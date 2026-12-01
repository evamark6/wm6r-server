package dev.wm6rport.server

import com.google.protobuf.Message
import com.google.protobuf.Parser
import dev.arcadeport.server.HttpRequest
import dev.arcadeport.server.ServerLog
import dev.wm6rport.proto.wm.Car
import dev.wm6rport.proto.wm.CreateCarRequest
import dev.wm6rport.proto.wm.CreateCarResponse
import dev.wm6rport.proto.wm.ErrorCode
import com.google.protobuf.ByteString
import dev.wm6rport.proto.wm.ConsumeUserItemRequest
import dev.wm6rport.proto.wm.ConsumeUserItemResponse
import dev.wm6rport.proto.wm.GameMode
import dev.wm6rport.proto.wm.GhostCar
import dev.wm6rport.proto.wm.GhostTrail
import dev.wm6rport.proto.wm.ItemCategory
import dev.wm6rport.proto.wm.LoadCarRequest
import dev.wm6rport.proto.wm.LoadCarResponse
import dev.wm6rport.proto.wm.LoadGameHistoryRequest
import dev.wm6rport.proto.wm.LoadGameHistoryResponse
import dev.wm6rport.proto.wm.LoadTimeAttackRecordRequest
import dev.wm6rport.proto.wm.LoadTimeAttackRecordResponse
import dev.wm6rport.proto.wm.LoadUserRequest
import dev.wm6rport.proto.wm.LoadUserResponse
import dev.wm6rport.proto.wm.RegisterGhostTrailRequest
import dev.wm6rport.proto.wm.RegisterGhostTrailResponse
import dev.wm6rport.proto.wm.SaveGameResultRequest
import dev.wm6rport.proto.wm.SaveGameResultResponse
import dev.wm6rport.proto.wm.SearchCarsRequest
import dev.wm6rport.proto.wm.SearchCarsResponse
import dev.wm6rport.proto.wm.GhostSelectionMethod
import dev.wm6rport.proto.wm.GhostType
import dev.wm6rport.proto.wm.TutorialType
import dev.wm6rport.proto.wm.UpdateCarRequest
import dev.wm6rport.proto.wm.UpdateCarResponse
import dev.wm6rport.proto.wm.UserItem
import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.FieldDescriptor.JavaType
import dev.wm6rport.proto.wm.CarSetting
import dev.wm6rport.server.save.CarExtra
import dev.wm6rport.server.save.CrownHolder
import dev.wm6rport.server.save.Events
import dev.wm6rport.server.save.ExpeditionProgress
import dev.wm6rport.server.save.Player
import dev.wm6rport.server.save.TimeAttackRecord
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * The saves' flows as the game sends them: a new card (load_user, create_car, a story play), time attack records,
 * car tickets, deleting a car, ghost trails; each read back through a new server instance (from disk).
 */
class SavesTest {
    private val dir = Files.createTempDirectory("wm6r-saves").toFile()

    private fun server() = GameApi(ServerLog { _, _ -> }).apply {
        val saved = Wm6rSaves(dir, ServerLog { _, _ -> })
        saves(saved)
        ghostBattles(saved)
    }

    private fun <R : Message> GameApi.call(name: String, request: Message.Builder, parser: Parser<R>): R =
        parser.parseFrom(answer(HttpRequest("POST", "/method/$name", emptyMap(), request.fillRequired().build().toByteArray()))!!.body)

    private val card = LoadUserRequest.newBuilder().setCardChipId(CHIP).setAccessCode(CODE).setRomVersion(30503).setMaxCars(5)

    /** The server's log never holds the card's data (requests are logged in short). */
    @Test
    fun logLinesLeaveOutTheCard() {
        val line = CreateCarRequest.newBuilder().setCardChipId(CHIP).setAccessCode(CODE)
            .setCar(Car.newBuilder().setName("TEST").fillRequired()).setTimestamp(1).fillRequired().build().summary(2000)
        assertTrue(CHIP !in line && CODE !in line && "access_code" !in line, line)
        assertTrue("TEST" in line, line)
    }

