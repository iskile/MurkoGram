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
 * The texts go only to the one that the user has chosen for this type of chats; [isAllowed] keeps the secret chats out.
 * [Int] here is one of NekoConfig.AI_DECISIONS_*.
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

    /** Who decides about the chats of this type, as the settings are now. */
    private fun getChoice(target: AiClient.Target): Int = NekoConfig.aiChatsDecisions.getOrElse(target.chats) { NekoConfig.AI_DECISIONS_OFF }

    private fun getService(decisions: Int): DecisionProtocol.Service? = when (decisions) {
        NekoConfig.AI_DECISIONS_JEV -> DecisionProtocol.Service.JEV
        NekoConfig.AI_DECISIONS_GEMINI -> DecisionProtocol.Service.GEMINI
        NekoConfig.AI_DECISIONS_OPENAI -> DecisionProtocol.Service.OPENAI
        NekoConfig.AI_DECISIONS_OPENROUTER -> DecisionProtocol.Service.OPENROUTER
        else -> null
    }

    /** Empty also when the saved key is of another server than the one of OpenAI: it is not sent there. */
    private fun getKey(service: DecisionProtocol.Service): String = AiProtocol.cleanKey(
        when (service) {
            DecisionProtocol.Service.JEV -> NekoConfig.aiJevKey
            DecisionProtocol.Service.GEMINI -> NekoConfig.aiGeminiKey
            DecisionProtocol.Service.OPENAI -> if (isOpenAiServer) NekoConfig.aiOpenAiKey else ""
            DecisionProtocol.Service.OPENROUTER -> NekoConfig.aiRouterKey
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

    /** Why it does not work with the present settings, null if it does or if it is switched off. */
    @JvmStatic
    fun getNotReadyText(decisions: Int): String? {
        val service = getService(decisions)
        return when {
            decisions == NekoConfig.AI_DECISIONS_OFF -> null
            service == null -> if (getDeviceModel() != null) null else LocaleController.getString(R.string.AiDecisionsNoModel)
            getKey(service).isNotEmpty() -> null
            service == DecisionProtocol.Service.OPENAI && !isOpenAiServer -> LocaleController.getString(R.string.AiDecisionsOtherServer)
            else -> LocaleController.formatString(R.string.AiDecisionsNoKey, service.title)
        }
    }

    /** Who answers, to show it to the user. */
    @JvmStatic
    fun getTitle(decisions: Int): String = getService(decisions)?.title ?: getDeviceModel()?.title ?: LocaleController.getString(R.string.AiProviderDevice)

    @JvmStatic
    fun getTitle(target: AiClient.Target): String = getTitle(getChoice(target))

    /** How many texts can be judged in a few seconds. */
    @JvmStatic
    fun getMaxItems(target: AiClient.Target): Int = if (getChoice(target) == NekoConfig.AI_DECISIONS_DEVICE) MAX_DEVICE_ITEMS else MAX_ITEMS

    /** Whether the texts of a chat may go to the one that the user has chosen for its type. A secret chat never leaves the device. */
    @JvmStatic
    fun isAllowed(target: AiClient.Target, dialogId: Long): Boolean {
        val decisions = getChoice(target)
        return decisions != NekoConfig.AI_DECISIONS_OFF && getNotReadyText(decisions) == null
                && (decisions == NekoConfig.AI_DECISIONS_DEVICE || !DialogObject.isEncryptedDialog(dialogId))
    }

    /** As [isAllowed], for a text with a post of a channel next to a message of this chat: both types have to be of the same one. */
    @JvmStatic
    fun isAllowedWithPosts(target: AiClient.Target, dialogId: Long): Boolean =
        isAllowed(target, dialogId) && getChoice(target) == NekoConfig.aiChatsDecisions[NekoConfig.AI_CHATS_CHANNELS]

    /** After [isAllowed]. */
    @JvmStatic
    fun ask(target: AiClient.Target, items: List<Item>, callback: Callback): AiClient.Task = ask(getChoice(target), items, false, callback)

    /** [isPatient]: nothing else can be done meanwhile, so a model on the device gets the time that its loading takes. */
    @JvmStatic
    fun ask(decisions: Int, items: List<Item>, isPatient: Boolean, callback: Callback): AiClient.Task {
        val task = AiClient.Task()
        val error = getNotReadyText(decisions)
        val service = getService(decisions)
        val key = service?.let { getKey(it) }.orEmpty()
        val model = getDeviceModel()
        Thread({
            val result = runCatching {
                when {
                    error != null -> throw IOException(error)
                    decisions == NekoConfig.AI_DECISIONS_OFF -> throw IOException("The decisions are switched off")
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
        val text = shorten(item.text, MAX_CHARS)
        val request = if (service == DecisionProtocol.Service.OPENROUTER) {
            DecisionProtocol.build(service, key, item.question, text, NekoConfig.aiRouterDecisionModel, NekoConfig.aiRouterPrivate)
        } else {
            DecisionProtocol.build(service, key, item.question, text)
        }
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
