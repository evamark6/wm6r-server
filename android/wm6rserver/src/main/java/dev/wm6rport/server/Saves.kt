package dev.wm6rport.server

import com.google.protobuf.ByteString
import dev.arcadeport.server.HttpRequest
import dev.wm6rport.proto.wm.Car
import dev.wm6rport.proto.wm.CarSetting
import dev.wm6rport.proto.wm.ConsumeUserItemRequest
import dev.wm6rport.proto.wm.ConsumeUserItemResponse
import dev.wm6rport.proto.wm.CreateCarRequest
import dev.wm6rport.proto.wm.CreateCarResponse
import dev.wm6rport.proto.wm.CreateUserRequest
import dev.wm6rport.proto.wm.CreateUserResponse
import dev.wm6rport.proto.wm.ErrorCode
import dev.wm6rport.proto.wm.GameMode
import dev.wm6rport.proto.wm.GhostTrail
import dev.wm6rport.proto.wm.ItemCategory
import dev.wm6rport.proto.wm.LoadCarRequest
import dev.wm6rport.proto.wm.LoadCarResponse
import dev.wm6rport.proto.wm.LoadDriveInformationRequest
import dev.wm6rport.proto.wm.LoadDriveInformationResponse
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
import dev.wm6rport.proto.wm.SmartphoneAppState
import dev.wm6rport.proto.wm.TransferState
import dev.wm6rport.proto.wm.TutorialType
import dev.wm6rport.proto.wm.UpdateCarRequest
import dev.wm6rport.proto.wm.UpdateCarResponse
import dev.wm6rport.proto.wm.UserItem
import dev.wm6rport.server.save.CarExtra
import dev.wm6rport.server.save.Player
import dev.wm6rport.server.save.TimeAttackRecord
import java.util.concurrent.atomic.AtomicLong

/**
 * The players' saves (docs/wm6r/w5-server.md): a Banapass card's player and cars. A new card has no player
 * (load_user: no cars, the game offers a new registration); its first car (create_car) creates it. Each car is kept
 * as load_car answers it; what the game sends after a play (save_game_result) or from the car's menus (update_car)
 * is merged in: the car, its settings, and the progress the game computed (story, versus, ghost counters).
 * Also kept:
 *  - the items the player earned (car tickets and the like) until a new car (create_car) or the game
 *    (consume_user_item) uses them;
 *  - each car's best time attack run per course, for its personal best and the rankings (this server's cars);
 *  - each car's latest ghost trail per area (register_ghost_trail, after a ghost battle), given back by
 *    /resource/ghost_trail;
 *  - a car's deletion mark, until the player creates a car in its place, which deletes it with its records and
 *    trails.
 * The online events ([events], Wm6rEvents) take their part of a card's and a car's data and of each play's result.
 * Not kept: opponents from other players.
 */
