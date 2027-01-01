package tw.nekomimi.nekogram.summary

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Wire formats of the supported AI providers: builds the HTTP request and reads the answer.
 * Has no Android or app dependencies, so it is unit-tested on the JVM (AiProtocolTest).
 */
object AiProtocol {

    enum class Provider { OPENAI, ANTHROPIC, GEMINI, OPENROUTER }

    /** [baseUrl] is used by [Provider.OPENAI] only, [maxOutput] and [isPrivate] by [Provider.OPENROUTER]: how long an answer of the model can be, 0 if it is not known, and only the providers that do not keep the texts. */
    class Config @JvmOverloads constructor(
        @JvmField val provider: Provider,
        @JvmField val baseUrl: String,
        @JvmField val apiKey: String,
        @JvmField val model: String,
        @JvmField val effort: AiEffort = AiEffort.DEFAULT,
        @JvmField val maxOutput: Int = 0,
        @JvmField val isPrivate: Boolean = false,
    ) {
        internal fun with(effort: AiEffort) = Config(provider, baseUrl, apiKey, model, effort, maxOutput, isPrivate)

        /** Any of the free models that work now. */
        internal fun withFreeRouter() = Config(provider, baseUrl, apiKey, OpenRouter.FREE, effort, 0, isPrivate)
    }

    /** A page that the search of the provider has found and the answer rests on. */
    class Source(@JvmField val url: String, @JvmField val title: String)

    /**
     * [cut]: the model reached its output limit before the end of the answer. With a search of the web: [sources] are the
     * pages that the answer names, [queries] what the model has looked for, as far as the provider tells.
     * [noSearch]: why the provider has answered without the search that was asked for, null if it has not refused it.
     */
    class Answer @JvmOverloads constructor(
        val text: String,
        val cut: Boolean,
        @JvmField val sources: List<Source> = emptyList(),
        @JvmField val queries: List<String> = emptyList(),
        @JvmField val noSearch: String? = null,
        // Anthropic: the turn is not over, the next request goes on with these blocks
        @JvmField val paused: JSONArray? = null,
    ) {
        internal fun withoutSearch(reason: String?) = Answer(text, cut, noSearch = reason?.take(MAX_ERROR_CHARS) ?: "")

        /** The end of a turn that [earlier] has begun. */
        internal fun after(earlier: Answer) = Answer(text, cut, sources, (earlier.queries + queries).distinct(), noSearch, paused)
    }

    /**
     * The question is longer than the model accepts. [limit]: how many tokens it accepts, [actual]: how many there
     * were, by its own count; 0 if the server does not tell.
     */
    class TooLongException(message: String, @JvmField val limit: Int, @JvmField val actual: Int) : IOException(message)

    /** [system] has promised the search of the web to the model, and the provider has refused it: the question goes once more. */
    internal fun withoutWeb(system: String) = "$system\nThe search of the web does not work now: answer without it and name nothing as found in the web."

    /** An answer without a text. [refused]: because of what the messages say, so it would be the same again. */
    class NoTextException(message: String, @JvmField val refused: Boolean) : IOException(message)

    /** The server answers with an error. [retry]: see [getRetryDelay]. */
    class HttpException(message: String, @JvmField val code: Int, @JvmField val retry: Int = -1) : IOException(message) {

        /** [header]: Retry-After, which can say it better than the text. */
        fun with(header: String?): HttpException {
            val seconds = header?.trim()?.toIntOrNull()
            return if (seconds == null || retry <= 0) this else HttpException(message.orEmpty(), code, seconds.coerceIn(0, 1_000_000) + 1)
        }
    }

    private val retryIn = Regex("""try(?: again)? in (?:about )?((?:\d+(?:\.\d+)?\s*(?:hours?|h|minutes?|min|ms|m|seconds?|sec|s)(?![a-z])[\s,]*)+)""", RegexOption.IGNORE_CASE)
    private val retryTime = Regex("""(\d+(?:\.\d+)?)\s*(h|ms|m|s)""", RegexOption.IGNORE_CASE)
    private val busyCodes = setOf(429, 503, 529)

    private val failedCodes = setOf(408, 409, 425, 500, 502, 504, 520, 522, 524)
    private const val BUSY_SECONDS = 20

