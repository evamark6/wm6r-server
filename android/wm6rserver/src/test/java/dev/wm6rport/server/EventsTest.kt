package dev.wm6rport.server

import com.google.protobuf.Message
import com.google.protobuf.Parser
import dev.arcadeport.server.HttpRequest
import dev.arcadeport.server.ServerLog
import dev.wm6rport.proto.wm.Car
import dev.wm6rport.proto.wm.CarItem
import dev.wm6rport.proto.wm.CreateCarRequest
import dev.wm6rport.proto.wm.CreateCarResponse
import dev.wm6rport.proto.wm.CrownList
import dev.wm6rport.proto.wm.GameMode
import dev.wm6rport.proto.wm.GhostCompetitionTarget
import dev.wm6rport.proto.wm.GhostKoshienParticipantState
import dev.wm6rport.proto.wm.GhostKoshienTarget
import dev.wm6rport.proto.wm.LoadGhostKoshienRankingRequest
import dev.wm6rport.proto.wm.LoadGhostKoshienRankingResponse
import dev.wm6rport.proto.wm.RegisterGhostTrailRequest
import dev.wm6rport.proto.wm.GhostCar
import com.google.protobuf.ByteString
import dev.wm6rport.proto.wm.GhostSelectionMethod
import dev.wm6rport.proto.wm.GhostType
import dev.wm6rport.proto.wm.ItemCategory
import dev.wm6rport.proto.wm.LoadCarRequest
import dev.wm6rport.proto.wm.LoadCarResponse
import dev.wm6rport.proto.wm.LoadGhostBattleInfoRequest
import dev.wm6rport.proto.wm.LoadGhostBattleInfoResponse
import dev.wm6rport.proto.wm.LoadGhostCompetitionInfoRequest
import dev.wm6rport.proto.wm.LoadGhostCompetitionInfoResponse
import dev.wm6rport.proto.wm.LoadGhostExpeditionInfoRequest
import dev.wm6rport.proto.wm.LoadGhostExpeditionInfoResponse
import dev.wm6rport.proto.wm.LoadGhostExpeditionTargetsRequest
import dev.wm6rport.proto.wm.LoadGhostExpeditionTargetsResponse
import dev.wm6rport.proto.wm.LoadGhostKoshienInfoRequest
import dev.wm6rport.proto.wm.LoadGhostKoshienInfoResponse
import dev.wm6rport.proto.wm.LoadUserRequest
import dev.wm6rport.proto.wm.LoadUserResponse
import dev.wm6rport.proto.wm.RegisterSystemInfoRequest
import dev.wm6rport.proto.wm.RegisterSystemInfoResponse
import dev.wm6rport.proto.wm.SaveGameResultRequest
import dev.wm6rport.proto.wm.SaveGameResultResponse
import dev.wm6rport.proto.wm.UserItem
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The online events (Wm6rEvents) as the game drives them: each event's stages moving on with the plays (at the next
 * register_system_info, as at the game's next start), what the game is told at each, the results and prizes kept;
 * the state read back by a new server instance. Made-up default ghosts and game data (the user's own: EventData's
 * test at the end, skipped without the game).
 */
class EventsTest {
    private val dir = Files.createTempDirectory("wm6r-events").toFile()
    private var clock = 1_800_000_000

    /** One car per ghost level (1..11), and the 15 crown holders (titles name their areas). */
    private val ghosts = DefaultGhosts(
        (1..11).flatMap { level -> (0 until 12).map { i -> ghost(level * 100 + i, level) } },
        (0 until 15).map { ghost(901 + it, 11) })

    private fun ghost(id: Int, level: Int) = Car.newBuilder().setCarId(DefaultGhosts.ID_BASE + id).setName("G$id")
        .setManufacturer(1).setModel(1).setVisualModel(1).setGhostLevel(level).setTunePower(level).setTuneHandling(level)
        .setRegionId(13).fillRequired().build()

    private val data = EventData(
        competitions = listOf(EventData.Competition(18, (230..235).toList()), EventData.Competition(3, (247..252).toList())),
        expeditionMeters = listOf(listOf(23, 24), listOf(27, 28)),
        koshienPlates = (265..276).toList(), koshienMeters = (43..48).toList(),
        koshienTitles = (1..12).map { "${it}回甲子園激闘の地" }, customFrames = (1..20).toList(),
        prefectures = (1..47).map { "P$it" }, shopNameTemplate = "$1 店")

