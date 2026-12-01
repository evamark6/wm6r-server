package dev.arcadeport.server

/**
 * segatools' `[clock] timewarp` (common/platform/clock.c): the game's clock runs each day's 24 hours as the 19 hours
 * outside Japan's nightly maintenance (02:00-07:00 JST, when the games stop). A server that tells the game the time
 * (ALL.Net's PowerOn, a title server's dates) must use the same clock, or the game sees its time jump.
 */
object TimeWarp {
    private const val HOUR = 3_600_000L
    private const val DAY = 24 * HOUR

    /** The game's time (epoch milliseconds) for the real time [realMillis]. */
    fun warp(realMillis: Long): Long {
        // UTC + 2 h puts the maintenance hours (UTC 17:00-22:00) at the end of the day; the day's time is scaled into
        // its first 19 hours. Days since 1970 and since 1601 (FILETIME, as clock.c counts) start at the same instant.
        val biased = realMillis + 2 * HOUR
        val day = Math.floorDiv(biased, DAY)
        val time = Math.floorMod(biased, DAY)
        return day * DAY + time * 19 / 24 - 2 * HOUR
    }

    fun now(): Long = warp(System.currentTimeMillis())
}
