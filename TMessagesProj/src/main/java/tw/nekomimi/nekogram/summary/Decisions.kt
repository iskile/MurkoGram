package tw.nekomimi.nekogram.summary

import android.os.SystemClock
import okhttp3.Call
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.DialogObject
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import tw.nekomimi.nekogram.NekoConfig
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Fast decisions: a question about a text is answered with a probability, without writing an answer. It is a help for the
 * other features: every caller goes on in its usual way when there is no answer.
 * The texts go only to the one that the user has chosen in the settings; the caller keeps the secret chats out.
 */
object Decisions {

    /** One text and what is asked about it. */
    class Item(@JvmField val question: String, @JvmField val text: String)

    fun interface Callback {
        /** On the UI thread. [probabilities]: from 0 to 1 for every item, NaN where there is no answer; null after an error. */
        fun onResult(probabilities: DoubleArray?, error: Throwable?)
    }

    /** The first ones are enough to judge a text by. */
    private const val MAX_CHARS = 8000
    private const val MAX_DEVICE_CHARS = 2000
    // every text is a request of its own
    private const val PARALLEL = 8
    // what is not judged until then stays without an answer
    private const val MAX_TIME_MS = 12_000L
    // with the loading of the model
    private const val MAX_DEVICE_TIME_MS = 30_000L
    private const val PATIENT_DEVICE_TIME_MS = 5 * 60_000L
    // in a row
    private const val MAX_ERRORS = 4
    private const val RETRY_MS = 1500L

    /** A model on the device reads them one by one, about a second for each. */
    const val MAX_DEVICE_ITEMS = 30
    const val MAX_ITEMS = 60

    private val httpClient by lazy { AiClient.httpClient.newBuilder().callTimeout(MAX_TIME_MS, TimeUnit.MILLISECONDS).build() }

    private fun getService(): DecisionProtocol.Service? = when (NekoConfig.aiDecisions) {
        NekoConfig.AI_DECISIONS_JEV -> DecisionProtocol.Service.JEV
        NekoConfig.AI_DECISIONS_GEMINI -> DecisionProtocol.Service.GEMINI
        NekoConfig.AI_DECISIONS_OPENAI -> DecisionProtocol.Service.OPENAI
        else -> null
    }

    /** Empty also when the saved key is of another server than the one of OpenAI: it is not sent there. */
    private fun getKey(service: DecisionProtocol.Service): String = AiProtocol.cleanKey(
        when (service) {
            DecisionProtocol.Service.JEV -> NekoConfig.aiJevKey
            DecisionProtocol.Service.GEMINI -> NekoConfig.aiGeminiKey
            DecisionProtocol.Service.OPENAI -> if (isOpenAiServer) NekoConfig.aiOpenAiKey else ""
        }
    )

    private val isOpenAiServer: Boolean
        get() = runCatching { AiProtocol.openAiUrl(NekoConfig.aiOpenAiBaseUrl).host }.getOrNull() == DecisionProtocol.Service.OPENAI.host

    /** The model of the settings, or another one that is downloaded; null if there is none. */
    private fun getDeviceModel(): AiDeviceModel? {
        if (!AiModelStore.isSupported) {
            return null
        }
        val chosen = AiDeviceModel.byId(NekoConfig.aiDeviceModel)
        return (listOf(chosen) + AiDeviceModel.entries).firstOrNull { AiModelStore.isReady(it) }
    }

    /** The texts do not leave the device. */
    @JvmStatic
    val isDevice: Boolean
        get() = NekoConfig.aiDecisions == NekoConfig.AI_DECISIONS_DEVICE

    @JvmStatic
    val isReady: Boolean
        get() = NekoConfig.aiDecisions != NekoConfig.AI_DECISIONS_OFF && notReadyText == null

    /** Why it does not work with the present settings, null if it does. */
    @JvmStatic
    val notReadyText: String?
        get() {
            val service = getService()
            return when {
                service == null -> if (getDeviceModel() != null) null else LocaleController.getString(R.string.AiDecisionsNoModel)
                getKey(service).isNotEmpty() -> null
                service == DecisionProtocol.Service.OPENAI && !isOpenAiServer -> LocaleController.getString(R.string.AiDecisionsOtherServer)
                else -> LocaleController.formatString(R.string.AiDecisionsNoKey, service.title)
            }
        }

    /** Who answers, to show it to the user. */
    @JvmStatic
    val title: String
        get() = getService()?.title ?: getDeviceModel()?.title ?: LocaleController.getString(R.string.AiProviderDevice)