    @Test
    fun newCardStoryPlayAndRestart() {
        val first = server()
        val fresh = first.call("load_user", card, LoadUserResponse.parser())
        assertEquals(0, fresh.numOfOwnedCars)
        assertEquals(0, fresh.userId)

        val car = Car.newBuilder().setName("TEST").setManufacturer(2).setModel(8).setVisualModel(8).fillRequired()
        val created = first.call("create_car", CreateCarRequest.newBuilder().setCardChipId(CHIP).setAccessCode(CODE)
            .setCar(car).setTransmission(true).setTimestamp(1_800_000_000), CreateCarResponse.parser())
        assertEquals(ErrorCode.ERR_SUCCESS, created.error)

        val story = SaveGameResultRequest.StoryResult.newBuilder().setStPlayCount(1).setStPlayedStory(1)
            .setTuningPoint(3).setStClearBits(1).setStClearDivCount(0).setStClearCount(1).setStConsecutiveWins(1)
        val saved = first.call("save_game_result", SaveGameResultRequest.newBuilder().setCarId(created.carId)
            .setGameMode(GameMode.MODE_STORY).setPlayedAt(1_800_000_600).setPlayCount(1).setRetired(false).setTimeup(false)
            .setCar(car.clone().setCarId(created.carId).setUserId(created.userId).setTunePower(1))
            .setOdometer(12).setStResult(story).addConfirmedTutorials(TutorialType.TUTORIAL_ID_STORY),
            SaveGameResultResponse.parser())
        assertEquals(ErrorCode.ERR_SUCCESS, saved.error)

        // A new server reads the saves from disk.
        val second = server()
        val user = second.call("load_user", card, LoadUserResponse.parser())
        assertEquals(created.userId, user.userId)
        assertEquals(1, user.numOfOwnedCars)
        assertEquals("TEST", user.getCars(0).name)
        assertEquals(1, user.getCars(0).tunePower)
        assertEquals(true, user.getTutorials(TutorialType.TUTORIAL_ID_STORY.number))
        val loaded = second.call("load_car", LoadCarRequest.newBuilder().setCarId(created.carId), LoadCarResponse.parser())
        assertEquals(ErrorCode.ERR_SUCCESS, loaded.error)
        assertEquals(1, loaded.stClearCount)
        assertEquals(1, loaded.stConsecutiveWinsMax)
        assertEquals(3, loaded.tuningPoint)
        assertEquals(12, loaded.odometer)
        assertEquals(true, loaded.setting.transmission)
        assertEquals(1_800_000_600, loaded.car.lastPlayedAt)
    }

    private fun GameApi.get(path: String): ByteArray =
        answer(HttpRequest("GET", path, emptyMap(), ByteArray(0)))!!.body

    private val testCar = Car.newBuilder().setName("TEST").setManufacturer(2).setModel(8).setVisualModel(8)
        .setTunePower(10).setTuneHandling(10).fillRequired()

    private fun GameApi.newCar(itemId: Int = 0, replacing: Int = 0): CreateCarResponse =
        call("create_car", CreateCarRequest.newBuilder().setCardChipId(CHIP).setAccessCode(CODE).setCar(testCar)
            .setTransmission(true).setTimestamp(1_800_000_000).setUserItemId(itemId).setDeletedCarId(replacing),
            CreateCarResponse.parser())

    private fun play(carId: Int, mode: GameMode) = SaveGameResultRequest.newBuilder().setCarId(carId).setGameMode(mode)
        .setPlayedAt(1_800_000_600).setPlayCount(1).setRetired(false).setTimeup(false)

    private fun timeAttack(time: Int) = SaveGameResultRequest.TimeAttackResult.newBuilder().setTime(time).setCourse(5)
        .setIsMorning(false).setSection1Time(time / 4).setSection2Time(time / 4).setSection3Time(time / 4)
        .setSection4Time(time - 3 * (time / 4))

