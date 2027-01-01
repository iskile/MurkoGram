package tw.nekomimi.nekogram.summary

import android.content.Context
import okhttp3.Request
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog

/** The list of the models of OpenRouter. It is public: the request has neither the key nor anything about the user. UI thread. */
object OpenRouterClient {

    private const val MAX_BYTES = 16L * 1024 * 1024
    private const val KEEP_MS = 30 * 60_000L

    fun interface Callback {
        /** One of the two is null. */
        fun onResult(models: List<OpenRouter.Model>?, error: Throwable?)
    }

    private class Loaded(val time: Long, val models: List<OpenRouter.Model>)

    // by whether they are the ones for decisions
    private val loaded = HashMap<Boolean, Loaded>()

    private val preferences by lazy { ApplicationLoader.applicationContext.getSharedPreferences("openrouter", Context.MODE_PRIVATE) }

    /** The ones that are loaded already, null if there are none or they can be out of date. */
    @JvmStatic
    fun getModels(decisions: Boolean): List<OpenRouter.Model>? = loaded[decisions]?.takeIf { android.os.SystemClock.elapsedRealtime() - it.time < KEEP_MS }?.models

    @JvmStatic
    fun load(decisions: Boolean, callback: Callback): AiClient.Task {
        val task = AiClient.Task()
        Thread({
            val result = runCatching {
                val request = Request.Builder().url("https://${OpenRouter.HOST}/api/v1/models" + if (decisions) "?output_modalities=decisions" else "").build()
                val call = AiClient.httpClient.newCall(request)
                task.call = call
                if (task.isCanceled) {
                    call.cancel()
                }
                call.execute().use { OpenRouter.parseModels(it.code, it.peekBody(MAX_BYTES).string(), decisions) }
            }
            AndroidUtilities.runOnUIThread {
                if (!task.isCanceled) {
                    result.onSuccess { loaded[decisions] = Loaded(android.os.SystemClock.elapsedRealtime(), it) }.onFailure { FileLog.e(it) }
                    callback.onResult(result.getOrNull(), result.exceptionOrNull())
                }
            }
        }, "OpenRouterModels").start()
        return task
    }

    /** What the requests have to know about a model that the user has chosen. */
    @JvmStatic
    fun remember(model: OpenRouter.Model) {
        preferences.edit().putInt("context|${model.id}", model.context).putInt("output|${model.id}", model.maxOutput).apply()
    }

    /** In tokens, 0 if it is not known. */
    internal fun getContext(model: String): Int = preferences.getInt("context|$model", 0)

    internal fun getMaxOutput(model: String): Int = preferences.getInt("output|$model", 0)
}
