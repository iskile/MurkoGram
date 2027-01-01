package tw.nekomimi.nekogram.summary

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.text.TextUtils
import androidx.browser.customtabs.CustomTabsClient
import androidx.browser.customtabs.CustomTabsIntent
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.LaunchActivity
import tw.nekomimi.nekogram.NekoConfig
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * The ChatGPT account of the user: signs in through the browser, keeps the tokens on this phone and asks the models of
 * the ChatGPT plan. The formats are in [ChatGptProtocol].
 */
object ChatGptClient {

    enum class Status {
        SIGNED_OUT,

        /** The user is in the browser. */
        BROWSER,

        /** The browser has come back, the account is being checked. */
        CHECKING,
        SIGNED_IN,
    }

    /** The plan or the share of it that the user has given to this app is used up. */
    class LimitException internal constructor(message: String, cause: Throwable) : IOException(message, cause)

    /** How the last attempt to sign in has ended. [error] is null after success. */
    class Result internal constructor(@JvmField val error: String?, @JvmField val isFirst: Boolean)

    private const val LOGIN_TIMEOUT_MS = 10 * 60 * 1000L
    // an access token lives for an hour, a question can take minutes
    private const val REFRESH_BEFORE_MS = 5 * 60 * 1000L
    private const val MODELS_MAX_AGE_MS = 6 * 60 * 60 * 1000L
    private const val MAX_BODY_BYTES = 8L * 1024 * 1024
    private const val MAX_KNOWN_ACCOUNTS = 5

    private val limitCodes = setOf("subscription_sharing_usage_limit_exceeded", "subscription_sharing_workplace_individual_usage_limit_exceeded")
    private val noPlanCodes = setOf("chatpass_v2_scope_not_authorized", "chatpass_v2_invalid_authorization_context")

    // not a part of NekoConfig: its settings can be exported
    private val preferences by lazy { ApplicationLoader.applicationContext.getSharedPreferences("chatgpt", Context.MODE_PRIVATE) }

    private val httpClient: OkHttpClient by lazy { AiClient.httpClient.newBuilder().callTimeout(60, TimeUnit.SECONDS).build() }

    // a refresh token works once, so there is one refresh at a time
    private val refreshLock = Any()

    @Volatile
    private var account: ChatGptProtocol.Account? = null

    // the ones that have signed in on this phone, without tokens, the last one first
    @Volatile
    private var known: List<ChatGptProtocol.Account> = emptyList()

    @Volatile
    private var models: List<ChatGptProtocol.Model> = emptyList()

    // these belong to the UI thread
    private val listeners = ArrayList<Runnable>()
    private var login: Login? = null
    private var result: Result? = null
    private var loadingModels = false

    private class Login(val attempt: ChatGptProtocol.Attempt) {
        @Volatile
        var server: ChatGptCallbackServer? = null

        @Volatile
        var isCanceled = false
        var isChecking = false
        val timeout = Runnable { finish(this, null, IOException(string(R.string.ChatGptTimeout))) }
    }

    init {
        account = preferences.getString("account", null)?.let { ChatGptProtocol.Account.fromJson(it) }
        known = preferences.getString("known", null)?.lines().orEmpty().mapNotNull { ChatGptProtocol.Account.fromJson(it) }
        models = preferences.getString("models", null)?.let { ChatGptProtocol.fromCache(it) }.orEmpty()
    }

    private fun string(id: Int): String = LocaleController.getString(id)

    @JvmStatic
    val isSignedIn: Boolean
        get() = account?.tokens != null

    /** UI thread. */
    @JvmStatic
    val status: Status
        get() = login?.let { if (it.isChecking) Status.CHECKING else Status.BROWSER } ?: if (isSignedIn) Status.SIGNED_IN else Status.SIGNED_OUT

    /** Of the account that has signed in the last, empty if there was none. */
    @JvmStatic
    val email: String
        get() = account?.email.orEmpty()

    /** The account has signed in, but ChatGPT does not let the app use its plan. */
    @JvmStatic
    val needsConsent: Boolean
        get() = account?.needsConsent == true

    /** Accounts to sign in to again, the last one first. */
    @JvmStatic
    fun getKnownAccounts(): List<ChatGptProtocol.Account> = known

