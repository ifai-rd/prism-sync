package app.prismsync.core

import kotlinx.coroutines.runBlocking
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.util.concurrent.Executors

/**
 * A deliberately small HTTP/1.1 server. Bodies are bounded (≤ 8 MiB) because the
 * protocol moves files in 4 MiB chunks, so everything can be handled in memory.
 */
class HttpServer(private val handler: suspend (Request) -> Response) {

    class Request(
        val method: String,
        val target: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,     // lowercased names
        val body: ByteArray,
        val remoteHost: String?,
    ) {
        fun header(name: String) = headers[name.lowercase()]
    }

    class Response(val status: Int, val headers: MutableMap<String, String> = mutableMapOf(), val body: ByteArray = ByteArray(0)) {
        companion object {
            inline fun <reified T> json(status: Int, value: T) = Response(
                status, mutableMapOf("Content-Type" to "application/json"),
                Prism.json.encodeToString(kotlinx.serialization.serializer<T>(), value).toByteArray(),
            )
        }
    }

    private var socket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "prism-http").apply { isDaemon = true } }
    val port: Int get() = socket?.localPort ?: 0

    fun start(preferredPort: Int): Int {
        val s = ServerSocket().apply { reuseAddress = true }
        try {
            s.bind(InetSocketAddress(preferredPort))
        } catch (e: Exception) {
            s.bind(InetSocketAddress(0))
        }
        socket = s
        pool.execute {
            while (!s.isClosed) {
                val client = try { s.accept() } catch (e: SocketException) { break }
                pool.execute { serve(client) }
            }
        }
        return s.localPort
    }

    fun stop() {
        runCatching { socket?.close() }
        socket = null
    }

    private fun serve(client: Socket) = client.use { sock ->
        sock.soTimeout = 120_000
        sock.tcpNoDelay = true
        val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)
        val output = sock.getOutputStream().buffered(64 * 1024)
        val remote = sock.inetAddress?.hostAddress
        while (true) {
            val head = readHead(input) ?: return
            val lines = head.split("\r\n")
            val parts = lines.first().split(" ")
            if (parts.size < 2) { write(output, Response(400), false); return }
            val headers = lines.drop(1).mapNotNull { line ->
                val i = line.indexOf(':')
                if (i <= 0) null else line.substring(0, i).trim().lowercase() to line.substring(i + 1).trim()
            }.toMap()
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            if (length < 0 || length > MAX_BODY) { write(output, Response(413), false); return }
            val body = readExactly(input, length) ?: return

            val target = parts[1]
            val q = target.indexOf('?')
            val path = if (q >= 0) target.substring(0, q) else target
            val query = if (q >= 0) target.substring(q + 1).split("&").filter { it.isNotEmpty() }.associate {
                val e = it.indexOf('=')
                if (e < 0) decode(it) to "" else decode(it.substring(0, e)) to decode(it.substring(e + 1))
            } else emptyMap()

            val req = Request(parts[0].uppercase(), target, path, query, headers, body, remote)
            val resp = try { runBlocking { handler(req) } } catch (e: Exception) { Response(500) }
            val keepAlive = !headers["connection"].equals("close", ignoreCase = true)
            write(output, resp, keepAlive)
            if (!keepAlive) return
        }
    }

    private fun decode(s: String) = URLDecoder.decode(s, "UTF-8")

    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var matched = 0
        val pattern = byteArrayOf(13, 10, 13, 10)
        while (true) {
            val b = try { input.read() } catch (e: Exception) { -1 }
            if (b < 0) return null
            buf.write(b)
            matched = if (b.toByte() == pattern[matched]) matched + 1 else if (b == 13) 1 else 0
            if (matched == 4) return buf.toString(Charsets.UTF_8.name()).removeSuffix("\r\n\r\n")
            if (buf.size() > MAX_HEADER) return null
        }
    }

    private fun readExactly(input: InputStream, n: Int): ByteArray? {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = try { input.read(out, off, n - off) } catch (e: Exception) { -1 }
            if (r < 0) return null
            off += r
        }
        return out
    }

    private fun write(out: java.io.OutputStream, resp: Response, keepAlive: Boolean) {
        val sb = StringBuilder("HTTP/1.1 ${resp.status} ${reason(resp.status)}\r\n")
        resp.headers["Content-Length"] = resp.body.size.toString()
        resp.headers["Connection"] = if (keepAlive) "keep-alive" else "close"
        resp.headers["Server"] = "PrismSync/1"
        resp.headers.forEach { (k, v) -> sb.append(k).append(": ").append(v).append("\r\n") }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray())
        out.write(resp.body)
        out.flush()
    }

    private fun reason(status: Int) = when (status) {
        200 -> "OK"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found"; 409 -> "Conflict"
        410 -> "Gone"; 413 -> "Payload Too Large"; 422 -> "Unprocessable Entity"; 426 -> "Upgrade Required"
        else -> if (status < 400) "OK" else "Error"
    }

    companion object {
        private const val MAX_HEADER = 64 * 1024
        private const val MAX_BODY = 8 * 1024 * 1024
    }
}
