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
     * [guilty]: by itself and while it was loading the model.
     */
    private class EngineDiedException(val guilty: Boolean) : IOException()

    private class Connection : ServiceConnection {
        val events = LinkedBlockingQueue<Message>()
        val replyTo = Messenger(Handler(Looper.getMainLooper()) {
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
        while (!lock.tryLock(200, TimeUnit.MILLISECONDS)) {
            checkCanceled(task)
        }
        try {
            if (!AiModelStore.isSupported || !AiModelStore.isReady(model)) {
                throw IOException(LocaleController.formatString(R.string.AiDeviceNotDownloaded, model.title))
            }
            AndroidUtilities.runOnUIThread { AndroidUtilities.cancelRunOnUIThread(stopIdle) }
            val gpu = NekoConfig.aiDeviceGpu && !(diedOfPictures && pictures.isNotEmpty())
            return try {
                request(task, model, system, user, pictures, gpu)
            } catch (e: EngineDiedException) {
                checkCanceled(task)
                if (gpu && e.guilty && pictures.isNotEmpty()) {
                    diedOfPictures = true
                } else if (gpu && e.guilty) {
                    // a driver that takes the process down would do it every time
                    AndroidUtilities.runOnUIThread { NekoConfig.setAiDeviceGpu(false) }
                }
                try {
                    request(task, model, system, user, pictures, gpu && !e.guilty)
                } catch (_: EngineDiedException) {
                    throw IOException(LocaleController.formatString(R.string.AiDeviceDied, model.title))
                }
            }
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

    private fun request(task: AiClient.Task, model: AiDeviceModel, system: String, user: String, pictures: List<ByteArray>, gpu: Boolean): AiProtocol.Answer {
        val connection = connect()
        val id = ++lastId
        var sent = false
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
                        putInt(AiEngineService.KEY_MAX_OUTPUT, model.maxOutputTokens)
                        putBoolean(AiEngineService.KEY_GPU, gpu)
                        putString(AiEngineService.KEY_SYSTEM, system)
                        putString(AiEngineService.KEY_USER, user)
                        pictures.forEachIndexed { i, picture -> putByteArray(AiEngineService.KEY_PICTURE + i, picture) }
                    }
                    sent = true
                    send(service, message)
                }
            }
            val event = connection.events.poll(200, TimeUnit.MILLISECONDS)
            if (task.isCanceled) {
                connection.service?.takeIf { sent }?.let { send(it, Message.obtain(null, AiEngineService.MSG_CANCEL, id, 0)) }
                checkCanceled(task)
            }
            if (event == null) {
                if (System.nanoTime() > deadline) {
                    AndroidUtilities.runOnUIThread { stop() }
                    throw IOException(LocaleController.formatString(R.string.AiDeviceTimeout, model.title))
                }
                continue
            }
            if (event.what == EVENT_DIED) {
                throw EngineDiedException(loading && !connection.stopped)
            }
            if (event.what == EVENT_CONNECTED || event.arg1 != id) {
                // the rest of an earlier, canceled question
                continue
            }
            if (event.what == AiEngineService.MSG_GENERATING) {
                loading = false
            }
            deadline = System.nanoTime() + (if (loading) LOADING_TIMEOUT_MS else ANSWER_TIMEOUT_MS) * 1_000_000
            when (event.what) {
                AiEngineService.MSG_NO_GPU -> AndroidUtilities.runOnUIThread { NekoConfig.setAiDeviceGpu(false) }
                AiEngineService.MSG_ERROR -> throw IOException("${model.title}: ${event.data.getString(AiEngineService.KEY_TEXT).orEmpty().take(400)}")
                AiEngineService.MSG_RESULT -> {
                    val text = AiProtocol.cleanDeviceAnswer(event.data.getString(AiEngineService.KEY_TEXT).orEmpty())
                    if (text.isEmpty()) {
                        throw IOException(LocaleController.formatString(R.string.AiDeviceEmpty, model.title))
                    }
                    return AiProtocol.Answer(text, event.data.getBoolean(AiEngineService.KEY_CUT))
                }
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
