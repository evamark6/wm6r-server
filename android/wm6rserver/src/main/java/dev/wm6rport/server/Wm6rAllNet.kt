package dev.wm6rport.server

import dev.arcadeport.server.HttpHandler
import dev.arcadeport.server.HttpRequest
import dev.arcadeport.server.HttpResponse
import dev.arcadeport.server.ServerLog
import dev.arcadeport.server.parseForm
import java.nio.charset.Charset
import java.time.LocalDateTime
import java.util.Base64
import java.util.zip.InflaterInputStream

/**
 * ALL.Net's startup server as Namco's AMAuthd uses it (`naominet.jp`, HTTP port 80 -> the app's port): PowerOn,
 * answered with the game's server ([gameUri], [gameHost]) and a shop. AMAuthd sends the form as base64 of its zlib
 * stream; the answer is one plain `key=value&...` line in Shift-JIS. Fields and values as the community server
 * Bayshore (6RR branch) answers, which real AMAuthd accepts. Unlike SEGA's amdaemon (arcadeserver's AllNet), no DFI
 * header and no compressed answer.
 */
class Wm6rAllNet(private val log: ServerLog, private val gameUri: String, private val gameHost: String) : HttpHandler {
    override fun answer(request: HttpRequest): HttpResponse? {
        if (!request.path.endsWith("/PowerOn")) return null
        val text = decode(request.body)
        log.i("allnet: ${request.path} ${text.trim()}")
        val form = parseForm(text)
        val now = LocalDateTime.now() // the cabinet's local time (AMAuthd's clock setting is ours, amauthd_hook.c)
        val answer = listOf(
            "stat" to "1", "uri" to gameUri, "host" to gameHost,
            "place_id" to Wm6rServer.PLACE_ID, "name" to Wm6rServer.SHOP_NAME, "nickname" to Wm6rServer.SHOP_NAME,
            "region0" to Wm6rServer.REGION_ID.toString(), "region_name0" to Wm6rServer.REGION_NAME,
            "region_name1" to "X", "region_name2" to "Y", "region_name3" to "Z",
            "country" to Wm6rServer.COUNTRY, "allnet_id" to "456", "timezone" to "002:00", "setting" to "",
            "year" to now.year.toString(), "month" to now.monthValue.toString(), "day" to now.dayOfMonth.toString(),
            "hour" to now.hour.toString(), "minute" to now.minute.toString(), "second" to now.second.toString(),
            "res_class" to "PowerOnResponseVer2", "token" to form["token"].orEmpty(),
        ).joinToString("&") { (key, value) -> "$key=$value" } + "\n"
        log.i("allnet: -> ${answer.trim()}")
        return HttpResponse(answer.toByteArray(SHIFT_JIS))
    }

    /** The request's form: base64 of zlib (AMAuthd), or plain text. */
    private fun decode(body: ByteArray): String = runCatching {
        InflaterInputStream(Base64.getMimeDecoder().decode(body).inputStream()).readBytes().toString(Charsets.ISO_8859_1)
    }.getOrElse { body.toString(Charsets.ISO_8859_1) }

    private companion object {
        val SHIFT_JIS: Charset = Charset.forName("Shift_JIS")
    }
}
