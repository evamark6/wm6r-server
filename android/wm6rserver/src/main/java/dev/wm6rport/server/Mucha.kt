package dev.wm6rport.server

import dev.arcadeport.server.HttpHandler
import dev.arcadeport.server.HttpRequest
import dev.arcadeport.server.HttpResponse
import dev.arcadeport.server.ServerLog
import dev.arcadeport.server.parseForm
import java.net.URLDecoder
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * mucha, Namco's board authentication (HTTPS port 10082, AMAuthd's muchacd): boardauth (the shop the board is in,
 * which services it may use) and updatacheck (no update). The forms come URL-encoded and go back as plain
 * `KEY=value&...`. The keys are the ones the client reads (as the community server Bayshore answers them); [baseUrl]
 * is this server, for the URLs the client may call later.
 */
class Mucha(private val log: ServerLog, private val baseUrl: String) : HttpHandler {
    override fun answer(request: HttpRequest): HttpResponse? {
        val form = parseForm(request.body.toString(Charsets.ISO_8859_1)).mapValues { URLDecoder.decode(it.value, "UTF-8") }
        val fields = when {
            request.path.endsWith("/boardauth.do") -> boardAuth(form)
            request.path.endsWith("/updatacheck.do") -> updateCheck(form)
            else -> return null
        }
        log.i("mucha: ${request.path} ${form.keys.joinToString(",")}")
        return HttpResponse(fields.joinToString("&") { (key, value) -> "$key=$value" }.toByteArray(Charsets.UTF_8))
    }

    private fun boardAuth(form: Map<String, String>): List<Pair<String, String>> {
        val local = LocalDateTime.now()
        val utc = LocalDateTime.now(ZoneOffset.UTC)
        val areas = (0..3).flatMap { i ->
            listOf("AREA_$i" to "%03d".format(8 + i), "AREA_${i}_EN" to "", "AREA_FULL_$i" to "", "AREA_FULL_${i}_EN" to "")
        }
        return listOf("RESULTS" to "001") + areas + listOf(
            "AUTH_INTERVAL" to "86400", "CHARGE_URL" to "$baseUrl/charge/", "CONSUME_TOKEN" to "0",
            "COUNTRY_CD" to Wm6rServer.COUNTRY, "DONGLE_FLG" to "1", "EXPIRATION_DATE" to "null", "FILE_URL" to "$baseUrl/file/",
            "FORCE_BOOT" to "0", "PLACE_ID" to form["placeId"].orEmpty(), "PREFECTURE_ID" to "14",
            "SERVER_TIME" to local.format(TIME), "UTC_SERVER_TIME" to utc.format(TIME),
            "SHOP_NAME" to Wm6rServer.SHOP_NAME, "SHOP_NAME_EN" to Wm6rServer.SHOP_NAME,
            "SHOP_NICKNAME" to Wm6rServer.SHOP_NAME, "SHOP_NICKNAME_EN" to Wm6rServer.SHOP_NAME,
            "URL_1" to "$baseUrl/url1/", "URL_2" to "$baseUrl/url2/", "URL_3" to "$baseUrl/url3/", "USE_TOKEN" to "0",
        )
    }

    private fun updateCheck(form: Map<String, String>): List<Pair<String, String>> {
        val version = form["gameVer"].orEmpty()
        return listOf(
            "RESULTS" to "001", "UPDATE_VER_1" to version, "UPDATE_URL_1" to "$baseUrl/updUrl1/",
            "UPDATE_SIZE_1" to "9318000", "UPDATE_CRC_1" to "55C4000000000000", "CHECK_URL_1" to "$baseUrl/checkUrl/",
            "EXE_VER_1" to version, "INFO_SIZE_1" to "180", "COM_SIZE_1" to "16384", "COM_TIME_1" to "100",
            "LAN_INFO_SIZE_1" to "180",
        )
    }

    private companion object {
        val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmm")
    }
}
