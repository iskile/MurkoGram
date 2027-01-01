package tw.nekomimi.nekogram.summary

import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import okio.ByteString
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.EOFException
import java.io.IOException
import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.RSAPublicKeySpec

/**
 * Sign in with ChatGPT and the use of the user's ChatGPT plan, as OpenAI offers them to open-source apps:
 * https://developers.openai.com/siwc/token-sharing-open-source. There is no key and no registration of the app: each
 * account gets a client ID of its own when it signs in for the first time.
 * Has no Android or app dependencies, so it is unit-tested on the JVM (ChatGptProtocolTest).
 */
object ChatGptProtocol {

    /** Where the user sees what the plan was spent on and limits this app. */
    const val USAGE_URL = "https://chatgpt.com/settings/usage"

    private const val ISSUER = "https://auth.openai.com"
    private const val AUTHORIZE_URL = "$ISSUER/api/accounts/authorize"
    private const val TOKEN_URL = "$ISSUER/api/accounts/oauth/token"
    private const val REVOKE_URL = "$ISSUER/api/accounts/oauth/revoke"
    private const val KEYS_URL = "$ISSUER/.well-known/jwks.json"
    private const val RESOURCE = "https://api.openai.com/v1"

    private const val NEW_CLIENT = "dynamic_agent_client"
    private const val PLAN_SCOPE = "chatgpt.tokens.use.direct"
    private const val SCOPES = "openid profile email offline_access resource.invoke $PLAN_SCOPE"

    private const val MAX_ERROR_CHARS = 400
    // one event of an answer; the last one repeats the whole answer
    private const val MAX_EVENT_BYTES = 8L * 1024 * 1024
    private const val MAX_ANSWER_CHARS = 1024 * 1024
    // the clock of a phone can be wrong, and the nonce already proves that the token is new
    private const val CLOCK_SKEW_SECONDS = 24 * 60 * 60L

    // a refresh token that cannot be used any more, whatever the reason
    private val busyCodes = setOf("rate_limit_exceeded", "slow_down", "server_is_overloaded")
    private val signedOutCodes = setOf(
        "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused",
    )

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val random = SecureRandom()

    /** [code]: the name of the error, empty if the server gives none. */
    class ApiException(message: String, @JvmField val status: Int, @JvmField val code: String) : IOException(message) {

        /** The code that HTTP has for it: what goes wrong in the middle of an answer comes after the code 200. */
        val httpStatus: Int
            get() = when {
                status != 200 -> status
                code in busyCodes -> 429
                code == "server_error" -> 500
                else -> status
            }

        /** Of a refresh only: the user has to sign in again. */
        val isSignedOut: Boolean
            get() = code in signedOutCodes
    }

    /** The user has signed in, but without the permission to use the plan. */
    class NoPlanException : IOException("The use of the ChatGPT plan is not allowed")

    /** [clientId] stays with the account after signing out, so that the next time ChatGPT recognizes the app. */
    class Account(
        @JvmField val clientId: String,
        /** Empty while the account behind the client is not known yet. */
        @JvmField val subject: String,
        @JvmField val email: String,
        /** Null after signing out. */
        @JvmField val tokens: Tokens?,
        /** The app may not use the plan: ChatGPT has to ask the user again, which it does not do by itself. */
        @JvmField val needsConsent: Boolean,
    ) {
        fun with(tokens: Tokens?, needsConsent: Boolean = this.needsConsent) = Account(clientId, subject, email, tokens, needsConsent)

        fun toJson(): String {
            val json = JSONObject().put("client", clientId).put("subject", subject).put("email", email).put("consent", needsConsent)
            if (tokens != null) {
                json.put("access", tokens.access).put("refresh", tokens.refresh).put("expires", tokens.expiresAt)
            }
            return json.toString()
        }

        companion object {
            fun fromJson(text: String): Account? = try {
                val json = JSONObject(text)
                val tokens = if (json.has("refresh")) Tokens(json.getString("access"), json.getString("refresh"), json.getLong("expires")) else null
                Account(json.getString("client"), json.getString("subject"), json.getString("email"), tokens, json.optBoolean("consent"))
            } catch (_: JSONException) {
                null
            }
        }
    }

