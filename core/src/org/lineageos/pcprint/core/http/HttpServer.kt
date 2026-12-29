package org.lineageos.pcprint.core.http

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** A request a client sent to this computer's server; [body] reads exactly its body and then ends. */
class ServerRequest(
    val method: String,
    val target: String,
    val version: String,
    val headers: Map<String, String>,
    val body: InputStream,
) {
    fun header(name: String): String? = headers[name.lowercase()]

    val path: String get() = target.substringBefore('?')

    /** HTTP/1.1 keeps the connection unless the client says close; HTTP/1.0 only when it asks for it. */
    val isKeepAlive: Boolean
        get() {
            val connection = header("connection")?.lowercase().orEmpty()
            if (version == HTTP_1_0) return connection.contains("keep-alive")
            return !connection.contains("close")
        }

    /** The client waits for "100 Continue" before it sends the body (CUPS does for every Print-Job). */
    val expectsContinue: Boolean get() = header("expect")?.lowercase() == "100-continue"

    private companion object {
        const val HTTP_1_0 = "HTTP/1.0"
    }
}

/** An answer of this computer's server: [body] goes out whole, with its length. */
class ServerResponse(val status: Int, val type: String?, val body: ByteArray, val headers: Map<String, String> = emptyMap())

/** The server side of HTTP/1.1: requests with Content-Length or chunks, answers with Content-Length. */
object HttpServerWire {
    private val REASONS: Map<Int, String> = mapOf(
        200 to "OK",
        400 to "Bad Request",
        404 to "Not Found",
        405 to "Method Not Allowed",
        500 to "Internal Server Error",
    )

    /** The next request on the connection, or null when the client closed it between requests. */
    fun readRequest(input: InputStream): ServerRequest? {
        var line = HttpWire.readLine(input) ?: return null
        // RFC 9112 2.2: empty lines before a request line are skipped.
        while (line.isEmpty()) line = HttpWire.readLine(input) ?: return null
        val parts = line.split(' ')
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) throw IOException("bad request line")
        val headers = HttpWire.readHeaders(input)
        return ServerRequest(parts[0].uppercase(), parts[1], parts[2], headers, bodyOf(input, headers))
    }

    private fun bodyOf(input: InputStream, headers: Map<String, String>): InputStream {
        if (headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true) return ChunkedInput(input)
        return LimitedInput(input, headers["content-length"]?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L)
    }

    fun writeContinue(out: OutputStream) {
        out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    fun writeResponse(out: OutputStream, response: ServerResponse, keepAlive: Boolean, withBody: Boolean) {
        val head = StringBuilder()
        head.append("HTTP/1.1 ${response.status} ${REASONS[response.status] ?: "Status"}\r\n")
        head.append("Server: LineageOS-PcPrint/1.0 IPP/2.0\r\n")
        head.append("Connection: ${if (keepAlive) "keep-alive" else "close"}\r\n")
        response.type?.let { head.append("Content-Type: $it\r\n") }
        head.append("Content-Length: ${response.body.size}\r\n")
        response.headers.forEach { (name, value) -> head.append("$name: $value\r\n") }
        head.append("\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        if (withBody) out.write(response.body)
        out.flush()
    }
}

/** At most [remaining] bytes of the connection; closing it leaves the connection open. */
class LimitedInput(private val input: InputStream, private var remaining: Long) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0) return -1
        val b = input.read()
        if (b < 0) throw IOException("connection closed")
        remaining--
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining <= 0) return -1
        val n = input.read(b, off, minOf(len.toLong(), remaining).toInt())
        if (n < 0) throw IOException("connection closed")
        remaining -= n
        return n
    }

    override fun close() = Unit
}

/** A chunked body (RFC 9112 7.1): the chunks' data, then the end; closing it leaves the connection open. */
class ChunkedInput(private val input: InputStream) : InputStream() {
    private var left = 0L
    private var isDone = false
    private val one = ByteArray(1)

    override fun read(): Int = if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xff

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!hasData()) return -1
        val n = input.read(b, off, minOf(len.toLong(), left).toInt())
        if (n < 0) throw IOException("connection closed")
        left -= n
        if (left == 0L) HttpWire.readLine(input)
        return n
    }

    /** True while the current chunk has bytes left, reading the next chunk's size when it ended. */
    private fun hasData(): Boolean {
        if (isDone) return false
        if (left > 0) return true
        val line = HttpWire.readLine(input) ?: throw IOException("connection closed")
        left = line.substringBefore(';').trim().toLongOrNull(16)?.takeIf { it >= 0 } ?: throw IOException("bad chunk")
        if (left > 0) return true
        isDone = true
        while (HttpWire.readLine(input)?.isNotEmpty() == true) Unit
        return false
    }

    override fun close() = Unit
}
