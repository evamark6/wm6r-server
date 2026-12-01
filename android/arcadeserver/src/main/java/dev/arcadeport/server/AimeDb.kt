package dev.arcadeport.server

import java.io.DataInputStream
import java.io.EOFException
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * AimeDB (`aime.naominet.jp`, TCP 22345), where amdaemon looks up a card's Aime id. Messages are AES-128-ECB
 * encrypted with the fixed key `Copyright(C)SEGA`: a 0x20-byte header (magic 0xA13E, protocol version, command,
 * length, status, game id, store id, keychip id), then the command's body; an answer repeats the request's header
 * with the answer's command and length and status 1. Lookup and register give the Aime id 1000000000 plus the access
 * code's last 9 digits, so a card always has the same id without a database. IDZ Ver.2 reads Aime (MIFARE) cards
 * only; FeliCa cards get their IDm as the access code. Formats as windowsarcadeloader's aimedb.rs (GPL-3.0), after ARTEMiS' core/aimedb.py (WTFPL).
 */
class AimeDb(private val log: ServerLog) {
    fun handle(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        while (true) {
            val head = ByteArray(HEADER)
            try {
                input.readFully(head)
            } catch (e: EOFException) {
                return
            }
            val plainHead = crypt(head, Cipher.DECRYPT_MODE)
            val header = ByteBuffer.wrap(plainHead).order(ByteOrder.LITTLE_ENDIAN)
            if (header.getShort(0).toInt() and 0xFFFF != MAGIC) {
                log.w("aimedb: bad message")
                return
            }
            val length = maxOf(header.getShort(6).toInt() and 0xFFFF, HEADER)
            val raw = head.copyOf(roundUp(length))
            input.readFully(raw, HEADER, raw.size - HEADER)
            val answer = answer(crypt(raw, Cipher.DECRYPT_MODE)) ?: return
            output.write(crypt(answer.copyOf(roundUp(answer.size)), Cipher.ENCRYPT_MODE))
            output.flush()
        }
    }

    /** The answer to one decrypted request; null: goodbye (the connection ends). */
    private fun answer(request: ByteArray): ByteArray? {
        val command = ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN).getShort(4).toInt() and 0xFFFF
        return when (command) {
            0x66 -> null
            0x04, 0x05, 0x0F -> {
                val code = accessCode(request, HEADER)
                val id = aimeId(code)
                log.i("aimedb: card") // not the access code nor the Aime id: the user's card
                if (command == 0x0F) {
                    // Aime id, padding, the auth key (256 bytes), portal / company relations -1
                    val body = ByteBuffer.allocate(0x110).order(ByteOrder.LITTLE_ENDIAN).putInt(0, id)
                        .putInt(0x108, -1).putInt(0x10C, -1)
                    reply(request, 0x10, 0x130, body.array())
                } else {
                    reply(request, 0x06, 0x30, ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(id).array())
                }
            }
            0x01, 0x02, 0x11 -> {
                // FeliCa: the IDm as the access code
                val at = if (command == 0x11) 0x30 else HEADER
                val code = ByteArray(10).also { request.copyInto(it, 2, at, at + 8) }
                val digits = code.joinToString("") { "%02x".format(it) }
                if (command == 0x11) {
                    val body = ByteBuffer.allocate(0x110).order(ByteOrder.LITTLE_ENDIAN).putInt(0, aimeId(digits))
                        .putInt(4, -1).putInt(8, -1)
                    code.copyInto(body.array(), 12)
                    reply(request, 0x12, 0x130, body.array())
                } else {
                    reply(request, 0x03, 0x30, ByteArray(0x10).also { code.copyInto(it, 4) })
                }
            }
            0x0B -> {
                val version = ByteBuffer.wrap(request).order(ByteOrder.LITTLE_ENDIAN).getShort(2).toInt() and 0xFFFF
                reply(request, 0x0C, if (version >= 0x3030) 0x200 else 0x30, ByteArray(0))
            }
            0x0D -> reply(request, 0x0E, 0x50, ByteArray(0))
            0x13 -> reply(request, 0x14, 0x40, ByteArray(20) { 1 })
            0x07 -> reply(request, 0x08, HEADER, ByteArray(0))
            0x09 -> reply(request, 0x0A, HEADER, ByteArray(0))
            0x64 -> reply(request, 0x65, HEADER, ByteArray(0))
            else -> {
                log.i("aimedb: command 0x${command.toString(16)} (${request.size} bytes)")
                reply(request, command + 1, HEADER, ByteArray(0))
            }
        }
    }

    /** 10 BCD bytes -> 20 digits. */
    private fun accessCode(request: ByteArray, at: Int) =
        request.copyOfRange(at, at + 10).joinToString("") { "%02x".format(it) }

    private fun reply(request: ByteArray, command: Int, length: Int, body: ByteArray): ByteArray {
        val out = ByteArray(length)
        request.copyInto(out, 0, 0, HEADER)
        ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).putShort(4, command.toShort()).putShort(6, length.toShort())
            .putShort(8, 1)
        body.copyInto(out, HEADER)
        return out
    }

    private fun roundUp(n: Int) = (n + 15) / 16 * 16

    private fun crypt(data: ByteArray, mode: Int): ByteArray =
        Cipher.getInstance("AES/ECB/NoPadding").apply { init(mode, KEY) }.doFinal(data)

    companion object {
        private const val HEADER = 0x20
        private const val MAGIC = 0xA13E
        private val KEY = SecretKeySpec("Copyright(C)SEGA".toByteArray(Charsets.US_ASCII), "AES")

        /** 1000000000 plus the access code's last 9 digits: a positive ten-digit id. */
        fun aimeId(accessCode: String) = 1_000_000_000 + (accessCode.drop(11).toIntOrNull() ?: 1)
    }
}
