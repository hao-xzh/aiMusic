package app.pipo.nativeapp.mcp

import android.content.Context
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okio.Buffer
import okio.BufferedSource
import okio.buffer
import okio.sink
import okio.source

/** One bounded HTTP request per connection, no LAN binding, redirects, files or CORS. */
internal class McpHttpServer(
    context: Context,
    authorization: String,
    private val report: (McpHttpServer, String) -> Unit,
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val expected = authorization.toByteArray()
    private val tools = McpProtocol(context, scope) { report(this, it) }
    @Volatile private var probe: Pair<Int, CompletableDeferred<Unit>>? = null
    private val listener = ServerSocket().apply {
        try {
            reuseAddress = true
            bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), LocalMcp.PORT), 8)
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun start(onStopped: (McpHttpServer) -> Unit) {
        thread(name = "Pipo-MCP-accept", isDaemon = true) {
            try {
                while (scope.isActive) {
                    val socket = listener.accept()
                    val check = probe
                    if (check != null && socket.port == check.first && socket.inetAddress == listener.inetAddress) {
                        check.second.complete(Unit)
                        socket.close()
                        continue
                    }
                    report(this, "已收到本机连接")
                    if (!socket.inetAddress.isLoopbackAddress || clients.size >= 8) {
                        socket.close()
                        continue
                    }
                    clients.add(socket)
                    scope.launch {
                        try {
                            serve(socket)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: IOException) {
                            if (isActive) report(this@McpHttpServer, "本机连接中断或读写超时")
                        } catch (_: Exception) {
                            report(this@McpHttpServer, "本机请求处理失败")
                        }
                    }.invokeOnCompletion {
                        clients.remove(socket)
                        runCatching { socket.close() }
                    }
                }
            } catch (_: IOException) {
                // Closing the listening socket also releases a blocked accept().
            } finally {
                if (scope.isActive) onStopped(this)
            }
        }
    }

    // A bound port alone doesn't tell us whether this instance is accepting connections.
    // Match a locally reserved source port, never send a bearer token or simulate a tool request.
    suspend fun acceptsLoopback(): Boolean {
        if (listener.isClosed || !scope.isActive) return false
        return try {
            Socket().use { socket ->
                socket.bind(InetSocketAddress(listener.inetAddress, 0))
                val accepted = CompletableDeferred<Unit>()
                probe = socket.localPort to accepted
                socket.connect(listener.localSocketAddress, 1000)
                withTimeoutOrNull(1500L) { accepted.await() } != null
            }
        } catch (_: IOException) {
            false
        } finally {
            probe = null
        }
    }

    override fun close() {
        scope.cancel()
        runCatching { listener.close() }
        clients.forEach { runCatching { it.close() } }
    }

    private suspend fun serve(socket: Socket) {
        val input = socket.source().buffer()
        input.timeout().deadline(6, TimeUnit.SECONDS)
        fun reply(status: String, json: String = "", sse: Boolean = false) {
            if (status.startsWith("4") && !status.startsWith("401")) {
                report(this, "请求被拒绝 · HTTP " + status.take(3))
            }
            val output = socket.sink().buffer()
            output.timeout().deadline(5, TimeUnit.SECONDS)
            val body = (if (sse) "event: message\ndata: $json\n\n" else json).toByteArray()
            output.writeUtf8("HTTP/1.1 $status\r\nConnection: close\r\nCache-Control: no-store\r\n")
            if (status.startsWith("401")) output.writeUtf8("WWW-Authenticate: Bearer\r\n")
            if (status.startsWith("405")) output.writeUtf8("Allow: POST\r\n")
            if (body.isNotEmpty()) output.writeUtf8(if (sse) "Content-Type: text/event-stream\r\n" else "Content-Type: application/json\r\n")
            output.writeUtf8("Content-Length: " + body.size + "\r\n\r\n").write(body).flush()
        }

        val request = input.readUtf8LineStrict(1024).split(' ')
        if (request.size != 3 || request[2] !in listOf("HTTP/1.0", "HTTP/1.1")) return reply("400 Bad Request")
        if (request[1] !in listOf("/mcp", "/mcp/")) return reply("404 Not Found")
        val headers = mutableMapOf<String, String>()
        var remaining = 16_384L
        while (true) {
            if (remaining < 2) return reply("431 Request Header Fields Too Large")
            val line = input.readUtf8LineStrict(remaining)
            if (line.isEmpty()) break
            remaining -= line.length + 2L
            val colon = line.indexOf(':')
            if (colon <= 0 || headers.size >= 64) return reply("400 Bad Request")
            val name = line.take(colon).lowercase(Locale.ROOT)
            if (name.any { it <= ' ' || it >= '\u007f' }) return reply("400 Bad Request")
            val value = line.substring(colon + 1).trim()
            if (name == "accept" && name in headers) headers[name] = headers[name] + "," + value
            else if (headers.put(name, value) != null) return reply("400 Bad Request")
        }
        val host = headers["host"]
        if (host != "127.0.0.1:" + LocalMcp.PORT && host != "localhost:" + LocalMcp.PORT) return reply("403 Forbidden")
        if (headers["origin"]?.let { it != "http://$host" } == true) return reply("403 Forbidden")
        if (!MessageDigest.isEqual(expected, headers["authorization"].orEmpty().toByteArray())) {
            report(this, "收到本机请求，令牌不匹配")
            return reply("401 Unauthorized")
        }
        if (request[0] != "POST") return reply("405 Method Not Allowed")
        if (!headers["content-type"].orEmpty().substringBefore(';').trim().equals("application/json", true)) {
            return reply("415 Unsupported Media Type")
        }
        val body = readBody(input, headers) ?: return reply("400 Bad Request")
        input.timeout().clearDeadline()
        report(this, "已通过本机令牌校验")
        val result = tools.handle(body, headers) ?: return reply("202 Accepted")
        val accept = headers["accept"].orEmpty().lowercase(Locale.ROOT)
        reply(result.status, result.json, result.status.startsWith("200") &&
            "text/event-stream" in accept && "application/json" !in accept)
    }

    private fun readBody(input: BufferedSource, headers: Map<String, String>): String? {
        val max = 64 * 1024L
        val encoding = headers["transfer-encoding"]
        if (encoding == null) {
            val size = headers["content-length"]?.toLongOrNull() ?: return null
            return if (size in 1L..max) input.readUtf8(size) else null
        }
        if (!encoding.equals("chunked", true) || "content-length" in headers) return null
        val buffer = Buffer()
        for (chunk in 0..1024) {
            val size = input.readUtf8LineStrict(128).substringBefore(';').trim().toLongOrNull(16) ?: return null
            if (size < 0 || size > max - buffer.size) return null
            if (size == 0L) return if (input.readUtf8LineStrict(2).isEmpty()) buffer.readUtf8() else null
            input.readFully(buffer, size)
            if (input.readUtf8LineStrict(2).isNotEmpty()) return null
        }
        return null
    }
}