fun GameApi.saves(saves: Wm6rSaves, events: Wm6rEvents? = null) {
    val ghostSessions = AtomicLong()
    method("load_user", LoadUserRequest.parser()) { q ->
        saves.locked {
            events?.cardRead()
            loadUser(saves, q).also { response ->
                saves.byCard(q.cardChipId, q.accessCode)?.takeIf { it.carsCount > 0 }?.let { events?.loadUser(it, response) }
            }
        }
    }
    method("create_user", CreateUserRequest.parser()) { q ->
        saves.locked {
            val player = saves.byCard(q.cardChipId, q.accessCode)
                ?: saves.newPlayer(q.cardChipId, q.accessCode).also(saves::save)
            CreateUserResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS).setUserId(player.userId)
        }
    }
    method("load_drive_information", LoadDriveInformationRequest.parser()) { q ->
        saves.locked {
            LoadDriveInformationResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
                .addAllAvailableTickets(saves.byUser(q.userId)?.let(::tickets).orEmpty())
        }
    }
    method("create_car", CreateCarRequest.parser()) { q -> saves.locked { createCar(saves, q) } }
    method("load_car", LoadCarRequest.parser()) { q ->
        saves.locked {
            val player = saves.byCar(q.carId)
            player?.carsList?.find { it.car.carId == q.carId }?.toBuilder()?.also { events?.loadCar(player, it) }
                ?: LoadCarResponse.newBuilder().setError(ErrorCode.ERR_CAR_NOT_FOUND)
        }
    }
    method("update_car", UpdateCarRequest.parser()) { q ->
        saves.locked {
            val found = changeCar(saves, q.carId, extra = { extra ->
                if (q.hasToBeDeleted()) extra.toBeDeleted = q.toBeDeleted
            }) { car ->
                if (q.hasCar()) car.car = merged(car.car, q.car)
                if (q.hasSetting()) car.setting = q.setting.toBuilder().setCarId(q.carId).build()
                car.addAllOwnedItems(q.earnedItemsList)
                if (q.hasAuraMotifAutoChange()) car.auraMotifAutoChange = q.auraMotifAutoChange
                if (q.hasRgStamp()) car.rgStamp = q.rgStamp
            }
            UpdateCarResponse.newBuilder().setError(if (found) ErrorCode.ERR_SUCCESS else ErrorCode.ERR_CAR_NOT_FOUND)
        }
    }
    method("save_game_result", SaveGameResultRequest.parser()) { q ->
        saves.locked {
            saveGameResult(saves, q, events).apply {
                // A ghost battle's trail comes next (register_ghost_trail), with this session.
                if (error == ErrorCode.ERR_SUCCESS && q.gameMode == GameMode.MODE_GHOST_BATTLE) {
                    ghostSessionId = ghostSessions.incrementAndGet()
                }
            }
        }
    }
    method("consume_user_item", ConsumeUserItemRequest.parser()) { q ->
        saves.locked {
            val player = saves.byUser(q.userId)
            val used = player?.let { useItem(it.toBuilder(), q.userItemId) }
            if (used != null) saves.save(used.build())
            ConsumeUserItemResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
        }
    }
    method("load_time_attack_record", LoadTimeAttackRecordRequest.parser()) { q ->
        saves.locked { timeAttackRecord(saves, q) }
    }
    method("load_game_history", LoadGameHistoryRequest.parser()) { q -> saves.locked { gameHistory(saves, q) } }
    method("register_ghost_trail", RegisterGhostTrailRequest.parser()) { q ->
        saves.locked {
            val ghost = q.ghost
            if (saves.byCar(ghost.car.carId) != null) {
                saves.saveGhost(GhostTrail.newBuilder().setCarId(ghost.car.carId).setArea(ghost.area)
                    .setRamp(ghost.ramp).setPath(ghost.path).setPlayedAt((System.currentTimeMillis() / 1000).toInt())
                    .setPlayedPlace(shop()).setTrail(q.trail).build())
            }
            RegisterGhostTrailResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
        }
    }
    resource("ghost_trail") { request -> saves.locked { ghostTrail(saves, request) } }
}

/** The game's names for its car tickets: what load_user and the ticket lists offer. */
private val CAR_TICKETS = setOf(ItemCategory.CAT_CAR_TICKET, ItemCategory.CAT_CAR_TICKET_FREE)

private fun tickets(player: Player): List<UserItem> = player.itemsList.filter { it.category in CAR_TICKETS }

