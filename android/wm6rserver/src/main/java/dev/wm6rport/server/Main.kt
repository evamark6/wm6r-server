package dev.wm6rport.server

import java.io.File
import java.net.InetAddress

/**
 * A server outside the app: a desktop run (bring-up, tests with curl) or a custom server (docker/wm6r,
 * docs/wm6r/w9-remote-server.md). The data in WM6R_DATA or the first argument (default wm6r-data), the game (its
 * default ghosts, the events' prizes) in WM6R_GAME or the second; [configFrom] the rest.
 */
fun main(args: Array<String>) {
    val env = System.getenv()
    val data = File(env["WM6R_DATA"] ?: args.getOrNull(0) ?: "wm6r-data")
    val game = (env["WM6R_GAME"] ?: args.getOrNull(1))?.let(::File)
    Wm6rServer(data, game, config = configFrom(env)).start()
    Thread.currentThread().join()
}

/**
 * WM6R_BIND: the address to listen on (default 127.0.0.1; a custom server 0.0.0.0); WM6R_PKI: the directory of the
 * server's certificate (server.crt, server.key; default this build's); WM6R_EVENTS=calendar: the events on a calendar
 * (default: by the plays), its stages WM6R_EVENT_STAGE_DAYS and WM6R_EVENT_CLOSING_DAYS long (7, 2); WM6R_PORT_API=1:
 * the app's calls (改卡, uploads), WM6R_IMPORT=0 without uploads.
 */
fun configFrom(env: Map<String, String>): Wm6rServer.Config {
    val defaults = Wm6rServer.Config()
    fun days(name: String, default: Int) =
        env[name]?.let { it.toIntOrNull() ?: throw IllegalArgumentException("$name: not a number of days: $it") } ?: default
    val calendar = when (val events = env["WM6R_EVENTS"] ?: "progress") {
        "calendar" -> Wm6rEvents.Calendar(days("WM6R_EVENT_STAGE_DAYS", 7), days("WM6R_EVENT_CLOSING_DAYS", 2))
        "progress" -> null
        else -> throw IllegalArgumentException("WM6R_EVENTS: calendar or progress, not $events")
    }
    return Wm6rServer.Config(
        bind = env["WM6R_BIND"]?.let(InetAddress::getByName) ?: defaults.bind,
        pkiDir = env["WM6R_PKI"]?.let(::File),
        calendar = calendar,
        portApi = env["WM6R_PORT_API"] == "1",
        imports = env["WM6R_IMPORT"] != "0",
    )
}