    private fun server(calendar: Wm6rEvents.Calendar? = null) = GameApi(ServerLog { _, _ -> }).apply {
        val saved = Wm6rSaves(dir, ServerLog { _, _ -> })
        val events = Wm6rEvents(dir, saved, ghosts, { data }, ServerLog { _, _ -> }, calendar) { clock }
        startup(saved, events)
        saves(saved, events)
        ghostBattles(saved)
        events(saved, events)
    }

    private fun <R : Message> GameApi.call(name: String, request: Message.Builder, parser: Parser<R>): R =
        parser.parseFrom(answer(HttpRequest("POST", "/method/$name", emptyMap(), request.fillRequired().build().toByteArray()))!!.body)

    private fun <R : Message> GameApi.get(path: String, parser: Parser<R>): R =
        parser.parseFrom(answer(HttpRequest("GET", path, emptyMap(), ByteArray(0)))!!.body)

    private fun GameApi.boot(): RegisterSystemInfoResponse =
        call("register_system_info", RegisterSystemInfoRequest.newBuilder(), RegisterSystemInfoResponse.parser())

    private val card = LoadUserRequest.newBuilder().setCardChipId("CHIP").setAccessCode("CODE").setRomVersion(30503).setMaxCars(5)

    private fun GameApi.loadUser() = call("load_user", card, LoadUserResponse.parser())

    private fun GameApi.newCar(level: Int = 5): Int = call("create_car", CreateCarRequest.newBuilder().setCardChipId("CHIP")
        .setAccessCode("CODE").setCar(Car.newBuilder().setName("ME").setManufacturer(2).setModel(8).setVisualModel(8)
            .setGhostLevel(level).fillRequired()).setTransmission(true).setTimestamp(clock), CreateCarResponse.parser()).carId

    private fun GameApi.loadCar(carId: Int) = call("load_car", LoadCarRequest.newBuilder().setCarId(carId), LoadCarResponse.parser())

    private fun ghostPlay(carId: Int, method: GhostSelectionMethod, vararg results: Int,
                          rg: (SaveGameResultRequest.GhostBattleResult.Builder) -> Unit = {}) =
        SaveGameResultRequest.newBuilder().setCarId(carId).setGameMode(GameMode.MODE_GHOST_BATTLE).setPlayedAt(clock)
            .setPlayCount(1).setRetired(false).setTimeup(false)
            .setRgResult(SaveGameResultRequest.GhostBattleResult.newBuilder().setPath(20).setIsMorning(false)
                .setSelectionMethod(method).setRgPlayCount(1)
                .addAllOpponents(results.map {
                    SaveGameResultRequest.GhostBattleResult.GhostBattleOpponent.newBuilder().setResult(it)
                        .setCarId(DefaultGhosts.ID_BASE + 1).setTunePower(1).setTuneHandling(1).build()
                }).also(rg))

    private fun GameApi.save(request: SaveGameResultRequest.Builder) =
        call("save_game_result", request, SaveGameResultResponse.parser())

    private fun now(start: Int, end: Int) = clock in start until end

    private fun plate(id: Int) = CarItem.newBuilder().setCategory(ItemCategory.CAT_NAME_PLATE).setItemId(id).setAmount(1).build()

    private fun owns(car: LoadCarResponse, category: ItemCategory, id: Int) =
        car.ownedItemsList.any { it.category == category && it.itemId == id }

