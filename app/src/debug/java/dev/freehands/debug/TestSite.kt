package dev.freehands.debug

import android.content.Context
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import kotlin.concurrent.thread

/** The test pages, served by this phone to itself. What a form really sent ends up in `posted`. */
class TestSite(private val context: Context) : AutoCloseable {
    @Volatile var posted: Map<String, String>? = null
    private val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
    val url get() = "http://127.0.0.1:${server.localPort}"

    init {
        thread(name = "test-site") {
            while (!server.isClosed) runCatching { server.accept() }.getOrNull()?.let { socket -> thread { runCatching { socket.use(::answer) } } }
        }
    }

    private fun answer(socket: Socket) {
        val input = socket.getInputStream()
        fun line(): String {
            val out = StringBuilder()
            while (true) { val c = input.read(); if (c < 0 || c == '\n'.code) return out.toString().trim(); out.append(c.toChar()) }
        }
        val (method, path) = line().split(' ')
        val headers = generateSequence { line().ifEmpty { null } }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        if (method == "POST") {
            val body = ByteArray(headers["content-length"]?.toInt() ?: 0)
            var n = 0
            while (n < body.size) n += input.read(body, n, body.size - n).also { if (it < 0) return }
            posted = String(body).split('&').associate { URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
            return send(socket, "200 OK", "text/html; charset=utf-8", "<!doctype html><title>完成</title><h1>下单成功</h1>".toByteArray())
        }
        val name = path.substringBefore('?').trim('/').ifEmpty { "index.html" }
        val bytes = runCatching { context.assets.open("site/$name").use { it.readBytes() } }.getOrNull()
            ?: return send(socket, "404 Not Found", "text/plain", ByteArray(0))
        val type = when (name.substringAfterLast('.')) { "html" -> "text/html; charset=utf-8"; "jpg" -> "image/jpeg"; else -> "video/mp4" }
        // A player seeks by asking for ranges.
        val range = headers["range"]?.let { Regex("bytes=(\\d+)-(\\d*)").find(it) } ?: return send(socket, "200 OK", type, bytes, "Accept-Ranges: bytes\r\n")
        val from = range.groupValues[1].toInt()
        val to = minOf(range.groupValues[2].toIntOrNull() ?: bytes.lastIndex, bytes.lastIndex)
        send(socket, "206 Partial Content", type, bytes.copyOfRange(from, to + 1), "Accept-Ranges: bytes\r\nContent-Range: bytes $from-$to/${bytes.size}\r\n")
    }

    private fun send(socket: Socket, status: String, type: String, body: ByteArray, extra: String = "") {
        val out = socket.getOutputStream()
        out.write("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n${extra}Connection: close\r\n\r\n".toByteArray())
        out.write(body)
        out.flush()
    }

    override fun close() = server.close()
}