    /** The title stock as the game sends it after a play (its whole stock; none in a mode without titles). */
    @Test
    fun theTitleStockIsWhatTheGameKeeps() {
        val game = server()
        val car = game.newCar()
        fun titles() = game.call("load_car", LoadCarRequest.newBuilder().setCarId(car.carId), LoadCarResponse.parser()).earnedTitlesList
        // a story race (as recorded on the phone: the one title it earned)
        game.call("save_game_result", play(car.carId, GameMode.MODE_STORY).addPreservedTitles("称号Ａ"), SaveGameResultResponse.parser())
        assertEquals(listOf("称号Ａ"), titles())
        game.call("save_game_result", play(car.carId, GameMode.MODE_TIME_ATTACK), SaveGameResultResponse.parser())
        assertEquals(listOf("称号Ａ"), titles())
        game.call("save_game_result", play(car.carId, GameMode.MODE_STORY).addAllPreservedTitles(listOf("称号Ｂ", "称号Ａ")),
            SaveGameResultResponse.parser())
        assertEquals(listOf("称号Ｂ", "称号Ａ"), titles())
    }

    @Test
    fun timeAttackKeepsTheBestRun() {
        val game = server()
        val car = game.newCar()
        for (time in listOf(200_000, 190_000, 210_000)) {
            game.call("save_game_result", play(car.carId, GameMode.MODE_TIME_ATTACK).setTaResult(timeAttack(time)),
                SaveGameResultResponse.parser())
        }
        // A run that ran out of time is not a record.
        game.call("save_game_result", play(car.carId, GameMode.MODE_TIME_ATTACK).setTimeup(true)
            .setTaResult(timeAttack(100_000)), SaveGameResultResponse.parser())

        val second = server()
        val record = second.call("load_time_attack_record", LoadTimeAttackRecordRequest.newBuilder().setCarId(car.carId)
            .setModel(8).setCourse(5), LoadTimeAttackRecordResponse.parser())
        assertEquals(190_000, record.personalBestTime)
        assertEquals(47_500, record.pbSection1Time)
        assertEquals(listOf(190_000), record.wholeRankingList)
        assertEquals(listOf(190_000), record.modelRankingList)
        val other = second.call("load_time_attack_record", LoadTimeAttackRecordRequest.newBuilder().setCarId(car.carId)
            .setModel(8).setCourse(6), LoadTimeAttackRecordResponse.parser())
        assertEquals(false, other.hasPersonalBestTime())
        val history = second.call("load_game_history", LoadGameHistoryRequest.newBuilder().setCarId(car.carId),
            LoadGameHistoryResponse.parser())
        assertEquals(1, history.taRecordsCount)
        assertEquals(190_000, history.getTaRecords(0).time)
        assertEquals(1, history.getTaRecords(0).wholeRank)
        assertEquals(1, history.getTaRecords(0).wholeParticipants)
    }

    @Test
    fun carTicketsAreKeptUntilUsed() {
        val game = server()
        val car = game.newCar()
        val ticket = UserItem.newBuilder().setCategory(ItemCategory.CAT_CAR_TICKET).setItemId(10)
        val consumable = UserItem.newBuilder().setCategory(ItemCategory.CAT_CONSUMPTION_ITEM).setItemId(1)
        val saved = game.call("save_game_result", play(car.carId, GameMode.MODE_STORY).addEarnedUserItems(ticket)
            .addEarnedUserItems(consumable), SaveGameResultResponse.parser())
        assertEquals(1, saved.availableTicketsCount)

        val second = server()
        val user = second.call("load_user", card, LoadUserResponse.parser())
        assertEquals(1, user.unusedCarTicketsCount)
        val held = user.getUnusedCarTickets(0)
        assertEquals(10, held.itemId)
        assertNotEquals(0, held.userItemId)
        // A new car on the ticket uses it.
        second.newCar(itemId = held.userItemId)
        assertEquals(0, server().call("load_user", card, LoadUserResponse.parser()).unusedCarTicketsCount)
        // The consumable goes when the game consumes it.
        val third = server()
        val consumableId = held.userItemId + 1
        third.call("consume_user_item", ConsumeUserItemRequest.newBuilder().setUserId(car.userId).setCarId(car.carId)
            .setUserItemId(consumableId), ConsumeUserItemResponse.parser())
        val left = File(dir, "players/${car.userId}.pb").readBytes()
        assertEquals(0, dev.wm6rport.server.save.Player.parseFrom(left).itemsCount)
    }