private fun loadUser(saves: Wm6rSaves, q: LoadUserRequest): LoadUserResponse.Builder {
    val player = saves.byCard(q.cardChipId, q.accessCode)
    if (player == null || player.carsCount == 0) {
        // A new card: the game offers to register it, then sends its first car (create_car).
        return LoadUserResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS).setNumOfOwnedCars(0)
            .setSpappState(SmartphoneAppState.SPAPP_UNREGISTERED).setTransferState(TransferState.NOT_REGISTERED)
    }
    val cars = player.carsList.take(if (q.maxCars > 0) q.maxCars else player.carsCount)
    return LoadUserResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS).setUserId(player.userId)
        .setBanapassportAmId(1).setMbid(1)
        .setNumOfOwnedCars(player.carsCount)
        .addAllCars(cars.map { it.car })
        .addAllCarStates(cars.map {
            LoadUserResponse.CarState.newBuilder().setDriveLastPlayedAt(it.car.lastPlayedAt)
                .setToBeDeleted(carExtra(player, it.car.carId).toBeDeleted).fillRequired().build()
        })
        .addAllUnusedCarTickets(tickets(player))
        .addAllTutorials(player.tutorialsList)
        .apply {
            val sticker = cars.first().car
            if (sticker.hasWindowStickerString()) {
                windowStickerString = sticker.windowStickerString
                windowStickerFont = sticker.windowStickerFont
            }
        }
        // Registered and past the move from the previous version: no smartphone or transfer notices.
        .setSpappState(SmartphoneAppState.SPAPP_BNID).setTransferState(TransferState.TRANSFERRED)
        // The expedition opens with a car's 50th ghost battle win (the game shows 「あと(50−rg_score)撃破」 until then;
        // the flag is the player's, the community server's rule: any car).
        .setGhostExpeditionLocked(player.carsList.none { it.rgScore >= EXPEDITION_WINS })
}

/** Ghost battle wins that open the expedition (the game's mode select, 0x14034310e). */
const val EXPEDITION_WINS = 50

private fun createCar(saves: Wm6rSaves, q: CreateCarRequest): CreateCarResponse.Builder {
    val player = ((if (q.userId != 0) saves.byUser(q.userId) else null)
        ?: saves.byCard(q.cardChipId, q.accessCode)
        ?: saves.newPlayer(q.cardChipId, q.accessCode)).toBuilder()
    // A car ticket used for it (the game has applied its tune to the car it sends), a car it replaces.
    if (q.userItemId != 0) useItem(player, q.userItemId)
    if (q.deletedCarId != 0 && player.carsList.any { it.car.carId == q.deletedCarId }) deleteCar(saves, player, q.deletedCarId)
    val carId = saves.newCarId()
    val car = q.car.toBuilder().setCarId(carId).setUserId(player.userId).setLastPlayedAt(q.timestamp)
        .setLastPlayedPlace(shop())
    // The player's window sticker is the same on all cars.
    player.carsList.firstOrNull()?.car?.takeIf { it.hasWindowStickerString() }?.let {
        car.windowStickerString = it.windowStickerString
        car.windowStickerFont = it.windowStickerFont
    }
    // The settings of a new car as the game shows them (the community server's defaults).
    val setting = CarSetting.newBuilder().setCarId(carId).setView(true).setTransmission(q.transmission)
        .setRetire(false).setMeter(0).setNavigationMap(true).setVolume(2).setBgm(0).setNameplate(0)
        .setNameplateColor(0).setTerminalBackground(0)
    val saved = LoadCarResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS).setCar(car.fillRequired())
        .setSetting(setting).fillRequired().build()
    saves.save(player.addCars(0, saved).build())
    return CreateCarResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS).setUserId(player.userId).setCarId(carId)
}

/** Removes item [userItemId] from [player]; [player] if it had it, else null. */
private fun useItem(player: Player.Builder, userItemId: Int): Player.Builder? {
    val index = player.itemsList.indexOfFirst { it.userItemId == userItemId }
    if (index < 0) return null
    return player.removeItems(index)
}

/** Deletes car [carId] from [player], with its time attack records, its extras and its ghost trails. */
private fun deleteCar(saves: Wm6rSaves, player: Player.Builder, carId: Int) {
    val cars = player.carsList.filter { it.car.carId != carId }
    val records = player.timeAttackList.filter { it.carId != carId }
    val extras = player.carExtrasList.filter { it.carId != carId }
    player.clearCars().addAllCars(cars).clearTimeAttack().addAllTimeAttack(records).clearCarExtras().addAllCarExtras(extras)
    saves.deleteGhosts(carId)
}

private fun carExtra(player: Player, carId: Int): CarExtra =
    player.carExtrasList.find { it.carId == carId } ?: CarExtra.newBuilder().setCarId(carId).build()

