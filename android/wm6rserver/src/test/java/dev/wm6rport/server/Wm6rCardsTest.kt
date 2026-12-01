package dev.wm6rport.server

import dev.arcadeport.server.ServerLog
import dev.wm6rport.proto.wm.Car
import dev.wm6rport.proto.wm.CarItem
import dev.wm6rport.proto.wm.ItemCategory
import dev.wm6rport.proto.wm.LoadCarResponse
import dev.wm6rport.server.Wm6rCardEditor.Companion.dressupLevel
import dev.wm6rport.server.Wm6rCardEditor.Companion.ghostLevel
import dev.wm6rport.server.Wm6rCardEditor.Companion.levelForClears
import dev.wm6rport.server.Wm6rCardEditor.Companion.tuneReachable
import dev.wm6rport.server.save.Player
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 改卡 for Wangan: the game's rules (tune, ghost level, dress-up, story) and a car changed and saved. */
class Wm6rCardsTest {
    private val dir = Files.createTempDirectory("wm6r-cards").toFile()
    private val log = ServerLog { _, _ -> }
    private val carId = Wm6rSaves.FIRST_CAR_ID + 5

    private fun saved(car: Car.Builder, story: (LoadCarResponse.Builder) -> Unit = {}): File {
        val saves = Wm6rSaves(dir, log)
        val lcr = LoadCarResponse.newBuilder().setCar(car.setCarId(carId).setUserId(1).setName("ア").fillRequired())
        story(lcr)
        saves.save(Player.newBuilder().setUserId(1).setChipId("c").setAccessCode("a").addCars(lcr.fillRequired()).build())
        return File(dir, "players/1.pb")
    }