    @Test
    fun replacingACarDeletesItWithItsRecords() {
        val game = server()
        val old = game.newCar()
        game.call("save_game_result", play(old.carId, GameMode.MODE_TIME_ATTACK).setTaResult(timeAttack(200_000)),
            SaveGameResultResponse.parser())
        game.call("update_car", UpdateCarRequest.newBuilder().setCarId(old.carId).setToBeDeleted(true)
            .setTimestamp(1_800_000_700), UpdateCarResponse.parser())
        assertEquals(true, server().call("load_user", card, LoadUserResponse.parser()).getCarStates(0).toBeDeleted)

        val replacement = server().newCar(replacing = old.carId)
        val user = server().call("load_user", card, LoadUserResponse.parser())
        assertEquals(1, user.numOfOwnedCars)
        assertEquals(replacement.carId, user.getCars(0).carId)
        val ranking = server().call("load_time_attack_record", LoadTimeAttackRecordRequest.newBuilder()
            .setCarId(replacement.carId).setModel(8).setCourse(5), LoadTimeAttackRecordResponse.parser())
        assertEquals(0, ranking.wholeRankingCount)
    }

    @Test
    fun ghostBattleTrailIsKept() {
        val game = server()
        val car = game.newCar()
        val rg = SaveGameResultRequest.GhostBattleResult.newBuilder().setPath(3).setIsMorning(false)
            .setRgPlayCount(1).addRgRegionMapScore(1).addRgRegionMapScore(2).setStampSheetCount5(1).addStampSheet6(5)
            .fillRequired()
        val saved = game.call("save_game_result", play(car.carId, GameMode.MODE_GHOST_BATTLE).setRgResult(rg),
            SaveGameResultResponse.parser())
        assertNotEquals(0L, saved.ghostSessionId)
        val trail = ByteString.copyFrom(ByteArray(3000) { it.toByte() })
        game.call("register_ghost_trail", RegisterGhostTrailRequest.newBuilder().setGhostSessionId(saved.ghostSessionId)
            .setGhost(GhostCar.newBuilder().setCar(testCar.clone().setCarId(car.carId)).setArea(4).setRamp(1).setPath(3))
            .setTrail(trail), RegisterGhostTrailResponse.parser())

        val second = server()
        val got = GhostTrail.parseFrom(second.get("/resource/ghost_trail?car_id=${car.carId}&area=4"))
        assertEquals(trail, got.trail)
        assertEquals(3, got.path)
        assertTrue(second.get("/resource/ghost_trail?car_id=${car.carId}&area=5").isEmpty())
        val history = second.call("load_game_history", LoadGameHistoryRequest.newBuilder().setCarId(car.carId),
            LoadGameHistoryResponse.parser())
        assertEquals(1, history.ghostBattleCount)
        assertEquals(3, history.ghostBattleWinCount)
        assertEquals(listOf(5), history.stampSheet8List)
    }

    @Test
    fun ghostBattleFindsOpponents() {
        val game = server()
        val car = game.newCar()
        val search = SearchCarsRequest.newBuilder().setCarId(car.carId)
            .setSelectionMethod(GhostSelectionMethod.GHOST_SELECT_BY_PLACE).setArea(8).setPlaceId("JPN0123")
        // The player's own car, driven by the game, from Nagoya's one ramp and path.
        val first = game.call("search_cars", search, SearchCarsResponse.parser())
        assertEquals(1, first.ghostsCount)
        assertEquals(true, first.getGhosts(0).nonhuman)
        assertEquals(GhostType.GHOST_DEFAULT, first.getGhosts(0).type)
        assertEquals(25, first.ramp)
        assertEquals(49, first.path)
        assertNotEquals(0, first.getGhosts(0).car.regionId)
        // With a trail in that area, it races the trail, on the trail's path.
        game.call("register_ghost_trail", RegisterGhostTrailRequest.newBuilder().setGhostSessionId(1)
            .setGhost(GhostCar.newBuilder().setCar(testCar.clone().setCarId(car.carId)).setArea(8).setRamp(25).setPath(49))
            .setTrail(ByteString.copyFrom(ByteArray(10))), RegisterGhostTrailResponse.parser())
        val second = server().call("search_cars", search, SearchCarsResponse.parser())
        assertEquals(false, second.getGhosts(0).nonhuman)
        assertEquals(GhostType.GHOST_NORMAL, second.getGhosts(0).type)
        assertNotEquals(0L, second.getGhosts(0).trailId)
        // A manufacturer with no cars here: the cars there are.
        val other = game.call("search_cars", search.clone().setSelectManufacturer(5), SearchCarsResponse.parser())
        assertEquals(1, other.ghostsCount)
    }

