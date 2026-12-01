package dev.wm6rport.server

import dev.arcadeport.server.ServerLog
import dev.arcadeport.server.fullWidth
import dev.wm6rport.proto.wm.CarItem
import dev.wm6rport.proto.wm.ItemCategory
import dev.wm6rport.proto.wm.LoadCarResponse
import dev.wm6rport.server.save.Player
import java.io.File

/**
 * 改卡 for Wangan: the players' cars in [root] (Wm6rSaves' directory), for when the game is not running. The rules
 * are the game's (its code: docs/wm6r/w5-server.md「改卡」, work/wm6r/re/cardedit/REPORT.md).
 */
class Wm6rCards(private val root: File, private val log: ServerLog) {
    class Entry(val carId: Int, val name: String, val level: Int, val tunePower: Int, val tuneHandling: Int)

    fun list(): List<Entry> = Wm6rSaves(root, log).all.flatMap { it.carsList }.map { it.car }
        .map { Entry(it.carId, it.name, it.level, it.tunePower, it.tuneHandling) }.sortedBy { it.carId }

    /** Car [carId]'s editor, its changes in memory until [Wm6rCardEditor.save]; null when no player has it. */
    fun open(carId: Int): Wm6rCardEditor? {
        val saves = Wm6rSaves(root, log)
        val player = saves.byCar(carId) ?: return null
        return Wm6rCardEditor(saves, player.toBuilder(), carId)
    }
}

/**
 * A kind of a car's items (LoadCarResponse.owned_items: the game lets a car use an item other than 0 only when it owns
 * it, 0x1406ec510), with the ids the game offers (its code, addresses below) and the msgdb names' prefix. The other
 * kinds have no range in the game's code (custom colors, parts) or no ownership check (19, 22, 24).
 */
enum class Wm6rStock(internal val category: ItemCategory, internal val ids: List<Int>, internal val messages: String? = null) {
    /** Car.aura_motif (0x1404ff1f0). */
    AURA_MOTIF(ItemCategory.CAT_AURA_MOTIF, (1..45) + listOf(100, 101)),
    /** CarSetting.meter (0x140206790: below 50). */
    METER(ItemCategory.CAT_METER, (1..49).toList(), "A191_5"),
    /** CarSetting.bgm (its table at 0x1414689f0: 7, 0 always). */
    BGM(ItemCategory.CAT_BGM, (1..6).toList()),
    /** CarSetting.nameplate (0x140544ca0: 276), names in ZenichiConfig.lua. */
    NAME_PLATE(ItemCategory.CAT_NAME_PLATE, (1..276).toList()),
    /** Car.custom_frame: Customframe.lua's (0x140551070 lists the owned ones). */
    CUSTOM_FRAME(ItemCategory.CAT_CUSTOM_FRAME, (1..999).toList()),
    /** Car.window_decoration (0x1405123d1). */
    WINDOW_DECORATION(ItemCategory.CAT_WINDOW_DECORATION, (1..60).toList(), "A191_1"),
    /** Car.rival_marker (0x140514d6a). */
    RIVAL_MARKER(ItemCategory.CAT_RIVAL_MARKER, (1..83).toList(), "A191_2"),
    /** LoadCarResponse.rg_stamp (0x1405049ba: from 2; the game sets 1 itself). */
    STAMP(ItemCategory.CAT_STAMP, (2..180).toList(), "A191_3"),
    /** CarSetting.terminal_background (0x140557720). */
    TERMINAL_BACKGROUND(ItemCategory.CAT_TERMINAL_BACKGROUND, (1..25).toList(), "A191_4"),
}

/** One car as load_car answers it (its LoadCarResponse in the player's save). */
class Wm6rCardEditor internal constructor(private val saves: Wm6rSaves, private val player: Player.Builder, val carId: Int) {
    private val index = player.carsList.indexOfFirst { it.car.carId == carId }
    internal val car: LoadCarResponse.Builder get() = player.getCarsBuilder(index)

    val name: String get() = car.car.name
    val tunePower: Int get() = car.car.tunePower
    val tuneHandling: Int get() = car.car.tuneHandling
    val level: Int get() = car.car.level
    val dressupPoint: Int get() = car.dressupPoint

    /** The tune (power, handling) when the game's own tuning could reach it ([tuneReachable]); its ghost level with it. */
    fun setTune(power: Int, handling: Int) {
        require(tuneReachable(power, handling)) { "not a tune the game reaches: $power/$handling" }
        car.car = car.car.toBuilder().setTunePower(power).setTuneHandling(handling)
            .setGhostLevel(ghostLevel(power + handling, car.rgScore)).build()
    }

