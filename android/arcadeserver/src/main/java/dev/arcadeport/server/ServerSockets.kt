package dev.arcadeport.server

import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread

/**
 * A game's network services on [bind] (127.0.0.1 in the apps): listening sockets with a thread per connection, at most
 * [MAX_CONNECTIONS] at a time per port (more are closed at once), all closed by [stop] in reverse order. The Wine
 * processes reach them through segatools' DNS ([dns] default = the server address) and libid0compat.so's redirection
 * of that address to 127.0.0.1, or to a server elsewhere (emu/id0/net/net_redirect.c, ID0_SERVER_TARGET).
 * [name] prefixes the threads' names; [pki] opens the PKI files by name: segatools' dummy PKI (server.pem,
 * server.key, ca.pem, billing.key; [segatoolsPki]) for ALL.Net's billing, or a game's own.
 */
class ServerSockets(
    private val log: ServerLog,
    private val name: String,
    private val pki: (String) -> InputStream = ::segatoolsPki,
    private val bind: InetAddress = LOOPBACK,
) {
    private val closeables = mutableListOf<Closeable>()

    /** A TCP port: [handle] gets each connection, closed after it returns. Throws when the port cannot be opened. */
    fun listen(port: Int, label: String, handle: (Socket) -> Unit) = listen(port, label, ServerSocket(), handle)

    /** The same with TLS, the certificate chain and key [tls] from [pki]. */
    fun listenTls(port: Int, label: String, tls: TlsFiles = TlsFiles(), handle: (Socket) -> Unit) =
        listen(port, label, tlsServerSocket(label, tls), handle)

    /**
     * An HTTP port (HTTPS with [tls]): each request goes to the first of [handlers] that answers it, 404 when none
     * does.
     */
    fun http(port: Int, label: String, handlers: List<HttpHandler>, tls: TlsFiles? = null) {
        val server = if (tls != null) tlsServerSocket(label, tls) else ServerSocket()
        listen(port, label, server) { socket -> serveHttp(socket, label, handlers) }
    }

    private fun serveHttp(socket: Socket, label: String, handlers: List<HttpHandler>) {
        val request = HttpRequest.read(socket) ?: return
        val response = handlers.firstNotNullOfOrNull { it.answer(request) }
        if (response == null) log.i("$label: ${request.method} ${request.path}: not found")
        writeHttpResponse(socket.getOutputStream(), response ?: HttpResponse(ByteArray(0), status = "404 Not Found"))
    }

    /** A UDP port answering every datagram with itself (the games ping some of their servers). */
    fun echo(port: Int) {
        val socket = try {
            DatagramSocket(InetSocketAddress(bind, port))
        } catch (e: IOException) {
            log.e("echo: port $port: $e")
            throw e
        }
        onStop(socket)
        thread(name = "$name-echo-$port", isDaemon = true) {
            val packet = DatagramPacket(ByteArray(2048), 2048)
            while (true) {
                try {
                    packet.length = 2048
                    socket.receive(packet)
                    socket.send(DatagramPacket(packet.data, packet.length, packet.socketAddress))
                } catch (e: IOException) {
                    break // closed
                }
            }
        }
    }

    /** Closed by [stop] after everything opened later (e.g. a database, once the requests using it are done). */
    fun onStop(closeable: Closeable) {
        synchronized(closeables) { closeables += closeable }
    }

    fun stop() {
        synchronized(closeables) {
            closeables.asReversed().forEach { runCatching { it.close() } }
            closeables.clear()
        }
    }

    /** A PKCS#8 RSA key of the PKI ([pki]). */
    fun privateKey(file: String): PrivateKey {
        val pem = pki(file).bufferedReader().use { it.readText() }
            .lines().filter { !it.startsWith("-----") }.joinToString("")
        return KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)))
    }

    private fun listen(port: Int, label: String, server: ServerSocket, handle: (Socket) -> Unit) {
        onStop(server)
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(bind, port))
        } catch (e: IOException) {
            log.e("$label: port $port: $e")
            throw e
        }
        log.i("$label: listening on ${bind.hostAddress}:$port")
        val open = AtomicInteger()
        var refusing = false
        thread(name = "$name-$label", isDaemon = true) {
            while (true) {
                val socket = try {
                    server.accept()
                } catch (e: IOException) {
                    break // closed
                }
                if (open.incrementAndGet() > MAX_CONNECTIONS) {
                    open.decrementAndGet()
                    runCatching { socket.close() }
                    if (!refusing) log.w("$label: $MAX_CONNECTIONS connections open, closing new ones")
                    refusing = true
                    continue
                }
                refusing = false
                thread(name = "$name-$label-client", isDaemon = true) {
                    try {
                        socket.use {
                            try {
                                handle(it)
                            } catch (e: Exception) {
                                log.w("$label: $e")
                            }
                        }
                    } finally {
                        open.decrementAndGet()
                    }
                }
            }
        }
    }

    /** A TLS server's certificate chain (PEM, the server's first) and PKCS#8 key (PEM), by [pki] name. */
    class TlsFiles(val chain: List<String> = listOf("server.pem", "ca.pem"), val key: String = "server.key")

    /**
     * A TLS server socket; by default (segatools' certificate for ib.naominet.jp, signed by the dummy CA the keychip
     * gives amdaemon) the billing server's. RSA key exchange with AES-CBC is offered too: the only suites amdaemon's
     * OpenSSL 1.0.2 offers.
     */
    private fun tlsServerSocket(label: String, tls: TlsFiles): SSLServerSocket {
        val certificates = CertificateFactory.getInstance("X.509")
        val chain = tls.chain.map { file ->
            pki(file).use { certificates.generateCertificate(it) as X509Certificate }
        }
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry(label, privateKey(tls.key), CharArray(0), chain.toTypedArray())
        }
        val keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, CharArray(0))
        }.keyManagers
        val context = SSLContext.getInstance("TLS").apply { init(keyManagers, null, null) }
        val server = context.serverSocketFactory.createServerSocket() as SSLServerSocket
        val wanted = listOf("TLS_RSA_WITH_AES_128_CBC_SHA", "TLS_RSA_WITH_AES_256_CBC_SHA")
        val available = wanted.filter { it in server.supportedCipherSuites }
        log.i("$label: RSA key exchange suites supported: $available")
        server.enabledCipherSuites = (available + server.enabledCipherSuites).distinct().toTypedArray()
        server.enabledProtocols = server.supportedProtocols.filter { it.startsWith("TLSv1") }.toTypedArray()
        return server
    }

    companion object {
        /** segatools' dummy PKI, this module's resources pki/ (build.gradle.kts). */
        fun segatoolsPki(file: String): InputStream =
            ServerSockets::class.java.getResourceAsStream("/pki/$file") ?: throw IOException("no pki/$file resource")

        /** ALL.Net's billing (HTTPS) and AimeDB ports, as the games address them. */
        const val BILLING_PORT = 8443
        const val AIMEDB_PORT = 22345
        /** Connections a port serves at a time (a game makes a few; a server on the internet may be flooded). */
        const val MAX_CONNECTIONS = 64
        val LOOPBACK: InetAddress = InetAddress.getByName("127.0.0.1")
    }
}