private fun saveGameResult(saves: Wm6rSaves, q: SaveGameResultRequest, events: Wm6rEvents?): SaveGameResultResponse.Builder {
    val found = changeCar(saves, q.carId, confirmed = q.confirmedTutorialsList, extra = { extra ->
        // (The game's stamp_sheet_count and stamp_sheet clash: protoc gives their accessors the field numbers.)
        if (q.hasRgResult() && q.rgResult.hasStampSheetCount5()) {
            extra.stampSheets = q.rgResult.stampSheetCount5
            extra.clearStamps().addAllStamps(q.rgResult.stampSheet6List)
        }
    }, player = { player, car ->
        for (item in q.earnedUserItemsList) {
            player.addItems(item.toBuilder().setUserItemId(saves.newUserItemId()).setEarnedAt(q.playedAt))
        }
        if (q.gameMode == GameMode.MODE_TIME_ATTACK && q.hasTaResult() && !q.retired && !q.timeup &&
            q.taResult.time > 0) {
            val played = if (q.hasCar()) merged(car.car, q.car) else car.car
            keepBest(player, timeAttackRecord(q.carId, played, q.taResult, q.playedAt))
        }
        events?.result(player, q)
    }) { car ->
        if (q.hasCar()) car.car = merged(car.car, q.car)
        if (q.hasSetting()) car.setting = q.setting.toBuilder().setCarId(q.carId).build()
        if (q.hasOdometer()) car.odometer = q.odometer
        car.playCount = q.playCount
        if (q.earnedCustomColor) car.earnedCustomColor = true
        if (q.playedAt != 0) {
            car.car = car.car.toBuilder().setLastPlayedAt(q.playedAt).setLastPlayedPlace(shop()).build()
            car.driveLastPlayedAt = q.playedAt
        }
        car.addAllOwnedItems(q.earnedItemsList)
        // The car's titles in stock: the game sends the whole stock after the play (what load_car gave it and the
        // titles earned, its first 3 earned and 3 special by rarity, one title per element), and nothing in a mode
        // that does not award titles, where the stock stays (docs/wm6r/w5-server.md「称号」).
        if (q.preservedTitlesCount > 0) car.clearEarnedTitles().addAllEarnedTitles(q.preservedTitlesList).clearSpecialTitles()
        // The progress as the game computed it for this play.
        if (q.hasStResult()) with(q.stResult) {
            car.stPlayCount = stPlayCount
            if (hasTuningPoint()) car.tuningPoint = tuningPoint
            if (hasStClearBits()) car.stClearBits = stClearBits
            if (hasStClearDivCount()) car.stClearDivCount = stClearDivCount
            if (hasStClearCount()) car.stClearCount = stClearCount
            if (hasStLoseBits()) car.stLoseBits = stLoseBits
            if (hasStConsecutiveWins()) {
                car.stConsecutiveWins = stConsecutiveWins
                car.stConsecutiveWinsMax = maxOf(car.stConsecutiveWinsMax, stConsecutiveWins)
            }
            if (hasStCompleted100Episodes()) car.stCompleted100Episodes = stCompleted100Episodes
        }
        if (q.hasVsResult()) with(q.vsResult) {
            car.vsPlayCount = vsPlayCount
            if (hasVsBurstCount()) car.vsBurstCount = vsBurstCount
            if (hasVsStarCount()) car.vsStarCount = vsStarCount
            if (hasVsStarCountMax()) car.vsStarCountMax = vsStarCountMax
            if (hasVsCoolOrWild()) car.vsCoolOrWild = vsCoolOrWild
            if (hasVsSmoothOrRough()) car.vsSmoothOrRough = vsSmoothOrRough
            if (hasVsTripleStarMedals()) car.vsTripleStarMedals = vsTripleStarMedals
            if (hasVsDoubleStarMedals()) car.vsDoubleStarMedals = vsDoubleStarMedals
            if (hasVsSingleStarMedals()) car.vsSingleStarMedals = vsSingleStarMedals
            if (hasVsPlainMedals()) car.vsPlainMedals = vsPlainMedals
        }
        if (q.hasRgResult()) with(q.rgResult) {
            car.rgPlayCount = rgPlayCount
            if (hasDressupLevel()) car.dressupLevel = dressupLevel
            if (hasDressupPoint()) car.dressupPoint = dressupPoint
            if (hasRgTrophy()) car.rgTrophy = rgTrophy
            if (hasRgStamp()) car.rgStamp = rgStamp
            if (rgRegionMapScoreCount > 0) {
                car.clearRgRegionMapScore().addAllRgRegionMapScore(rgRegionMapScoreList)
                // The wins per region: their sum is the car's ghost battle wins (as the community server counts),
                // also its score: the game counts the wins still needed for the expedition from it.
                car.rgWinCount = rgRegionMapScoreList.sum()
                car.rgScore = car.rgWinCount
            }
            if (acquireAllCrowns) car.rgAcquireAllCrowns = true
            if (hasHighwayResult()) with(highwayResult) {
                car.rgHighwayClearCount = rgHighwayClearCount
                car.rgHighwayPoint = rgHighwayPoint
                car.rgHighwayStationClearBits = rgHighwayStationClearBits
                car.rgHighwayPreviousDice = rgHighwayPreviousDice
            }
        }
    }
    val tickets = saves.byCar(q.carId)?.let(::tickets).orEmpty()
    return SaveGameResultResponse.newBuilder().setError(if (found) ErrorCode.ERR_SUCCESS else ErrorCode.ERR_CAR_NOT_FOUND)
        .addAllAvailableTickets(tickets)
}