    /**
     * Fully tuned as the game's own full tune ticket makes a car (0x140773ca0): power and handling 17 (or as they were
     * when already full), level 8, ghost level 10, 80 story episodes won in a row, story segment 5; what was more stays.
     */
    fun fullTune() {
        val keep = tunePower + tuneHandling == TUNE_MAX
        setTune(if (keep) tunePower else 17, if (keep) tuneHandling else 17)
        setLevel(maxOf(level, 8))
        storyAtLeast(clears = 80, segments = 4)
        car.stConsecutiveWins = maxOf(car.stConsecutiveWins, 80)
        car.stConsecutiveWinsMax = maxOf(car.stConsecutiveWinsMax, 80)
    }

    fun setLevel(level: Int) {
        require(level in 1..LEVEL_MAX) { "level $level" }
        car.car = car.car.toBuilder().setLevel(level).build()
    }

    /** The dress-up points, their level with them (the game's table, 0x1406ebb60). */
    fun setDressupPoint(points: Int) {
        require(points in 0..DRESSUP_POINT_MAX) { "dress-up points $points" }
        car.dressupPoint = points
        car.dressupLevel = dressupLevel(points)
    }

    /**
     * The story's 100 episodes cleared (5 segments of 20), as the game leaves a car after its 100th: its clears, the
     * 100 episodes' flag, the level they bring (9); what was more stays.
     */
    fun clearStory() {
        storyAtLeast(clears = STORY_EPISODES, segments = SEGMENTS)
        car.stCompleted100Episodes = true
        car.stPlayCount = maxOf(car.stPlayCount, car.stClearCount)
        setLevel(maxOf(level, levelForClears(car.stClearCount)))
    }

    /**
     * The story episode the car plays next, 1-100 in its lap. The game keeps the story as segments of 20 episodes
     * done (st_clear_div_count, on into the next laps: 5 a lap) and the current segment's episodes cleared
     * (st_clear_bits: chapter c's episode e is bit c * 5 + e), work/wm6r/re/cardedit/REPORT.md 4.
     */
    val storyEpisode: Int
        get() {
            val first = (0 until SEGMENT_EPISODES).firstOrNull { car.stClearBits and (1 shl it) == 0 } ?: (SEGMENT_EPISODES - 1)
            return car.stClearDivCount % SEGMENTS * SEGMENT_EPISODES + first + 1
        }

    /**
     * The story from [episode] (1-100) of the car's lap on, as the game leaves a car that has cleared the episodes
     * before it: their segments done, the segment's earlier episodes cleared, no losses. Forward, the clears count
     * them (the play count and the level follow, as in [clearStory]); back, the clears, the level and the wins in a
     * row stay: the game counts every clear of the car's, a second lap's too.
     */
    fun setStoryEpisode(episode: Int) {
        require(episode in 1..STORY_EPISODES) { "story episode $episode" }
        val lap = car.stClearDivCount / SEGMENTS
        val before = episode - 1
        car.stClearDivCount = lap * SEGMENTS + before / SEGMENT_EPISODES
        car.stClearBits = (1 shl (before % SEGMENT_EPISODES)) - 1
        car.stLoseBits = 0
        car.stClearCount = maxOf(car.stClearCount, lap * STORY_EPISODES + before)
        car.stPlayCount = maxOf(car.stPlayCount, car.stClearCount)
        setLevel(maxOf(level, levelForClears(car.stClearCount)))
    }

    /** At least [clears] episodes cleared and [segments] segments done (the segment's episode bits and losses reset). */
    private fun storyAtLeast(clears: Int, segments: Int) {
        car.stClearCount = maxOf(car.stClearCount, clears)
        if (car.stClearDivCount < segments) {
            car.stClearDivCount = segments
            car.stClearBits = 0
            car.stLoseBits = 0
        }
        car.stPlayCount = maxOf(car.stPlayCount, car.stClearCount)
    }

    val title: String get() = car.car.title

    /** The car's title: one of the game's ([Wm6rGameData.titles]; the game itself takes any text). */
    fun setTitle(title: String, data: Wm6rGameData) {
        require(title in data.titles) { "not a title of the game's: $title" }
        car.car = car.car.toBuilder().setTitle(title).build()
    }

    /** The car's name in the game's form ([gameName]): at most [NAME_MAX] of its keyboard's characters. */
    fun setName(text: String, data: Wm6rGameData) {
        val name = gameName(text)
        require(nameOk(name, data)) { "not a name the game's keyboard enters: $text" }
        car.car = car.car.toBuilder().setName(name).build()
    }

    fun unlocked(stock: Wm6rStock): Set<Int> =
        car.ownedItemsList.filter { it.category == stock.category && (!it.hasAmount() || it.amount > 0) }.map { it.itemId }.toSet()

