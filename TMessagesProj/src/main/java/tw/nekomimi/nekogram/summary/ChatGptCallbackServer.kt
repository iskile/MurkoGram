package tw.nekomimi.nekogram.summary

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.buffer
import okio.sink
import okio.source
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The address on this phone that the browser opens at the end of the sign-in. Other apps can open it too, so only
 * the request that knows [state] is taken, and only once.
 *
 * @param page what the browser shows then, HTML
 */
internal class ChatGptCallbackServer(
    private val state: String,
    private val page: String,
    private val onCallback: (HttpUrl) -> Unit,
) : Closeable {

    // IPv4, as the address is registered
    private val server = ServerSocket(0, 8, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    private val host = "127.0.0.1:${server.localPort}"
    private val connections = AtomicInteger()
    private val done = AtomicBoolean()

    val redirectUri = "http://$host$PATH"

    fun start() = Thread({
        while (true) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                break
            }
            // a browser also opens connections it sends nothing to, so they must not wait for each other
            if (connections.incrementAndGet() > MAX_CONNECTIONS) {
                connections.decrementAndGet()
                socket.closeQuietly()
                continue
            }
            Thread({
                try {
                    socket.use { serve(it) }
                } catch (_: IOException) {
                    // the browser has gone
                } finally {
                    connections.decrementAndGet()
                }
            }, "ChatGptCallback").start()
        }
    }, "ChatGptCallbackServer").start()

    private fun serve(socket: Socket) {
        socket.soTimeout = TIMEOUT_MS
        val source = socket.source().buffer()
        val request = source.readUtf8LineStrict(MAX_LINE).split(' ')
        var requestHost = ""
        for (i in 0..MAX_HEADERS) {
            val line = source.readUtf8LineStrict(MAX_LINE)
            if (line.isEmpty()) {
                break
            }
            if (line.startsWith("Host:", true)) {
                requestHost = line.substring(5).trim()
            }
        }
        val url = if (request.size == 3 && request[0] == "GET" && requestHost == host) "http://$host${request[1]}".toHttpUrlOrNull() else null
        val isCallback = url != null && url.encodedPath == PATH && ChatGptProtocol.isSame(url.queryParameter("state").orEmpty(), state) && done.compareAndSet(false, true)
        val body = if (isCallback) page.toByteArray() else "Not found".toByteArray()
        socket.sink().buffer().apply {
            writeUtf8(if (isCallback) "HTTP/1.1 200 OK\r\n" else "HTTP/1.1 404 Not Found\r\n")
            writeUtf8("Content-Type: text/${if (isCallback) "html" else "plain"}; charset=utf-8\r\n")
            // the address has the code in it
            writeUtf8("Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n")
            write(body)
            flush()
        }
        if (isCallback) {
            onCallback(url)
        }
    }

    override fun close() = try {
        server.close()
    } catch (_: IOException) {
    }

    private fun Socket.closeQuietly() = try {
        close()
    } catch (_: IOException) {
    }

    private companion object {
        const val PATH = "/auth/callback"
        const val MAX_CONNECTIONS = 16
        const val MAX_HEADERS = 100
        const val MAX_LINE = 16L * 1024
        const val TIMEOUT_MS = 15000
    }
}