    @Test
    fun competitionQualifyingMainDrawResultsThenTheNext() {
        val game = server()
        val car = game.newCar()
        var rsi = game.boot()
        with(rsi.competitionSchedule) {
            assertEquals(1, competitionId)
            assertEquals(18, area)
            assertTrue(now(qualifyingPeriodStartAt, qualifyingPeriodCloseAt), "qualifying")
        }
        fun info() = game.call("load_ghost_competition_info", LoadGhostCompetitionInfoRequest.newBuilder().setCarId(car)
            .setCompetitionId(1), LoadGhostCompetitionInfoResponse.parser())
        assertEquals(0, info().periodId)
        assertFalse(info().qualified)
        // Qualifying races the area's default crown holder (the game drives it).
        val target = game.get("/resource/ghost_competition_target?competition_id=1&period_id=0", GhostCompetitionTarget.parser())
        assertEquals(ghosts.crown(18)!!.carId, target.ghostCar.car.carId)
        assertTrue(target.ghostCar.nonhuman)
        // (The game refuses a target without a last play date.)
        assertTrue(target.ghostCar.car.lastPlayedAt in clock - 8 * Wm6rEvents.DAY until clock)

        // Qualifying played (the game gives the qualifying plate itself, in earned_items) -> the main draw.
        game.save(ghostPlay(car, GhostSelectionMethod.GHOST_COMPETITION, 1500) {
            it.setCompetitionId(1).setPeriodId(0).setBrakingPoint(7)
        }.addEarnedItems(plate(230)))
        assertTrue(owns(game.loadCar(car), ItemCategory.CAT_NAME_PLATE, 230))
        assertEquals(1500, info().result)
        assertEquals(listOf(1500), info().topResultsList)
        assertEquals(7, info().brakingPoint)
        rsi = game.boot()
        assertTrue(now(rsi.competitionSchedule.competitionStartAt, rsi.competitionSchedule.competitionCloseAt), "main draw")
        assertEquals(1, info().periodId)
        assertTrue(info().qualified)
        // Its first period races the qualifying's best: this car (no trail: the game drives it).
        val main = game.get("/resource/ghost_competition_target?competition_id=1&period_id=1", GhostCompetitionTarget.parser())
        assertEquals(car, main.ghostCar.car.carId)

        for (period in 1..Wm6rEvents.MAIN_PERIODS) {
            assertEquals(period, info().periodId)
            game.save(ghostPlay(car, GhostSelectionMethod.GHOST_COMPETITION, 1000 + period) {
                it.setCompetitionId(1).setPeriodId(period)
            })
            rsi = game.boot()
        }
        // The main draw's end: results (closed until the end), its plates to the car.
        with(rsi.competitionSchedule) { assertTrue(clock in competitionCloseAt until competitionEndAt, "results") }
        assertEquals(1, rsi.latestCompetitionId)
        assertTrue(info().closed)
        val loaded = game.loadCar(car)
        assertTrue(owns(loaded, ItemCategory.CAT_NAME_PLATE, 234) && owns(loaded, ItemCategory.CAT_NAME_PLATE, 235))
        // Still the results until a card has been read; then the next competition.
        assertEquals(1, game.boot().competitionSchedule.competitionId)
        game.loadUser()
        rsi = server().boot()
        assertEquals(2, rsi.competitionSchedule.competitionId)
        assertEquals(3, rsi.competitionSchedule.area)
        assertTrue(now(rsi.competitionSchedule.qualifyingPeriodStartAt, rsi.competitionSchedule.qualifyingPeriodCloseAt))
    }

