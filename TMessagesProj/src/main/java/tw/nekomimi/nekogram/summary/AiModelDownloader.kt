package tw.nekomimi.nekogram.summary

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * Downloads one big file: continues after a lost connection or a restart of the app and gives the file
 * its final name only after its checksum matched. No Android dependencies, unit-tested on the JVM.
 */
class AiModelDownloader(
    private val client: OkHttpClient,
    private val retryDelayMs: Long = 2000L,
) {
    interface Listener {
        val isCanceled: Boolean

        /** [verifying]: everything is received, the checksum is being computed. */
        fun onProgress(done: Long, verifying: Boolean)
    }

    class CanceledException : IOException("Canceled")

    /** Trying again does not help. */
    private class FinalException(message: String) : IOException(message)

    @Throws(IOException::class)
    fun download(url: String, size: Long, sha256: String, part: File, target: File, listener: Listener) {
        if (part.length() > size) {
            part.delete()
        }
        var failures = 0
        while (part.length() < size) {
            val before = part.length()
            try {
                receive(url, size, part, listener)
                if (part.length() < size) {
                    throw IOException("The connection was closed at ${part.length()} of $size bytes")
                }
            } catch (e: IOException) {
                checkCanceled(listener)
                failures = if (part.length() > before) 1 else failures + 1
                if (e is FinalException || failures >= MAX_FAILURES) {
                    throw e
                }
                sleep(retryDelayMs shl (failures - 1), listener)
            }
        }
        if (!hash(part, listener).equals(sha256, ignoreCase = true)) {
            // what is wrong in it is not known, so none of it is kept
            part.delete()
            throw IOException("The downloaded file is damaged: its checksum does not match")
        }
        target.delete()
        if (!part.renameTo(target)) {
            throw IOException("Cannot rename ${part.name}")
        }
    }

    private fun receive(url: String, size: Long, part: File, listener: Listener) {
        var done = part.length()
        val builder = Request.Builder().url(url).header("Accept-Encoding", "identity")
        if (done > 0) {
            builder.header("Range", "bytes=$done-")
        }
        client.newCall(builder.build()).execute().use { response ->
            val append = response.code == 206
            when {
                append -> {
                    val range = response.header("Content-Range").orEmpty()
                    if (!range.startsWith("bytes $done-") || !range.endsWith("/$size")) {
                        part.delete()
                        throw IOException("Unexpected range: ${range.take(100)}")
                    }
                }
                // the server ignored the range and sends the file from its start
                response.code == 200 -> done = 0
                response.code == 416 -> {
                    part.delete()
                    throw IOException("HTTP 416")
                }
                response.code in 400..499 && response.code != 408 && response.code != 429 ->
                    throw FinalException("HTTP ${response.code} from ${response.request.url.host}")
                else -> throw IOException("HTTP ${response.code} from ${response.request.url.host}")
            }
            val input = response.body.byteStream()
            FileOutputStream(part, append).use { output ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    checkCanceled(listener)
                    val count = input.read(buffer)
                    if (count < 0) {
                        break
                    }
                    if (done + count > size) {
                        throw FinalException("The server sends more than the expected $size bytes")
                    }
                    try {
                        output.write(buffer, 0, count)
                    } catch (e: IOException) {
                        // no space left
                        throw FinalException(e.message ?: "Cannot write the file")
                    }
                    done += count
                    listener.onProgress(done, false)
                }
                output.fd.sync()
            }
        }
    }

    private fun hash(file: File, listener: Listener): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        file.inputStream().use { input ->
            val buffer = ByteArray(1024 * 1024)
            while (true) {
                checkCanceled(listener)
                val count = input.read(buffer)
                if (count < 0) {
                    break
                }
                digest.update(buffer, 0, count)
                done += count
                listener.onProgress(done, true)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun sleep(ms: Long, listener: Listener) {
        val end = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < end) {
            checkCanceled(listener)
            Thread.sleep(minOf(200L, ms))
        }
    }

    private fun checkCanceled(listener: Listener) {
        if (listener.isCanceled) {
            throw CanceledException()
        }
    }

    private companion object {
        // in a row without a single received byte
        const val MAX_FAILURES = 6
    }
}
