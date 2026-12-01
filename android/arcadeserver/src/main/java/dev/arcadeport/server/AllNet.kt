package dev.arcadeport.server

import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.util.Base64
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * ALL.Net's startup server (`naominet.jp`, HTTP port 80 -> the app's port): amdaemon's PowerOn check, answered as a
 * shop that exists ([placeName], [nickname]) with the game's title server ([titleUri] and [titleHost] for its game
 * id: games read one or the other); DownloadOrder: no update. With `Pragma: DFI` the body is zlib then base64, and so
 * is the answer. Fields as in windowsarcadeloader's allnet.rs (GPL-3.0) / ARTEMiS' core/allnet.py (WTFPL).
 * The times come from [clock] (epoch milliseconds; [TimeWarp.now] when segatools warps the game's clock).
 * A game whose PowerOn answer differs overrides [powerOn].
 */
open class AllNet(
    private val log: ServerLog,
    private val placeName: String,
    private val nickname: String,
    private val titleUri: (gameId: String) -> String,
    private val titleHost: (gameId: String) -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) : HttpHandler {
    override fun answer(request: HttpRequest): HttpResponse? {
        val powerOn = request.path.endsWith("/PowerOn")
        if (!powerOn && !request.path.endsWith("/DownloadOrder")) return null
        val dfi = request.header("Pragma").equals("DFI", ignoreCase = true)
        val text = if (dfi) inflate(Base64.getMimeDecoder().decode(request.body)) else request.body.toString(Charsets.ISO_8859_1)
        log.i("allnet: ${request.path} ${text.trim()}")
        val form = parseForm(text)
        val answer = if (powerOn) powerOn(form) else "stat=1&serial=${form["serial"].orEmpty()}&uri=null\n"
        log.i("allnet: -> ${answer.trim()}")
        return if (dfi) {
            HttpResponse((Base64.getEncoder().encodeToString(deflate(answer.toByteArray())) + "\r\n").toByteArray(),
                extraHeaders = "Pragma: DFI\r\n")
        } else {
            HttpResponse(answer.toByteArray(Charsets.ISO_8859_1))
        }
    }

    /** The PowerOn answer (one line) to the cabinet's [form]. */
    protected open fun powerOn(form: Map<String, String>): String {
        val gameId = form["game_id"].orEmpty()
        val now = ZonedDateTime.ofInstant(Instant.ofEpochMilli(clock()), ZoneOffset.UTC)
        val answer = StringBuilder("stat=1&uri=${titleUri(gameId)}&host=${titleHost(gameId)}")
        answer.append("&place_id=0123&name=$placeName&nickname=$nickname&region0=1")
        answer.append("&region_name0=W&region_name1=X&region_name2=Y&region_name3=Z&setting=1")
        val format = form["format_ver"].orEmpty()
        if (format.startsWith("3")) {
            answer.append("&country=JPN&allnet_id=123&client_timezone=+0900")
            answer.append(String.format("&utc_time=%04d-%02d-%02dT%02d:%02d:%02dZ", now.year, now.monthValue, now.dayOfMonth,
                now.hour, now.minute, now.second))
            answer.append("&res_ver=3&token=${form["token"].orEmpty()}")
        } else {
            val jst = now.withZoneSameInstant(ZoneOffset.ofHours(9))
            answer.append("&year=${jst.year}&month=${jst.monthValue}&day=${jst.dayOfMonth}")
            answer.append("&hour=${jst.hour}&minute=${jst.minute}&second=${jst.second}")
            if (format.startsWith("2")) answer.append("&country=JPN&timezone=+09:00&res_class=PowerOnResponseV2")
        }
        return answer.append('\n').toString()
    }

    private fun inflate(data: ByteArray): String =
        runCatching { InflaterInputStream(data.inputStream()).readBytes().toString(Charsets.ISO_8859_1) }.getOrDefault("")

    private fun deflate(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DeflaterOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }
}
