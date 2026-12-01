package dev.wm6rport.server

import dev.arcadeport.server.Recorder
import dev.arcadeport.server.ServerLog
import dev.arcadeport.server.ServerSockets
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress

/**
 * Wangan Midnight Maximum Tune 6RR's network services on 127.0.0.1, while the game runs (docs/wm6r/w5-server.md):
 *  - ALL.Net's startup (HTTP, port 80 of `naominet.jp` -> [HTTP_PORT]), for AMAuthd;
 *  - mucha's board authentication (HTTPS, [MUCHA_PORT]), for AMAuthd's muchacd;
 *  - the game's server (HTTPS, [GAME_PORT], the PowerOn answer's uri), the players' data in [dataDir].
 * The Wine processes reach them at [ADDRESS] (libid0compat.so redirects it to 127.0.0.1, emu/id0/net/net_redirect.c),
 * the address the hostnames resolve to. HTTPS presents this build's own certificate (wm6r-pki/server.crt,
 * scripts/wm6r/make-pki.sh), which the app writes over the game's trusted root ([caCertificate]).
 * [game], the imported game (none: a desktop run), gives the events their other players (DefaultGhosts).
 * [config]: the app's built-in server by default; a custom server (docker/wm6r, docs/wm6r/w9-remote-server.md) listens
 * where other phones reach it, with its own certificate.
 */
class Wm6rServer(private val dataDir: File, private val game: File? = null,
                 private val log: ServerLog = ServerLog.STDOUT, private val config: Config = Config()) {
    private val sockets = ServerSockets(log, "wm6rserver", ::pki, config.bind)

    /**
     * Where the server listens ([bind]) and the certificate it presents: server.crt and server.key in [pkiDir]
     * (scripts/wm6r/make-pki.sh), this build's (resources wm6r-pki/) when null. A server many phones share puts the
     * events on a [calendar] (none: they follow the plays, Wm6rEvents) and answers the app's own calls ([portApi]:
     * 改卡, uploads when [imports]; Wm6rPortApi).
     */
    class Config(
        val bind: InetAddress = ServerSockets.LOOPBACK,
        val pkiDir: File? = null,
        val calendar: Wm6rEvents.Calendar? = null,
        val portApi: Boolean = false,
        val imports: Boolean = true,
    )

    /** The game's names, titles and items for 改卡 (Wm6rPortApi), read when first needed; none without the game. */
    private val gameData: Wm6rGameData? by lazy {
        game?.let { dir ->
            runCatching { Wm6rGameData.load(dir) }
                .onFailure { log.e("game data: not read from $dir ($it), 改卡 that checks against it is refused") }
                .getOrNull()
        }
    }

    fun start() {
        val tls = ServerSockets.TlsFiles(chain = listOf("server.crt"), key = "server.key")
        try {
            sockets.http(HTTP_PORT, "allnet", listOf(Wm6rAllNet(log, "https://$ADDRESS:$GAME_PORT", "$ADDRESS:$GAME_PORT")))
            sockets.http(MUCHA_PORT, "mucha", listOf(Mucha(log, "https://$ADDRESS:$MUCHA_PORT")), tls)
            val saved = Wm6rSaves(dataDir, log)
            val defaults = defaultGhosts()
            val events = Wm6rEvents(dataDir, saved, defaults, { this.game?.let(EventData::load) ?: EventData.NONE }, log,
                config.calendar)
            // Tests: every call in clear in tmp/wm6r-record next to the saves, when it exists.
            val api = GameApi(log, Recorder.at(File(dataDir.parentFile, "tmp/wm6r-record"), log)).apply {
                startup(saved, events)
                saves(saved, events)
                ghostBattles(saved)
                events(saved, events)
            }
            val port = if (config.portApi) Wm6rPortApi(saved, { gameData }, config.imports, log) else null
            sockets.http(GAME_PORT, "game", listOfNotNull(api, port), tls)
        } catch (e: IOException) {
            sockets.stop()
            throw e
        }
        log.i("wm6rserver: started, data in $dataDir" + (config.calendar?.let { ", events on a calendar" } ?: "") +
            (if (config.portApi) ", the app's calls" + (if (config.imports) " (uploads too)" else "") else ""))
    }

    fun stop() = sockets.stop()

    private fun pki(file: String): InputStream = config.pkiDir?.let { File(it, file).inputStream() } ?: buildPki(file)

    /** The game's default ghosts; none (the events race this server's cars only) when its files cannot be read. */
    private fun defaultGhosts(): DefaultGhosts {
        val game = game ?: return DefaultGhosts.NONE
        return try {
            DefaultGhosts.load(game).also { log.i("default ghosts: ${it.cars.size} cars, ${it.crowns.size} crowns") }
        } catch (e: Exception) {
            log.e("default ghosts: not read from $game ($e), the events race this server's cars only")
            DefaultGhosts.NONE
        }
    }

    companion object {
        /** Where the game finds its servers (as IDZ's dev.id0port.link.Id0Link: the same redirection). */
        const val ADDRESS = "192.168.100.1"
        /** ALL.Net's port 80 (an app cannot listen below 1024; libid0compat.so maps it). */
        const val HTTP_PORT = 18080
        const val MUCHA_PORT = 10082
        const val GAME_PORT = 9002
        /** The ports the Wine processes' connections to [ADDRESS] are redirected for (ID0_SERVER_PORTS). */
        const val REDIRECTED_PORTS = "80,$MUCHA_PORT,$GAME_PORT"
        /** The names AMAuthd resolves: ALL.Net, its router checks, mucha (ID0_SERVER_NAMES). */
        const val SERVER_NAMES = "naominet.jp,tenporouter.loc,bbrouter.loc,v388-front.mucha-prd.nbgi-amnet.jp"

        const val PLACE_ID = "JPN0123"
        const val SHOP_NAME = "Wangan Port"
        /** The shop's prefecture, by JIS X 0401 code as the game shows it (a car registered with 1 reads 北海道). */
        const val REGION_ID = 13
        const val REGION_NAME = "Tokyo"
        /** The shop's country (ALL.Net, mucha, the place list, every car the game is given). */
        const val COUNTRY = "JPN"

        /** This build's certificate, which the game must trust (written over data_jp/network/certs/v388-ca-cert.pem). */
        fun caCertificate(): ByteArray = buildPki("server.crt").use { it.readBytes() }

        private fun buildPki(file: String): InputStream =
            Wm6rServer::class.java.getResourceAsStream("/wm6r-pki/$file") ?: throw IOException("no wm6r-pki/$file resource")
    }
}