    @JvmStatic
    fun addListener(listener: Runnable) {
        listeners.add(listener)
    }

    @JvmStatic
    fun removeListener(listener: Runnable) {
        listeners.remove(listener)
    }

    private fun notifyListeners() = ArrayList(listeners).forEach { it.run() }

    /** The result of the last sign-in, once. UI thread. */
    @JvmStatic
    fun takeResult(): Result? = result.also { result = null }

    // --- signing in ---

    /** Opens the browser. @param again one of [getKnownAccounts], null for another one. UI thread. */
    @JvmStatic
    fun signIn(activity: Activity, again: ChatGptProtocol.Account?) {
        cancelSignIn()
        result = null
        val hostId = preferences.getString("host", null) ?: "urn:uuid:${UUID.randomUUID()}".also { preferences.edit().putString("host", it).apply() }
        val login = Login(ChatGptProtocol.Attempt(hostId, string(R.string.Nekogram), again ?: takeUnfinished()))
        this.login = login
        AndroidUtilities.runOnUIThread(login.timeout, LOGIN_TIMEOUT_MS)
        val page = getPage()
        val isDark = Theme.getActiveTheme().isDark
        Thread({
            try {
                val server = ChatGptCallbackServer(login.attempt.state, page) { onCallback(login, it) }
                login.server = server
                server.start()
                AndroidUtilities.runOnUIThread {
                    if (login.isCanceled) {
                        server.close()
                        return@runOnUIThread
                    }
                    keepRunning()
                    try {
                        openBrowser(activity, login.attempt.getUrl(server.redirectUri), isDark)
                    } catch (e: ActivityNotFoundException) {
                        finish(login, null, IOException(string(R.string.ChatGptNoBrowser), e))
                    }
                }
            } catch (e: IOException) {
                AndroidUtilities.runOnUIThread { finish(login, null, e) }
            }
        }, "ChatGptLogin").start()
        notifyListeners()
    }

    /**
     * The client of an attempt that has failed after ChatGPT had registered the app, so that it is not registered twice.
     * Only once: if ChatGPT does not accept it, the next attempt starts anew.
     */
    private fun takeUnfinished(): ChatGptProtocol.Account? {
        val clientId = preferences.getString("unfinished", null) ?: return null
        preferences.edit().remove("unfinished").apply()
        return ChatGptProtocol.Account(clientId, "", "", null, false)
    }

    /**
     * A tab of the browser over the app: it knows the passwords and sessions of the browser, and the app sees nothing
     * of it. OpenAI refuses to sign in inside of a WebView.
     */
    private fun openBrowser(activity: Activity, url: HttpUrl, isDark: Boolean) {
        val tab = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .setColorScheme(if (isDark) CustomTabsIntent.COLOR_SCHEME_DARK else CustomTabsIntent.COLOR_SCHEME_LIGHT)
            .build()
        // without a package the ChatGPT app could take the address
        CustomTabsClient.getPackageName(activity, null)?.let { tab.intent.setPackage(it) }
        tab.launchUrl(activity, android.net.Uri.parse(url.toString()))
    }

    /** Android stops or freezes an app that is not on the screen, and then nobody would answer the browser. */
    private fun keepRunning() {
        val context = ApplicationLoader.applicationContext
        try {
            context.startService(Intent(context, ChatGptLoginService::class.java))
        } catch (e: Exception) {
            FileLog.e(e)
        }
    }

    private fun getPage(): String {
        val title = TextUtils.htmlEncode(string(R.string.ChatGptReturn))
        // the address with the code leaves the page at once
        return "<!doctype html><html><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\"><meta name=\"color-scheme\" content=\"light dark\">" +
                "<title>$title</title><p style=\"font:20px sans-serif;text-align:center;margin:30vh 24px 0\">$title</p><script>history.replaceState(null,'','/')</script></html>"
    }