    /** How many texts can be judged in a few seconds. */
    @JvmStatic
    val maxItems: Int
        get() = if (isDevice) MAX_DEVICE_ITEMS else MAX_ITEMS

    /**
     * Whether the texts of a chat may go to the chosen one: when the user keeps this kind of chats on the device, a service
     * must not get them from here either. A secret chat never leaves the device.
     */
    @JvmStatic
    fun isAllowed(target: AiClient.Target, dialogId: Long): Boolean = isReady && (isDevice || !target.isDevice && !DialogObject.isEncryptedDialog(dialogId))

    /** [isPatient]: nothing else can be done meanwhile, so a model on the device gets the time that its loading takes. */
    @JvmStatic
    @JvmOverloads
    fun ask(items: List<Item>, isPatient: Boolean = false, callback: Callback): AiClient.Task {
        val task = AiClient.Task()
        val error = notReadyText
        val service = getService()
        val key = service?.let { getKey(it) }.orEmpty()
        val model = getDeviceModel()
        Thread({
            val result = runCatching {
                when {
                    error != null -> throw IOException(error)
                    service != null -> askService(task, service, key, items)
                    else -> AiDeviceClient.decide(task, model!!, AiDevicePrompt.decisionSystem(), items.map { AiDevicePrompt.decisionUser(it.question, shorten(it.text, MAX_DEVICE_CHARS)) },
                        if (isPatient) PATIENT_DEVICE_TIME_MS else MAX_DEVICE_TIME_MS)
                }
            }
            AndroidUtilities.runOnUIThread {
                if (!task.isCanceled) {
                    result.onFailure { FileLog.e(it) }
                    callback.onResult(result.getOrNull(), result.exceptionOrNull())
                }
            }
        }, "Decisions").start()
        return task
    }

    private fun shorten(text: String, chars: Int): String = SummaryPrompt.withoutHidden(text).let { if (it.length > chars) it.take(chars) + "…" else it }

    /** An answer that has come counts, whatever happens to the others. */
    private fun askService(task: AiClient.Task, service: DecisionProtocol.Service, key: String, items: List<Item>): DoubleArray {
        val answers = DoubleArray(items.size) { Double.NaN }
        val next = AtomicInteger()
        val failure = AtomicReference<Throwable>()
        val refused = AtomicBoolean()
        val errors = AtomicInteger()
        val calls = ConcurrentHashMap.newKeySet<Call>()
        val end = SystemClock.elapsedRealtime() + MAX_TIME_MS
        val left = { if (task.isCanceled) 0 else end - SystemClock.elapsedRealtime() }
        val threads = List(minOf(PARALLEL, items.size)) {
            thread(name = "Decision") {
                while (left() > 0) {
                    val i = next.getAndIncrement()
                    if (i >= items.size) {
                        break
                    }
                    try {
                        answers[i] = askOne(service, key, items[i], calls, left)
                        errors.set(0)
                    } catch (e: DecisionProtocol.RefusedException) {
                        // no answer for this one
                        FileLog.e(e)
                        refused.set(true)
                    } catch (e: Throwable) {
                        failure.compareAndSet(null, e)
                        if (e is AiProtocol.HttpException && (DecisionProtocol.isForAll(e.code) || errors.incrementAndGet() >= MAX_ERRORS)) {
                            next.set(items.size)
                        }
                    }
                }
            }
        }
        for (thread in threads) {
            while (thread.isAlive) {
                thread.join(100)
                if (task.isCanceled) {
                    calls.forEach { it.cancel() }
                }
            }
        }
        if (!refused.get() && answers.all { it.isNaN() }) {
            throw failure.get() ?: IOException("${service.title}: timeout")
        }
        return answers
    }

    private fun askOne(service: DecisionProtocol.Service, key: String, item: Item, calls: MutableSet<Call>, left: () -> Long): Double {
        val request = DecisionProtocol.build(service, key, item.question, shorten(item.text, MAX_CHARS))
        val ask = {
            val call = httpClient.newCall(request)
            call.timeout().timeout(maxOf(1, left()), TimeUnit.MILLISECONDS)
            calls.add(call)
            try {
                call.execute().use { DecisionProtocol.parse(service, it.code, it.peekBody(MAX_RESPONSE_BYTES).string()) }
            } finally {
                calls.remove(call)
            }
        }
        return try {
            ask()
        } catch (e: AiProtocol.HttpException) {
            if (!DecisionProtocol.isBusy(e.code) || left() < 2 * RETRY_MS) {
                throw e
            }
            Thread.sleep(RETRY_MS)
            if (left() <= 0) {
                throw e
            }
            ask()
        }
    }

    private const val MAX_RESPONSE_BYTES = 256L * 1024
}