    /**
     * Saves from before car ids started above Wm6rSaves.FIRST_CAR_ID (cars 1 and 2): every car id moved (the cars, their
     * settings, time attack records and extras, an expedition's opponents, a crown's holder, a ghost trail and its
     * file), every other number kept (a default ghost raced, a wanted car's id); a second opening changes nothing; a
     * new car comes after the moved ones, the first car of new saves after FIRST_CAR_ID.
     */
    @Test
    fun oldCarIdsMoveClearOfTheGamesDefaultGhosts() {
        val first = Wm6rSaves.FIRST_CAR_ID
        val raced = DefaultGhosts.ID_BASE + 5
        fun car(id: Int) = LoadCarResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
            .setCar(testCar.clone().setCarId(id).setUserId(3)).setSetting(CarSetting.newBuilder().setCarId(id).fillRequired())
            .fillRequired().build()
        File(dir, "players").mkdirs()
        File(dir, "ghosts").mkdirs()
        File(dir, "players/3.pb").writeBytes(Player.newBuilder().setUserId(3).setChipId(CHIP).setAccessCode(CODE)
            .addCars(car(1)).addCars(car(2))
            .addTimeAttack(TimeAttackRecord.newBuilder().setCarId(1).setCourse(5).fillRequired())
            .addCarExtras(CarExtra.newBuilder().setCarId(2).setExpedition(ExpeditionProgress.newBuilder().setSerial(1)
                .addAftereventCars(2).addAftereventCars(raced).fillRequired()))
            .build().toByteArray())
        File(dir, Wm6rEvents.FILE).writeBytes(Events.newBuilder()
            .addCrowns(CrownHolder.newBuilder().setArea(4).setCar(testCar.clone().setCarId(2)).setAcquiredAt(1))
            .addCrowns(CrownHolder.newBuilder().setArea(5).setCar(testCar.clone().setCarId(DefaultGhosts.ID_BASE + 905))
                .setAcquiredAt(1))
            .addBeatenWanted(11).build().toByteArray())
        File(dir, "ghosts/1-4.pb").writeBytes(GhostTrail.newBuilder().setCarId(1).setArea(4).setRamp(1).setPath(3)
            .setPlayedAt(1).setTrail(ByteString.copyFrom(byteArrayOf(1, 2, 3))).build().toByteArray())

        val game = server()
        assertEquals(listOf(first + 1, first + 2), game.call("load_user", card, LoadUserResponse.parser()).carsList.map { it.carId })
        assertEquals(first + 1, game.call("load_car", LoadCarRequest.newBuilder().setCarId(first + 1), LoadCarResponse.parser())
            .setting.carId)
        val trail = GhostTrail.parseFrom(game.get("/resource/ghost_trail?car_id=${first + 1}&area=4"))
        assertEquals(listOf(first + 1, 3), listOf(trail.carId, trail.trail.size()))
        assertFalse(File(dir, "ghosts/1-4.pb").exists())
        val player = Player.parseFrom(File(dir, "players/3.pb").readBytes())
        assertEquals(first + 1, player.getTimeAttack(0).carId)
        assertEquals(first + 2, player.getCarExtras(0).carId)
        assertEquals(listOf(first + 2, raced), player.getCarExtras(0).expedition.aftereventCarsList)
        val events = Events.parseFrom(File(dir, Wm6rEvents.FILE).readBytes())
        assertEquals(listOf(first + 2, DefaultGhosts.ID_BASE + 905), events.crownsList.map { it.car.carId })
        assertEquals(listOf(11), events.beatenWantedList)

        val files = listOf("players/3.pb", Wm6rEvents.FILE, "ghosts/${first + 1}-4.pb").map { File(dir, it) }
        val before = files.map { it.readBytes().toList() }
        server()
        assertEquals(before, files.map { it.readBytes().toList() })
        assertEquals(first + 3, game.newCar().carId)
        assertEquals(first + 1, Wm6rSaves(Files.createTempDirectory("wm6r-new").toFile(), ServerLog { _, _ -> }).newCarId())
    }

