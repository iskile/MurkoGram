package tw.nekomimi.nekogram.summary

import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.concurrent.Executors

/**
 * Runs the on-device model in a process of its own (":ai"), started by [AiDeviceClient]: the model takes gigabytes
 * of memory and a GPU driver can crash, and neither may close the messenger. The process ends with the last client,
 * which gives all of the memory back. Nothing of the messenger is initialized here (ApplicationLoader), so the
 * code uses no NekoConfig, FileLog or LocaleController. The text of the chats is neither logged nor stored.
 */
class AiEngineService : Service() {

    private class Request(val id: Int, val replyTo: Messenger, val data: Bundle) {
        @Volatile
        var canceled = false

        @Volatile
        var finished = false
    }

    private val worker = Executors.newSingleThreadExecutor()
    private val handler = Handler(Looper.getMainLooper(), ::onMessage)
    private var current: Request? = null
    private val engine = AiEngine()

    override fun onBind(intent: Intent?): IBinder = Messenger(handler).binder

    override fun onUnbind(intent: Intent?): Boolean {
        // closing the engine can hang in a driver; the end of the process frees the same memory for certain
        Process.killProcess(Process.myPid())
        return false
    }

    private fun onMessage(message: Message): Boolean {
        when (message.what) {
            MSG_RUN -> {
                val request = Request(message.arg1, message.replyTo, message.data)
                current = request
                worker.execute { run(request) }
            }

            MSG_CANCEL -> current?.takeIf { it.id == message.arg1 }?.let { request ->
                request.canceled = true
                engine.cancel()
                handler.postDelayed({
                    // not while the model is loading: that ends by itself and the next question needs it
                    if (!request.finished && engine.isBusy) {
                        // still busy with an answer nobody waits for
                        Process.killProcess(Process.myPid())
                    }
                }, CANCEL_TIMEOUT_MS)
            }
        }
        return true
    }

    private fun send(request: Request, what: Int, data: Bundle? = null) {
        val message = Message.obtain(null, what, request.id, 0)
        data?.let { message.data = it }
        try {
            request.replyTo.send(message)
        } catch (e: RemoteException) {
            // the messenger is gone, onUnbind follows
            request.canceled = true
        }
    }

    private fun run(request: Request) {
        if (request.canceled) {
            request.finished = true
            return
        }
        try {
            val answer = answer(request)
            request.finished = true
            if (!request.canceled) {
                send(request, MSG_RESULT, answer)
            }
        } catch (e: Throwable) {
            request.finished = true
            Log.e(TAG, "The request failed: ${e.javaClass.simpleName}")
            if (!request.canceled) {
                send(request, MSG_ERROR, Bundle().apply { putString(KEY_TEXT, e.message ?: e.javaClass.simpleName) })
            }
        }
    }

    private fun answer(request: Request): Bundle {
        val data = request.data
        send(request, MSG_LOADING)
        val pictures = generateSequence(0) { it + 1 }.map { data.getByteArray(KEY_PICTURE + it) }.takeWhile { it != null }.filterNotNull().toList()
        engine.prepare(data.getString(KEY_MODEL)!!, data.getString(KEY_CACHE)!!, data.getInt(KEY_CONTEXT), data.getBoolean(KEY_GPU), pictures.size) {
            Log.e(TAG, "No GPU for the model: ${it.message}")
            // the client does not ask for it again
            send(request, MSG_NO_GPU)
        }
        send(request, MSG_GENERATING)
        var reported = SystemClock.elapsedRealtime()
        val answer = engine.answer(data.getString(KEY_SYSTEM)!!, data.getString(KEY_USER)!!, pictures, data.getInt(KEY_MAX_OUTPUT), { request.canceled }) {
            val now = SystemClock.elapsedRealtime()
            if (now - reported >= 1000) {
                reported = now
                send(request, MSG_GENERATING)
            }
        }
        return Bundle().apply {
            putString(KEY_TEXT, answer.text)
            putBoolean(KEY_CUT, answer.cut)
        }
    }

    companion object {
        private const val TAG = "AiEngineService"
        private const val CANCEL_TIMEOUT_MS = 5000L

        internal const val MSG_RUN = 1
        internal const val MSG_CANCEL = 2

        internal const val MSG_LOADING = 10
        internal const val MSG_NO_GPU = 11
        /** Sent about once a second while the answer grows. */
        internal const val MSG_GENERATING = 12
        internal const val MSG_RESULT = 13
        internal const val MSG_ERROR = 14

        internal const val KEY_MODEL = "model"
        internal const val KEY_CACHE = "cache"
        internal const val KEY_CONTEXT = "context"
        internal const val KEY_MAX_OUTPUT = "max_output"
        internal const val KEY_GPU = "gpu"
        internal const val KEY_SYSTEM = "system"
        internal const val KEY_USER = "user"
        /** With the number of the picture after it. */
        internal const val KEY_PICTURE = "picture"
        internal const val KEY_TEXT = "text"
        internal const val KEY_CUT = "cut"

        private const val PROCESS_SUFFIX = ":ai"

        /** This is the process of the model: ApplicationLoader starts nothing of the messenger here. */
        @JvmStatic
        val isEngineProcess: Boolean by lazy {
            val name = if (Build.VERSION.SDK_INT >= 28) {
                Application.getProcessName()
            } else {
                runCatching { File("/proc/self/cmdline").readText().substringBefore('\u0000') }.getOrDefault("")
            }
            name.endsWith(PROCESS_SUFFIX)
        }
    }
}