private fun timeAttackRecord(carId: Int, car: Car, ta: SaveGameResultRequest.TimeAttackResult, playedAt: Int) =
    TimeAttackRecord.newBuilder().setCarId(carId).setCourse(ta.course).setModel(car.model).setTime(ta.time)
        .addAllSectionTimes(listOfNotNull(ta.section1Time, ta.section2Time, ta.section3Time, ta.section4Time,
            ta.section5Time.takeIf { ta.hasSection5Time() }, ta.section6Time.takeIf { ta.hasSection6Time() },
            ta.section7Time.takeIf { ta.hasSection7Time() }))
        .setTunePower(car.tunePower).setTuneHandling(car.tuneHandling).setPlayedAt(playedAt)
        .setIsMorning(ta.isMorning).build()

/** Keeps [record] if it is the car's first or fastest run on its course. */
private fun keepBest(player: Player.Builder, record: TimeAttackRecord) {
    val index = player.timeAttackList.indexOfFirst { it.carId == record.carId && it.course == record.course }
    when {
        index < 0 -> player.addTimeAttack(record)
        record.time < player.getTimeAttack(index).time -> player.setTimeAttack(index, record)
    }
}

/** Every car's record on [course] (of [model] if given), fastest first. */
private fun ranking(saves: Wm6rSaves, course: Int, model: Int? = null): List<TimeAttackRecord> =
    saves.all.flatMap { it.timeAttackList }.filter { it.course == course && (model == null || it.model == model) }
        .sortedBy { it.time }

private fun timeAttackRecord(saves: Wm6rSaves, q: LoadTimeAttackRecordRequest): LoadTimeAttackRecordResponse.Builder {
    val response = LoadTimeAttackRecordResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
        .addAllWholeRanking(ranking(saves, q.course).take(RANKING).map { it.time })
        .addAllModelRanking(ranking(saves, q.course, q.model).take(RANKING).map { it.time })
    val best = saves.byCar(q.carId)?.timeAttackList?.find { it.carId == q.carId && it.course == q.course }
        ?: return response
    response.personalBestTime = best.time
    val sections = best.sectionTimesList
    sections.getOrNull(0)?.let { response.pbSection1Time = it }
    sections.getOrNull(1)?.let { response.pbSection2Time = it }
    sections.getOrNull(2)?.let { response.pbSection3Time = it }
    sections.getOrNull(3)?.let { response.pbSection4Time = it }
    sections.getOrNull(4)?.let { response.pbSection5Time = it }
    sections.getOrNull(5)?.let { response.pbSection6Time = it }
    sections.getOrNull(6)?.let { response.pbSection7Time = it }
    return response
}

