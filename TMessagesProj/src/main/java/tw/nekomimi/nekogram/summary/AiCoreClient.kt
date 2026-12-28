package tw.nekomimi.nekogram.summary

import android.os.Build
import androidx.annotation.RequiresApi
import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.common.GenAiException
import com.google.mlkit.genai.prompt.Candidate
import com.google.mlkit.genai.prompt.Feature
import com.google.mlkit.genai.prompt.GenerateContentRequest
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import com.google.mlkit.genai.prompt.ImagePart
import com.google.mlkit.genai.prompt.ModelPreference
import com.google.mlkit.genai.prompt.ModelReleaseStage
import com.google.mlkit.genai.prompt.SystemInstruction
import com.google.mlkit.genai.prompt.TextPart
import com.google.mlkit.genai.prompt.generateContentRequest
import com.google.mlkit.genai.prompt.generationConfig
import com.google.mlkit.genai.prompt.modelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Asks Gemini Nano, the model that Android AICore keeps for all apps. AICore downloads and runs it in a process of
 * its own, so there is no file to manage here, only its state.
 * AICore takes requests only while the app is on the screen and limits how much of the battery one app may use.
 */
object AiCoreClient {

    private const val PACKAGE = "com.google.android.aicore"

    /** Longest answer in tokens. The context is small, and the question needs most of it. */
    private const val MAX_OUTPUT_TOKENS = 1024
    private const val MIN_OUTPUT_TOKENS = 256
    // "typically 4000" in the documentation, used until AICore has told its own number
    private const val DEFAULT_CONTEXT_TOKENS = 4000
    private const val TIMEOUT_MS = 3 * 60_000L
    private const val STATUS_TIMEOUT_MS = 30_000L
    // AICore serves other apps too
    private const val BUSY_RETRIES = 4
    private const val BUSY_DELAY_MS = 2_000L
    private const val MAX_BUSY_DELAY_MS = 20_000L

    enum class Status { CHECKING, UNAVAILABLE, DOWNLOADABLE, DOWNLOADING, READY }

    class State internal constructor(
        @JvmField val status: Status,
        /** Of the download, -1 if unknown. */
        @JvmField val percent: Int = -1,
        /** Name of the model behind the variant, empty if unknown. */
        @JvmField val name: String = "",
        @JvmField val error: String? = null,
    )

    /** AICore takes no more questions for now, whatever they are. */
    class RefusedException internal constructor(message: String, cause: Throwable? = null) : IOException(message, cause)

    /** The content filter of AICore has stopped this question or its answer. Another question can pass. */
    class BlockedException internal constructor(message: String, cause: Throwable? = null) : IOException(message, cause)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // changed on the UI thread
    private val states = ConcurrentHashMap<AiCoreModel, State>()

    // these belong to the UI thread
    private val downloads = HashMap<AiCoreModel, Job>()
    private val listeners = ArrayList<Runnable>()

    private val contexts = ConcurrentHashMap<AiCoreModel, Int>()

    private fun getContext(model: AiCoreModel): Int = contexts[model] ?: DEFAULT_CONTEXT_TOKENS

    /** Longest question in tokens. */
    fun getMaxPromptTokens(model: AiCoreModel): Int = getContext(model) - MAX_OUTPUT_TOKENS

    /**
     * The model that really answers. On phones that have only the fast model AICore gives it to those who ask for the
     * full one, and only the name tells it.
     */
    @JvmStatic
    fun resolve(model: AiCoreModel): AiCoreModel =
        model.fastTwin?.takeIf { isSameModel(getState(model), getState(it)) } ?: model

    internal fun isSameModel(full: State, fast: State): Boolean =
        full.status == Status.READY && fast.status == Status.READY && full.name.isNotEmpty() && full.name == fast.name

    /** AICore is on this phone. Whether it has a model for the app is asked in [refresh]. */
    @JvmStatic
    val isInstalled: Boolean by lazy {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && runCatching {
            ApplicationLoader.applicationContext.packageManager.getPackageInfo(PACKAGE, 0)
        }.isSuccess
    }

    @JvmStatic
    fun addListener(listener: Runnable) {
        listeners.add(listener)
    }

    @JvmStatic
    fun removeListener(listener: Runnable) {
        listeners.remove(listener)
    }

    @JvmStatic
    fun getState(model: AiCoreModel): State = states[model] ?: State(Status.CHECKING)

    private fun setState(model: AiCoreModel, state: State) = AndroidUtilities.runOnUIThread {
        states[model] = state
        ArrayList(listeners).forEach { it.run() }
    }

