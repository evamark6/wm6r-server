package dev.wm6rport.server

import com.google.protobuf.Message
import com.google.protobuf.Parser
import dev.wm6rport.proto.wm.GhostTrail
import dev.wm6rport.server.port.CardEditRequest
import dev.wm6rport.server.port.CardImportRequest
import dev.wm6rport.server.port.CardImportResponse
import dev.wm6rport.server.port.CardRequest
import dev.wm6rport.server.port.CardResponse
import dev.wm6rport.server.port.PortCard
import dev.wm6rport.server.port.TrailImportRequest
import dev.wm6rport.server.port.TrailImportResponse
import dev.wm6rport.server.save.Player
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * The app's side of a custom server's calls (Wm6rPortApi, wm6r_port.proto) for [card], at [host] (an IP address or a
 * name). The server is trusted by its certificate alone: [certificate], the one the user accepted
 * ([fetchCertificate]), which the game is given to trust as well; any other ends the call. Each call blocks (not on
 * Android's main thread); a refusal or a network failure is an IOException with the server's reason.
 */
class Wm6rPortClient(private val host: String, private val certificate: X509Certificate, private val card: BanapassCard) {
    private val portCard = PortCard.newBuilder().setChipId(card.chipId).setAccessCode(card.accessCode).build()

    /** The card's save on the server; null when the card has not played there. */
    fun card(): Player? =
        call("card", CardRequest.newBuilder().setCard(portCard).build(), CardResponse.parser()).takeIf { it.hasPlayer() }?.player

    /** [edits] made to car [carId] on the server; the card's save after them. */
    fun edit(carId: Int, edits: List<Wm6rCardEdit>): Player =
        call("card/edit", CardEditRequest.newBuilder().setCard(portCard).setCarId(carId)
            .addAllEdits(edits.map { it.toProto() }).build(), CardResponse.parser()).player

    /** [player] (another server's save of this card) as the card's save there; each car's id there by its id in [player]. */
    fun import(player: Player, overwrite: Boolean): Map<Int, Int> =
        call("card/import", CardImportRequest.newBuilder().setCard(portCard).setPlayer(player).setOverwrite(overwrite).build(),
            CardImportResponse.parser()).movedList.associate { it.from to it.to }

    /** [trail] (of a car of the card, by its id on the server) kept on the server. */
    fun trail(trail: GhostTrail) {
        call("card/trail", TrailImportRequest.newBuilder().setCard(portCard).setTrail(trail).build(), TrailImportResponse.parser())
    }

    /**
     * The card's save in [local] (the phone's own server, the game not running) uploaded as its save on the server,
     * with its cars' ghost trails ([import], [trail]); each car's id there by its id here. IOException when [local]
     * has no save of the card.
     */
    fun upload(local: Wm6rSaves, overwrite: Boolean): Map<Int, Int> {
        val player = local.byCard(card.chipId, card.accessCode) ?: throw IOException("no save of this card on the phone")
        val moved = import(player, overwrite)
        for ((from, to) in moved) {
            for (ghost in local.ghosts(from)) trail(Wm6rSaves.withCarIds(ghost) { if (it == from) to else it })
        }
        return moved
    }

    private fun <R : Message> call(name: String, request: Message, parser: Parser<R>): R {
        val connection = URL("https", host, Wm6rServer.GAME_PORT, Wm6rPortApi.PATH + name).openConnection() as HttpsURLConnection
        try {
            connection.sslSocketFactory = context(pinned(certificate)).socketFactory
            connection.setHostnameVerifier { _, _ -> true } // the certificate is the server's identity, not a name
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/x-protobuf")
            connection.outputStream.use { request.writeTo(it) }
            val status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) {
                val reason = connection.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                throw IOException("$name: ${reason.ifEmpty { "HTTP $status" }}")
            }
            return connection.inputStream.use(parser::parseFrom)
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val TIMEOUT_MS = 15_000

        /**
         * The certificate the server at [host] presents on the game's port (to be shown to the user and kept: the
         * server makes its own, scripts/wm6r/make-pki.sh).
         */
        fun fetchCertificate(host: String, port: Int = Wm6rServer.GAME_PORT): X509Certificate {
            val socket = context(TRUST_ALL).socketFactory.createSocket() as SSLSocket
            socket.use {
                it.connect(InetSocketAddress(host, port), TIMEOUT_MS)
                it.soTimeout = TIMEOUT_MS
                it.startHandshake()
                return it.session.peerCertificates.first() as X509Certificate
            }
        }

        /** [certificate]'s SHA-256 fingerprint, as AB:CD:... */
        fun fingerprint(certificate: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString(":") { "%02X".format(it) }

        private fun context(trust: X509TrustManager): SSLContext =
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), SecureRandom()) }

        /** Trusts [certificate] and nothing else. */
        private fun pinned(certificate: X509Certificate) = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) =
                throw java.security.cert.CertificateException("not a server")

            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
                if (chain.isEmpty() || !chain[0].encoded.contentEquals(certificate.encoded)) {
                    throw java.security.cert.CertificateException("not the server's certificate as accepted")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf(certificate)
        }

        /** Takes any certificate: only to see which one a server presents ([fetchCertificate]). */
        private val TRUST_ALL = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
    }
}