    /**
     * The fields the car id move changes (Wm6rSaves.CAR_ID_FIELDS) are every field named for cars in the messages the
     * saves keep (players, the events' state, ghost trails; Events.beaten_wanted holds the wanted cars' own ids).
     */
    @Test
    fun theMovedFieldsAreEveryCarIdTheSavesKeep() {
        val seen = mutableSetOf<String>()
        val found = mutableSetOf<String>()
        fun walk(message: Descriptor) {
            if (!seen.add(message.fullName)) return
            for (field in message.fields) {
                if (field.javaType == JavaType.MESSAGE) walk(field.messageType)
                else if (field.javaType in setOf(JavaType.INT, JavaType.LONG) && CAR_NAME.containsMatchIn(field.name) &&
                    !field.name.startsWith("num_of")) found += field.name
            }
        }
        listOf(Player.getDescriptor(), Events.getDescriptor(), GhostTrail.getDescriptor()).forEach(::walk)
        assertEquals(Wm6rSaves.CAR_ID_FIELDS, found)
    }

    @Test
    fun everyCarHasTheShopsRegionAndCountry() {
        // A save from before cars were placed: the game's create_car sends no country (the car's plate then read FRA
        // once it came back from load_user) and may send region 0.
        val old = LoadCarResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
            .setCar(testCar.clone().setCarId(7).setUserId(3).setRegionId(0).clearCountry()).fillRequired().build()
        File(dir, "players").mkdirs()
        File(dir, "players/3.pb").writeBytes(Player.newBuilder().setUserId(3).setChipId(CHIP).setAccessCode(CODE)
            .addCars(old).build().toByteArray())
        val game = server()
        val user = game.call("load_user", card, LoadUserResponse.parser())
        assertEquals(Wm6rServer.COUNTRY, user.getCars(0).country)
        assertEquals(Wm6rServer.REGION_ID, user.getCars(0).regionId)
        assertEquals(Wm6rServer.COUNTRY, game.call("load_car", LoadCarRequest.newBuilder().setCarId(user.getCars(0).carId),
            LoadCarResponse.parser()).car.country)
        // A new car, as the game sends it (without a country), read back from disk.
        val created = game.newCar()
        val loaded = server().call("load_car", LoadCarRequest.newBuilder().setCarId(created.carId), LoadCarResponse.parser())
        assertEquals(Wm6rServer.COUNTRY, loaded.car.country)
        assertEquals(Wm6rServer.REGION_ID, loaded.car.regionId)
        // A car that has a country keeps it.
        val foreign = game.call("create_car", CreateCarRequest.newBuilder().setCardChipId(CHIP).setAccessCode(CODE)
            .setCar(testCar.clone().setCountry("HKG")).setTransmission(true).setTimestamp(1_800_000_000),
            CreateCarResponse.parser())
        assertEquals("HKG", server().call("load_car", LoadCarRequest.newBuilder().setCarId(foreign.carId),
            LoadCarResponse.parser()).car.country)
    }

    private companion object {
        /** A field name about cars (car_id, *_cars), not cards (card_region_code). */
        val CAR_NAME = Regex("car(?!d)")
        // Made up (a card's chip id: 32 hex digits; its access code: 20 digits).
        const val CHIP = "0123456789ABCDEF0123456789ABCDEF"
        const val CODE = "12345678901234567890"
    }
}