    /** On a thread of the server. */
    private fun onCallback(login: Login, url: HttpUrl) {
        login.server?.close()
        AndroidUtilities.runOnUIThread {
            if (!login.isCanceled) {
                login.isChecking = true
                closeBrowser()
                notifyListeners()
            }
        }
        var clientId = ""
        var tokens: ChatGptProtocol.Tokens? = null
        val account = try {
            val grant = login.attempt.readCallback(url)
            clientId = grant.clientId
            if (known.none { it.clientId == clientId }) {
                preferences.edit().putString("unfinished", clientId).commit()
            }
            val now = System.currentTimeMillis()
            val response = send(login.attempt.buildTokenRequest(grant, login.server!!.redirectUri)) { status, body -> ChatGptProtocol.parseTokens(status, body, now) }
            tokens = response.tokens
            val keys = send(ChatGptProtocol.buildKeysRequest()) { status, body -> if (status == 200) body else throw ChatGptProtocol.apiError(status, body) }
            login.attempt.readAccount(grant, response, keys, now)
        } catch (e: IOException) {
            AndroidUtilities.runOnUIThread { finish(login, null, e) }
            tokens?.let { revoke(clientId, it) }
            return
        }
        val list = try {
            account.tokens?.let { requestModels(it.access) }
        } catch (e: IOException) {
            // the settings ask again
            FileLog.e(e)
            null
        }
        val received = tokens
        AndroidUtilities.runOnUIThread {
            val isTaken = finish(login, account, null, list)
            if (received != null && (!isTaken || account.tokens == null)) {
                Thread({ revoke(account.clientId, received) }, "ChatGptLogout").start()
            }
        }
    }

    /** The tab is in the task of the app, so bringing the app to the front closes it. */
    private fun closeBrowser() {
        val activity = LaunchActivity.instance ?: return
        try {
            activity.startActivity(
                Intent(activity, LaunchActivity::class.java).setAction(Intent.ACTION_MAIN)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            )
        } catch (e: Exception) {
            // the page asks the user to return
            FileLog.e(e)
        }
    }

    /** Returns false if the attempt is not needed any more. */
    private fun finish(login: Login, account: ChatGptProtocol.Account?, error: IOException?, list: List<ChatGptProtocol.Model>? = null): Boolean {
        if (login.isCanceled || this.login !== login) {
            return false
        }
        cancel(login)
        if (account != null) {
            save(account)
            // the models of another account are not offered to this one
            saveModels(list.orEmpty())
            preferences.edit().remove("unfinished").apply()
        }
        if (account?.needsConsent == true) {
            result = Result(string(R.string.ChatGptNoPlan), false)
        } else if (account != null) {
            result = Result(null, !preferences.getBoolean("welcomed", false))
            preferences.edit().putBoolean("welcomed", true).apply()
        } else if (error != null) {
            FileLog.e(error)
            result = Result(describe(error), false)
        }
        notifyListeners()
        return true
    }

    private fun cancel(login: Login) {
        login.isCanceled = true
        login.server?.close()
        AndroidUtilities.cancelRunOnUIThread(login.timeout)
        this.login = null
    }

    /** Opens the browser again: the tab was closed. UI thread. */
    @JvmStatic
    fun repeatSignIn(activity: Activity) = signIn(activity, login?.attempt?.known)

    /** UI thread. */
    @JvmStatic
    fun cancelSignIn() {
        login?.let {
            cancel(it)
            notifyListeners()
        }
    }

    /** Forgets the tokens here and at OpenAI. UI thread. */
    @JvmStatic
    fun signOut() {
        val old = account ?: return
        val tokens = old.tokens ?: return
        // at once: a refresh that is under way brings nothing back
        replace(old, old.with(null))
        notifyListeners()
        Thread({
            if (!revoke(old.clientId, tokens)) {
                AndroidUtilities.runOnUIThread {
                    // the user can disconnect the app in the settings of ChatGPT
                    result = Result(string(R.string.ChatGptNotRevoked), false)
                    notifyListeners()
                }
            }
        }, "ChatGptLogout").start()
    }

    private fun revoke(clientId: String, tokens: ChatGptProtocol.Tokens): Boolean = try {
        send(ChatGptProtocol.buildRevokeRequest(clientId, tokens)) { status, body -> if (status != 200) throw ChatGptProtocol.apiError(status, body) }
        true
    } catch (e: IOException) {
        FileLog.e(e)
        false
    }

