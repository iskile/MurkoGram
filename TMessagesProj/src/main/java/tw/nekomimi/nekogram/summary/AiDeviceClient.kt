package tw.nekomimi.nekogram.summary

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException
import android.os.SystemClock
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import org.telegram.messenger.LocaleController
import org.telegram.messenger.R
import tw.nekomimi.nekogram.NekoConfig
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/** Asks the on-device model in [AiEngineService]. One question at a time. */
internal object AiDeviceClient {

    // a second summary soon after the first one does not load the model again
    private const val IDLE_MS = 60_000L
    // without any news from the model. Building the cache of the weights at the first start is slow
    private const val LOADING_TIMEOUT_MS = 5 * 60_000L
    // nothing is reported while the model reads the question: minutes for a long one on a slow phone without a GPU
    private const val ANSWER_TIMEOUT_MS = 15 * 60_000L

    /**
     * The process of the model ended: a crash, the system needed its memory, or [stop].
     * [guilty]: by itself and while it was loading the model. [working]: by itself and after that.
     */
    private class EngineDiedException(val guilty: Boolean, val working: Boolean) : IOException()

    /** [working]: the model was loaded, it is the question that has failed. */
    private class EngineErrorException(message: String, val working: Boolean) : IOException(message)

    private class Connection : ServiceConnection {
        val events = LinkedBlockingQueue<Message>()
        val replyTo = Messenger(Handler(Looper.getMainLooper()) {
            if (it.what == AiEngineService.MSG_NO_GPU) {
                // also of a question that nobody waits for any more: the model stays loaded, so it is not told again
                NekoConfig.setAiDeviceGpu(false)
            }
            events.add(Message.obtain(it))
            true
        })

        @Volatile
        var service: Messenger? = null

        @Volatile
        var dead = false

        @Volatile
        var stopped = false

        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (dead) {
                return
            }
            service = Messenger(binder)
            events.add(Message.obtain(null, EVENT_CONNECTED))
        }

        override fun onServiceDisconnected(name: ComponentName?) = die()

        override fun onBindingDied(name: ComponentName?) = die()

        override fun onNullBinding(name: ComponentName?) = die()