    @Test
    fun expeditionOpensAtFiftyWinsAndMovesOnWithItsLastGoal() {
        val game = server()
        val car = game.newCar(level = 4)
        assertTrue(game.loadUser().ghostExpeditionLocked)
        // 50 ghost battle wins (the sum of the regions' scores): the expedition opens.
        game.save(ghostPlay(car, GhostSelectionMethod.GHOST_SELECT_BY_PLACE, 100) { it.addAllRgRegionMapScore(listOf(30, 20)) })
        assertFalse(game.loadUser().ghostExpeditionLocked)
        assertEquals(50, game.loadCar(car).rgScore)

        var rsi = game.boot()
        with(rsi.expeditionSchedule) {
            assertEquals(1, ghostExpeditionId)
            assertEquals("AUS", opponentCountry)
            assertTrue(now(startAt, endAt))
        }
        val targets = game.call("load_ghost_expedition_targets", LoadGhostExpeditionTargetsRequest.newBuilder()
            .setGhostExpeditionId(1).setCarId(car).setPath(20), LoadGhostExpeditionTargetsResponse.parser())
        assertEquals(10, targets.candidatesCount)
        assertTrue(targets.candidatesList.all {
            it.nonhuman && it.type == GhostType.GHOST_REGION && it.car.country == "AUS" && it.car.ghostLevel == 4 &&
                it.area == 4 && it.car.lastPlayedAt > 0 && it.car.lastPlayedPlace.placeId == Wm6rServer.PLACE_ID
        })
        assertTrue(targets.wantedCarsList.all { it.ghost.car.lastPlayedAt > 0 })
        assertEquals(3, targets.wantedCarsCount)
        val wanted = targets.getWantedCars(0).wantedId

        // The game's totals after a race; the board's prizes; a wanted car beaten.
        game.save(ghostPlay(car, GhostSelectionMethod.GHOST_EXPEDITION, 100) {
            it.setExpeditionResult(SaveGameResultRequest.GhostBattleResult.GhostExpeditionResult.newBuilder()
                .setGhostExpeditionId(1).setSugorokuPoint(12).setEarnedScore(5).setScore(30).setWantedId(wanted)
                .addEarnedItems(UserItem.newBuilder().setCategory(ItemCategory.CAT_NAME_PLATE).setItemId(195))
                .addEarnedItems(UserItem.newBuilder().setCategory(ItemCategory.CAT_CONSUMPTION_ITEM).setItemId(1)))
        })
        val info = game.call("load_ghost_expedition_info", LoadGhostExpeditionInfoRequest.newBuilder()
            .setGhostExpeditionId(1).setCarId(car), LoadGhostExpeditionInfoResponse.parser())
        assertEquals(12, info.sugorokuPoint)
        assertEquals(30, info.score)
        assertEquals(30, info.localScore)
        assertTrue(owns(game.loadCar(car), ItemCategory.CAT_NAME_PLATE, 195))
        assertEquals(30, game.loadCar(car).rgExpeditionScore)
        val again = game.call("load_ghost_expedition_targets", LoadGhostExpeditionTargetsRequest.newBuilder()
            .setGhostExpeditionId(1).setCarId(car).setPath(20), LoadGhostExpeditionTargetsResponse.parser())
        assertTrue(again.wantedCarsList.none { it.wantedId == wanted })
        assertEquals(2, again.wantedCarsCount)
        // Not done until the last goal's meter.
        with(game.boot().expeditionSchedule) { assertTrue(ghostExpeditionId == 1 && now(startAt, endAt)) }
        game.save(ghostPlay(car, GhostSelectionMethod.GHOST_EXPEDITION, 100) {
            it.setExpeditionResult(SaveGameResultRequest.GhostBattleResult.GhostExpeditionResult.newBuilder()
                .setGhostExpeditionId(1).setSugorokuPoint(140).setScore(200)
                .addEarnedItems(UserItem.newBuilder().setCategory(ItemCategory.CAT_METER).setItemId(24)))
        })
        rsi = game.boot()
        with(rsi.expeditionSchedule) { assertTrue(clock in endAt until aftereventEndAt, "after-event") }
        game.loadUser()
        rsi = server().boot()
        assertEquals(2, rsi.expeditionSchedule.ghostExpeditionId)
        assertEquals("CHN", rsi.expeditionSchedule.opponentCountry)
        assertTrue(now(rsi.expeditionSchedule.startAt, rsi.expeditionSchedule.endAt))
        assertTrue(rsi.expeditionEventWasHeld)
    }