    /** [expiresAt]: of the access token, in milliseconds of the system clock. */
    class Tokens(@JvmField val access: String, @JvmField val refresh: String, @JvmField val expiresAt: Long)

    /** [tokens] can be null only without the permission to use the plan, [hasPlan]. */
    class TokenResponse(@JvmField val tokens: Tokens?, @JvmField val idToken: String, @JvmField val hasPlan: Boolean)

    /** [context] in tokens, 0 if unknown. */
    class Model(@JvmField val id: String, @JvmField val title: String, @JvmField val context: Int)

    /**
     * One attempt to sign in.
     *
     * @param known the account to sign in to again, or the client that was issued to an unfinished attempt; null for a new one
     */
    class Attempt(private val hostId: String, private val appName: String, @JvmField val known: Account?) {

        @JvmField
        val state = randomText()
        internal val nonce = randomText()
        private val verifier = randomText()

        /** The page to open in the browser. */
        fun getUrl(redirectUri: String): HttpUrl {
            val url = AUTHORIZE_URL.toHttpUrl().newBuilder()
                .addQueryParameter("client_id", known?.clientId ?: NEW_CLIENT)
                .addQueryParameter("ext_agent_host_id", hostId)
                .addQueryParameter("response_type", "code")
                .addQueryParameter("redirect_uri", redirectUri)
                .addQueryParameter("scope", SCOPES)
                .addQueryParameter("resource", RESOURCE)
                .addQueryParameter("state", state)
                .addQueryParameter("nonce", nonce)
                .addQueryParameter("code_challenge_method", "S256")
                .addQueryParameter("code_challenge", verifier.encodeUtf8().sha256().base64Url().trimEnd('='))
            if (known == null) {
                url.addQueryParameter("agent_name_hint", appName)
            } else {
                if (known.email.isNotEmpty()) {
                    url.addQueryParameter("login_hint", known.email)
                }
                if (known.needsConsent) {
                    url.addQueryParameter("prompt", "consent")
                }
            }
            return url.build()
        }

        /** Reads the address the browser comes back to. Its state is checked by [ChatGptCallbackServer]. */
        @Throws(IOException::class)
        fun readCallback(url: HttpUrl): Grant {
            url.queryParameter("error")?.let {
                throw ApiException(url.queryParameter("error_description")?.take(MAX_ERROR_CHARS) ?: it, 0, it)
            }
            val issued = url.queryParameter("client_id")
            // signing in again may leave it out
            val clientId = issued ?: known?.clientId
            val code = url.queryParameter("code")
            if (code.isNullOrEmpty() || clientId.isNullOrBlank() || clientId == NEW_CLIENT || (known != null && known.clientId != clientId)) {
                throw IOException("ChatGPT has not registered the app")
            }
            return Grant(clientId, code)
        }

        fun buildTokenRequest(grant: Grant, redirectUri: String): Request = post(
            TOKEN_URL,
            "grant_type" to "authorization_code",
            "client_id" to grant.clientId,
            "code" to grant.code,
            "code_verifier" to verifier,
            "redirect_uri" to redirectUri,
            "resource" to RESOURCE,
        )

        /**
         * The account can come without tokens, see [Account.needsConsent].
         *
         * @param keys the answer to [buildKeysRequest]
         */
        @Throws(IOException::class)
        fun readAccount(grant: Grant, response: TokenResponse, keys: String, now: Long): Account {
            val claims = verifyIdToken(response.idToken, keys, grant.clientId, nonce, now)
            val subject = claims.optString("sub")
            if (known != null && known.subject.isNotEmpty() && known.subject != subject) {
                throw IOException("Another ChatGPT account has signed in")
            }
            return Account(grant.clientId, subject, if (claims.isNull("email")) "" else claims.optString("email"), response.tokens.takeIf { response.hasPlan }, !response.hasPlan)
        }
    }

    class Grant(@JvmField val clientId: String, @JvmField val code: String)

    private fun randomText(): String = ByteArray(32).also { random.nextBytes(it) }.toByteString().base64Url().trimEnd('=')

    private fun post(url: String, vararg fields: Pair<String, String>): Request {
        val form = FormBody.Builder()
        fields.forEach { (name, value) -> form.add(name, value) }
        return Request.Builder().url(url).header("Accept", "application/json").post(form.build()).build()
    }

