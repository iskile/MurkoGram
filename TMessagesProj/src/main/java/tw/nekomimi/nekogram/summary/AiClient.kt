package tw.nekomimi.nekogram.summary

import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import tw.nekomimi.nekogram.NekoConfig
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Sends one system + user prompt to a model: to an AI provider (OpenAI-compatible, Anthropic or Gemini)
 * with the user's own API key, to ChatGPT with the user's plan, or to the one on this device. The wire formats are
 * in [AiProtocol] and [ChatGptProtocol].
 */
object AiClient {

    // an answer is a few kilobytes of text, with a search of the web also the pages that it has found; a broken server must not fill the memory
    private const val MAX_RESPONSE_BYTES = 8L * 1024 * 1024

    // a long search of the web comes in several answers
    private const val MAX_PAUSES = 3

    // Gemini takes requests up to 20 MB, and a recording grows by a third in one
    private const val MAX_AUDIO_BYTES = 14 * 1024 * 1024

    internal val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30L, TimeUnit.SECONDS)
            .readTimeout(300L, TimeUnit.SECONDS)
            .writeTimeout(120L, TimeUnit.SECONDS)
            // HTTP/2 only: a connection lost while the model is thinking fails in a minute, not at the read timeout
            .pingInterval(30L, TimeUnit.SECONDS)
            // a redirect would carry the chat text, and for two of the providers the key, to another address
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    fun interface Callback {
        /** Called on the UI thread; exactly one of the arguments is non-null. */
        fun onResult(answer: AiProtocol.Answer?, error: Throwable?)
    }

    class Task internal constructor() {
        @Volatile
        internal var call: Call? = null

        @Volatile
        var isCanceled = false
            private set

        /** The same caller has asked it after this one: they are cancelled together. */
        @Volatile
        @JvmField
        var next: Task? = null

        fun cancel() {
            isCanceled = true
            call?.cancel()
            next?.cancel()
        }
    }

    // a model on the device gets a long chat in parts of about a hundred messages
    private const val DEVICE_PART_TOKENS = 3000
    // of the instructions and the template of a question, about
    private const val DEVICE_SYSTEM_TOKENS = 800
    // of all the parts, by NekoConfig.aiSummaryVolume: small, medium, large
    private val DEVICE_VOLUME_TOKENS = intArrayOf(9000, 15000, 24000)

    /** A model with a small context gets as many messages as the others, in more parts. */
    internal fun getDeviceParts(volume: Int, maxPromptTokens: Int): Int {
        val part = minOf(DEVICE_PART_TOKENS, maxPromptTokens - DEVICE_SYSTEM_TOKENS)
        return (DEVICE_VOLUME_TOKENS[volume] + part - 1) / part
    }

    // by Target.setup, until the app is closed: what a model that has refused an effort has taken instead
    private val learnedEfforts = ConcurrentHashMap<String, AiEffort>()
    // by Target.key, until the app is closed: how long a question may be, in estimated tokens, and the context the model has
    private val learnedPrompts = ConcurrentHashMap<String, Int>()
    private val learnedContexts = ConcurrentHashMap<String, Int>()

    /**
     * A provider and its model, as the settings choose them for a type of chats. [chats]: this type, one of
     * NekoConfig.AI_CHATS_*, or -1.
     */
    class Target internal constructor(@JvmField val provider: Int, @JvmField val model: String, @JvmField val chats: Int = -1, effort: AiEffort = AiEffort.DEFAULT) {

        /** The messages do not leave the device. */
        @JvmField
        val isDevice = provider == NekoConfig.AI_PROVIDER_DEVICE || provider == NekoConfig.AI_PROVIDER_AICORE

        /** [isDevice], or the server is in the network of the user. */
        val staysHome: Boolean
            get() = isDevice || config?.let { it.provider == AiProtocol.Provider.OPENAI && AiProtocol.isLocalHost(AiProtocol.destination(it)) } == true

        private val isAiCore = provider == NekoConfig.AI_PROVIDER_AICORE

        private val isOpenAi = provider == NekoConfig.AI_PROVIDER_OPENAI

        private val isChatGpt = provider == NekoConfig.AI_PROVIDER_CHATGPT

        private val isRouter = provider == NekoConfig.AI_PROVIDER_OPENROUTER

        /** A model on the phone does not think. */
        @JvmField
        val effort = if (isDevice) AiEffort.DEFAULT else effort

        internal val config: AiProtocol.Config? = when (provider) {
            NekoConfig.AI_PROVIDER_DEVICE, NekoConfig.AI_PROVIDER_AICORE, NekoConfig.AI_PROVIDER_CHATGPT -> null
            NekoConfig.AI_PROVIDER_ANTHROPIC -> AiProtocol.Config(AiProtocol.Provider.ANTHROPIC, "", NekoConfig.aiAnthropicKey, model)
            NekoConfig.AI_PROVIDER_GEMINI -> AiProtocol.Config(AiProtocol.Provider.GEMINI, "", NekoConfig.aiGeminiKey, model)
            NekoConfig.AI_PROVIDER_OPENROUTER -> AiProtocol.Config(AiProtocol.Provider.OPENROUTER, "", NekoConfig.aiRouterKey, model, maxOutput = OpenRouter.getMaxOutput(OpenRouterClient.getMaxOutput(model), OpenRouterClient.getContext(model)), isPrivate = NekoConfig.aiRouterPrivate)
            else -> AiProtocol.Config(AiProtocol.Provider.OPENAI, NekoConfig.aiOpenAiBaseUrl, NekoConfig.aiOpenAiKey, model)
        }

        /** Changes when another provider, server or model would answer. */
        @JvmField
        val key: String = "$provider|${config?.baseUrl?.trim().orEmpty()}|${model.trim()}"

        /** Changes also when the same model would think longer: for the answers that are kept. */
        @JvmField
        val setup: String = if (this.effort == AiEffort.DEFAULT) key else "$key|${this.effort}"

        /** The same model would answer in the same way, with the same key of the account and with the same choice of who may keep the texts. */
        fun isSame(other: Target) = setup == other.setup && config?.apiKey == other.config?.apiKey && config?.isPrivate == other.config?.isPrivate

        /** For what is not the answer itself: the words of a search, the check of a post. */
        fun forHelp() = Target(provider, model, chats, AiEffort.byId(NekoConfig.aiHelpEffort))

        /** The model on the device or the host the messages are sent to, to show it to the user. */
        val destination: String
            get() = config?.let { AiProtocol.destination(it) } ?: when {
                isChatGpt -> "ChatGPT"
                isAiCore -> AiCoreClient.resolve(AiCoreModel.byId(model)).title
                else -> AiDeviceModel.byId(model).title
            }

        /** [destination] with the model: one host can answer for two types of chats with different models. */
        val title: String
            get() = when {
                isDevice -> destination
                isChatGpt -> "$destination, ${ChatGptClient.getModelTitle(model)}"
                else -> "$destination, ${model.trim()}"
            }

        /** There is a key or an account, or the model is downloaded. AICore tells the state of its model only when it is asked. */
        val isReady: Boolean
            get() {
                if (isAiCore) {
                    return AiCoreClient.isInstalled
                }
                if (isChatGpt) {
                    return ChatGptClient.isSignedIn
                }
                val config = config ?: return AiModelStore.isSupported && AiModelStore.isReady(AiDeviceModel.byId(model))
                // local servers (Ollama, LM Studio, ...) accept requests without a key
                return AiProtocol.cleanKey(config.apiKey).isNotEmpty() ||
                        (config.provider == AiProtocol.Provider.OPENAI && config.baseUrl.trim().trimEnd('/') != NekoConfig.AI_OPENAI_DEFAULT_BASE_URL)
            }

        /** Longest question in tokens, 0 if only the volume from the settings limits it. */
        val maxPromptTokens: Int
            get() = when {
                isAiCore -> AiCoreClient.getMaxPromptTokens(AiCoreModel.byId(model))
                isDevice -> AiDeviceClient.getMaxPromptTokens(AiDeviceModel.byId(model))
                else -> {
                    val context = if (isOpenAi) NekoConfig.aiOpenAiContext else if (isChatGpt) ChatGptClient.getContext(model) else if (isRouter) OpenRouterClient.getContext(model) else 0
                    listOf(if (context > 0) AiProtocol.promptTokens(context) else 0, learnedPrompts[key] ?: 0).filter { it > 0 }.minOrNull() ?: 0
                }
            }

        /** The model has refused a question of [estimate] tokens as too long: the next ones are shorter. */
        fun learn(error: AiProtocol.TooLongException, estimate: Int) {
            val prompt = AiProtocol.shorten(estimate, error.limit, error.actual)
            learnedPrompts[key] = prompt
            learnedContexts[key] = if (error.limit > 0) error.limit else prompt * 4 / 3
        }

        /** The settings can keep [learn] for the next start: as the context of the server or as a smaller volume. */
        val canSaveLimit: Boolean
            get() = !isDevice && learnedContexts.containsKey(key) && !NekoConfig.isAiLimitHintHidden(key) && (isOpenAi || NekoConfig.aiSummaryVolume > 0)

        fun saveLimit() {
            if (isOpenAi) {
                NekoConfig.setAiOpenAiContext(learnedContexts[key] ?: return)
            } else {
                NekoConfig.setAiSummaryVolume(maxOf(0, NekoConfig.aiSummaryVolume - 1))
            }
        }

        /** How many questions one long chat may take. */
        @JvmField
        val maxParts = when {
            // more of them in a row can be refused to save the battery
            isAiCore -> 6
            isDevice -> getDeviceParts(NekoConfig.aiSummaryVolume, maxPromptTokens)
            else -> 1
        }

        /** The provider has a search of the web that its model can use by itself, see [complete]. */
        @JvmField
        val canSearch = isChatGpt || config?.let { AiProtocol.canSearch(it.provider) } == true

        /** Pictures in one question, 0 if the model sees none. */
        @JvmField
        val maxPictures = when {
            isAiCore -> 1
            isDevice -> AiDeviceModel.byId(model).maxPictures
            else -> 4
        }

        /** The longer side of a picture. A model on the phone makes it smaller itself, and there is little room on the way to it. */
        @JvmField
        val pictureSize = if (isDevice) 800 else 1280

        /** Longest part of a chat in tokens, 0 if it takes the whole prompt, see [SummaryPrompt.Limits]. */
        @JvmField
        val partTokens = if (isDevice && !isAiCore) DEVICE_PART_TOKENS else 0

        /** Why [isReady] is false. */
        val notReadyText: String
            get() = when {
                isAiCore -> LocaleController.getString(R.string.AiCoreMissing)
                isChatGpt -> LocaleController.getString(R.string.ChatGptSignedOut)
                !isDevice -> LocaleController.formatString(R.string.AiSummaryNotConfigured, destination)
                AiModelStore.isSupported -> LocaleController.formatString(R.string.AiDeviceNotDownloaded, destination)
                else -> LocaleController.getString(R.string.AiDeviceUnsupported)
            }

        internal fun execute(handle: Task, system: String, user: String, pictures: List<ByteArray> = emptyList(), search: Boolean = false, stable: Int = 0): AiProtocol.Answer {
            var asked = learnedEfforts[setup] ?: effort
            while (true) {
                try {
                    val answer = execute(handle, asked, system, user, pictures, search, stable)
                    if (asked != effort) {
                        learnedEfforts[setup] = asked
                    }
                    return answer
                } catch (e: IOException) {
                    if (asked == AiEffort.DEFAULT || handle.isCanceled || !isAboutEffort(e)) {
                        throw e
                    }
                    FileLog.e(e)
                    asked = asked.next()
                }
            }
        }

        private fun execute(handle: Task, effort: AiEffort, system: String, user: String, pictures: List<ByteArray>, search: Boolean, stable: Int): AiProtocol.Answer {
            return config?.let { execute(handle, it.with(effort), system, user, pictures, search && canSearch, stable) } ?: when {
                isChatGpt -> ChatGptClient.execute(handle, model, system, user, pictures, search, effort)
                else -> try {
                    if (isAiCore) {
                        AiCoreClient.execute(handle, AiCoreModel.byId(model), system, user, pictures)
                    } else {
                        AiDeviceClient.execute(handle, AiDeviceModel.byId(model), system, user, pictures)
                    }
                } catch (e: IOException) {
                    val isOther = pictures.isEmpty() || handle.isCanceled || e is AiCoreClient.RefusedException || e is AiCoreClient.BlockedException
                    throw if (isOther) e else AiProtocol.PicturesException(e)
                }
            }
        }
    }

    private fun isAboutEffort(error: Throwable?): Boolean = when (error) {
        null -> false
        is AiProtocol.TooLongException -> false
        is AiProtocol.HttpException -> AiEffort.isRefused(error.code, error.message)
        is ChatGptProtocol.ApiException -> AiEffort.isRefused(error.httpStatus, error.message)
        else -> isAboutEffort(error.cause)
    }

    /** [chats]: one of NekoConfig.AI_CHATS_*, also the translation. A choice that cannot be used is never replaced by another one. */
    @JvmStatic
    fun getTarget(chats: Int): Target {
        val own = NekoConfig.aiChatsProvider[chats]
        val effort = AiEffort.byId(NekoConfig.aiChatsEffort[chats])
        if (own == NekoConfig.AI_PROVIDER_SAME) {
            return Target(NekoConfig.aiProvider, NekoConfig.getAiModel(NekoConfig.aiProvider), chats, effort)
        }
        val model = NekoConfig.aiChatsModel[chats].ifEmpty { NekoConfig.getAiModel(own) }
        return Target(own, if (own == NekoConfig.AI_PROVIDER_CHATGPT) ChatGptClient.resolveModel(model) else model, chats, effort)
    }

    /** The downloaded model for what the filter of AICore blocks: the messages stay on the phone. Null if there is none. */
    @JvmStatic
    @JvmOverloads
    fun getUnfilteredDeviceTarget(chats: Int = -1): Target? {
        if (!AiModelStore.isSupported) {
            return null
        }
        val chosen = AiDeviceModel.byId(NekoConfig.aiDeviceModel)
        val model = (listOf(chosen) + AiDeviceModel.entries).firstOrNull { AiModelStore.isReady(it) } ?: return null
        return Target(NekoConfig.AI_PROVIDER_DEVICE, model.id, chats)
    }

    /** Blocks until the model has answered. Worker thread. */
    @JvmStatic
    @Throws(IOException::class)
    fun ask(target: Target, system: String, user: String): AiProtocol.Answer = target.execute(Task(), system, user)

    @JvmStatic
    fun complete(target: Target, system: String, user: String, callback: Callback): Task = complete(target, system, user, 0, callback)

    /** [stable]: see [AiProtocol.buildRequest]. */
    @JvmStatic
    fun complete(target: Target, system: String, user: String, stable: Int, callback: Callback): Task = complete(target, system, user, emptyList(), false, stable, callback)

    /**
     * [pictures]: JPEG files, no more than [Target.maxPictures]; the error is a [AiProtocol.PicturesException] if they can be the reason of it.
     * [search]: the model may search the web with the search of its provider, where [Target.canSearch]. The user has allowed
     * it: the model writes the queries itself, from what it is given. If the provider refuses the search, the answer comes
     * without it, see [AiProtocol.Answer.noSearch]. [stable]: see [AiProtocol.buildRequest].
     */
    @JvmStatic
    fun complete(target: Target, system: String, user: String, pictures: List<ByteArray>, search: Boolean, stable: Int, callback: Callback): Task {
        val handle = Task()
        Thread({
            val result = runCatching { target.execute(handle, system, user, pictures, search, stable) }
            AndroidUtilities.runOnUIThread {
                if (handle.isCanceled) {
                    return@runOnUIThread
                }
                result.fold(
                    onSuccess = { callback.onResult(it, null) },
                    onFailure = {
                        FileLog.e(it)
                        callback.onResult(null, it)
                    }
                )
            }
        }, "AiClient").start()
        return handle
    }

    /** Several requests at the same time: a server at home has one model, and it takes them one by one. */
    @JvmStatic
    fun canReadAtOnce(target: Target): Boolean {
        val config = target.config ?: return !target.isDevice
        return config.provider != AiProtocol.Provider.OPENAI || !AiProtocol.isLocalHost(AiProtocol.destination(config))
    }

    /** When the same request can go through, see [AiProtocol.getRetryDelay]; [GroupQueue.OFFLINE] without a connection. */
    @JvmStatic
    fun getRetryDelay(error: Throwable): Int {
        val api = error.cause as? ChatGptProtocol.ApiException
        val noText = error as? AiProtocol.NoTextException ?: error.cause as? AiProtocol.NoTextException
        return when {
            error is AiProtocol.HttpException -> error.retry
            error is AiProtocol.TooLongException || error is AiProtocol.PicturesException || error is ChatGptClient.LimitException -> -1
            error is AiCoreClient.RefusedException || error is AiCoreClient.BlockedException -> -1
            api != null -> AiProtocol.getRetryDelay(api.httpStatus, "${api.code} ${api.message}")
            noText != null -> if (noText.refused) -1 else 0
            else -> if (error is IOException) GroupQueue.OFFLINE else -1
        }
    }

    /**
     * Who can answer with a search of the web: the model of the channels if it can, then the main one, then any other that
     * is ready. Null if there is none. The user sees whom it is before the question is sent.
     */
    @JvmStatic
    fun getWebTarget(): Target? {
        val others = listOf(NekoConfig.aiProvider, NekoConfig.AI_PROVIDER_ANTHROPIC, NekoConfig.AI_PROVIDER_GEMINI, NekoConfig.AI_PROVIDER_CHATGPT)
        return (sequenceOf(getTarget(NekoConfig.AI_CHATS_CHANNELS)) + others.asSequence().map { Target(it, NekoConfig.getAiModel(it)) }).firstOrNull { it.canSearch && it.isReady }
    }

    /** What writes down voice messages. [provider]: AI_PROVIDER_OPENAI, with a model of its own for that, or AI_PROVIDER_GEMINI. */
    @JvmStatic
    fun getVoiceTarget(provider: Int): Target {
        return Target(provider, if (provider == NekoConfig.AI_PROVIDER_OPENAI) NekoConfig.aiOpenAiVoiceModel else NekoConfig.getAiModel(provider))
    }

    /** Blocks until the recording is written down, empty if nothing is said. Worker thread. */
    @JvmStatic
    @Throws(IOException::class)
    fun transcribe(handle: Task, target: Target, audio: ByteArray): String {
        val config = target.config
        if (config == null || !target.isReady) {
            throw IOException(target.notReadyText)
        }
        if (audio.size > MAX_AUDIO_BYTES) {
            throw IOException(LocaleController.getString(R.string.AiVoiceTooLong))
        }
        return send(handle, AiProtocol.buildTranscription(config, audio)) { code, body -> AiProtocol.parseTranscription(config.provider, code, body) }
    }

    private fun execute(handle: Task, config: AiProtocol.Config, system: String, user: String, pictures: List<ByteArray>, search: Boolean, stable: Int): AiProtocol.Answer {
        try {
            var answer = ask(handle, config, system, user, pictures, search, null, stable)
            var blocks = answer.paused
            var turns = 0
            while (turns++ < MAX_PAUSES && !handle.isCanceled) {
                val sent = blocks ?: break
                val next = ask(handle, config, system, user, pictures, search, sent, stable)
                // one message of the model: what it has got so far and what comes now
                blocks = next.paused?.let { join(sent, it) }
                answer = next.after(answer)
            }
            if (answer.text.isBlank()) {
                throw IOException("The search of the web has not come to an end")
            }
            return answer
        } catch (e: AiProtocol.HttpException) {
            if (config.provider == AiProtocol.Provider.OPENROUTER && OpenRouter.canBeReplaced(config.model, e.code) && !handle.isCanceled) {
                return execute(handle, config.withFreeRouter(), system, user, pictures, search, stable)
            }
            if (search && AiProtocol.canBeAboutSearch(e.code) && !handle.isCanceled) {
                return execute(handle, config, AiProtocol.withoutWeb(system), user, pictures, false, stable).withoutSearch(e.message)
            }
            throw if (pictures.isNotEmpty() && AiProtocol.canBeAboutPictures(e.code)) AiProtocol.PicturesException(e) else e
        }
    }

    private fun join(first: JSONArray, second: JSONArray) = JSONArray().also { all ->
        for (part in listOf(first, second)) {
            for (i in 0 until part.length()) {
                all.put(part.get(i))
            }
        }
    }

    private fun ask(handle: Task, config: AiProtocol.Config, system: String, user: String, pictures: List<ByteArray>, search: Boolean, paused: JSONArray?, stable: Int): AiProtocol.Answer {
        return send(handle, AiProtocol.buildRequest(config, system, user, pictures, search, paused, stable)) { code, body -> AiProtocol.parseResponse(config.provider, code, body) }
    }

    private fun <T> send(handle: Task, request: Request, parse: (Int, String) -> T): T {
        val call = httpClient.newCall(request)
        handle.call = call
        if (handle.isCanceled) {
            call.cancel()
        }
        call.execute().use { response ->
            if (response.isRedirect) {
                val location = response.header("Location").orEmpty().take(200)
                throw IOException("HTTP ${response.code}: the server redirects to $location. Set the final address as the base URL.")
            }
            // a longer body is cut here and then reported as an unexpected response
            val body = response.peekBody(MAX_RESPONSE_BYTES).string()
            try {
                return parse(response.code, body)
            } catch (e: AiProtocol.HttpException) {
                throw e.with(response.header("Retry-After"))
            }
        }
    }
}