    @Test
    fun koshienRoundsPrizesWithTheCar() {
        val game = server()
        val car = game.newCar(level = 11)
        var rsi = game.boot()
        with(rsi.koshienInfo) {
            assertTrue(qualified && reception && isKoshienShop)
            assertEquals(1, koshienSchedule.koshienId)
            assertTrue(now(koshienSchedule.qualifyingFirstPeriodStartAt, koshienSchedule.qualifyingFirstPeriodCloseAt))
            assertEquals(265, koshienPrize.firstParticipationPrize.itemId)
            assertEquals(43, koshienPrize.winnerPrize.itemId)
            assertEquals("1回甲子園激闘の地", koshienPrize.aftereventSpecialTitle)
        }
        assertEquals(GhostKoshienParticipantState.KOSHIEN_NOT_PARTICIPATED, game.loadUser().koshienUserState)
        val states = listOf(GhostKoshienParticipantState.KOSHIEN_FIRST_QUALIFIED, GhostKoshienParticipantState.KOSHIEN_SECOND_QUALIFIED,
            GhostKoshienParticipantState.KOSHIEN_REGION_PARTICIPATED, GhostKoshienParticipantState.KOSHIEN_PARTICIPATED)
        for (round in 0..3) {
            val info = game.call("load_ghost_koshien_info", LoadGhostKoshienInfoRequest.newBuilder().setCarId(car)
                .setKoshienId(1).setPlaceId(Wm6rServer.PLACE_ID), LoadGhostKoshienInfoResponse.parser())
            assertFalse(info.closed)
            val schedule = rsi.koshienInfo.koshienSchedule
            assertEquals(listOf(schedule.qualifyingFirstPeriodStartAt, schedule.qualifyingSecondPeriodStartAt,
                schedule.regionFinalStartAt, schedule.koshienStartAt)[round], info.koshienPeriodId)
            val target = game.get("/resource/ghost_koshien_target?koshien_id=1&round_id=$round&koshien_period_id=${info.koshienPeriodId}",
                GhostKoshienTarget.parser())
            assertTrue(target.ghostCar.nonhuman)
            assertEquals(info.koshienPeriodId, target.koshienPeriodId)
            // The round's two other shops: in the ranking (the title screen's names), the target's one of them.
            val ranking = game.call("load_ghost_koshien_ranking", LoadGhostKoshienRankingRequest.newBuilder().setCarId(car)
                .setKoshienId(1).setPlaceId(Wm6rServer.PLACE_ID).setRoundId(round), LoadGhostKoshienRankingResponse.parser())
            val rivals = ranking.rankingEntriesList.filter { it.placeId != Wm6rServer.PLACE_ID }
            assertEquals(2, rivals.map { it.placeId }.toSet().size)
            assertTrue(rivals.all { it.shopName == "P${it.regionId} 店" && it.regionId != Wm6rServer.REGION_ID })
            assertEquals(rivals[0].placeId, target.participantShop.placeId)
            game.save(ghostPlay(car, GhostSelectionMethod.GHOST_KOSHIEN, 300 + round) {
                it.setKoshienId(1).setKoshienPeriodId(info.koshienPeriodId)
            })
            assertEquals(states[round], game.loadUser().koshienUserState)
            rsi = game.boot()
        }
        // After the national final: the after-event, the prizes with the car until the game has merged them.
        with(rsi.koshienInfo.koshienSchedule) { assertTrue(now(aftereventStartAt, aftereventEndAt)) }
        assertEquals(GhostKoshienParticipantState.KOSHIEN_WON, game.loadUser().koshienUserState)
        val prizes = game.loadCar(car).koshienPrizeList.map { it.itemId }
        assertEquals(listOf(265, 266, 267, 268, 43), prizes)
        game.save(ghostPlay(car, GhostSelectionMethod.GHOST_SELECT_BY_PLACE, 1)
            .addAllEarnedItems(game.loadCar(car).koshienPrizeList))
        assertEquals(emptyList(), game.loadCar(car).koshienPrizeList)
        game.loadUser()
        rsi = server().boot()
        assertEquals(2, rsi.koshienInfo.koshienSchedule.koshienId)
        assertEquals(1, rsi.previousKoshienId)
        assertTrue(now(rsi.koshienInfo.koshienSchedule.qualifyingFirstPeriodStartAt, rsi.koshienInfo.koshienSchedule.qualifyingFirstPeriodCloseAt))
    }

    @Test
    fun bingoNumbersLinesPrizesAndANewCard() {
        val game = server()
        val car = game.newCar()
        val rsi = game.boot()
        val card = rsi.bingoNumbersList
        assertEquals(25, card.size)
        assertEquals(25, card.toSet().size)
        assertEquals(listOf(1, 2, 3), rsi.bingoPrizeList.map { it.bingoPatterns })
        fun drawn() = game.call("load_ghost_battle_info", LoadGhostBattleInfoRequest.newBuilder().setCarId(car),
            LoadGhostBattleInfoResponse.parser()).acquiredBingoNumbersList
        fun draw(vararg numbers: Int) = game.save(ghostPlay(car, GhostSelectionMethod.GHOST_BINGO_CHALLENGE,
            *IntArray(numbers.size) { 100 }) { rg ->
            for ((i, n) in numbers.withIndex()) rg.setOpponents(i, rg.getOpponents(i).toBuilder().setBingoNumber(n))
        })
        // The first row: a line, its prize to the car.
        draw(card[0], card[1], card[2])
        draw(card[3], card[4], card[3])
        assertEquals(card.take(5), drawn())
        assertTrue(owns(game.loadCar(car), ItemCategory.CAT_CUSTOM_FRAME, rsi.getBingoPrize(0).itemId))
        assertEquals(2, game.loadUser().bingoPlayedCount)
        // Two more rows: three lines, the card is cleared -> a new card at the next start.
        draw(*IntArray(10) { card[5 + it] })
        assertTrue(owns(game.loadCar(car), ItemCategory.CAT_CUSTOM_FRAME, rsi.getBingoPrize(2).itemId))
        val second = server()
        assertNotEquals(card, second.boot().bingoNumbersList)
        assertEquals(emptyList(), second.call("load_ghost_battle_info", LoadGhostBattleInfoRequest.newBuilder().setCarId(car),
            LoadGhostBattleInfoResponse.parser()).acquiredBingoNumbersList)
    }