    /** Asks AICore for the state of the model, the listeners get the answer. UI thread. */
    @JvmStatic
    fun refresh(model: AiCoreModel) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isInstalled || downloads[model]?.isActive == true) {
            return
        }
        scope.launch {
            val state = try {
                withTimeoutOrNull(STATUS_TIMEOUT_MS) { use(model) { readState(it, model) } } ?: State(Status.UNAVAILABLE)
            } catch (e: Exception) {
                FileLog.e(e)
                State(Status.UNAVAILABLE, error = describe(model, e))
            }
            AndroidUtilities.runOnUIThread {
                if (downloads[model]?.isActive != true) {
                    setState(model, state)
                }
            }
        }
    }

    /** AICore downloads the model from Google, for all apps. UI thread. */
    @JvmStatic
    fun download(model: AiCoreModel) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isInstalled || downloads[model]?.isActive == true) {
            return
        }
        setState(model, State(Status.DOWNLOADING))
        downloads[model] = scope.launch {
            val state = try {
                use(model) { client ->
                    var total = 0L
                    var shown = -1
                    var failure: GenAiException? = null
                    client.download().collect { status ->
                        when (status) {
                            is DownloadStatus.DownloadStarted -> total = status.bytesToDownload
                            is DownloadStatus.DownloadProgress -> if (total > 0) {
                                val percent = (status.totalBytesDownloaded * 100 / total).toInt().coerceIn(0, 100)
                                if (percent != shown) {
                                    shown = percent
                                    setState(model, State(Status.DOWNLOADING, percent))
                                }
                            }
                            is DownloadStatus.DownloadFailed -> failure = status.e
                            else -> {}
                        }
                    }
                    failure?.let { throw it }
                    readState(client, model)
                }
            } catch (e: Exception) {
                FileLog.e(e)
                State(Status.DOWNLOADABLE, error = describe(model, e))
            }
            setState(model, state)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun readState(client: GenerativeModel, model: AiCoreModel): State = when (client.checkStatus()) {
        FeatureStatus.AVAILABLE -> {
            readContext(client, model)
            State(Status.READY, name = runCatching { client.getBaseModelName() }.getOrDefault(""))
        }
        FeatureStatus.DOWNLOADABLE -> State(Status.DOWNLOADABLE)
        FeatureStatus.DOWNLOADING -> State(Status.DOWNLOADING)
        else -> State(Status.UNAVAILABLE)
    }

    private suspend fun readContext(client: GenerativeModel, model: AiCoreModel) {
        try {
            val limit = client.getTokenLimit()
            if (limit > 2 * MAX_OUTPUT_TOKENS) {
                contexts[model] = limit
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLog.e(e)
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun <T> use(model: AiCoreModel, block: suspend (GenerativeModel) -> T): T {
        val client = Generation.getClient(generationConfig {
            modelConfig = modelConfig {
                releaseStage = if (model.preview) ModelReleaseStage.PREVIEW else ModelReleaseStage.STABLE
                preference = if (model.fast) ModelPreference.FAST else ModelPreference.FULL
            }
        })
        try {
            return block(client)
        } finally {
            client.close()
        }
    }

    /** Blocks until the model has answered. Worker thread. */
    @Throws(IOException::class)
    internal fun execute(task: AiClient.Task, model: AiCoreModel, system: String, user: String, pictures: List<ByteArray>): AiProtocol.Answer {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isInstalled) {
            throw RefusedException(LocaleController.getString(R.string.AiCoreMissing))
        }
        val request = scope.async {
            withTimeoutOrNull(TIMEOUT_MS) { use(model) { ask(it, model, system, user, pictures) } }
                ?: throw IOException(LocaleController.formatString(R.string.AiDeviceTimeout, resolve(model).title))
        }
        return runBlocking {
            while (withTimeoutOrNull(200L) { request.join() } == null) {
                if (task.isCanceled) {
                    request.cancel()
                    throw IOException("Canceled")
                }
            }
            try {
                request.await()
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                throw when ((e as? GenAiException)?.errorCode) {
                    GenAiException.ErrorCode.BUSY,
                    GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED,
                    GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED -> RefusedException(describe(model, e), e)
                    GenAiException.ErrorCode.REQUEST_PROCESSING_ERROR,
                    GenAiException.ErrorCode.RESPONSE_PROCESSING_ERROR,
                    GenAiException.ErrorCode.RESPONSE_GENERATION_ERROR -> BlockedException(describe(model, e), e)
                    else -> IOException(describe(model, e), e)
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun ask(client: GenerativeModel, model: AiCoreModel, system: String, user: String, pictures: List<ByteArray>): AiProtocol.Answer {
        val state = readState(client, model)
        setState(model, state)
        when (state.status) {
            Status.READY -> {}
            Status.UNAVAILABLE -> throw RefusedException(LocaleController.formatString(R.string.AiCoreUnavailable, resolve(model).title))
            else -> throw RefusedException(LocaleController.formatString(R.string.AiDeviceNotDownloaded, resolve(model).title))
        }
        // older versions of the model know no system instruction
        val instruction = try {
            Feature.SYSTEM_PROMPT in client.getAvailableFeatures()
        } catch (e: GenAiException) {
            FileLog.e(e)
            false
        }
        fun request(maxOutput: Int): GenerateContentRequest {
            val options: GenerateContentRequest.Builder.() -> Unit = {
                temperature = 0.3f
                topK = 40
                candidateCount = 1
                maxOutputTokens = maxOutput
            }
            // no more than one picture goes there, see AiClient.Target
            val picture = pictures.firstOrNull()?.let { ImagePart(it) }
            val text = TextPart(if (instruction) user else "$system\n\n$user")
            return when {
                instruction && picture != null -> generateContentRequest(SystemInstruction(system), picture, text, options)
                instruction -> generateContentRequest(SystemInstruction(system), text, options)
                picture != null -> generateContentRequest(picture, text, options)
                else -> generateContentRequest(text, options)
            }
        }
        // the length of the question was only estimated before
        val room = getContext(model) - client.countTokens(request(MAX_OUTPUT_TOKENS)).totalTokens
        if (room < MIN_OUTPUT_TOKENS) {
            throw IOException(LocaleController.formatString(R.string.AiCoreTooLong, resolve(model).title))
        }
        val request = request(minOf(room, MAX_OUTPUT_TOKENS))
        val candidate = retryWhileBusy { client.generateContent(request) }.candidates.firstOrNull()
        val text = AiProtocol.cleanDeviceAnswer(candidate?.text.orEmpty())
        if (text.isEmpty()) {
            throw IOException(LocaleController.formatString(R.string.AiDeviceEmpty, resolve(model).title))
        }
        return AiProtocol.Answer(text, candidate?.finishReason == Candidate.FinishReason.MAX_TOKENS)
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun <T> retryWhileBusy(block: suspend () -> T): T {
        var pause = BUSY_DELAY_MS
        repeat(BUSY_RETRIES) {
            try {
                return block()
            } catch (e: GenAiException) {
                if (e.errorCode != GenAiException.ErrorCode.BUSY) {
                    throw e
                }
                delay((e.retryDelay?.toMillis() ?: 0L).coerceIn(pause, MAX_BUSY_DELAY_MS))
                pause = minOf(pause * 2, MAX_BUSY_DELAY_MS)
            }
        }
        return block()
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun describe(model: AiCoreModel, error: Exception): String {
        val code = (error as? GenAiException)?.errorCode
        val text = when (code) {
            GenAiException.ErrorCode.BUSY -> R.string.AiCoreBusy
            GenAiException.ErrorCode.PER_APP_BATTERY_USE_QUOTA_EXCEEDED -> R.string.AiCoreQuota
            GenAiException.ErrorCode.BACKGROUND_USE_BLOCKED -> R.string.AiCoreBackground
            GenAiException.ErrorCode.REQUEST_PROCESSING_ERROR,
            GenAiException.ErrorCode.RESPONSE_PROCESSING_ERROR,
            GenAiException.ErrorCode.RESPONSE_GENERATION_ERROR -> R.string.AiCoreRefused
            GenAiException.ErrorCode.REQUEST_TOO_LARGE -> R.string.AiCoreTooLong
            GenAiException.ErrorCode.NOT_ENOUGH_DISK_SPACE -> R.string.AiCoreNoSpace
            GenAiException.ErrorCode.NOT_AVAILABLE,
            GenAiException.ErrorCode.NOT_SUPPORTED,
            GenAiException.ErrorCode.NEEDS_SYSTEM_UPDATE,
            GenAiException.ErrorCode.FEATURE_NOT_FOUND,
            GenAiException.ErrorCode.AICORE_INCOMPATIBLE -> R.string.AiCoreUnavailable
            else -> return "${resolve(model).title}: ${(error.message ?: error.javaClass.simpleName).take(400)}"
        }
        return LocaleController.formatString(text, resolve(model).title)
    }
}
