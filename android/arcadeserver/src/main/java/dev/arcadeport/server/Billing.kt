package dev.arcadeport.server

import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.PrivateKey
import java.security.Signature
import java.util.zip.Inflater

/**
 * ALL.Net's billing server (`ib.naominet.jp:8443`, HTTPS: [ServerSockets.listenTls] with segatools' dummy PKI), where
 * amdaemon checks in the play count: until it has, Aime cards do not work (error 8304). A request is a POST of raw
 * deflated lines, the first the cabinet's form. Trace logs left: asked for first (`result=6`); then the play limit
 * (raised by 1024 plays when reached) and the near-full count, each signed with the billing key whose public half
 * segatools gives the game (DEVICE\billing.pub): RSA PKCS#1 v1.5 over SHA-1 of the value (u32 little endian) and the
 * keychip id. As windowsarcadeloader's billing.rs (GPL-3.0), after ARTEMiS' core/allnet.py (WTFPL).
 */
class Billing(private val log: ServerLog, private val billingKey: PrivateKey) {
    fun handle(socket: Socket) {
        val request = HttpRequest.read(socket) ?: return
        val text = inflateRaw(request.body)
        val cabinet = parseForm(text.split("\r\n").first())
        log.i("billing: ${text.split("\r\n").first()}")
        val answer = answer(cabinet)
        log.i("billing: -> ${answer.trim()}")
        writeHttpResponse(socket.getOutputStream(), HttpResponse(answer.toByteArray(Charsets.ISO_8859_1)))
    }

    private fun answer(cabinet: Map<String, String>): String {
        fun num(key: String) = cabinet[key]?.trim()?.toLongOrNull() ?: 0L
        if (num("traceleft") > 0) return "result=6&waittime=0&linelimit=20\r\n"
        val count = num("playcnt")
        val near = num("nearfull")
        var limit = num("playlimit")
        while (count >= limit - near) limit += 1024
        val nearfull = near or (num("billingtype") shl 16)
        val keychip = cabinet["keychipid"].orEmpty()
        val protocol = cabinet["protocolver"].orEmpty().ifEmpty { "1.000" }
        return "result=0&requestno=${cabinet["requestno"].orEmpty()}&traceerase=1&fixinterval=120&fixlogcnt=100" +
            "&playlimit=$limit&playlimitsig=${sign(limit, keychip)}&playhistory=000000/0:000000/0:000000/0" +
            "&nearfull=$nearfull&nearfullsig=${sign(nearfull, keychip)}&linelimit=100&protocolver=$protocol\r\n"
    }

    private fun sign(value: Long, keychip: String): String {
        val data = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value.toInt()).array() +
            keychip.toByteArray(Charsets.ISO_8859_1)
        val signature = Signature.getInstance("SHA1withRSA").apply {
            initSign(billingKey)
            update(data)
        }.sign()
        return signature.joinToString("") { "%02x".format(it) }
    }

    /** The body is raw deflate; a plain body is taken as it is. */
    private fun inflateRaw(body: ByteArray): String {
        val inflater = Inflater(true)
        return try {
            inflater.setInput(body)
            val out = ByteArray(64 * 1024)
            val n = inflater.inflate(out)
            if (n > 0) String(out, 0, n, Charsets.ISO_8859_1) else body.toString(Charsets.ISO_8859_1)
        } catch (e: java.util.zip.DataFormatException) {
            body.toString(Charsets.ISO_8859_1)
        } finally {
            inflater.end()
        }
    }
}
