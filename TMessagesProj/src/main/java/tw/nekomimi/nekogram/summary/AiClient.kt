package tw.nekomimi.nekogram.summary

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.FileLog
import tw.nekomimi.nekogram.NekoConfig
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Sends one system + user prompt to the AI provider chosen in the settings
 * (OpenAI-compatible, Anthropic or Gemini) with the user's own API key.
 */
object AiClient {

    private const val ANTHROPIC_URL = "https://api.anthropic.com/v1/messages"
    private const val ANTHROPIC_VERSION = "2026-10-21"
    private const val ANTHROPIC_FALLBACK_BETA = "server-side-fallback-2026-07-01"
    private const val ANTHROPIC_MAX_TOKENS = 16000
    private const val GEMINI_URL = "https://generativelanguage.googleapis.com/v1beta/models/"

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30L, TimeUnit.SECONDS)
            .readTimeout(300L, TimeUnit.SECONDS)
            .writeTimeout(120L, TimeUnit.SECONDS)
            .build()
    }

    fun interface Callback {
        /** Called on the UI thread; exactly one of the arguments is non-null. */
        fun onResult(text: String?, error: Throwable?)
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

    @JvmStatic
    fun isConfigured(): Boolean {
        return NekoConfig.getAiApiKey().isNotBlank() ||
                (NekoConfig.aiProvider == NekoConfig.AI_PROVIDER_OPENAI && isCustomOpenAiEndpoint())
    }

    // local servers (Ollama, LM Studio, ...) accept requests without a key
    private fun isCustomOpenAiEndpoint(): Boolean {
        return NekoConfig.aiOpenAiBaseUrl.trimEnd('/') != NekoConfig.AI_OPENAI_DEFAULT_BASE_URL
    }

    @JvmStatic
    fun complete(system: String, user: String, callback: Callback): Task {
        val handle = Task()
        Thread({
            val result = runCatching {
                when (NekoConfig.aiProvider) {
                    NekoConfig.AI_PROVIDER_ANTHROPIC -> requestAnthropic(handle, system, user)
                    NekoConfig.AI_PROVIDER_GEMINI -> requestGemini(handle, system, user)
                    else -> requestOpenAi(handle, system, user)
                }
            }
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

    private fun execute(handle: Task, builder: okhttp3.Request.Builder, body: JSONObject): JSONObject {
        val request = builder.post(body.toString().toRequestBody(jsonMediaType)).build()
        val call = httpClient.newCall(request)
        handle.call = call
        if (handle.isCanceled) {
            call.cancel()
        }
        call.execute().use { response ->
            val text = response.body.string()
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (!response.isSuccessful) {
                throw IOException(extractError(json) ?: "HTTP ${response.code}: ${text.take(300)}")
            }
            return json ?: throw IOException("Unexpected response: ${text.take(300)}")
        }
    }

    private fun extractError(json: JSONObject?): String? {
        // all three providers answer {"error": {"message": "..."}}; some compatible servers send a plain string
        val error = json?.opt("error") ?: return null
        if (error is JSONObject) {
            return error.optString("message").ifBlank { error.toString() }
        }
        return error.toString()
    }

    private fun requestOpenAi(handle: Task, system: String, user: String): String {
        val body = JSONObject()
            .put("model", NekoConfig.aiOpenAiModel)
            .put(
                "messages", JSONArray()
                    .put(JSONObject().put("role", "system").put("content", system))
                    .put(JSONObject().put("role", "user").put("content", user))
            )
        val builder = okhttp3.Request.Builder()
            .url(NekoConfig.aiOpenAiBaseUrl.trimEnd('/') + "/chat/completions")
        if (NekoConfig.aiOpenAiKey.isNotBlank()) {
            builder.header("Authorization", "Bearer " + NekoConfig.aiOpenAiKey.trim())
        }
        val json = execute(handle, builder, body)
        val message = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        val content = message?.opt("content")
        val text = when (content) {
            is String -> content
            // some compatible servers return a list of content parts
            is JSONArray -> buildString {
                for (i in 0 until content.length()) {
                    append(content.optJSONObject(i)?.optString("text").orEmpty())
                }
            }

            else -> ""
        }
        if (text.isBlank()) {
            throw IOException(message?.optString("refusal")?.ifBlank { null } ?: "Empty response")
        }
        return text.trim()
    }

    private fun requestAnthropic(handle: Task, system: String, user: String): String {
        val model = NekoConfig.aiAnthropicModel
        val body = JSONObject()
            .put("model", model)
            .put("max_tokens", ANTHROPIC_MAX_TOKENS)
            .put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
        val builder = okhttp3.Request.Builder()
            .url(ANTHROPIC_URL)
            .header("x-api-key", NekoConfig.aiAnthropicKey.trim())
            .header("anthropic-version", ANTHROPIC_VERSION)
        if (supportsAnthropicFallbacks(model)) {
            // a request declined by the safety classifiers is re-run on a fallback model in the same call
            builder.header("anthropic-beta", ANTHROPIC_FALLBACK_BETA)
            body.put("fallbacks", "default")
        }
        val json = execute(handle, builder, body)
        val stopReason = json.optString("stop_reason")
        if (stopReason == "refusal") {
            val explanation = json.optJSONObject("stop_details")?.optString("explanation")
            throw IOException(explanation?.ifBlank { null } ?: "The model declined this request")
        }
        val content = json.optJSONArray("content")
        val text = buildString {
            if (content != null) {
                for (i in 0 until content.length()) {
                    val block = content.optJSONObject(i) ?: continue
                    if (block.optString("type") == "text") {
                        append(block.optString("text"))
                    }
                }
            }
        }
        if (text.isBlank()) {
            throw IOException("Empty response (stop reason: $stopReason)")
        }
        return text.trim()
    }

    private fun supportsAnthropicFallbacks(model: String): Boolean {
        return model.startsWith("claude-opus-5") ||
                model.startsWith("claude-fable-5-") ||
                model.startsWith("claude-sonnet-5-5") ||
                model.startsWith("claude-sonnet-5-6")
    }

    private fun requestGemini(handle: Task, system: String, user: String): String {
        val body = JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system)))
            )
            .put(
                "contents", JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", JSONArray().put(JSONObject().put("text", user)))
                )
            )
        val builder = okhttp3.Request.Builder()
            .url(GEMINI_URL + NekoConfig.aiGeminiModel.trim().removePrefix("models/") + ":generateContent")
            .header("x-goog-api-key", NekoConfig.aiGeminiKey.trim())
        val json = execute(handle, builder, body)
        val candidate = json.optJSONArray("candidates")?.optJSONObject(0)
        val parts = candidate?.optJSONObject("content")?.optJSONArray("parts")
        val text = buildString {
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (!part.optBoolean("thought")) {
                        append(part.optString("text"))
                    }
                }
            }
        }
        if (text.isBlank()) {
            val reason = json.optJSONObject("promptFeedback")?.optString("blockReason")?.ifBlank { null }
                ?: candidate?.optString("finishReason")?.ifBlank { null }
            throw IOException(if (reason != null) "Empty response ($reason)" else "Empty response")
        }
        return text.trim()
    }
}
