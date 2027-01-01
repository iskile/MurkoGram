package tw.nekomimi.nekogram.summary

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException

/**
 * What is special about OpenRouter, one address and one key for the models of many providers: its list of models and its
 * errors. The requests are in [AiProtocol] and [DecisionProtocol].
 * Has no Android or app dependencies, so it is unit-tested on the JVM (OpenRouterTest).
 */
object OpenRouter {

    const val HOST = "openrouter.ai"

    /** Chooses one of the free models that work now. */
    const val FREE = "openrouter/free"
    private const val FREE_SUFFIX = ":free"

    /** Answers a day later, for half of the price: not for somebody who waits. */
    private const val BATCH_SUFFIX = ":batch"

    /**
     * [prompt] and [completion]: dollars for a million tokens, negative if the price is the one of the model that will be
     * chosen. [context] and [maxOutput]: in tokens, 0 if it is not known.
     */
    class Model(@JvmField val id: String, @JvmField val title: String, @JvmField val prompt: Double, @JvmField val completion: Double, @JvmField val context: Int, @JvmField val maxOutput: Int) {

        @JvmField
        val isFree = prompt == 0.0 && completion == 0.0

        /** [query]: words that are all in the name or in the id. */
        fun matches(query: String): Boolean {
            val text = "$title $id".lowercase()
            return query.lowercase().split(' ').all { it in text }
        }
    }

    @JvmStatic
    fun isFree(model: String): Boolean = model == FREE || model.endsWith(FREE_SUFFIX)

    /** How long an answer may be at most, 0 if nothing is known of the model: the question needs its part of the [context]. */
    @JvmStatic
    fun getMaxOutput(maxOutput: Int, context: Int): Int = listOf(maxOutput, context / 4).filter { it > 0 }.minOrNull() ?: 0

    /** The free models are often overloaded, and another one can answer instead; never a free one instead of a paid one: its provider may keep the texts. */
    @JvmStatic
    fun canBeReplaced(model: String, code: Int): Boolean = model.endsWith(FREE_SUFFIX) && (code == 408 || code == 429 || code in 500..599)

    /** Claude keeps the repeated beginning of a question only if it is told to. */
    internal fun isClaude(model: String): Boolean = model.trimStart('~').startsWith("anthropic/")

    /** The models that answer with a text, or [decisions]: the ones for DecisionProtocol. The free ones first, or else in the order of the list. */
    @JvmStatic
    @Throws(IOException::class)
    fun parseModels(code: Int, body: String, decisions: Boolean): List<Model> {
        val json = try {
            JSONObject(body)
        } catch (_: JSONException) {
            null
        }
        val data = json?.optJSONArray("data")
        if (code !in 200..299 || data == null) {
            throw IOException(getError(json)?.message ?: "HTTP $code")
        }
        val models = ArrayList<Model>()
        for (i in 0 until data.length()) {
            val model = data.optJSONObject(i) ?: continue
            val id = model.optString("id")
            val output = model.optJSONObject("architecture")?.optJSONArray("output_modalities")
            if (id.isEmpty() || id.endsWith(BATCH_SUFFIX) || !output.has(if (decisions) "decisions" else "text")) {
                continue
            }
            val prices = model.optJSONObject("pricing")
            val context = model.optInt("context_length")
            val maxOutput = model.optJSONObject("top_provider")?.optInt("max_completion_tokens") ?: 0
            models.add(Model(id, model.optString("name").ifEmpty { id }, perMillion(prices, "prompt"), perMillion(prices, "completion"), context, maxOutput))
        }
        return models.sortedBy { if (it.id == FREE) 0 else if (it.isFree) 1 else 2 }
    }

    private fun JSONArray?.has(value: String): Boolean = (0 until (this?.length() ?: 0)).any { this?.opt(it) == value }

    /** A price is a text with dollars for one token. One that is missing is not a free one. */
    private fun perMillion(prices: JSONObject?, name: String): Double {
        val price = prices?.optString(name)?.toDoubleOrNull() ?: return -1.0
        return if (price < 0) -1.0 else Math.round(price * 1e12) / 1e6
    }

    /** [retry]: seconds, 0 if it does not tell. */
    internal class Error(val code: Int, val message: String, val retry: Int)

    /** An error can come with the status 200, for all of the answer or for the only choice. [Error.message] names the reason of the provider behind. */
    internal fun getError(json: JSONObject?): Error? {
        val error = json?.optJSONObject("error") ?: json?.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("error") ?: return null
        val metadata = error.optJSONObject("metadata")
        val raw = metadata?.opt("raw") as? String
        // the provider's own answer can be JSON again
        val reason = raw?.trim()?.let { text -> if (text.startsWith("{")) runCatching { JSONObject(text).optJSONObject("error")?.optString("message") }.getOrNull() else text }
        val message = reason?.takeIf { it.isNotBlank() } ?: error.optString("message").ifEmpty { "Error" }
        return Error(error.optInt("code"), message, metadata?.optInt("retry_after_seconds") ?: 0)
    }
}