    fun buildKeysRequest(): Request = Request.Builder().url(KEYS_URL).build()

    fun buildRefreshRequest(account: Account, tokens: Tokens): Request = post(
        TOKEN_URL,
        "grant_type" to "refresh_token",
        "client_id" to account.clientId,
        "refresh_token" to tokens.refresh,
        "resource" to RESOURCE,
    )

    fun buildRevokeRequest(clientId: String, tokens: Tokens): Request = post(
        REVOKE_URL,
        "token" to tokens.refresh,
        "token_type_hint" to "refresh_token",
        "client_id" to clientId,
    )

    @Throws(IOException::class)
    fun parseTokens(status: Int, body: String, now: Long): TokenResponse {
        val json = parse(body)
        if (status != 200) {
            throw apiError(status, json, body)
        }
        val access = json?.text("access_token").orEmpty()
        val refresh = json?.text("refresh_token").orEmpty()
        val seconds = json?.optLong("expires_in") ?: 0
        // left out when it is what the app has asked for
        val hasPlan = json?.text("scope")?.let { PLAN_SCOPE in it.trim().split(' ') } ?: true
        // the HTTP client would refuse other characters with an error that quotes the token
        val isComplete = refresh.isNotEmpty() && seconds > 0 && AiProtocol.cleanKey(access) == access
        // there is a refresh token only for the use of the plan
        if (json == null || access.isEmpty() || (hasPlan && !isComplete)) {
            throw IOException("Unexpected answer to the sign-in")
        }
        return TokenResponse(if (isComplete) Tokens(access, refresh, now + seconds * 1000) else null, json.text("id_token").orEmpty(), hasPlan)
    }