    @Test
    fun crownsAreTheDefaultHoldersUntilACarTakesOne() {
        val game = server()
        val car = game.newCar()
        val crowns = game.get("/resource/crown_list", CrownList.parser()).crownsList
        assertEquals(DefaultGhosts.CROWN_AREAS, crowns.map { it.area })
        assertEquals(ghosts.crown(4)!!.carId, crowns.first { it.area == 4 }.car.carId)
        // Path 20 is the Wangan's.
        game.save(ghostPlay(car, GhostSelectionMethod.GHOST_SELECT_CROWN_MATCH, 100) { it.setAcquireCrown(true) })
        val taken = server().get("/resource/crown_list", CrownList.parser()).crownsList.first { it.area == 4 }
        assertEquals(car, taken.carId)
        assertEquals("ME", taken.car.name)
    }

    @Test
    fun aCarsTrailIsTheKoshiensAndTheCompetitionsTarget() {
        val game = server()
        val car = game.newCar()
        game.boot()
        // A ghost battle's trail in the koshien's area (C1, path 0) and in the competition's (Hiroshima, path 56).
        for ((area, ramp, path) in listOf(Triple(0, 0, 0), Triple(18, 37, 56))) {
            game.call("register_ghost_trail", RegisterGhostTrailRequest.newBuilder().setGhostSessionId(1)
                .setGhost(GhostCar.newBuilder().setCar(Car.newBuilder().setCarId(car).fillRequired()).setArea(area)
                    .setRamp(ramp).setPath(path)).setTrail(ByteString.copyFromUtf8("trail")),
                dev.wm6rport.proto.wm.RegisterGhostTrailResponse.parser())
        }
        val koshien = game.get("/resource/ghost_koshien_target?koshien_id=1&round_id=0&koshien_period_id=1", GhostKoshienTarget.parser())
        assertFalse(koshien.ghostCar.nonhuman)
        assertEquals(car, koshien.ghostCar.car.carId)
        assertEquals(Wm6rServer.PLACE_ID, koshien.participantShop.placeId)
        // The game asks for it by car and trail id only.
        val trail = game.get("/resource/ghost_trail?car_id=$car&trail_id=${koshien.trailId}", dev.wm6rport.proto.wm.GhostTrail.parser())
        assertEquals(0, trail.area)
        val competition = game.get("/resource/ghost_competition_target?competition_id=1&period_id=0", GhostCompetitionTarget.parser())
        assertFalse(competition.ghostCar.nonhuman)
        assertEquals(56, competition.ghostCar.path)
        assertEquals(Wm6rEvents.trailId(car, 18), competition.trailId)
    }

    /** work/ (not in the repo): skipped without the user's game. */
    @Test
    fun theUsersGameData() {
        val game = File("../../work/wm6r/game")
        assumeTrue(File(game, "data_jp/menu/Zenichi/ZenichiConfig.lua").exists(), "no game in $game")
        val data = EventData.load(game)
        assertEquals(listOf(18, 3, 13, 1), data.competitions.map { it.area })
        assertEquals((230..235).toList(), data.competitions[0].plates)
        assertTrue(data.competitions.all { it.plates.size == 6 })
        assertEquals(listOf(listOf(23, 24), listOf(27, 28), listOf(35, 36), listOf(37, 38), listOf(39, 40)), data.expeditionMeters)
        assertEquals((265..276).toList(), data.koshienPlates)
        assertEquals((43..48).toList(), data.koshienMeters)
        assertEquals(12, data.koshienTitles.size)
        assertTrue(data.koshienTitles.all { "甲子園激闘の地" in it })
        assertEquals(183, data.customFrames.size)
        assertEquals(47, data.prefectures.size)
        assertEquals("兵庫 未来研究所出張所", data.shopName(28))
    }