    /**
     * When the same request can go through: in so many seconds, 0 for at once, -1 for never. The providers write it in
     * the text of the error: "Please retry in 43.2s", "Please try again in 1m2s".
     */
    @JvmStatic
    fun getRetryDelay(code: Int, body: String): Int {
        if (code in failedCodes) {
            return 0
        }
        // there is nothing to wait for: no money on the account, or all of a day is used up
        if (code !in busyCodes || body.contains("insufficient_quota") || body.contains("PerDay") || body.contains("per-day")) {
            return -1
        }
        val told = retryIn.find(body)?.groupValues?.get(1) ?: return BUSY_SECONDS
        val seconds = retryTime.findAll(told).sumOf {
            val unit = when (it.groupValues[2].lowercase()) {
                "h" -> 3600.0
                "m" -> 60.0
                "ms" -> 0.001
                else -> 1.0
            }
            it.groupValues[1].toDouble() * unit
        }
        // a second more: the clocks differ
        return kotlin.math.ceil(seconds).coerceAtMost(1e6).toInt() + 1
    }

    /** The model, or the server, does not take pictures: the question can be asked again without them. */
    class PicturesException(cause: IOException?) : IOException(cause?.message, cause)

    /** There is no common code for it: the request, the address or the type of the content is wrong, or the server fails. */
    @JvmStatic
    fun canBeAboutPictures(code: Int): Boolean = code in setOf(400, 404, 415, 422, 500, 501)

    /**
     * The model or the account can be without the search of the web, or out of the searches of the day: the question is
     * asked again without it. A wrong key (401) and a server that fails are not about the search.
     */
    @JvmStatic
    fun canBeAboutSearch(code: Int): Boolean = code in setOf(400, 403, 404, 422, 429, 501)

    private const val ANTHROPIC_URL = "https://api.anthropic.com/v1/messages"
    private const val ANTHROPIC_VERSION = "2026-10-21"
    private const val ANTHROPIC_FALLBACK_BETA = "server-side-fallback-2026-07-01"
    private const val MAX_TOKENS = 16000
    // the thoughts count too
    private const val MAX_TOKENS_HIGH = 32000
    private const val OPENROUTER_URL = "https://${OpenRouter.HOST}/api/v1/chat/completions"
    private const val GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/models"

    // the basic search: every model has it, and the model calls it itself, without code that it runs
    private const val ANTHROPIC_SEARCH = "web_search_20250305"

    /** In one answer: a search is paid for apart from the tokens. */
    const val MAX_SEARCHES = 3
    private const val MAX_SOURCES = 8
    private const val MAX_SOURCE_CHARS = 2000
    private const val MAX_TITLE_CHARS = 120
    private const val MAX_QUERY_CHARS = 200

    private const val MAX_ERROR_CHARS = 400
    private const val MAX_RESPONSE_SCAN_CHARS = 4000
    private const val MAX_ANSWER_TOKENS = 16000
    private const val MIN_PROMPT_TOKENS = 1000

    private const val PICTURE_TYPE = "image/jpeg"

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    // reasoning models served by local OpenAI-compatible servers put their thoughts into the answer
    private val thinkBlock = Regex("^\\s*<think>.*?</think>\\s*", RegexOption.DOT_MATCHES_ALL)

    /** A model of this provider can search the web by itself. A compatible server has no common way to ask for it. */
    @JvmStatic
    fun canSearch(provider: Provider): Boolean = provider == Provider.ANTHROPIC || provider == Provider.GEMINI