    @Test
    fun theTuneIsOneTheGameReaches() {
        assertTrue(tuneReachable(10, 10))
        assertTrue(tuneReachable(10, 0))
        assertFalse(tuneReachable(11, 9)) // up to 20 points, both at most 10
        assertTrue(tuneReachable(15, 10))
        assertFalse(tuneReachable(21, 5)) // over 20, both at least 10
        assertTrue(tuneReachable(17, 17))
        assertTrue(tuneReachable(24, 10))
        assertFalse(tuneReachable(24, 11)) // 35
        assertFalse(tuneReachable(25, 9))
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10), listOf(5, 6, 19, 20, 27, 28, 30, 31, 33, 34).map { ghostLevel(it, 0) })
        assertEquals(11, ghostLevel(34, 1000))
        assertEquals(9, ghostLevel(33, 1000))
    }

    @Test
    fun dressUpAndStoryLevels() {
        assertEquals(listOf(0, 0, 1, 5, 13, 23, 66, 67), listOf(0, 99, 100, 500, 2100, 5100, 53099, 53100).map(::dressupLevel))
        assertEquals(53100, Wm6rCardEditor.DRESSUP_POINT_MAX)
        // the game's tickets: 20 clears are level 3, 80 level 8
        assertEquals(listOf(1, 3, 8, 9, 10), listOf(9, 20, 80, 100, 140).map(::levelForClears))
    }

    @Test
    fun fullTuneAsTheGamesTicket() {
        saved(Car.newBuilder().setTunePower(1).setLevel(2))
        val e = Wm6rCards(dir, log).open(carId)!!
        e.fullTune()
        e.save()
        val c = Wm6rCards(dir, log).open(carId)!!.car
        assertEquals(listOf(17, 17, 8, 10), listOf(c.car.tunePower, c.car.tuneHandling, c.car.level, c.car.ghostLevel))
        assertEquals(listOf(80, 4, 80, 80), listOf(c.stClearCount, c.stClearDivCount, c.stConsecutiveWins, c.stConsecutiveWinsMax))
        // already full: its own split stays
        e.setTune(24, 10)
        e.fullTune()
        assertEquals(24, e.tunePower)
        assertFailsWith<IllegalArgumentException> { e.setTune(24, 11) }
    }

    @Test
    fun theWholeStory() {
        saved(Car.newBuilder().setLevel(3)) { it.setStClearCount(20).setStClearDivCount(1).setStClearBits(0b111).setStLoseBits(2) }
        val e = Wm6rCards(dir, log).open(carId)!!
        e.clearStory()
        val c = e.car
        assertEquals(listOf(100, 5, 0, 9), listOf(c.stClearCount, c.stClearDivCount, c.stClearBits, c.car.level))
        assertEquals(0L, c.stLoseBits)
        assertTrue(c.stCompleted100Episodes)
    }

    @Test
    fun theStoryFromAnEpisode() {
        // the full tune ticket's car (80 cleared, 4 segments done: episode 81) back to episode 1: its clears, level and
        // wins in a row stay
        saved(Car.newBuilder().setLevel(8)) {
            it.setStClearCount(80).setStPlayCount(80).setStClearDivCount(4).setStConsecutiveWins(80).setStLoseBits(4)
        }
        val e = Wm6rCards(dir, log).open(carId)!!
        assertEquals(81, e.storyEpisode)
        e.setStoryEpisode(1)
        e.save()
        val back = Wm6rCards(dir, log).open(carId)!!
        assertEquals(1, back.storyEpisode)
        assertEquals(listOf(0, 0, 80, 80, 8), with(back.car) { listOf(stClearDivCount, stClearBits, stClearCount, stConsecutiveWins, car.level) })
        assertEquals(0L, back.car.stLoseBits)

        // a new car forward to episode 47: segments 1 and 2 done, 6 episodes of the third cleared; 46 clears, level 5
        saved(Car.newBuilder().setLevel(1))
        val fwd = Wm6rCards(dir, log).open(carId)!!
        fwd.setStoryEpisode(47)
        assertEquals(47, fwd.storyEpisode)
        assertEquals(listOf(2, 0b111111, 46, 46, 5), with(fwd.car) { listOf(stClearDivCount, stClearBits, stClearCount, stPlayCount, car.level) })

        // the second lap (all 100 cleared: 2周目 第1話) stays the second lap
        saved(Car.newBuilder().setLevel(9)) { it.setStClearCount(100).setStClearDivCount(5).setStCompleted100Episodes(true) }
        val lap2 = Wm6rCards(dir, log).open(carId)!!
        assertEquals(1, lap2.storyEpisode)
        lap2.setStoryEpisode(21)
        assertEquals(listOf(6, 0, 120), with(lap2.car) { listOf(stClearDivCount, stClearBits, stClearCount) })
        assertEquals(21, lap2.storyEpisode)
        assertFailsWith<IllegalArgumentException> { lap2.setStoryEpisode(0) }
        assertFailsWith<IllegalArgumentException> { lap2.setStoryEpisode(101) }
    }

    private val game = File("../../work/wm6r/game")

    /** Names, titles and items against the user's own game (work/, not in the repo): skipped without it. */
    @Test
    fun nameTitleAndItems() {
        assumeTrue(File(game, "wmn6r.exe").exists(), "no game in $game")
        val data = Wm6rGameData.load(game)
        saved(Car.newBuilder().setWindowDecoration(3).setTitle(data.titles[0])) {
            it.addOwnedItems(CarItem.newBuilder().setCategory(ItemCategory.CAT_WINDOW_DECORATION).setItemId(3).setAmount(1))
                .addOwnedItems(CarItem.newBuilder().setCategory(ItemCategory.CAT_CUSTOM_COLOR).setItemId(7).setAmount(1))
        }
        val e = Wm6rCards(dir, log).open(carId)!!
        e.setName("gt-r", data)
        assertEquals("ｇｔ－ｒ", e.name)
        e.setName("ハチロク", data)
        assertFailsWith<IllegalArgumentException> { e.setName("ハチロクトレノ", data) } // 6
        assertFailsWith<IllegalArgumentException> { e.setName("8 6", data) } // no space
        assertFailsWith<IllegalArgumentException> { e.setName("ー", data) } // the keyboard's is －
        e.setTitle(data.titles[1], data)
        assertEquals(data.titles[1], e.title)
        assertFailsWith<IllegalArgumentException> { e.setTitle("最強", data) }
        assertEquals(setOf(3), e.kept(Wm6rStock.WINDOW_DECORATION))
        e.setUnlocked(Wm6rStock.WINDOW_DECORATION, emptySet(), data)
        assertEquals(setOf(3), e.unlocked(Wm6rStock.WINDOW_DECORATION)) // in use
        e.setUnlocked(Wm6rStock.WINDOW_DECORATION, (1..60).toSet(), data)
        assertEquals((1..60).toSet(), e.unlocked(Wm6rStock.WINDOW_DECORATION))
        e.setUnlocked(Wm6rStock.WINDOW_DECORATION, setOf(5), data)
        assertEquals(setOf(3, 5), e.unlocked(Wm6rStock.WINDOW_DECORATION))
        assertEquals(1, e.car.ownedItemsList.count { it.category == ItemCategory.CAT_CUSTOM_COLOR }) // not ours
        assertFailsWith<IllegalArgumentException> { e.setUnlocked(Wm6rStock.STAMP, setOf(1), data) } // the game's own
    }

    @Test
    fun anUnchangedCarSavesTheSameBytes() {
        val file = saved(Car.newBuilder().setTunePower(10).setTuneHandling(10).setLevel(4)) { it.setDressupPoint(300).setDressupLevel(3) }
        val before = file.readBytes()
        val e = Wm6rCards(dir, log).open(carId)!!
        e.setDressupPoint(600)
        e.save()
        assertEquals(5, Wm6rCards(dir, log).open(carId)!!.car.dressupLevel)
        val back = Wm6rCards(dir, log).open(carId)!!
        back.setDressupPoint(300)
        back.save()
        assertContentEquals(before, file.readBytes())
    }
}