        fun die() {
            dead = true
            events.add(Message.obtain(null, EVENT_DIED))
        }
    }

    private const val EVENT_CONNECTED = 100
    private const val EVENT_DIED = 101

    private val lock = ReentrantLock()
    private val stopIdle = Runnable { stop() }

    // changed on the UI thread
    @Volatile
    private var connection: Connection? = null

    @Volatile
    private var lastId = 0

    // the driver has taken the process down, but there were pictures: a text alone can still be answered by the GPU
    @Volatile
    private var diedOfPictures = false

    // a decision is only a help: the one that needs it does not wait for a long answer
    private const val MAX_WAIT_MS = 10_000L

    // of the question that is read when the time is over
    private const val LAST_QUESTION_MS = 10_000L

    // whether the library can tell a probability with this model, on the GPU or without it; if not, the model writes the word.
    // Guarded by the lock
    private var scoring: Pair<AiDeviceModel, Boolean>? = null
    private var scoringFailures = 0
    private const val MAX_SCORING_FAILURES = 2
    private const val MIN_TRIED = 3

    /** Tokens for the question and the answer together. More of them need more memory. */
    fun getContextTokens(model: AiDeviceModel): Int {
        val room = if (AiModelStore.memoryGb >= 10) 16384 else 8192
        return if (model.maxContextTokens > 0) minOf(room, model.maxContextTokens) else room
    }

    /** Longest question in tokens. */
    fun getMaxPromptTokens(model: AiDeviceModel): Int = getContextTokens(model) - model.maxOutputTokens

    /** Ends the process of the model. UI thread. */
    fun stop() {
        AndroidUtilities.cancelRunOnUIThread(stopIdle)
        val old = connection ?: return
        connection = null
        old.stopped = true
        old.die()
        try {
            ApplicationLoader.applicationContext.unbindService(old)
        } catch (e: Exception) {
            FileLog.e(e)
        }
    }

    /** Blocks until the model has answered. Worker thread. */
    @Throws(IOException::class)
    fun execute(task: AiClient.Task, model: AiDeviceModel, system: String, user: String, pictures: List<ByteArray>): AiProtocol.Answer {
        return withModel(task, model) { answerSurely(task, model, system, user, pictures) }
    }

    /** The process of the model can end for reasons that do not come back, so it is tried again. */
    private fun answerSurely(task: AiClient.Task, model: AiDeviceModel, system: String, user: String, pictures: List<ByteArray>): AiProtocol.Answer {
        var gpu = NekoConfig.aiDeviceGpu && !(diedOfPictures && pictures.isNotEmpty())
        var again = false
        while (true) {
            try {
                return answer(task, model, system, user, pictures, gpu)
            } catch (e: EngineDiedException) {
                checkCanceled(task)
                if (gpu && e.guilty) {
                    // a driver that takes the process down would do it every time
                    if (pictures.isNotEmpty()) {
                        diedOfPictures = true
                    } else {
                        AndroidUtilities.runOnUIThread { NekoConfig.setAiDeviceGpu(false) }
                    }
                    gpu = false
                } else if (again) {
                    throw IOException(LocaleController.formatString(R.string.AiDeviceDied, model.title))
                }
                again = true
            }
        }
    }

    /**
     * How probable "Yes" is as the answer to each of [questions], NaN where the model would say something else or there was no
     * time. Blocks until all are answered or [limitMs] are over, the loading of the model included. Worker thread.
     * The caller has another way: a process that has ended is not a reason to wait for a second one here.
     */
    @Throws(IOException::class)
    fun decide(task: AiClient.Task, model: AiDeviceModel, system: String, questions: List<String>, limitMs: Long): DoubleArray {
        val end = SystemClock.elapsedRealtime() + limitMs
        return withModel(task, model, MAX_WAIT_MS) {
            val gpu = NekoConfig.aiDeviceGpu
            val way = model to gpu
            if (scoring != way) {
                scoring = way
                scoringFailures = 0
            }
            try {
                if (scoringFailures < MAX_SCORING_FAILURES) {
                    try {
                        val scores = decide(task, model, null, questions.map { AiDevicePrompt.raw(model, system, it) }, gpu, end)
                        if (scores.any { !it.isNaN() }) {
                            scoringFailures = 0
                            return@withModel scores
                        }
                        // one or two can be strange questions
                        if (questions.size >= MIN_TRIED && SystemClock.elapsedRealtime() < end) {
                            scoringFailures = MAX_SCORING_FAILURES
                        }
                    } catch (e: IOException) {
                        checkCanceled(task)
                        if (!(e is EngineDiedException && e.working || e is EngineErrorException && e.working)) {
                            throw e
                        }
                        // the process can also have ended because the system needed its memory
                        scoringFailures++
                        FileLog.e(e)
                    }
                }
                if (SystemClock.elapsedRealtime() >= end) {
                    return@withModel DoubleArray(questions.size) { Double.NaN }
                }
                decide(task, model, system, questions, gpu, end)
            } catch (e: EngineDiedException) {
                checkCanceled(task)
                if (e.guilty && gpu) {
                    AndroidUtilities.runOnUIThread { NekoConfig.setAiDeviceGpu(false) }
                }
                throw IOException(LocaleController.formatString(R.string.AiDeviceDied, model.title))
            }
        }
    }

    private fun decide(task: AiClient.Task, model: AiDeviceModel, system: String?, questions: List<String>, gpu: Boolean, end: Long): DoubleArray {
        // the service stops by itself between two questions, with the answers that it has
        val result = request(task, model, gpu, end + LAST_QUESTION_MS) {
            system?.let { putString(AiEngineService.KEY_SYSTEM, it) }
            putStringArray(AiEngineService.KEY_DECISIONS, questions.toTypedArray())
            putLong(AiEngineService.KEY_END, end)
        }
        return result.getDoubleArray(AiEngineService.KEY_PROBABILITIES)?.takeIf { it.size == questions.size }
            ?: throw IOException(LocaleController.formatString(R.string.AiDeviceEmpty, model.title))
    }

    /** One question at a time, and the process of the model lives on for a while after it. [patience]: how long to wait for the others. */
    private fun <T> withModel(task: AiClient.Task, model: AiDeviceModel, patience: Long = Long.MAX_VALUE, ask: () -> T): T {
        val start = System.nanoTime()
        while (!lock.tryLock(200, TimeUnit.MILLISECONDS)) {
            checkCanceled(task)
            if ((System.nanoTime() - start) / 1_000_000 > patience) {
                throw IOException("${model.title}: busy")
            }
        }
        try {
            if (!AiModelStore.isSupported || !AiModelStore.isReady(model)) {
                throw IOException(LocaleController.formatString(R.string.AiDeviceNotDownloaded, model.title))
            }
            AndroidUtilities.runOnUIThread { AndroidUtilities.cancelRunOnUIThread(stopIdle) }
            return ask()
        } finally {
            AndroidUtilities.runOnUIThread(stopIdle, IDLE_MS)
            lock.unlock()
        }
    }

    private fun checkCanceled(task: AiClient.Task) {
        if (task.isCanceled) {
            throw IOException("Canceled")
        }
    }

    private fun connect(): Connection {
        connection?.let { if (!it.dead) return it }
        val created = Connection()
        AndroidUtilities.runOnUIThread {
            stop()
            connection = created
            val context = ApplicationLoader.applicationContext
            val bound = try {
                context.bindService(Intent(context, AiEngineService::class.java), created, Context.BIND_AUTO_CREATE or Context.BIND_IMPORTANT)
            } catch (e: Exception) {
                FileLog.e(e)
                false
            }
            if (!bound) {
                created.die()
            }
        }
        return created
    }

    private fun answer(task: AiClient.Task, model: AiDeviceModel, system: String, user: String, pictures: List<ByteArray>, gpu: Boolean): AiProtocol.Answer {
        val result = request(task, model, gpu) {
            putInt(AiEngineService.KEY_MAX_OUTPUT, model.maxOutputTokens)
            putString(AiEngineService.KEY_SYSTEM, system)
            putString(AiEngineService.KEY_USER, user)
            pictures.forEachIndexed { i, picture -> putByteArray(AiEngineService.KEY_PICTURE + i, picture) }
        }
        val text = AiProtocol.cleanDeviceAnswer(result.getString(AiEngineService.KEY_TEXT).orEmpty())
        if (text.isEmpty()) {
            throw IOException(LocaleController.formatString(R.string.AiDeviceEmpty, model.title))
        }
        return AiProtocol.Answer(text, result.getBoolean(AiEngineService.KEY_CUT))
    }

    /**
     * [ask] puts the question into the message; the result is the data of the answer. [end]: of the patience of the one who
     * asks, by [SystemClock.elapsedRealtime]. A model that is being loaded then goes on with it, for the next question.
     */
    private fun request(task: AiClient.Task, model: AiDeviceModel, gpu: Boolean, end: Long = Long.MAX_VALUE, ask: Bundle.() -> Unit): Bundle {
        val connection = connect()
        val id = ++lastId
        var sent = false
        // the process can also end because of an earlier, canceled question
        var started = false
        var loading = true
        var deadline = System.nanoTime() + LOADING_TIMEOUT_MS * 1_000_000
        while (true) {
            if (!sent) {
                connection.service?.let { service ->
                    val message = Message.obtain(null, AiEngineService.MSG_RUN, id, 0)
                    message.replyTo = connection.replyTo
                    message.data = Bundle().apply {
                        putString(AiEngineService.KEY_MODEL, AiModelStore.file(model).path)
                        putString(AiEngineService.KEY_CACHE, AiModelStore.cacheDirectory(model).path)
                        putInt(AiEngineService.KEY_CONTEXT, getContextTokens(model))
                        putBoolean(AiEngineService.KEY_GPU, gpu)
                        ask()
                    }
                    sent = true
                    send(service, message)
                }
            }
            val event = connection.events.poll(200, TimeUnit.MILLISECONDS)
            if (task.isCanceled || SystemClock.elapsedRealtime() > end) {
                connection.service?.takeIf { sent }?.let { send(it, Message.obtain(null, AiEngineService.MSG_CANCEL, id, 0)) }
                checkCanceled(task)
                throw IOException(LocaleController.formatString(R.string.AiDeviceTimeout, model.title))
            }
            if (event == null) {
                if (System.nanoTime() > deadline) {
                    AndroidUtilities.runOnUIThread { stop() }
                    throw IOException(LocaleController.formatString(R.string.AiDeviceTimeout, model.title))
                }
                continue
            }
            if (event.what == EVENT_DIED) {
                throw EngineDiedException(started && loading && !connection.stopped, !loading && !connection.stopped)
            }
            if (event.what == EVENT_CONNECTED || event.arg1 != id) {
                // the rest of an earlier, canceled question
                continue
            }
            started = true
            if (event.what == AiEngineService.MSG_GENERATING) {
                loading = false
            }
            deadline = System.nanoTime() + (if (loading) LOADING_TIMEOUT_MS else ANSWER_TIMEOUT_MS) * 1_000_000
            when (event.what) {
                AiEngineService.MSG_ERROR -> throw EngineErrorException("${model.title}: ${event.data.getString(AiEngineService.KEY_TEXT).orEmpty().take(400)}", !loading)
                AiEngineService.MSG_RESULT -> return event.data
            }
        }
    }

    private fun send(service: Messenger, message: Message) {
        try {
            service.send(message)
        } catch (e: RemoteException) {
            // EVENT_DIED follows
            FileLog.e(e)
        }
    }
}
