package dev.arcadeport.server

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.util.Locale

/**
 * One HTTP/1.1 request, read whole (the games' clients send small bodies with Content-Length). A server may face the
 * internet (Wangan's custom server, docs/wm6r/w9-remote-server.md), so a request has limits: [MAX_HEAD] bytes of
 * request line and headers, [MAX_BODY] of body (the largest the games send is a Wangan ghost trail, about 74 KB), and
 * [TIMEOUT_MS] to arrive whole; past any of them the connection is dropped (IOException).
 */
class HttpRequest(val method: String, val path: String, private val headers: Map<String, String>, val body: ByteArray) {
    fun header(name: String): String? = headers[name.lowercase(Locale.ROOT)]

    companion object {
        const val MAX_HEAD = 16 * 1024
        const val MAX_BODY = 1024 * 1024
        const val TIMEOUT_MS = 30_000

        /** Reads one request from [socket] within [TIMEOUT_MS]; null when the connection closes first. */
        fun read(socket: Socket): HttpRequest? {
            socket.soTimeout = TIMEOUT_MS
            val deadline = System.nanoTime() + TIMEOUT_MS * 1_000_000L
            return read(BufferedInputStream(socket.getInputStream())) {
                if (System.nanoTime() > deadline) throw IOException("request not whole within $TIMEOUT_MS ms")
            }
        }

        /** Reads one request; null when the connection closes first. [onProgress] runs after each read. */
        fun read(input: InputStream, onProgress: () -> Unit = {}): HttpRequest? {
            val head = ByteArrayOutputStream()
            var matched = 0
            while (matched < 4) {
                val b = input.read()
                if (b < 0) return null
                head.write(b)
                if (head.size() > MAX_HEAD) throw IOException("request head over $MAX_HEAD bytes")
                onProgress()
                matched = if (b == "\r\n\r\n"[matched].code) matched + 1 else if (b == '\r'.code) 1 else 0
            }
            val lines = head.toString(Charsets.ISO_8859_1.name()).split("\r\n")
            val requestLine = lines.first().split(' ')
            val headers = lines.drop(1).mapNotNull { line ->
                line.indexOf(':').takeIf { it > 0 }?.let { line.substring(0, it).trim().lowercase(Locale.ROOT) to line.substring(it + 1).trim() }
            }.toMap()
            val length = headers["content-length"]?.let { it.toIntOrNull() ?: throw IOException("bad Content-Length: $it") } ?: 0
            if (length < 0 || length > MAX_BODY) throw IOException("request body of $length bytes (at most $MAX_BODY)")
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(body, read, length - read)
                if (n < 0) break
                read += n
                onProgress()
            }
            return HttpRequest(requestLine.getOrElse(0) { "" }, requestLine.getOrElse(1) { "" }, headers, body.copyOf(read))
        }
    }
}

/** An answer; [extraHeaders] are whole CRLF-terminated header lines. */
class HttpResponse(
    val body: ByteArray,
    val status: String = "200 OK",
    val contentType: String = "text/plain",
    val extraHeaders: String = "",
)

/** Serves some of a port's requests: null for the ones it does not know (the next handler's, or 404). */
fun interface HttpHandler {
    fun answer(request: HttpRequest): HttpResponse?
}

/** Writes a response and ends the exchange (Connection: close, as the reference servers answer). */
fun writeHttpResponse(out: OutputStream, response: HttpResponse) {
    val head = "HTTP/1.1 ${response.status}\r\nContent-Type: ${response.contentType}\r\n${response.extraHeaders}" +
        "Content-Length: ${response.body.size}\r\nConnection: close\r\n\r\n"
    out.write(head.toByteArray(Charsets.ISO_8859_1))
    out.write(response.body)
    out.flush()
}

/** `a=1&b=2` (one line of a form) as pairs, in order. */
fun parseForm(text: String): Map<String, String> =
    text.trim().split('&').mapNotNull { kv -> kv.indexOf('=').takeIf { it >= 0 }?.let { kv.substring(0, it) to kv.substring(it + 1) } }
        .toMap()
