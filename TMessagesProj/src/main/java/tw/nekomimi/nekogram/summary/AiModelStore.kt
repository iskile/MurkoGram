package tw.nekomimi.nekogram.summary

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import okhttp3.OkHttpClient
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.FileLog
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The files of the on-device models: download, progress, deletion. UI thread, except where noted.
 * They are kept out of backups and out of the app's cache.
 */
object AiModelStore {

    /** The engine unpacks the weights next to the model on some devices. */
    private const val EXTRA_SPACE = 1024L * 1024 * 1024

    class Download internal constructor(@JvmField val model: AiDeviceModel) : AiModelDownloader.Listener {
        @Volatile
        override var isCanceled = false
            internal set

        @Volatile
        @JvmField
        var done = 0L

        @Volatile
        @JvmField
        var verifying = false

        private var shown = 0L

        val percent: Int
            get() = (done * 100 / model.size).toInt()

        override fun onProgress(done: Long, verifying: Boolean) {
            val changed = this.verifying != verifying
            this.done = done
            this.verifying = verifying
            val now = SystemClock.elapsedRealtime()
            if (changed || now - shown >= 500) {
                shown = now
                AndroidUtilities.runOnUIThread { notifyListeners() }
            }
        }
    }

    private val listeners = ArrayList<Runnable>()

    /** One at a time. */
    @JvmStatic
    var download: Download? = null
        private set

    /** Why the last download stopped, null if it did not fail. */
    @JvmStatic
    var error: String? = null
        private set

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30L, TimeUnit.SECONDS)
            .readTimeout(60L, TimeUnit.SECONDS)
            // the site redirects to its storage, but never to an unencrypted address
            .followSslRedirects(false)
            .build()
    }

    /** Any thread. The library exists for 64-bit devices with Android 7 and newer. */
    @JvmStatic
    val isSupported: Boolean by lazy {
        Build.VERSION.SDK_INT >= 24 && File(context().applicationInfo.nativeLibraryDir, "liblitertlm_jni.so").exists()
    }

    private fun context(): Context = ApplicationLoader.applicationContext

    private fun directory(model: AiDeviceModel) = File(context().noBackupFilesDir, "ai/${model.id}")

    /** Any thread. The file has this name only after its checksum matched. */
    @JvmStatic
    fun file(model: AiDeviceModel) = File(directory(model), "model.litertlm")

    private fun part(model: AiDeviceModel) = File(directory(model), "model.part")

    /** Any thread. Compiled weights and GPU programs; nothing from the chats is stored here. */
    fun cacheDirectory(model: AiDeviceModel) = File(directory(model), "cache")

    /** Any thread. */
    @JvmStatic
    fun isReady(model: AiDeviceModel): Boolean = file(model).length() == model.size

    /** Space taken by the model, its cache or an unfinished download. */
    @JvmStatic
    fun usedSpace(model: AiDeviceModel): Long = directory(model).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    /** Bytes that are missing on the disk to download the model, 0 if there is enough space. */
    @JvmStatic
    fun missingSpace(model: AiDeviceModel): Long {
        val needed = model.size - part(model).length() + EXTRA_SPACE
        return maxOf(0L, needed - context().noBackupFilesDir.usableSpace)
    }

    /** Memory of the device in GB as the makers count it: the system reports a little less. */
    @JvmStatic
    val memoryGb: Int by lazy {
        val info = ActivityManager.MemoryInfo()
        (context().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
        // 11.2 GiB of a phone sold with 12 GB
        Math.ceil(info.totalMem / 1073741824.0).toInt()
    }

    @JvmStatic
    fun addListener(listener: Runnable) {
        listeners.add(listener)
    }

    @JvmStatic
    fun removeListener(listener: Runnable) {
        listeners.remove(listener)
    }

    private fun notifyListeners() {
        ArrayList(listeners).forEach { it.run() }
    }

    @JvmStatic
    fun start(model: AiDeviceModel) {
        if (download != null || isReady(model)) {
            return
        }
        val current = Download(model)
        current.done = part(model).length()
        download = current
        error = null
        Thread({
            val result = runCatching {
                val directory = directory(model)
                if (!directory.isDirectory && !directory.mkdirs()) {
                    throw IOException("Cannot create ${directory.name}")
                }
                AiModelDownloader(client).download(model.url, model.size, model.sha256, part(model), file(model), current)
            }
            AndroidUtilities.runOnUIThread {
                result.exceptionOrNull()?.let {
                    if (!current.isCanceled) {
                        FileLog.e(it)
                        error = it.localizedMessage ?: it.javaClass.simpleName
                    }
                }
                if (download === current) {
                    download = null
                }
                notifyListeners()
            }
        }, "AiModelDownload").start()
        try {
            // keeps the process alive while the user is elsewhere; without it the download goes on until the app is closed
            context().startService(Intent(context(), AiModelDownloadService::class.java))
        } catch (e: Exception) {
            FileLog.e(e)
        }
        notifyListeners()
    }

    /** Keeps what is already received: the next start continues from there. */
    @JvmStatic
    fun pause() {
        download?.isCanceled = true
        // the thread clears the field when it is done with the file
        notifyListeners()
    }

    @JvmStatic
    fun delete(model: AiDeviceModel) {
        if (download?.model == model) {
            return
        }
        AiDeviceClient.stop()
        error = null
        directory(model).deleteRecursively()
        notifyListeners()
    }
}
