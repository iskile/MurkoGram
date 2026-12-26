package tw.nekomimi.nekogram.summary

import okhttp3.Call
import okhttp3.OkHttpClient
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLog
import tw.nekomimi.nekogram.NekoConfig
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Sends one system + user prompt to the AI provider chosen in the settings
 * (OpenAI-compatible, Anthropic or Gemini) with the user's own API key.
 * The wire formats are in [AiProtocol].
 */
object AiClient {

    // an answer is a few kilobytes of text; a broken server must not fill the memory
    private const val MAX_RESPONSE_BYTES = 4L * 1024 * 1024

    private val httpClient: OkHttpClient by lazy {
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

        fun cancel() {
            isCanceled = true
            call?.cancel()
        }
    }

    private fun config(): AiProtocol.Config {
        return when (NekoConfig.aiProvider) {
            NekoConfig.AI_PROVIDER_ANTHROPIC -> AiProtocol.Config(AiProtocol.Provider.ANTHROPIC, "", NekoConfig.aiAnthropicKey, NekoConfig.aiAnthropicModel)
            NekoConfig.AI_PROVIDER_GEMINI -> AiProtocol.Config(AiProtocol.Provider.GEMINI, "", NekoConfig.aiGeminiKey, NekoConfig.aiGeminiModel)
            else -> AiProtocol.Config(AiProtocol.Provider.OPENAI, NekoConfig.aiOpenAiBaseUrl, NekoConfig.aiOpenAiKey, NekoConfig.aiOpenAiModel)
        }
    }

    @JvmStatic
    fun isConfigured(): Boolean {
        val config = config()
        // local servers (Ollama, LM Studio, ...) accept requests without a key
        return AiProtocol.cleanKey(config.apiKey).isNotEmpty() ||
                (config.provider == AiProtocol.Provider.OPENAI && config.baseUrl.trim().trimEnd('/') != NekoConfig.AI_OPENAI_DEFAULT_BASE_URL)
    }

    /** The host the messages are sent to, to show it to the user. */
    @JvmStatic
    fun getDestination(): String {
        return AiProtocol.destination(config())
    }

    /** Changes when another provider, server or model would answer. */
    @JvmStatic
    fun getConfigKey(): String {
        val config = config()
        return "${config.provider}|${config.baseUrl.trim()}|${config.model.trim()}"
    }

    @JvmStatic
    fun complete(system: String, user: String, callback: Callback): Task {
        val handle = Task()
        val config = config()
        Thread({
            val result = runCatching { execute(handle, config, system, user) }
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

    private fun execute(handle: Task, config: AiProtocol.Config, system: String, user: String): AiProtocol.Answer {
        val call = httpClient.newCall(AiProtocol.buildRequest(config, system, user))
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
            return AiProtocol.parseResponse(config.provider, response.code, body)
        }
    }
}