    /** Returns false if the user has signed out or in since [old] was read. */
    @Synchronized
    private fun replace(old: ChatGptProtocol.Account?, new: ChatGptProtocol.Account): Boolean {
        if (account !== old) {
            return false
        }
        save(new)
        return true
    }

    @Synchronized
    private fun save(new: ChatGptProtocol.Account) {
        account = new
        known = (listOf(new.with(null)) + known.filter { it.clientId != new.clientId }).take(MAX_KNOWN_ACCOUNTS)
        // not later: the old refresh token does not work any more
        preferences.edit().putString("account", new.toJson()).putString("known", known.joinToString("\n") { it.toJson() }).commit()
    }

    // --- models ---

    /** The one the user has chosen if this account has it, or the default one. */
    @JvmStatic
    fun resolveModel(id: String): String {
        val list = models
        if (id.isNotEmpty() && (list.isEmpty() || list.any { it.id == id })) {
            return id
        }
        return ChatGptProtocol.chooseModel(list, NekoConfig.AI_OPENAI_DEFAULT_MODEL)?.id ?: NekoConfig.AI_OPENAI_DEFAULT_MODEL
    }

    @JvmStatic
    fun getModels(): List<ChatGptProtocol.Model> = models

    @JvmStatic
    fun getModelTitle(id: String): String = models.firstOrNull { it.id == id }?.title ?: id

    /** In tokens, 0 if unknown. */
    internal fun getContext(id: String): Int = models.firstOrNull { it.id == id }?.context ?: 0

    private fun saveModels(list: List<ChatGptProtocol.Model>) {
        models = list
        preferences.edit().putString("models", ChatGptProtocol.toCache(list)).putLong("models_at", if (list.isEmpty()) 0 else System.currentTimeMillis()).apply()
    }

    private fun requestModels(access: String): List<ChatGptProtocol.Model> = send(ChatGptProtocol.buildModelsRequest(access), ChatGptProtocol::parseModels)

    /** Loads the list when it is old. UI thread. */
    @JvmStatic
    fun refreshModels() {
        val age = System.currentTimeMillis() - preferences.getLong("models_at", 0)
        if (!isSignedIn || loadingModels || age in 0..MODELS_MAX_AGE_MS) {
            return
        }
        loadingModels = true
        val subject = account?.subject
        Thread({
            val list = try {
                requestModels(getAccess(null))
            } catch (e: IOException) {
                FileLog.e(e)
                null
            }
            AndroidUtilities.runOnUIThread {
                loadingModels = false
                if (list != null && isSignedIn && account?.subject == subject) {
                    saveModels(list)
                }
                notifyListeners()
            }
        }, "ChatGptModels").start()
    }

    // --- questions ---

    /** A token that is valid for the next minutes. @param refused the one that the server does not accept any more */
    @Throws(IOException::class)
    private fun getAccess(refused: String?): String {
        synchronized(refreshLock) {
            val old = account
            val tokens = old?.tokens ?: throw IOException(string(R.string.ChatGptSignedOut))
            if (tokens.access != refused && tokens.expiresAt - System.currentTimeMillis() > REFRESH_BEFORE_MS) {
                return tokens.access
            }
            val now = System.currentTimeMillis()
            val response = try {
                send(ChatGptProtocol.buildRefreshRequest(old, tokens)) { status, body -> ChatGptProtocol.parseTokens(status, body, now) }
            } catch (e: IOException) {
                if ((e as? ChatGptProtocol.ApiException)?.isSignedOut == true) {
                    replace(old, old.with(null))
                    AndroidUtilities.runOnUIThread { notifyListeners() }
                    throw IOException(string(R.string.ChatGptSignedOut), e)
                }
                throw e
            }
            val new = response.tokens
            // also without the plan: the old tokens do not work any more
            if (!replace(old, old.with(new, !response.hasPlan))) {
                new?.let { revoke(old.clientId, it) }
                throw IOException(string(R.string.ChatGptSignedOut))
            }
            if (new == null || !response.hasPlan) {
                AndroidUtilities.runOnUIThread { notifyListeners() }
                throw ChatGptProtocol.NoPlanException()
            }
            return new.access
        }
    }