private fun gameHistory(saves: Wm6rSaves, q: LoadGameHistoryRequest): LoadGameHistoryResponse.Builder {
    val response = LoadGameHistoryResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS)
    val player = saves.byCar(q.carId) ?: return response
    val car = player.carsList.first { it.car.carId == q.carId }
    for (record in player.timeAttackList.filter { it.carId == q.carId }.sortedBy { it.course }) {
        val whole = ranking(saves, record.course)
        val model = ranking(saves, record.course, record.model)
        response.addTaRecords(LoadGameHistoryResponse.TimeAttackRecord.newBuilder().setCourse(record.course)
            .setTime(record.time).setTunePower(record.tunePower).setTuneHandling(record.tuneHandling)
            .setWholeRank(whole.indexOf(record) + 1).setWholeParticipants(whole.size)
            .setModelRank(model.indexOf(record) + 1).setModelParticipants(model.size))
    }
    val extra = carExtra(player, q.carId)
    return response.setTaRankingUpdatedAt(player.timeAttackList.maxOfOrNull { it.playedAt } ?: 0)
        .setGhostBattleCount(car.rgPlayCount).setGhostBattleWinCount(car.rgWinCount)
        .setStampSheetCount7(extra.stampSheets).addAllStampSheet8(extra.stampsList)
}

/**
 * /resource/ghost_trail?car_id=..&area=..[&trail_id=..]: the car's saved trail in that area (none: no answer); by
 * the trail id alone (an event's target) when the area is not given (Wm6rEvents.trailId).
 */
private fun ghostTrail(saves: Wm6rSaves, request: HttpRequest): GhostTrail.Builder? {
    val trailId = request.query("trail_id")?.toLongOrNull()?.takeIf { it > 0 }
    val carId = request.query("car_id")?.toIntOrNull() ?: trailId?.let { (it / 100).toInt() } ?: return null
    val area = request.query("area")?.toIntOrNull() ?: trailId?.let { (it % 100).toInt() } ?: return null
    return saves.ghost(carId, area)?.toBuilder()
}

/**
 * Changes saved car [carId] ([change]; its extras with [extra]; the player with [player], given the car before the
 * change), marks the [confirmed] tutorials seen and makes the car the player's first (the last played); false if
 * no player has it.
 */
private fun changeCar(saves: Wm6rSaves, carId: Int, confirmed: List<TutorialType> = emptyList(),
                      extra: (CarExtra.Builder) -> Unit = {},
                      player: (Player.Builder, LoadCarResponse) -> Unit = { _, _ -> },
                      change: (LoadCarResponse.Builder) -> Unit): Boolean {
    val saved = saves.byCar(carId) ?: return false
    val index = saved.carsList.indexOfFirst { it.car.carId == carId }
    val before = saved.getCars(index)
    val car = before.toBuilder().also(change).build()
    val tutorials = saved.tutorialsList.toMutableList()
    for (tutorial in confirmed) {
        while (tutorials.size <= tutorial.number) tutorials += false
        tutorials[tutorial.number] = true
    }
    val cars = saved.carsList.toMutableList().apply { removeAt(index); add(0, car) }
    val extras = saved.carExtrasList.filter { it.carId != carId } +
        carExtra(saved, carId).toBuilder().also(extra).build()
    val changed = Player.newBuilder(saved).clearCars().addAllCars(cars).clearTutorials().addAllTutorials(tutorials)
        .clearCarExtras().addAllCarExtras(extras)
    player(changed, before)
    saves.save(changed.build())
    return true
}

/** [saved] with what the game sent ([update]) on top; the ids stay the saved ones. */
private fun merged(saved: Car, update: Car): Car =
    saved.toBuilder().mergeFrom(update).setCarId(saved.carId).setUserId(saved.userId).build()

/** The ranking lists' length (the community server's). */
private const val RANKING = 100