    /** The items the car uses (its aura motif, meter, BGM, name plate, frame, decoration, marker, stamp, background). */
    fun kept(stock: Wm6rStock): Set<Int> = setOf(when (stock) {
        Wm6rStock.AURA_MOTIF -> car.car.auraMotif
        Wm6rStock.METER -> car.setting.meter
        Wm6rStock.BGM -> car.setting.bgm
        Wm6rStock.NAME_PLATE -> car.setting.nameplate
        Wm6rStock.CUSTOM_FRAME -> car.car.customFrame
        Wm6rStock.WINDOW_DECORATION -> car.car.windowDecoration
        Wm6rStock.RIVAL_MARKER -> car.car.rivalMarker
        Wm6rStock.STAMP -> car.rgStamp
        Wm6rStock.TERMINAL_BACKGROUND -> car.setting.terminalBackground
    }).filter { it != 0 }.toSet()

    /** [stock]'s items of [data] owned as [ids] (and those in use); the car's other items as they were. */
    fun setUnlocked(stock: Wm6rStock, ids: Set<Int>, data: Wm6rGameData) {
        val listed = data.items(stock).map { it.id }.toSet()
        require(ids.all { it in listed }) { "$stock: not an item: ${ids - listed}" }
        val want = ids + kept(stock)
        val owned = unlocked(stock)
        val items = car.ownedItemsList.filterNot { it.category == stock.category && it.itemId in listed && it.itemId !in want }
        car.clearOwnedItems().addAllOwnedItems(items)
        for (id in want.sorted()) if (id !in owned) {
            car.addOwnedItems(CarItem.newBuilder().setCategory(stock.category).setItemId(id).setAmount(1))
        }
    }

    fun save() = saves.save(player.build())

    companion object {
        /** The name entry's slots (0x1402fdb77). */
        const val NAME_MAX = 5

        /** [text] as the game's keyboard enters it (full width letters, digits and symbols). */
        fun gameName(text: String): String = fullWidth(text)

        fun nameOk(name: String, data: Wm6rGameData) = name.length in 1..NAME_MAX && name.all { it in data.nameChars }

        const val TUNE_ITEM_MAX = 24
        const val TUNE_MAX = 34
        const val LEVEL_MAX = 74
        const val STORY_EPISODES = 100
        private const val SEGMENT_EPISODES = 20
        private const val SEGMENTS = STORY_EPISODES / SEGMENT_EPISODES

        /**
         * Whether the game's tuning reaches power [p] and handling [h] (adding a point: 0x1406e9370, 0x1406e95a0): each
         * 0..24, together at most 34; a point added to one at a total under 20 keeps it at most 10, 20-29 at most 20;
         * points move between them only from a total of 20 on and from one over 10. So up to 20 both stay at most 10,
         * over 20 both at least 10.
         */
        fun tuneReachable(p: Int, h: Int): Boolean {
            val t = p + h
            if (p !in 0..TUNE_ITEM_MAX || h !in 0..TUNE_ITEM_MAX || t > TUNE_MAX) return false
            return when {
                t <= 20 -> p <= 10 && h <= 10
                t < 30 -> p in 10..20 && h in 10..20
                else -> p >= 10 && h >= 10
            }
        }

        /** The ghost level of a tune of [total] points (0x1406e9484): 1-10, 11 when full with a ghost score of 1000. */
        fun ghostLevel(total: Int, rgScore: Int): Int = when {
            total <= 5 -> 1
            total <= 12 -> 2
            total <= 19 -> 3
            total <= 24 -> 4
            total <= 27 -> 5
            total <= 29 -> 6
            total == 30 -> 7
            total == 31 -> 8
            total <= 33 -> 9
            rgScore >= 1000 -> 11
            else -> 10
        }

        /** Points per dress-up level (0x1406eb7b0): 5 of 100, 8 of 200, 10 each of 300, 600, 900, 1200, 14 of 1500. */
        private val DRESSUP_STEPS = List(5) { 100 } + List(8) { 200 } + listOf(300, 600, 900, 1200).flatMap { s -> List(10) { s } } +
            List(14) { 1500 }
        val DRESSUP_POINT_MAX = DRESSUP_STEPS.sum()

        fun dressupLevel(points: Int): Int = DRESSUP_STEPS.runningReduce(Int::plus).count { it <= points }

        /** The story's clears at which a new episode won raises the level (0x1407a0590). */
        private val LEVEL_CLEARS = listOf(10, 20, 30, 40, 50, 60, 80, 100, 140, 200, 300, 400, 500, 600, 700, 900, 1100,
            1500) + (2000..9000 step 500)

        /** The level the story's [clears] bring a new car to. */
        fun levelForClears(clears: Int): Int = minOf(LEVEL_MAX, 1 + LEVEL_CLEARS.count { it <= clears } +
            if (clears > 9000) (clears - 9000) / 600 else 0)
    }
}
