package dev.wm6rport.server

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The game's default ghosts (DefaultGhosts), from the user's own game in work/ (not in the repo): skipped without it. */
class DefaultGhostsTest {
    @Test
    fun theUsersGame() {
        val game = File("../../work/wm6r/game")
        assumeTrue(File(game, "data/ghost/default_ghost_jp.bin").exists(), "no game in $game")
        val ghosts = DefaultGhosts.load(game)
        assertEquals(34166, ghosts.cars.size)
        assertEquals(15, ghosts.crowns.size)
        // The crown file's first record, as the game's loader reads it (work/wm6r/re/events/REPORT.md「E」).
        val crown = ghosts.crowns.first()
        assertEquals(DefaultGhosts.ID_BASE + 901, crown.carId)
        assertEquals(listOf(13, 2, 8, 8, 37, 2, 3, 18, 16, 11, 21), with(crown) {
            listOf(regionId, manufacturer, model, visualModel, wheel, aero, wing, tunePower, tuneHandling, ghostLevel, level)
        })
        assertEquals("さきがけ", crown.name)
        assertEquals("Ｃ１の強者", crown.title)
        // Ghost levels 1 to 11, about 3,100 cars each, their tune by level (level 11: 18/16).
        val byLevel = ghosts.cars.groupBy { it.ghostLevel }
        assertEquals((1..11).toSet(), byLevel.keys)
        assertTrue(byLevel.values.all { it.size in 3000..3200 })
        assertTrue(byLevel.getValue(11).all { it.tunePower == 18 && it.tuneHandling == 16 })
        assertTrue(ghosts.cars.all { DefaultGhosts.isDefault(it.carId) && it.name.isNotEmpty() })
    }
}