    @Throws(IOException::class)
    internal fun execute(handle: AiClient.Task, model: String, system: String, user: String, pictures: List<ByteArray>, search: Boolean, effort: AiEffort): AiProtocol.Answer {
        try {
            val access = getAccess(null)
            return try {
                ask(handle, access, model, system, user, pictures, search, effort)
            } catch (e: ChatGptProtocol.ApiException) {
                // the user can have disconnected the app in the settings of ChatGPT: the refresh tells
                if (e.status != 401) throw e
                ask(handle, getAccess(access), model, system, user, pictures, search, effort)
            }
        } catch (e: AiProtocol.TooLongException) {
            throw e
        } catch (e: IOException) {
            if (search && e is ChatGptProtocol.ApiException && isAboutSearch(e) && !handle.isCanceled) {
                // the plan or the model can be without the search of the web; an error of this try is thrown as it is
                return execute(handle, model, AiProtocol.withoutWeb(system), user, pictures, false, effort).withoutSearch(describe(e))
            }
            val code = (e as? ChatGptProtocol.ApiException)?.code
            if (code in noPlanCodes) {
                account?.let { replace(it, it.with(it.tokens, true)) }
                AndroidUtilities.runOnUIThread { notifyListeners() }
            }
            throw when {
                code in limitCodes -> LimitException(describe(e), e)
                pictures.isNotEmpty() && isAboutPictures(e) -> AiProtocol.PicturesException(IOException(describe(e), e))
                else -> IOException(describe(e), e)
            }
        }
    }

    private fun isAboutSearch(e: ChatGptProtocol.ApiException): Boolean {
        return e.status in setOf(400, 403, 404, 422) && e.code !in limitCodes && e.code !in knownCodes
    }

    // errors that say what is wrong: the same request in another form gets the same one
    private val knownCodes = noPlanCodes + setOf("access_denied", "subscription_sharing_user_not_eligible", "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable", "model_not_found")

    private fun ask(handle: AiClient.Task, access: String, model: String, system: String, user: String, pictures: List<ByteArray>, search: Boolean, effort: AiEffort): AiProtocol.Answer {
        val call = AiClient.httpClient.newCall(ChatGptProtocol.buildRequest(access, model, system, user, pictures, search, effort))
        start(handle, call)
        call.execute().use { response ->
            if (response.code != 200) {
                throw ChatGptProtocol.apiError(response.code, response.peekBody(MAX_BODY_BYTES).string())
            }
            return ChatGptProtocol.readAnswer(response.body.source())
        }
    }

    private fun start(handle: AiClient.Task, call: Call) {
        handle.call = call
        if (handle.isCanceled) {
            call.cancel()
        }
    }

    private fun <T> send(request: Request, read: (Int, String) -> T): T = httpClient.newCall(request).execute().use { response ->
        read(response.code, response.peekBody(MAX_BODY_BYTES).string())
    }

    /** What to tell the user: the codes are from the documentation of OpenAI, the rest is shown as the server says it. */
    /** Without the errors that say what is wrong. */
    private fun isAboutPictures(error: IOException): Boolean {
        return error is ChatGptProtocol.ApiException && error.code !in knownCodes && error.status != 500 && AiProtocol.canBeAboutPictures(error.status)
    }

    private fun describe(error: IOException): String {
        if (error is ChatGptProtocol.NoPlanException) {
            return string(R.string.ChatGptNoPlan)
        }
        return when ((error as? ChatGptProtocol.ApiException)?.code) {
            "access_denied" -> string(R.string.ChatGptDenied)
            in limitCodes -> string(R.string.ChatGptLimit)
            in noPlanCodes -> string(R.string.ChatGptNoPlan)
            "subscription_sharing_user_not_eligible" -> string(R.string.ChatGptNotEligible)
            "subscription_sharing_usage_unavailable", "subscription_sharing_user_unavailable" -> string(R.string.ChatGptUnavailable)
            "model_not_found" -> string(R.string.ChatGptNoModel)
            else -> error.localizedMessage?.takeIf { it.isNotBlank() } ?: string(R.string.ErrorOccurred)
        }
    }
}