    // ---- a server on a calendar (a custom server many phones share) ----

    private val day = Wm6rEvents.DAY
    private val hour = Wm6rEvents.HOUR

    @Test
    fun onACalendarTheStagesFollowTheClockNotThePlays() {
        val start = clock
        val game = server(Wm6rEvents.Calendar(stageDays = 7, closingDays = 2))
        val car = game.newCar()
        var rsi = game.boot()
        // Every event's round begins now, its stages a week each, play closing an hour before the next stage.
        with(rsi.competitionSchedule) {
            assertEquals(start, qualifyingPeriodStartAt)
            assertEquals(start + 7 * day - hour, qualifyingPeriodCloseAt)
            assertEquals(start + 7 * day, competitionStartAt)
            assertEquals(start + 28 * day - hour, competitionCloseAt)
            assertEquals(start + 30 * day, competitionEndAt)
        }
        with(rsi.expeditionSchedule) {
            assertEquals(start, startAt)
            assertEquals(start + 7 * day - hour, endAt)
            assertEquals(start + 9 * day, aftereventEndAt)
        }
        with(rsi.koshienInfo.koshienSchedule) {
            assertEquals(start, qualifyingFirstPeriodStartAt)
            assertEquals(start + 14 * day, regionFinalStartAt)
            assertEquals(start + 28 * day, aftereventStartAt)
            assertEquals(start + 30 * day, aftereventEndAt)
        }
        fun period() = game.call("load_ghost_competition_info", LoadGhostCompetitionInfoRequest.newBuilder().setCarId(car)
            .setCompetitionId(1), LoadGhostCompetitionInfoResponse.parser()).periodId

        // One player's qualifying does not move the others on to the main draw.
        game.save(ghostPlay(car, GhostSelectionMethod.GHOST_COMPETITION, 1500) { it.setCompetitionId(1).setPeriodId(0) })
        game.boot()
        assertEquals(0, period())
        // The week's end does, and each further week the next period; then the results, then the next competition.
        clock = start + 7 * day
        game.boot()
        assertEquals(1, period())
        clock = start + 21 * day + 5
        game.boot()
        assertEquals(3, period())
        clock = start + 28 * day
        rsi = game.boot()
        assertEquals(1, rsi.latestCompetitionId, "the results of competition 1")
        clock = start + 30 * day
        rsi = game.boot()
        assertEquals(2, rsi.competitionSchedule.competitionId)
        assertEquals(start + 30 * day, rsi.competitionSchedule.qualifyingPeriodStartAt)
        assertEquals(start + 30 * day, rsi.koshienInfo.koshienSchedule.qualifyingFirstPeriodStartAt)
        // The expedition's round (a week and its after-event) has turned over 3 times by now, a bingo card 4 times.
        assertEquals(start + 27 * day, rsi.expeditionSchedule.startAt)
    }

    @Test
    fun onACalendarAServerDownForAYearCatchesUpOnTheSameCalendar() {
        val start = clock
        val calendar = Wm6rEvents.Calendar(stageDays = 7, closingDays = 2)
        server(calendar).boot()
        clock = start + 365 * day
        val rsi = server(calendar).boot()
        // 12 rounds of 30 days have passed: round 13 (competitions take turns: 1, 2, ...) began on day 360.
        assertEquals(1, rsi.competitionSchedule.competitionId)
        assertEquals(start + 360 * day, rsi.competitionSchedule.qualifyingPeriodStartAt)
        assertTrue(now(rsi.competitionSchedule.qualifyingPeriodStartAt, rsi.competitionSchedule.qualifyingPeriodCloseAt))
    }

    @Test
    fun onACalendarTheRoundsStartIsKept() {
        val start = clock
        val calendar = Wm6rEvents.Calendar()
        server(calendar).boot()
        clock = start + 3 * day
        // A new server instance (a restart) reads the round's start back, the schedule as it was.
        val rsi = server(calendar).boot()
        assertEquals(start, rsi.competitionSchedule.qualifyingPeriodStartAt)
        assertEquals(start, rsi.koshienInfo.koshienSchedule.qualifyingFirstPeriodStartAt)
    }
}