    /**
     * [pictures]: JPEG files that belong to the question. [search]: the model may search the web with the search of its
     * provider, see [canSearch]. [paused]: see [Answer.paused]. [stable]: so many first characters of [user] come again
     * with the next question, which makes it cheaper: Anthropic has to be told, the others find it out.
     */
    @JvmStatic
    @JvmOverloads
    @Throws(IOException::class)
    fun buildRequest(
        config: Config, system: String, user: String, pictures: List<ByteArray> = emptyList(), search: Boolean = false, paused: JSONArray? = null, stable: Int = 0,
    ): Request {
        val model = config.model.trim()
        if (model.isEmpty()) {
            throw IOException("The model is not set")
        }
        val key = cleanKey(config.apiKey)
        return when (config.provider) {
            Provider.OPENAI -> {
                val url = openAiUrl(config.baseUrl)
                val body = JSONObject()
                    .put("model", model)
                    .put("messages", openAiMessages(system, parts(user, pictures, 0, ::openAiPicture)))
                AiEffort.ofOpenAi(config.effort, model, isLocalHost(url.host))?.let { body.put("reasoning_effort", it) }
                val builder = Request.Builder().url(url)
                if (key.isNotEmpty()) {
                    builder.header("Authorization", "Bearer $key")
                }
                builder.post(body)
            }

            Provider.OPENROUTER -> {
                val body = JSONObject()
                    .put("model", model)
                    .put("messages", openAiMessages(system, parts(user, pictures, if (OpenRouter.isClaude(model)) stable else 0, ::openAiPicture)))
                // the thoughts are not for the user
                config.effort.word.takeIf { it.isNotEmpty() }?.let { body.put("reasoning", JSONObject().put("effort", it).put("exclude", true)) }
                if (!OpenRouter.isFree(model)) {
                    // without it the account has to have money for the longest answer of the model
                    val longest = if (config.effort == AiEffort.HIGH) MAX_TOKENS_HIGH else MAX_TOKENS
                    body.put("max_tokens", if (config.maxOutput > 0) minOf(longest, config.maxOutput) else longest)
                }
                if (config.isPrivate) {
                    body.put("provider", openRouterPrivate())
                }
                Request.Builder().url(OPENROUTER_URL).header("Authorization", "Bearer $key").post(body)
            }

            Provider.ANTHROPIC -> {
                val effort = AiEffort.ofAnthropic(config.effort, model)
                val body = JSONObject()
                    .put("model", model)
                    .put("max_tokens", if (effort != null && config.effort == AiEffort.HIGH) MAX_TOKENS_HIGH else MAX_TOKENS)
                    .put("system", system)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", parts(user, pictures, stable) {
                        JSONObject().put("type", "image").put(
                            "source", JSONObject().put("type", "base64").put("media_type", PICTURE_TYPE).put("data", it.toByteString().base64())
                        )
                    })).also { messages ->
                        // the blocks go back as they came: the results of the searches are in them
                        paused?.let { messages.put(JSONObject().put("role", "assistant").put("content", it)) }
                    })
                effort?.let { body.put("output_config", JSONObject().put("effort", it)) }
                if (AiEffort.hasToAskForThoughts(config.effort, model)) {
                    body.put("thinking", JSONObject().put("type", "adaptive"))
                }
                if (search) {
                    body.put("tools", JSONArray().put(JSONObject().put("type", ANTHROPIC_SEARCH).put("name", "web_search").put("max_uses", MAX_SEARCHES)))
                }
                val builder = Request.Builder()
                    .url(ANTHROPIC_URL)
                    .header("x-api-key", key)
                    .header("anthropic-version", ANTHROPIC_VERSION)
                if (supportsAnthropicFallbacks(model)) {
                    // a request declined by the safety classifiers is re-run on a fallback model in the same call
                    builder.header("anthropic-beta", ANTHROPIC_FALLBACK_BETA)
                    body.put("fallbacks", "default")
                }
                builder.post(body)
            }

            Provider.GEMINI -> {
                val parts = JSONArray()
                pictures.forEach {
                    parts.put(JSONObject().put("inline_data", JSONObject().put("mime_type", PICTURE_TYPE).put("data", it.toByteString().base64())))
                }
                val body = JSONObject()
                    .put(
                        "system_instruction",
                        JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system)))
                    )
                    .put(
                        "contents", JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put("parts", parts.put(JSONObject().put("text", user)))
                        )
                    )
                AiEffort.ofGemini(config.effort, model)?.let {
                    body.put("generationConfig", JSONObject().put("thinkingConfig", JSONObject().put(if (it is Int) "thinkingBudget" else "thinkingLevel", it)))
                }
                if (search) {
                    body.put("tools", JSONArray().put(JSONObject().put("google_search", JSONObject())))
                }
                Request.Builder()
                    .url(geminiUrl(model))
                    .header("x-goog-api-key", key)
                    .post(body)
            }
        }
    }

    private fun openAiMessages(system: String, user: Any): JSONArray = JSONArray()
        .put(JSONObject().put("role", "system").put("content", system))
        .put(JSONObject().put("role", "user").put("content", user))

    private fun openAiPicture(picture: ByteArray): JSONObject = JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", dataUrl(picture)))

    internal fun openRouterPrivate(): JSONObject = JSONObject().put("data_collection", "deny")

    /** Only a text without pictures: some compatible servers know nothing else. [stable]: see [buildRequest]. */
    private fun parts(text: String, pictures: List<ByteArray>, stable: Int = 0, picture: (ByteArray) -> JSONObject): Any {
        val isKept = stable in 1 until text.length
        if (pictures.isEmpty() && !isKept) {
            return text
        }
        val parts = JSONArray()
        pictures.forEach { parts.put(picture(it)) }
        if (isKept) {
            parts.put(JSONObject().put("type", "text").put("text", text.take(stable)).put("cache_control", JSONObject().put("type", "ephemeral")))
        }
        return parts.put(JSONObject().put("type", "text").put("text", if (isKept) text.drop(stable) else text))
    }

    internal fun dataUrl(picture: ByteArray): String = "data:$PICTURE_TYPE;base64,${picture.toByteString().base64()}"

    /** What a recording is, by its first bytes: the servers go by the name and the type. */
    internal fun audioType(audio: ByteArray): Pair<String, String> {
        fun starts(text: String, offset: Int = 0) = audio.size >= offset + text.length && text.indices.all { audio[offset + it] == text[it].code.toByte() }
        return when {
            starts("ftyp", 4) -> "m4a" to "audio/m4a"
            starts("RIFF") -> "wav" to "audio/wav"
            starts("fLaC") -> "flac" to "audio/flac"
            starts("ID3") || audio.size > 1 && audio[0] == 0xFF.toByte() && (audio[1].toInt() and 0xE0) == 0xE0 -> "mp3" to "audio/mp3"
            // voice messages of Telegram
            else -> "ogg" to "audio/ogg"
        }
    }

    /** The recording is written down as text. Anthropic has no such API. */
    @JvmStatic
    @Throws(IOException::class)
    fun buildTranscription(config: Config, audio: ByteArray): Request {
        val model = config.model.trim()
        if (model.isEmpty()) {
            throw IOException("The model is not set")
        }
        val key = cleanKey(config.apiKey)
        val (extension, type) = audioType(audio)
        if (config.provider == Provider.GEMINI) {
            val parts = JSONArray()
                .put(JSONObject().put("inline_data", JSONObject().put("mime_type", type).put("data", audio.toByteString().base64())))
                .put(JSONObject().put("text", AiPrompts.transcribe()))
            return Request.Builder()
                .url(geminiUrl(model))
                .header("x-goog-api-key", key)
                .post(JSONObject().put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts))))
        }
        val url = openAiUrl(config.baseUrl).toString().removeSuffix("/chat/completions") + "/audio/transcriptions"
        val builder = Request.Builder().url(url)
        if (key.isNotEmpty()) {
            builder.header("Authorization", "Bearer $key")
        }
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", model)
            .addFormDataPart("response_format", "json")
            .addFormDataPart("file", "voice.$extension", audio.toRequestBody(type.toMediaType()))
        return builder.post(body.build()).build()
    }

    /** Empty if nothing is said in the recording. */
    @JvmStatic
    @Throws(IOException::class)
    fun parseTranscription(provider: Provider, code: Int, body: String): String {
        if (provider == Provider.GEMINI) {
            return AiPrompts.cleanTranscript(parseResponse(provider, code, body).text)
        }
        val json = runCatching { JSONObject(body) }.getOrNull()
        if (code in 200..299 && json != null && json.has("text")) {
            return json.raw("text").trim()
        }
        val details = (extractError(json) ?: body.trim()).take(MAX_ERROR_CHARS)
        throw IOException(if (details.isEmpty()) "HTTP $code" else "HTTP $code: $details")
    }

    private fun geminiUrl(model: String): HttpUrl {
        return GEMINI_URL.toHttpUrlOrNull()!!.newBuilder()
            .addPathSegment(model.removePrefix("models/") + ":generateContent")
            .build()
    }

    private fun Request.Builder.post(body: JSONObject): Request {
        return post(body.toString().toRequestBody(jsonMediaType)).build()
    }

    /**
     * A key is printable ASCII. Line breaks and invisible characters come from pasting, and with them
     * the HTTP client would refuse the header with an error that quotes the whole key.
     */
    @JvmStatic
    fun cleanKey(key: String): String {
        return key.filter { it in '\u0021'..'\u007e' }
    }

    /**
     * Accepts what people paste as a "base URL": with or without a trailing slash, the bare host
     * (the API then lives under /v1, as on every known server) or the full endpoint.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun openAiUrl(baseUrl: String): HttpUrl {
        var url = baseUrl.trim().trimEnd('/')
        val parsed = url.toHttpUrlOrNull() ?: throw IOException("Invalid base URL: ${baseUrl.trim().take(MAX_ERROR_CHARS)}")
        if (!parsed.isHttps && !isLocalHost(parsed.host)) {
            // the chats and the key would cross the internet unencrypted
            throw IOException("http:// is accepted for servers in the local network only, use https:// for ${parsed.host}")
        }
        if (parsed.encodedPath == "/") {
            url += "/v1"
        }
        if (!url.endsWith("/chat/completions")) {
            url += "/chat/completions"
        }
        return url.toHttpUrlOrNull() ?: throw IOException("Invalid base URL: ${baseUrl.trim().take(MAX_ERROR_CHARS)}")
    }

    /** Loopback, private and link-local addresses and the names that only a local network resolves. */
    @JvmStatic
    fun isLocalHost(host: String): Boolean {
        val name = host.lowercase().trim('[', ']').trimEnd('.')
        if (':' in name) {
            return name == "::1" || name.startsWith("fc") || name.startsWith("fd") ||
                    name.startsWith("fe8") || name.startsWith("fe9") || name.startsWith("fea") || name.startsWith("feb")
        }
        val parts = name.split('.')
        if (parts.size == 4 && parts.all { part -> part.length in 1..3 && part.all { it in '0'..'9' } }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            // 100.64/10 is the range of carrier NAT and of VPN meshes such as Tailscale
            return a == 127 || a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168) ||
                    (a == 169 && b == 254) || (a == 100 && b in 64..127)
        }
        return parts.size == 1 || name.endsWith(".localhost") || name.endsWith(".local") || name.endsWith(".lan") ||
                name.endsWith(".internal") || name.endsWith(".home.arpa")
    }

    private val chatHeader = Regex("^=+\\s*(?:Chat:\\s*)?(.*?)\\s*=*$")

    /** A small model copies the layout of the prompt and some Markdown into its answer. */
    @JvmStatic
    fun cleanDeviceAnswer(text: String): String {
        return text.trim().lines().joinToString("\n") { line ->
            chatHeader.replace(line.trim(), "$1").replace("**", "")
        }.trim()
    }

    /** The host the request goes to, to show it to the user. */
    @JvmStatic
    fun destination(config: Config): String {
        return when (config.provider) {
            Provider.OPENAI -> config.baseUrl.trim().toHttpUrlOrNull()?.host ?: config.baseUrl.trim().take(100)
            Provider.ANTHROPIC -> ANTHROPIC_URL.toHttpUrlOrNull()!!.host
            Provider.GEMINI -> GEMINI_URL.toHttpUrlOrNull()!!.host
            Provider.OPENROUTER -> OpenRouter.HOST
        }
    }

    @JvmStatic
    fun supportsAnthropicFallbacks(model: String): Boolean {
        return model.startsWith("claude-opus-5") ||
                model.startsWith("claude-fable-5-") ||
                model.startsWith("claude-sonnet-5-5") ||
                model.startsWith("claude-sonnet-5-6")
    }

    /** Returns the text of the answer, or throws an [IOException] whose message can be shown to the user. */
    @JvmStatic
    @Throws(IOException::class)
    fun parseResponse(provider: Provider, code: Int, body: String): Answer {
        val json = runCatching { JSONObject(body) }.getOrNull()
        if (provider == Provider.OPENROUTER) {
            OpenRouter.getError(json)?.let { error ->
                val real = if (error.code in 400..599) error.code else if (code in 200..299) 502 else code
                val message = "HTTP $real: ${error.message.take(MAX_ERROR_CHARS)}"
                val retry = getRetryDelay(real, body)
                throw tooLong(real, json, error.message, message) ?: HttpException(message, real, if (retry > 0 && error.retry > 0) error.retry + 1 else retry)
            }
        }
        if (code !in 200..299) {
            val details = extractError(json) ?: body.trim().ifEmpty { null }
            val message = if (details == null) "HTTP $code" else "HTTP $code: ${details.take(MAX_ERROR_CHARS)}"
            throw tooLong(code, json, details, message) ?: HttpException(message, code, getRetryDelay(code, body))
        }
        if (json == null) {
            throw IOException("Unexpected response: ${body.trim().take(MAX_ERROR_CHARS)}")
        }
        return when (provider) {
            Provider.OPENAI, Provider.OPENROUTER -> Answer(parseOpenAi(json).trim(), isCut(provider, json))
            Provider.ANTHROPIC -> parseAnthropic(json, isCut(provider, json))
            Provider.GEMINI -> {
                val found = json.optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("groundingMetadata")
                val sources = Sources()
                found?.optJSONArray("groundingChunks").objects().forEach { chunk ->
                    chunk.optJSONObject("web")?.let { sources.add(it.raw("uri"), it.raw("title")) }
                }
                Answer(parseGemini(json).trim(), isCut(provider, json), sources.list, queries(found?.optJSONArray("webSearchQueries").strings()))
            }
        }
    }

    private fun JSONArray?.objects(): List<JSONObject> = (0 until (this?.length() ?: 0)).mapNotNull { this?.optJSONObject(it) }

    private fun JSONArray?.strings(): List<String> = (0 until (this?.length() ?: 0)).mapNotNull { index -> this?.opt(index) as? String }

    internal fun queries(found: List<String>): List<String> {
        return found.map { it.trim().replace(Regex("\\s+"), " ").take(MAX_QUERY_CHARS) }.filter { it.isNotEmpty() }.distinct().take(MAX_SEARCHES * 3)
    }

    /** The pages of an answer, each once: only a web address is a source, and the title is one line. */
    internal class Sources {
        val list = ArrayList<Source>()

        fun add(url: String, title: String) {
            val address = url.trim()
            if (list.size >= MAX_SOURCES || address.length > MAX_SOURCE_CHARS || address.any { it.isWhitespace() || it.isISOControl() }) {
                return
            }
            if (!address.startsWith("https://", true) && !address.startsWith("http://", true) || list.any { it.url == address }) {
                return
            }
            list.add(Source(address, SummaryPrompt.singleLine(title, MAX_TITLE_CHARS)))
        }
    }

    /** The model reached its output limit, so the end of the answer is missing. */
    private fun isCut(provider: Provider, json: JSONObject): Boolean {
        return when (provider) {
            Provider.OPENAI, Provider.OPENROUTER -> json.optJSONArray("choices")?.optJSONObject(0)?.text("finish_reason") == "length"
            Provider.ANTHROPIC -> json.text("stop_reason") in setOf("max_tokens", "model_context_window_exceeded")
            Provider.GEMINI -> json.optJSONArray("candidates")?.optJSONObject(0)?.text("finishReason") == "MAX_TOKENS"
        }
    }

    private fun extractError(json: JSONObject?): String? {
        // all three providers answer {"error": {"message": "..."}}; some compatible servers send a plain string
        // or {"detail": "..."} / {"message": "..."}
        if (json == null) {
            return null
        }
        val error = json.opt("error")
        if (error is JSONObject) {
            return error.text("message") ?: error.toString()
        }
        if (error is String && error.isNotBlank()) {
            return error
        }
        return json.text("detail") ?: json.text("message")
    }

    // the servers have no common code for it. "Request too large" is an account whose limit per minute is less than the question
    private val tooLongTexts = listOf(
        "context length", "context_length", "context window", "context size", "context_size", "context limit",
        "prompt is too long", "prompt too long", "input is too long", "input token count", "input tokens exceed",
        "maximum number of tokens allowed", "request too large", "request_too_large",
    )
    private val limitTexts = listOf(
        "maximum context length (?:is|of) (\\d+)", "> (\\d+)", "limit of (\\d+) tokens", "tokens allowed \\((\\d+)\\)",
        "context size \\((\\d+)", "context length of (?:only )?(\\d+)", "context window of (\\d+)", "limit:? (\\d+)",
    ).map { Regex(it) }
    private val actualTexts = listOf(
        "too long: (\\d+)", "resulted in (\\d+)", "requested:? (?:about )?(\\d+)", "token count \\((\\d+)\\)", "request \\((\\d+) tokens",
    ).map { Regex(it) }

    internal fun tooLong(code: Int, json: JSONObject?, details: String?, message: String): TooLongException? {
        val error = json?.optJSONObject("error")
        val text = listOfNotNull(details, error?.text("code"), error?.text("type")).joinToString("\n").lowercase()
            .take(MAX_RESPONSE_SCAN_CHARS).replace(Regex("(?<=\\d)[,_](?=\\d{3})"), "")
        if (code != 413 && tooLongTexts.none { it in text }) {
            return null
        }
        fun find(patterns: List<Regex>) = patterns.firstNotNullOfOrNull { it.find(text) }?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val limit = error?.optInt("n_ctx")?.takeIf { it > 0 } ?: find(limitTexts)
        val actual = error?.optInt("n_prompt_tokens")?.takeIf { it > 0 } ?: find(actualTexts)
        return TooLongException(message, limit, actual)
    }

    /** What is left for the question in a context of this size: the model needs room for its thoughts and the answer. */
    @JvmStatic
    fun promptTokens(context: Int): Int {
        return context - minOf(MAX_ANSWER_TOKENS, context / 4)
    }

    /** How long the next question may be, in the same estimated tokens as [estimate], the length of the refused one. */
    @JvmStatic
    fun shorten(estimate: Int, limit: Int, actual: Int): Int {
        val next = when {
            limit <= 0 -> estimate / 2
            actual > 0 -> (promptTokens(limit).toDouble() * estimate / actual).toInt()
            else -> promptTokens(limit)
        }
        // the model counts more tokens than the estimate
        return maxOf(MIN_PROMPT_TOKENS, if (next > estimate * 0.9) (estimate * 0.6).toInt() else next)
    }

    private fun parseOpenAi(json: JSONObject): String {
        val message = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        if (message == null) {
            // some servers report errors with the status 200
            val details = extractError(json)
            val text = details?.take(MAX_ERROR_CHARS) ?: "Empty response"
            throw tooLong(200, json, details, text) ?: IOException(text)
        }
        val content = message.opt("content")
        val text = when (content) {
            is String -> content
            // some compatible servers return a list of content parts
            is JSONArray -> buildString {
                for (i in 0 until content.length()) {
                    val part = content.optJSONObject(i) ?: continue
                    val type = part.text("type")
                    if (type == null || type == "text" || type == "output_text") {
                        append(part.raw("text"))
                    }
                }
            }

            else -> ""
        }.replaceFirst(thinkBlock, "")
        if (text.isBlank()) {
            val refusal = message.text("refusal")
            throw NoTextException(refusal ?: "Empty response", refusal != null)
        }
        return text
    }

    private fun parseAnthropic(json: JSONObject, cut: Boolean): Answer {
        val stopReason = json.text("stop_reason")
        if (stopReason == "refusal") {
            throw NoTextException(json.optJSONObject("stop_details")?.text("explanation") ?: "The model declined this request", true)
        }
        val content = json.optJSONArray("content")
        val blocks = content.objects()
        // with a search, what the model writes before the last results is about the search and not the answer
        val from = blocks.indexOfLast { it.text("type") == "web_search_tool_result" } + 1
        val sources = Sources()
        val text = buildString {
            for (block in blocks.drop(from)) {
                if (block.text("type") == "text") {
                    append(block.raw("text"))
                    block.optJSONArray("citations").objects().forEach { sources.add(it.raw("url"), it.raw("title")) }
                }
            }
        }
        val asked = queries(blocks.filter { it.text("type") == "server_tool_use" && it.text("name") == "web_search" }.map { it.optJSONObject("input")?.raw("query").orEmpty() })
        if (stopReason == "pause_turn" && content != null && content.length() > 0) {
            // the search goes on in the next request
            return Answer(text.trim(), false, sources.list, asked, paused = content)
        }
        if (text.isBlank()) {
            throw NoTextException(if (stopReason == null) "Empty response" else "Empty response (stop reason: $stopReason)", false)
        }
        return Answer(text.trim(), cut, sources.list, asked)
    }

    private fun parseGemini(json: JSONObject): String {
        val candidate = json.optJSONArray("candidates")?.optJSONObject(0)
        val parts = candidate?.optJSONObject("content")?.optJSONArray("parts")
        val text = buildString {
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (!part.optBoolean("thought")) {
                        append(part.raw("text"))
                    }
                }
            }
        }
        if (text.isBlank()) {
            val reason = json.optJSONObject("promptFeedback")?.text("blockReason") ?: candidate?.text("finishReason")
            throw NoTextException(if (reason == null) "Empty response" else "Empty response ($reason)", reason != null && reason !in setOf("STOP", "MAX_TOKENS", "OTHER"))
        }
        return text
    }

    /** optString() turns a JSON null into the string "null". */
    private fun JSONObject.raw(name: String): String {
        return if (isNull(name)) "" else optString(name)
    }

    private fun JSONObject.text(name: String): String? {
        return raw(name).takeIf { it.isNotBlank() }
    }
}