    /** Returns the claims of a token that OpenAI has signed for this client and this attempt. */
    @Throws(IOException::class)
    internal fun verifyIdToken(token: String, keys: String, clientId: String, nonce: String, now: Long): JSONObject {
        try {
            val parts = token.split('.')
            val header = JSONObject(parts[0].decode().utf8())
            val claims = JSONObject(parts[1].decode().utf8())
            val signed = "${parts[0]}.${parts[1]}".toByteArray()
            val signature = parts[2].decode().toByteArray()
            val list = JSONObject(keys).getJSONArray("keys")
            val isSigned = header.getString("alg") == "RS256" && (0 until list.length()).map { list.getJSONObject(it) }.any {
                it.optString("kty") == "RSA" && it.optString("kid") == header.optString("kid") && Signature.getInstance("SHA256withRSA").run {
                    initVerify(KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(it.number("n"), it.number("e"))))
                    update(signed)
                    verify(signature)
                }
            }
            val audience = claims.get("aud").let { if (it is JSONArray) (0 until it.length()).map(it::getString) else listOf(it) }
            if (isSigned && claims.getString("iss") == ISSUER && clientId in audience && (audience.size == 1 || claims.optString("azp") == clientId) &&
                claims.getString("nonce") == nonce && claims.getString("sub").isNotEmpty() && claims.getLong("exp") + CLOCK_SKEW_SECONDS > now / 1000) {
                return claims
            }
        } catch (e: Exception) {
            if (e !is JSONException && e !is GeneralSecurityException && e !is IllegalArgumentException && e !is IndexOutOfBoundsException) {
                throw e
            }
        }
        throw IOException("The identity of the ChatGPT account is not confirmed")
    }

    // okio reads the URL-safe alphabet too
    private fun String.decode(): ByteString = decodeBase64() ?: throw IllegalArgumentException()

    private fun JSONObject.number(name: String) = BigInteger(1, getString(name).decode().toByteArray())

    fun buildModelsRequest(access: String): Request = Request.Builder().url("$RESOURCE/models").header("Authorization", "Bearer $access").build()

    /** The models of the account, in the order of the server. */
    @Throws(IOException::class)
    fun parseModels(status: Int, body: String): List<Model> {
        val json = parse(body)
        if (status != 200) {
            throw apiError(status, json, body)
        }
        return readModels(json?.optJSONArray("models")).ifEmpty { throw IOException("ChatGPT offers no models to this account") }
    }

    private fun readModels(list: JSONArray?): List<Model> = (0 until (list?.length() ?: 0)).mapNotNull { list?.optJSONObject(it) }
        .filter { it.optString("visibility") == "list" && it.optBoolean("supported_in_api", true) }
        .mapNotNull { model -> model.text("slug")?.let { Model(it, model.text("display_name") ?: it, model.optInt("context_window")) } }

    /** [models] as [fromCache] reads them. */
    fun toCache(models: List<Model>): String = JSONArray(models.map {
        JSONObject().put("slug", it.id).put("display_name", it.title).put("context_window", it.context).put("visibility", "list")
    }).toString()

    fun fromCache(text: String): List<Model> = try {
        readModels(JSONArray(text))
    } catch (_: JSONException) {
        emptyList()
    }

    /** While the user has chosen none: [preferred], else one of the same size, as the first one can be the most expensive. */
    fun chooseModel(models: List<Model>, preferred: String): Model? {
        return models.firstOrNull { it.id == preferred } ?: models.firstOrNull { it.id.endsWith(preferred.substringAfterLast('-')) } ?: models.firstOrNull()
    }

    /** [pictures]: JPEG files that belong to the question. [search]: the model may search the web by itself. */
    @JvmStatic
    @JvmOverloads
    fun buildRequest(access: String, model: String, system: String, user: String, pictures: List<ByteArray> = emptyList(), search: Boolean = false, effort: AiEffort = AiEffort.DEFAULT): Request {
        val content: Any = if (pictures.isEmpty()) user else JSONArray().apply {
            pictures.forEach { put(JSONObject().put("type", "input_image").put("image_url", AiProtocol.dataUrl(it))) }
            put(JSONObject().put("type", "input_text").put("text", user))
        }
        // the plan is served only as a stream of events and with nothing stored
        val body = JSONObject()
            .put("model", model)
            .put("instructions", system)
            .put("input", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
            .put("store", false)
            .put("stream", true)
        AiEffort.ofOpenAi(effort, model, false)?.let { body.put("reasoning", JSONObject().put("effort", it)) }
        if (search) {
            // only what the search has stored: a message or a page cannot make the service load an address of its choice
            body.put("tools", JSONArray().put(JSONObject().put("type", "web_search").put("external_web_access", false)))
        }
        return Request.Builder()
            .url("$RESOURCE/responses")
            .header("Authorization", "Bearer $access")
            .header("Accept", "text/event-stream")
            .post(body.toString().toRequestBody(jsonMediaType))
            .build()
    }

    /** Reads the answer to [buildRequest] while it is being written. */
    @Throws(IOException::class)
    fun readAnswer(source: BufferedSource): AiProtocol.Answer {
        val text = StringBuilder()
        val refusal = StringBuilder()
        val sources = AiProtocol.Sources()
        // all the named pages, also the ones that there is no room for below the answer
        val cited = HashSet<String>()
        val queries = ArrayList<String>()
        fun readSource(annotation: JSONObject?) {
            if (annotation?.optString("type") == "url_citation") {
                val url = withoutMark(annotation.text("url") ?: return)
                if (cited.size < MAX_CITED) cited.add(url)
                sources.add(url, annotation.text("title").orEmpty())
            }
        }
        // the pages and the searches come one by one and once more with the end of the answer
        fun readItem(item: JSONObject?) {
            if (item?.optString("type") == "web_search_call") {
                val action = item.optJSONObject("action")?.takeIf { it.optString("type") == "search" } ?: return
                action.text("query")?.let { queries.add(it) }
                val all = action.optJSONArray("queries")
                (0 until (all?.length() ?: 0)).forEach { index -> (all?.opt(index) as? String)?.let { queries.add(it) } }
            }
            val content = item?.optJSONArray("content")
            for (i in 0 until (content?.length() ?: 0)) {
                val annotations = content?.optJSONObject(i)?.optJSONArray("annotations")
                (0 until (annotations?.length() ?: 0)).forEach { readSource(annotations?.optJSONObject(it)) }
            }
        }

        fun finish(cut: Boolean) = AiProtocol.Answer(withoutCitations(text.toString(), cited).trim(), cut, sources.list, AiProtocol.queries(queries))
        while (true) {
            val line = try {
                source.readUtf8LineStrict(MAX_EVENT_BYTES)
            } catch (_: EOFException) {
                throw IOException("The answer has stopped before its end")
            }
            if (!line.startsWith("data:")) {
                continue
            }
            val event = parse(line.substring(5)) ?: continue
            when (event.optString("type")) {
                "response.output_text.delta" -> text.append(event.optString("delta"))
                "response.refusal.delta" -> refusal.append(event.optString("delta"))
                "response.output_text.annotation.added" -> readSource(event.optJSONObject("annotation"))
                "response.output_item.done" -> readItem(event.optJSONObject("item"))
                "response.completed" -> {
                    if (text.isBlank()) {
                        throw AiProtocol.NoTextException(refusal.toString().ifBlank { "Empty response" }, refusal.isNotBlank())
                    }
                    val output = event.optJSONObject("response")?.optJSONArray("output")
                    (0 until (output?.length() ?: 0)).forEach { readItem(output?.optJSONObject(it)) }
                    return finish(false)
                }

                "response.incomplete" -> {
                    val reason = event.optJSONObject("response")?.optJSONObject("incomplete_details")?.text("reason")
                    if (reason != "max_output_tokens" || text.isBlank()) {
                        throw AiProtocol.NoTextException("The answer is incomplete (${reason ?: "unknown reason"})", reason == "content_filter")
                    }
                    return finish(true)
                }

                "response.failed" -> throw apiError(200, event.optJSONObject("response"), line)
                "error" -> throw apiError(200, event, line)
            }
            if (text.length > MAX_ANSWER_CHARS) {
                throw IOException("The answer is too long")
            }
        }
    }

    /** The service signs the addresses that it gives with its name: the site need not know where the reader comes from. */
    internal fun withoutMark(url: String): String {
        return url.replace(Regex("([?&])utm_source=(?:openai|chatgpt\\.com)(&|$)")) { if (it.groupValues[2].isEmpty()) "" else it.groupValues[1] }
    }

    /**
     * The model writes its sources into the text as Markdown links. They are shown below the answer, and only the ones
     * that the service names are links there: a mark like "([site.com](https://site.com/page))" goes away, and of a link
     * inside of a sentence, like "as [Reuters](https://…) writes", the words stay. [cited]: the addresses that the
     * service names.
     */
    internal fun withoutCitations(text: String, cited: Collection<String>): String {
        if (cited.isEmpty() || text.indexOf("](") < 0) {
            return text
        }
        return citation.replace(text) {
            val (space, open, words, url, close) = it.destructured
            when {
                withoutMark(url) !in cited -> it.value
                open.isNotEmpty() && close.isNotEmpty() -> ""
                else -> space + open + words + close
            }
        }
    }

    // an address can have one pair of brackets in it, like ".../wiki/Mercury_(planet)"; all parts have a limit
    private val citation = Regex("( ?)(\\(?)\\[([^\\]\\n]{0,200})]\\((https?://[^\\s()]{1,2000}(?:\\([^\\s()]{0,200}\\)[^\\s()]{0,2000})?)\\)(\\)?)")
    private const val MAX_CITED = 200

    /** The errors of the sign-in are {"error": "code"}, those of the API {"error": {"code", "message"}} or {"detail": "text"}. */
    fun apiError(status: Int, body: String): IOException = apiError(status, parse(body), body)

    private fun apiError(status: Int, json: JSONObject?, body: String): IOException {
        val error = json?.optJSONObject("error") ?: json?.optJSONObject("detail") ?: json
        val code = error?.text("code") ?: json?.takeIf { it.optJSONObject("error") == null }?.text("error") ?: ""
        val details = error?.text("message") ?: json?.text("error_description") ?: json?.takeIf { it.optJSONObject("detail") == null }?.text("detail")
            ?: code.ifEmpty { body.trim() }
        val message = listOf(if (status == 200) "" else "HTTP $status", details.take(MAX_ERROR_CHARS)).filter { it.isNotEmpty() }.joinToString(": ")
        return AiProtocol.tooLong(status, JSONObject().put("error", JSONObject().put("code", code)), details, message) ?: ApiException(message, status, code)
    }

    private fun parse(text: String): JSONObject? = try {
        JSONObject(text)
    } catch (_: JSONException) {
        null
    }

    private fun JSONObject.text(name: String): String? = if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

    internal fun isSame(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
