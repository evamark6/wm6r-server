package dev.arcadeport.server

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The limits a server facing the internet puts on a request and on connections (Http.kt, ServerSockets). */
class HttpLimitsTest {
    private fun read(text: String, body: ByteArray = ByteArray(0)) =
        HttpRequest.read(ByteArrayInputStream(text.toByteArray(Charsets.ISO_8859_1) + body))

    @Test
    fun aRequestWithinTheLimitsIsReadWhole() {
        val body = ByteArray(HttpRequest.MAX_BODY) { it.toByte() }
        val request = read("POST /a HTTP/1.1\r\nContent-Length: ${body.size}\r\n\r\n", body)!!
        assertEquals("POST", request.method)
        assertEquals("/a", request.path)
        assertTrue(request.body.contentEquals(body))
    }

    @Test
    fun aBodyOverTheLimitIsRefusedBeforeItIsRead() {
        assertFailsWith<IOException> { read("POST /a HTTP/1.1\r\nContent-Length: ${HttpRequest.MAX_BODY + 1}\r\n\r\n") }
        assertFailsWith<IOException> { read("POST /a HTTP/1.1\r\nContent-Length: 2147483647\r\n\r\n") }
        assertFailsWith<IOException> { read("POST /a HTTP/1.1\r\nContent-Length: -1\r\n\r\n") }
        assertFailsWith<IOException> { read("POST /a HTTP/1.1\r\nContent-Length: lots\r\n\r\n") }
    }

    @Test
    fun aHeadOverTheLimitIsRefused() {
        val header = "X-Filler: " + "a".repeat(HttpRequest.MAX_HEAD) + "\r\n"
        assertFailsWith<IOException> { read("GET / HTTP/1.1\r\n$header\r\n") }
    }

    @Test
    fun connectionsOverTheLimitAreClosedAtOnce() {
        val sockets = ServerSockets(ServerLog.STDOUT, "test")
        val release = CountDownLatch(1)
        val busy = CountDownLatch(ServerSockets.MAX_CONNECTIONS)
        val port = freePort()
        sockets.listen(port, "hold") { busy.countDown(); release.await() }
        val held = (1..ServerSockets.MAX_CONNECTIONS).map { Socket("127.0.0.1", port) }
        try {
            assertTrue(busy.await(10, TimeUnit.SECONDS), "the first ${ServerSockets.MAX_CONNECTIONS} are served")
            Socket("127.0.0.1", port).use { extra ->
                extra.soTimeout = 5000
                assertEquals(-1, extra.getInputStream().read(), "one more is closed without being served")
            }
        } finally {
            release.countDown()
            held.forEach(Socket::close)
            sockets.stop()
        }
    }

    private fun freePort(): Int = java.net.ServerSocket().use { it.bind(InetSocketAddress("127.0.0.1", 0)); it.localPort }
}
