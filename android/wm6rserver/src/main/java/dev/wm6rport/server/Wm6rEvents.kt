package dev.wm6rport.server

import dev.arcadeport.server.ServerLog
import dev.arcadeport.server.writeAtomically
import dev.wm6rport.proto.wm.Car
import dev.wm6rport.proto.wm.CarItem
import dev.wm6rport.proto.wm.GhostCar
import dev.wm6rport.proto.wm.GhostCompetitionSchedule
import dev.wm6rport.proto.wm.GhostExpeditionParticipantState
import dev.wm6rport.proto.wm.GhostExpeditionSchedule
import dev.wm6rport.proto.wm.GhostKoshienParticipantState
import dev.wm6rport.proto.wm.GhostKoshienPrize
import dev.wm6rport.proto.wm.GhostKoshienSchedule
import dev.wm6rport.proto.wm.GhostKoshienWonShop
import dev.wm6rport.proto.wm.GhostSelectionMethod
import dev.wm6rport.proto.wm.GhostType
import dev.wm6rport.proto.wm.ItemCategory
import dev.wm6rport.proto.wm.BingoPrize
import dev.wm6rport.proto.wm.LoadCarResponse
import dev.wm6rport.proto.wm.LoadUserResponse
import dev.wm6rport.proto.wm.Place
import dev.wm6rport.proto.wm.RegisterSystemInfoResponse
import dev.wm6rport.proto.wm.SaveGameResultRequest
import dev.wm6rport.server.save.CarExtra
import dev.wm6rport.server.save.CompetitionResult
import dev.wm6rport.server.save.CrownHolder
import dev.wm6rport.server.save.EventStage
import dev.wm6rport.server.save.Events
import dev.wm6rport.server.save.ExpeditionProgress
import dev.wm6rport.server.save.KoshienResult
import dev.wm6rport.server.save.Player
import java.io.File
import kotlin.random.Random

/**
 * The online events on a server with one shop and its few players (docs/wm6r/w5-server.md「活动」; the game's rules
 * from its code, work/wm6r/re/events/REPORT.md):
 *  - the ghost competition (全国一位争奪戦): qualifying against a target ghost, then a main draw of [MAIN_PERIODS]
 *    periods, each against the previous one's best; name plates (ZenichiConfig.lua);
 *  - the expedition (ＶＳ海外分身): a board game against an overseas country's ghosts and wanted cars, its prizes on the
 *    board (ghost_expedition_sugoroku.lua), then an after-event; it opens with a car's 50th ghost battle win;
 *  - the Wangan koshien: two qualifying rounds, the region final, the national final, an after-event; prizes with the
 *    car (load_car's koshien_prize);
 *  - the ghost bingo challenge: a card of 25 numbers, one drawn for each opponent beaten;
 *  - the shop's crowns, one per area.
 *
 * The game takes each event's schedule from register_system_info (at every start, then daily) and compares it with
 * the phone's clock. The app's server has no calendar (the user's choice, one phone): each event stays at its stage
 * until the players' saves reach the stage's end, and the schedule it gives puts "now" inside that stage
 * ([systemInfo]), so qualifying played means the main draw from the next start. A closing stage (results, after-event)
 * moves on once a card was read during it ([cardRead]). A server many phones share (a custom server, the user's
 * choice: docs/wm6r/w9-remote-server.md) has a [calendar] instead: every stage a fixed time from the round's start,
 * the same for everyone. Opponents are the game's own default ghosts ([ghosts], driven by the game: no trails), and
 * this server's cars.
 *
 * Every call runs under the saves' lock (Wm6rSaves.locked). The state is [file] (wm6r_save.proto's Events), written
 * atomically; each car's results are in its CarExtra.
 */
class Wm6rEvents(root: File, private val saves: Wm6rSaves, private val ghosts: DefaultGhosts,
                 readData: () -> EventData, private val log: ServerLog, private val calendar: Calendar? = null,
                 private val clock: () -> Int = { (System.currentTimeMillis() / 1000).toInt() }) {
    /**
     * Events on a calendar: each running stage (qualifying, each main draw period, the expedition, each koshien round,
     * a bingo card) [stageDays] long, each closing stage (results, after-event) [closingDays]; our choice, the game's
     * data has no schedule. A running stage closes for play an hour before the next begins, as the app's schedules do.
     */
    class Calendar(stageDays: Int = 7, closingDays: Int = 2) {
        init {
            require(stageDays >= 1 && closingDays >= 1) { "event stages of at least a day: $stageDays, $closingDays" }
        }

        val stage = stageDays * DAY
        val closing = closingDays * DAY
    }

    private val file = File(root, FILE)
    /** The game's event data, read when first needed (msgdb takes a moment). */
    private val data: EventData by lazy {
        try {
            readData()
        } catch (e: Exception) {
            log.e("events: the game's event data not read ($e), the events run without prizes")
            EventData.NONE
        }
    }
    private var state: Events = read()

    /** The clock the events' schedules use (the phone's, as the game's). */
    fun now(): Int = clock()

    private fun read(): Events {
        if (file.exists()) {
            runCatching { Events.parseFrom(file.readBytes()) }.getOrNull()?.let { return it }
            log.e("events: $file does not parse, kept as .bad")
            file.renameTo(File(file.parentFile, "${file.name}.bad"))
        }
        return Events.newBuilder().setCompetition(stage(1, QUALIFYING)).setExpedition(stage(1, EXPEDITION_ON))
            .setKoshien(stage(1, KOSHIEN_FIRST)).setBingo(stage(1, BINGO_ON)).addAllBingoNumbers(bingoCard(1)).build()
    }

    private fun store(events: Events) {
        state = events
        file.writeAtomically(events.toByteArray())
    }

    // ---- register_system_info ----

    /** The events as they stand now, into the game's system info (after moving on what has ended). */
    fun systemInfo(rsi: RegisterSystemInfoResponse.Builder) {
        val now = clock()
        advance()
        val s = state
        val competition = s.competition
        rsi.competitionSchedule = competitionSchedule(competition, now)
        if (competition.stage == RESULTS) rsi.latestCompetitionId = competitionId(competition.serial)
        rsi.expeditionSchedule = expeditionSchedule(s.expedition, now)
        rsi.expeditionEventWasHeld = s.expedition.serial > 1
        rsi.koshienInfo = RegisterSystemInfoResponse.GhostKoshienInfo.newBuilder()
            .setKoshienSchedule(koshienSchedule(s.koshien, now)).setKoshienPrize(koshienPrize(s.koshien.serial))
            // This shop takes part and takes entries (CanParticipate, 0x1407066c0).
            .setReception(true).setIsKoshienShop(true).setQualified(true).build()
        if (s.koshien.serial > 1) {
            val previous = s.koshien.serial - 1
            rsi.koshienEventWasHeld = true
            rsi.previousKoshienId = koshienId(previous)
            rsi.previousKoshienPrize = koshienPrize(previous)
            rsi.addKoshienWonShopName(GhostKoshienWonShop.newBuilder().setKoshienId(koshienId(previous))
                .setShopName(Wm6rServer.SHOP_NAME).setRank(1))
        }
        rsi.addAllBingoNumbers(s.bingoNumbersList)
        rsi.addAllBingoPrize(bingoPrizes(s.bingo.serial))
    }

    /** A card was read (load_user): the closing stages on now have been seen. */
    fun cardRead() {
        val s = state.toBuilder()
        var changed = false
        if (s.competition.stage == RESULTS && !s.competition.seen) { s.competitionBuilder.seen = true; changed = true }
        if (s.expedition.stage == AFTEREVENT && !s.expedition.seen) { s.expeditionBuilder.seen = true; changed = true }
        if (s.koshien.stage == KOSHIEN_AFTEREVENT && !s.koshien.seen) { s.koshienBuilder.seen = true; changed = true }
        if (changed) store(s.build())
    }

    /**
     * Moves each event on whose stage has ended: the saves have finished it, or on a [calendar] its time is up (as many
     * stages as have passed since, when the server was down).
     */
    private fun advance() {
        val now = clock()
        val s = state.toBuilder()
        val steps = if (calendar != null) {
            s.competition = anchored(Kind.COMPETITION, s.competition, now)
            s.expedition = anchored(Kind.EXPEDITION, s.expedition, now)
            s.koshien = anchored(Kind.KOSHIEN, s.koshien, now)
            s.bingo = anchored(Kind.BINGO, s.bingo, now)
            MAX_CALENDAR_STEPS
        } else {
            1
        }
        repeat(steps) { if (competitionEnded(s.competition, now)) s.competition = nextCompetition(s.competition) }
        repeat(steps) {
            if (expeditionEnded(s.expedition, now)) {
                val on = s.expedition.stage == EXPEDITION_ON
                s.expedition = next(Kind.EXPEDITION, s.expedition, if (on) AFTEREVENT else EXPEDITION_ON)
                if (!on) s.clearBeatenWanted()
            }
        }
        repeat(steps) { if (koshienEnded(s.koshien, now)) s.koshien = nextKoshien(s.koshien) }
        repeat(steps) {
            if (bingoEnded(s.bingo, now)) {
                s.bingo = next(Kind.BINGO, s.bingo, BINGO_ON)
                s.clearBingoNumbers().addAllBingoNumbers(bingoCard(s.bingo.serial))
            }
        }
        val next = s.build()
        if (next != state) {
            log.i("events: competition ${next.competition.serial}/${next.competition.stage}, expedition " +
                "${next.expedition.serial}/${next.expedition.stage}, koshien ${next.koshien.serial}/${next.koshien.stage}, " +
                "bingo ${next.bingo.serial}")
            store(next)
        }
    }

    private fun competitionEnded(competition: EventStage, now: Int): Boolean = when {
        calendar != null -> timeUp(Kind.COMPETITION, competition, now)
        competition.stage == QUALIFYING -> competitionResults(competition.serial).any { it.second.period == 0 }
        competition.stage == MAIN_DRAW -> competitionResults(competition.serial).any { it.second.period == competition.period }
        competition.stage == RESULTS -> competition.seen
        else -> false
    }

    private fun nextCompetition(competition: EventStage): EventStage = when (competition.stage) {
        QUALIFYING -> next(Kind.COMPETITION, competition, MAIN_DRAW, period = 1)
        MAIN_DRAW -> if (competition.period < MAIN_PERIODS) {
            next(Kind.COMPETITION, competition, MAIN_DRAW, period = competition.period + 1)
        } else {
            competitionPrizes(competition.serial)
            next(Kind.COMPETITION, competition, RESULTS, period = competition.period)
        }
        else -> next(Kind.COMPETITION, competition, QUALIFYING)
    }

    private fun expeditionEnded(expedition: EventStage, now: Int): Boolean = when {
        calendar != null -> timeUp(Kind.EXPEDITION, expedition, now)
        expedition.stage == EXPEDITION_ON -> expeditions(expedition.serial).any { it.second.completed }
        expedition.stage == AFTEREVENT -> expedition.seen
        else -> false
    }

    private fun koshienEnded(koshien: EventStage, now: Int): Boolean = when {
        calendar != null -> timeUp(Kind.KOSHIEN, koshien, now)
        koshien.stage < KOSHIEN_AFTEREVENT -> koshienResults(koshien.serial).any { it.second.round == koshien.stage }
        koshien.stage == KOSHIEN_AFTEREVENT -> koshien.seen
        else -> false
    }

    private fun nextKoshien(koshien: EventStage): EventStage = when (koshien.stage) {
        KOSHIEN_AFTEREVENT -> next(Kind.KOSHIEN, koshien, KOSHIEN_FIRST)
        else -> {
            if (koshien.stage == KOSHIEN_NATIONAL) koshienPrizes(koshien.serial)
            next(Kind.KOSHIEN, koshien, koshien.stage + 1)
        }
    }

    private fun bingoEnded(bingo: EventStage, now: Int): Boolean =
        if (calendar != null) timeUp(Kind.BINGO, bingo, now)
        else allCars().any { (_, extra) -> extra.bingoSerial == bingo.serial && lines(extra.bingoNumbersList) >= BINGO_LINES }

    /**
     * [from]'s next stage [stage] (and [period]): in the same round when it comes later in it, else the next round
     * (serial + 1), which on a [calendar] begins when this one ends.
     */
    private fun next(kind: Kind, from: EventStage, stage: Int, period: Int? = null): EventStage {
        val sameRound = stage > from.stage || (stage == from.stage && (period ?: 0) > from.period)
        val next = stage(if (sameRound) from.serial else from.serial + 1, stage, period).toBuilder()
        if (from.hasCycleStart()) next.cycleStart = from.cycleStart + if (sameRound) 0 else lengths(kind).sum()
        return next.build()
    }

    // ---- the calendar ----

    private enum class Kind { COMPETITION, EXPEDITION, KOSHIEN, BINGO }

    /** [kind]'s stages in order (the running ones, then the closing one), their lengths on the [calendar]. */
    private fun lengths(kind: Kind): List<Int> {
        val c = checkNotNull(calendar)
        return when (kind) {
            Kind.COMPETITION -> List(MAIN_PERIODS + 1) { c.stage } + c.closing
            Kind.EXPEDITION -> listOf(c.stage, c.closing)
            Kind.KOSHIEN -> List(KOSHIEN_AFTEREVENT) { c.stage } + c.closing
            Kind.BINGO -> listOf(c.stage)
        }
    }

    /** [event]'s stage as an index of [lengths]. */
    private fun index(kind: Kind, event: EventStage): Int = when (kind) {
        Kind.COMPETITION -> when (event.stage) {
            QUALIFYING -> 0
            MAIN_DRAW -> event.period
            else -> MAIN_PERIODS + 1
        }
        Kind.EXPEDITION -> if (event.stage == EXPEDITION_ON) 0 else 1
        Kind.KOSHIEN -> event.stage
        Kind.BINGO -> 0
    }

    /** When stage [index] of [kind] begins and ends, from its round's start. */
    private fun calendarStart(kind: Kind, index: Int) = lengths(kind).take(index).sum()

    private fun calendarEnd(kind: Kind, index: Int) = lengths(kind).take(index + 1).sum()

    /** [event] with its round's start: a round without one (a new server, or one that had no calendar) begins so that its current stage begins [now]. */
    private fun anchored(kind: Kind, event: EventStage, now: Int): EventStage =
        if (event.hasCycleStart()) event
        else event.toBuilder().setCycleStart(now - calendarStart(kind, index(kind, event))).build()

    private fun timeUp(kind: Kind, event: EventStage, now: Int) = now >= event.cycleStart + calendarEnd(kind, index(kind, event))

    /**
     * The window of stages [from] until [until] (exclusive) of [event]'s round: from the first's start to an hour
     * before the next stage begins (play closes then).
     */
    private fun calendarWindow(kind: Kind, event: EventStage, from: Int, until: Int = from + 1): Pair<Int, Int> =
        (event.cycleStart + calendarStart(kind, from)) to (event.cycleStart + calendarStart(kind, until) - HOUR)

    /** When [kind]'s round [event] ends, its closing stage too. */
    private fun calendarRoundEnd(kind: Kind, event: EventStage) = event.cycleStart + lengths(kind).sum()

    // ---- load_user, load_car, save_game_result ----

    /** load_user: the player's koshien state per car and overall, ghost bingo plays. */
    fun loadUser(player: Player, response: LoadUserResponse.Builder) {
        val koshien = state.koshien
        for ((i, carState) in response.carStatesBuilderList.withIndex()) {
            val carId = response.getCars(i).carId
            carState.koshienState = koshienState(koshien, koshienResults(koshien.serial).filter { it.first == carId })
        }
        val mine = player.carsList.map { it.car.carId }.toSet()
        response.koshienUserState = koshienState(koshien, koshienResults(koshien.serial).filter { it.first in mine })
        response.bingoPlayedCount = player.bingoPlays
    }

    /** load_car: the car's expedition score and state, the koshien prizes it has yet to be given. */
    fun loadCar(player: Player, car: LoadCarResponse.Builder) {
        val extra = player.carExtrasList.find { it.carId == car.car.carId } ?: return
        if (extra.hasExpedition() && extra.expedition.serial == state.expedition.serial) {
            car.rgExpeditionScore = extra.expedition.score
            car.ghostExpeditionState = GhostExpeditionParticipantState.EXPEDITION_PARTICIPATED
        }
        car.addAllKoshienPrize(extra.koshienPrizesList.filter { !owned(car.ownedItemsList, it) })
    }

    /**
     * save_game_result: the event results of the play, into [player] (its car [q].car_id first, already merged with
     * what the game sent, its extras with the car's entry).
     */
    fun result(player: Player.Builder, q: SaveGameResultRequest) {
        val car = player.carsBuilderList.first { it.car.carId == q.carId }
        val extraIndex = player.carExtrasList.indexOfFirst { it.carId == q.carId }
        val extra = player.getCarExtras(extraIndex).toBuilder()
        val s = state.toBuilder()
        if (q.hasRgResult()) {
            val rg = q.rgResult
            competitionResult(s, rg, extra, q.playedAt)
            expeditionResult(s, rg, q, player, car, extra)
            koshienResult(s, rg, extra, q.playedAt)
            bingoResult(s, rg, player, car, extra)
            if (rg.acquireCrown) crown(s, rg.path, car.car, q.playedAt)
        }
        // The koshien prizes the game has merged into the car's items since (load_car gave them).
        val pending = extra.koshienPrizesList.filter { !owned(car.ownedItemsList, it) }
        extra.clearKoshienPrizes().addAllKoshienPrizes(pending)
        player.setCarExtras(extraIndex, extra)
        if (s.build() != state) store(s.build())
    }

    // ---- ghost competition ----

    /** The game's id of competition [serial]: ZenichiConfig.lua's entries in turn (1..4 in 3.05.03). */
    fun competitionId(serial: Int = state.competition.serial) = (serial - 1) % data.competitions.size + 1

    private fun competitionArea(serial: Int) = data.competitions[competitionId(serial) - 1].area

    /**
     * The competition stage's window around now, its others before and after (GetState, 0x1406f9190); on a
     * [calendar], the round's own.
     */
    private fun competitionSchedule(event: EventStage, now: Int): GhostCompetitionSchedule {
        val competition = if (calendar != null) anchored(Kind.COMPETITION, event, now) else event
        val current = competition.stage - 1 // qualifying 0, main draw 1, results 2
        val (qualifyingStart, qualifyingClose) =
            if (calendar != null) calendarWindow(Kind.COMPETITION, competition, 0) else window(0, current, now)
        val (mainStart, mainClose) =
            if (calendar != null) calendarWindow(Kind.COMPETITION, competition, 1, MAIN_PERIODS + 1) else window(1, current, now)
        val end = when {
            calendar != null -> calendarRoundEnd(Kind.COMPETITION, competition)
            competition.stage == RESULTS -> now + DAY
            else -> mainClose + DAY
        }
        // No periods within the main draw (length 0: all of it is "in a period", state 4); this server's periods
        // follow the plays, or the calendar ([advance]).
        return GhostCompetitionSchedule.newBuilder().setCompetitionId(competitionId(competition.serial))
            .setQualifyingPeriodStartAt(qualifyingStart).setQualifyingPeriodCloseAt(qualifyingClose)
            .setCompetitionStartAt(mainStart).setCompetitionCloseAt(mainClose)
            .setCompetitionEndAt(end)
            .setLengthOfPeriod(0).setLengthOfInterval(0).setArea(competitionArea(competition.serial))
            .setMinigamePatternId((competition.serial - 1) % MINIGAME_PATTERNS).build()
    }

    /** load_ghost_competition_info: the car's place in the current stage (CanPlay, 0x1406f82d0). */
    fun competitionInfo(carId: Int, competitionId: Int): CompetitionInfo? {
        val competition = state.competition
        if (competitionId != competitionId(competition.serial)) return null
        val period = if (competition.stage == QUALIFYING) 0 else competition.period
        val results = competitionResults(competition.serial)
        val mine = results.filter { it.first == carId }.map { it.second }
        val ranking = best(results.filter { it.second.period == period })
        val own = mine.filter { it.period == period }.maxOfOrNull { it.result }
        return CompetitionInfo(period, closed = competition.stage == RESULTS, qualified = mine.any { it.period == 0 },
            result = own, rank = own?.let { r -> ranking.count { it.second > r } + 1 },
            topResults = ranking.map { it.second }.take(RANKING),
            brakingPoint = mine.filter { it.hasBrakingPoint() }.maxByOrNull { it.playedAt }?.brakingPoint)
    }

    class CompetitionInfo(val period: Int, val closed: Boolean, val qualified: Boolean, val result: Int?,
                          val rank: Int?, val topResults: List<Int>, val brakingPoint: Int?)

    /**
     * The target of [period] (the game insists on a trail for it; our hook lets a car it drives stand in, the user's
     * choice): a car of this server with a trail in the area, the previous period's best first; else qualifying the
     * area's default crown holder, a main draw period the previous one's best car, both driven by the game.
     */
    fun competitionTarget(period: Int): Pair<GhostCar, Long>? {
        val serial = state.competition.serial
        val area = competitionArea(serial)
        val best = if (period > 0) {
            best(competitionResults(serial).filter { it.second.period == period - 1 }).firstOrNull()?.first
        } else null
        trailTarget(area, best)?.let { return it }
        val (ramp, path) = randomPath(area, Random(serial))
        val target = best?.let { carById(it) } ?: ghosts.crown(area)?.let(::played)
            ?: pool(MAX_GHOST_LEVEL, Random(serial)).firstOrNull() ?: return null
        return GhostCar.newBuilder().setCar(target).setArea(area).setRamp(ramp).setPath(path).setNonhuman(true)
            .build() to 0L
    }

    /**
     * A car of this server with a saved trail in [area] as a human ghost ([first]'s if it has one, else the latest
     * trail), with the trail id ghost_trail answers for it; null when no car has one.
     */
    private fun trailTarget(area: Int, first: Int?): Pair<GhostCar, Long>? {
        val cars = saves.all.flatMap { p -> p.carsList.map { it.car } }
        val trails = cars.mapNotNull { car -> saves.ghost(car.carId, area)?.let { car to it } }
        val (car, trail) = trails.find { it.first.carId == first } ?: trails.maxByOrNull { it.second.playedAt } ?: return null
        return GhostCar.newBuilder().setCar(car).setArea(area).setRamp(trail.ramp).setPath(trail.path)
            .setNonhuman(false).setType(GhostType.GHOST_NORMAL).build() to trailId(car.carId, area)
    }

    private fun competitionResult(s: Events.Builder, rg: SaveGameResultRequest.GhostBattleResult, extra: CarExtra.Builder,
                                  playedAt: Int) {
        if (!rg.hasCompetitionId() || rg.competitionId == 0 || rg.selectionMethod != GhostSelectionMethod.GHOST_COMPETITION) return
        val competition = s.competition
        if (rg.competitionId != competitionId(competition.serial) || competition.stage == RESULTS) return
        val result = rg.opponentsList.firstOrNull()?.result ?: return
        val period = rg.periodId
        val entry = CompetitionResult.newBuilder().setSerial(competition.serial).setPeriod(period).setResult(result)
            .setPlayedAt(playedAt).apply { if (rg.hasBrakingPoint()) brakingPoint = rg.brakingPoint }.build()
        val index = extra.competitionResultsList.indexOfFirst { it.serial == competition.serial && it.period == period }
        when {
            index < 0 -> extra.addCompetitionResults(entry)
            result > extra.getCompetitionResults(index).result -> extra.setCompetitionResults(index, entry)
            // Not better: the braking point (its latest score) still counts.
            rg.hasBrakingPoint() -> extra.setCompetitionResults(index, extra.getCompetitionResults(index).toBuilder()
                .setBrakingPoint(rg.brakingPoint).setPlayedAt(playedAt))
        }
    }

    /**
     * The main draw's prizes when it ends: ZenichiConfig.lua's 5th plate (本戦参加賞) to every car that raced it, its
     * 6th (本戦入賞) to the [PLACED] best (the qualifying plates come with the qualifying results: the game gives them).
     */
    private fun competitionPrizes(serial: Int) {
        val plates = data.competitions[competitionId(serial) - 1].plates
        if (plates.size < 6) return
        val main = best(competitionResults(serial).filter { it.second.period > 0 })
        for ((carId, _) in main) grant(carId, CarItem.newBuilder().setCategory(ItemCategory.CAT_NAME_PLATE).setItemId(plates[4]).setAmount(1).build())
        for ((carId, _) in main.take(PLACED)) grant(carId, CarItem.newBuilder().setCategory(ItemCategory.CAT_NAME_PLATE).setItemId(plates[5]).setAmount(1).build())
    }

    /** Every car's results in competition [serial]. */
    private fun competitionResults(serial: Int): List<Pair<Int, CompetitionResult>> =
        allCars().flatMap { (_, extra) -> extra.competitionResultsList.filter { it.serial == serial }.map { extra.carId to it } }

    // ---- expedition ----

    /** The game's id of expedition [serial]: the sugoroku's rounds in turn (GetMaxGhostExpeditionId: 5). */
    fun expeditionId(serial: Int = state.expedition.serial) = (serial - 1) % data.expeditionMeters.size + 1

    /** Its opponents' country: the game's list (0x141e0f630) in turn, without this shop's own. */
    private fun country(serial: Int) = COUNTRIES[(serial - 1) % COUNTRIES.size]

    private fun expeditionSchedule(event: EventStage, now: Int): GhostExpeditionSchedule {
        val schedule = GhostExpeditionSchedule.newBuilder().setGhostExpeditionId(expeditionId(event.serial))
            .setOpponentCountry(country(event.serial))
        if (calendar != null) {
            val expedition = anchored(Kind.EXPEDITION, event, now)
            val (start, end) = calendarWindow(Kind.EXPEDITION, expedition, 0)
            return schedule.setStartAt(start).setEndAt(end)
                .setAftereventEndAt(calendarRoundEnd(Kind.EXPEDITION, expedition)).build()
        }
        val on = event.stage == EXPEDITION_ON
        val start = if (on) now - DAY else now - WEEK - DAY
        val end = if (on) now + WEEK else now - HOUR
        return schedule.setStartAt(start).setEndAt(end)
            .setAftereventEndAt(if (on) end + AFTEREVENT_LENGTH else now + AFTEREVENT_LENGTH).build()
    }

    /** load_ghost_expedition_info's numbers for [carId]: null for another expedition than the current. */
    fun expeditionInfo(id: Int, carId: Int): Pair<ExpeditionProgress, Int>? {
        if (id != expeditionId()) return null
        val all = expeditions(state.expedition.serial)
        val mine = all.find { it.first == carId }?.second
            ?: ExpeditionProgress.newBuilder().setSerial(state.expedition.serial).setSugorokuPoint(0).setScore(0)
                .setPlays(0).build()
        return mine to all.sumOf { it.second.score }
    }

    /** The cars of the expedition ranked by score (the shop's ranking). */
    fun expeditionRanking(): List<Pair<Car, Int>> =
        expeditions(state.expedition.serial).sortedByDescending { it.second.score }
            .mapNotNull { (carId, progress) -> carById(carId)?.let { it to progress.score } }

    /** The overseas country's ghosts for [car] (its ghost level's default ghosts) on [path], and the wanted cars. */
    fun expeditionTargets(car: Car?, path: Int): Pair<List<GhostCar>, List<WantedTarget>> {
        val serial = state.expedition.serial
        val (area, ramp) = placeOfPath(path) ?: (0 to 0)
        val country = country(serial)
        fun ghost(of: Car, type: GhostType) = GhostCar.newBuilder().setCar(of.toBuilder().setCountry(country))
            .setArea(area).setRamp(ramp).setPath(path).setNonhuman(true).setType(type).build()
        val level = (car?.ghostLevel ?: 1).coerceIn(1, MAX_GHOST_LEVEL)
        val candidates = pool(level, Random.Default).take(OPPONENTS).map { ghost(it, GhostType.GHOST_REGION) }
        val wanted = WANTED_BONUS.withIndex().map { (i, bonus) -> serial * 10 + i + 1 to bonus }
            .filter { (id, _) -> id !in state.beatenWantedList }
            .mapNotNull { (id, bonus) ->
                pool(MAX_GHOST_LEVEL, Random(id)).firstOrNull()?.let { WantedTarget(ghost(it, GhostType.GHOST_REGION), id, bonus) }
            }
        return candidates to wanted
    }

    class WantedTarget(val ghost: GhostCar, val wantedId: Int, val bonus: Int)

    private fun expeditionResult(s: Events.Builder, rg: SaveGameResultRequest.GhostBattleResult, q: SaveGameResultRequest,
                                 player: Player.Builder, car: LoadCarResponse.Builder, extra: CarExtra.Builder) {
        if (!rg.hasExpeditionResult()) return
        val e = rg.expeditionResult
        val expedition = s.expedition
        if (e.ghostExpeditionId != expeditionId(expedition.serial)) return
        val progress = (if (extra.hasExpedition() && extra.expedition.serial == expedition.serial) extra.expedition.toBuilder()
            else ExpeditionProgress.newBuilder().setSerial(expedition.serial).setSugorokuPoint(0).setScore(0).setPlays(0))
        // The game's own totals after this race (0x1406f474d..0x1406f4840; every ghost battle during the expedition
        // sends them, its own races are the ones chosen as such).
        if (e.hasSugorokuPoint()) progress.sugorokuPoint = e.sugorokuPoint
        if (e.hasScore()) progress.score = e.score
        if (rg.selectionMethod == GhostSelectionMethod.GHOST_EXPEDITION) progress.plays = progress.plays + 1
        if (expedition.stage == AFTEREVENT) progress.addAllAftereventCars(rg.opponentsList.map { it.carId })
        if (e.wantedId != 0 && e.wantedId !in s.beatenWantedList) s.addBeatenWanted(e.wantedId)
        // The board's prizes (the game picks them from ghost_expedition_sugoroku.lua): the car's items to the car,
        // consumables to the player (unless the play's earned_user_items has them already); titles are the game's
        // own title stock (preserved_titles). The expedition's last meter is the last goal's: the board is done.
        val goal = data.expeditionMeters[expeditionId(expedition.serial) - 1].lastOrNull()
        for (item in e.earnedItemsList) {
            when (item.category) {
                in USER_CATEGORIES -> if (q.earnedUserItemsList.none { it.category == item.category && it.itemId == item.itemId }) {
                    player.addItems(item.toBuilder().setUserItemId(saves.newUserItemId()).setEarnedAt(q.playedAt))
                }
                ItemCategory.CAT_CAR_TITLE -> {}
                else -> {
                    val carItem = CarItem.newBuilder().setCategory(item.category).setItemId(item.itemId).setAmount(1).build()
                    if (!owned(car.ownedItemsList, carItem)) car.addOwnedItems(carItem)
                }
            }
            if (item.category == ItemCategory.CAT_METER && item.itemId == goal) progress.completed = true
        }
        extra.expedition = progress.build()
    }

    /** Every car's progress in expedition [serial]. */
    private fun expeditions(serial: Int): List<Pair<Int, ExpeditionProgress>> =
        allCars().mapNotNull { (_, extra) -> extra.expedition.takeIf { extra.hasExpedition() && it.serial == serial }?.let { extra.carId to it } }

    // ---- koshien ----

    /** The game's id of koshien [serial]: the koshien meters' rounds in turn (msgdb A191_5: 3 in 3.05.03). */
    fun koshienId(serial: Int = state.koshien.serial) = (serial - 1) % maxOf(1, data.koshienMeters.size / 2) + 1

    /**
     * The koshien stage's window around now, the others before and after it (the game's states 0..12, 0x140705ba0):
     * first and second qualifying, region final, national final (no periods: length 0), then the after-event.
     */
    private fun koshienSchedule(event: EventStage, now: Int): GhostKoshienSchedule {
        val koshien = if (calendar != null) anchored(Kind.KOSHIEN, event, now) else event
        val current = koshien.stage
        fun round(k: Int) = if (calendar != null) calendarWindow(Kind.KOSHIEN, koshien, k) else window(k, current, now)
        val q1 = round(0)
        val q2 = round(1)
        val region = round(2)
        val national = round(3)
        val afterStart = when {
            calendar != null -> national.second + HOUR
            current == KOSHIEN_AFTEREVENT -> now - HOUR
            else -> national.second + HOUR
        }
        val afterLength = calendar?.closing ?: AFTEREVENT_LENGTH
        return GhostKoshienSchedule.newBuilder().setKoshienId(koshienId(koshien.serial))
            .setQualifyingFirstPeriodStartAt(q1.first).setQualifyingFirstPeriodCloseAt(q1.second)
            .setQualifyingSecondPeriodStartAt(q2.first).setQualifyingSecondPeriodCloseAt(q2.second)
            .setRegionFinalStartAt(region.first).setRegionFinalCloseAt(region.second)
            .setKoshienStartAt(national.first).setKoshienCloseAt(national.second)
            .setLengthOfPeriod(0).setLengthOfInterval(0).setArea(KOSHIEN_AREA)
            .setAftereventStartAt(afterStart).setAftereventEndAt(afterStart + afterLength).build()
    }

    /** The start of the koshien stage on now: the game's koshien_period_id (0x1407055c0). */
    fun koshienPeriod(now: Int = clock()): Int {
        val schedule = koshienSchedule(state.koshien, now)
        return when (state.koshien.stage) {
            KOSHIEN_FIRST -> schedule.qualifyingFirstPeriodStartAt
            KOSHIEN_SECOND -> schedule.qualifyingSecondPeriodStartAt
            KOSHIEN_REGION -> schedule.regionFinalStartAt
            else -> schedule.koshienStartAt
        }
    }

    /** The koshien round on now (0..3; the after-event: none). */
    fun koshienRound(): Int? = state.koshien.stage.takeIf { it < KOSHIEN_AFTEREVENT }

    /**
     * Koshien [serial]'s prizes. The game names its koshien prizes (4 name plates and 2 meters per koshien, a title
     * per koshien) but not which is for what: the plates in turn for the rounds' participation and MVP, the meters
     * for the winner and the runner-up (a guess, docs/wm6r/w5-server.md「活动」).
     */
    private fun koshienPrize(serial: Int): GhostKoshienPrize {
        val k = koshienId(serial) - 1
        fun plate(i: Int) = item(ItemCategory.CAT_NAME_PLATE, data.koshienPlates.getOrNull(k * 4 + i) ?: 0)
        fun meter(i: Int) = item(ItemCategory.CAT_METER, data.koshienMeters.getOrNull(k * 2 + i) ?: 0)
        return GhostKoshienPrize.newBuilder()
            .setFirstParticipationPrize(plate(0)).setSecondParticipationPrize(plate(1))
            .setRegionParticipationPrize(plate(2)).setParticipationPrize(plate(3))
            .setFirstMvpPrize(plate(0)).setSecondMvpPrize(plate(1)).setRegionMvpPrize(plate(2)).setMvpPrize(plate(3))
            .setWinnerPrize(meter(0)).setSecondPlacePrize(meter(1))
            .setAftereventRivalMarker(item(ItemCategory.CAT_RIVAL_MARKER, 0))
            .setAftereventSpecialTitle(data.koshienTitles.getOrNull((serial - 1) % maxOf(1, data.koshienTitles.size)) ?: "")
            .build()
    }

    /**
     * At the national final's end: each car's prizes for the rounds it raced (with load_car, as the game takes them),
     * and the winner's meter to the national final's cars (this shop is the only one: it wins).
     */
    private fun koshienPrizes(serial: Int) {
        val prize = koshienPrize(serial)
        val participation = listOf(prize.firstParticipationPrize, prize.secondParticipationPrize,
            prize.regionParticipationPrize, prize.participationPrize)
        for ((carId, rounds) in koshienResults(serial).groupBy({ it.first }, { it.second.round })) {
            val items = rounds.distinct().sorted().map { participation[it] } +
                (if (KOSHIEN_NATIONAL in rounds) listOf(prize.winnerPrize) else emptyList())
            changeExtra(carId) { extra ->
                for (item in items.filter { it.itemId != 0 }) if (!owned(extra.koshienPrizesList, item)) extra.addKoshienPrizes(item)
            }
        }
    }

    /** load_ghost_koshien_info's numbers for [carId] in the round on now. */
    fun koshienInfo(carId: Int): Pair<Int?, List<Int>> {
        val round = koshienRound() ?: KOSHIEN_NATIONAL
        val ranking = best(koshienResults(state.koshien.serial).filter { it.second.round == round }
            .map { it.first to it.second.result })
        return ranking.find { it.first == carId }?.second to ranking.map { it.second }
    }

    /**
     * The koshien target of [round] and its trail id: a car of this server with a trail in the koshien's area (as
     * competitionTarget), else a default ghost of the round's level (the game drives it), from the round's first rival
     * shop ([rivalShops]).
     */
    fun koshienTarget(round: Int): Pair<GhostCar, Long>? {
        trailTarget(KOSHIEN_AREA, null)?.let { return it }
        val serial = state.koshien.serial
        val random = Random(serial * 10 + round)
        val (ramp, path) = randomPath(KOSHIEN_AREA, random)
        val car = pool(KOSHIEN_LEVELS.getOrElse(round) { MAX_GHOST_LEVEL }, random).firstOrNull() ?: return null
        return GhostCar.newBuilder().setCar(car.toBuilder().setRegionId(rivalShops(round).first().regionId))
            .setArea(KOSHIEN_AREA).setRamp(ramp).setPath(path).setNonhuman(true).build() to 0L
    }

    /**
     * The koshien round's other shops: [RIVAL_SHOPS] made-up shops in prefectures picked by the koshien and the round
     * (not this shop's), named as the game names one (「$1 未来研究所出張所」). The game shows them against this shop
     * (from the ranking: B175_2_1) and the target's shop.
     */
    fun rivalShops(round: Int): List<Place> {
        val regions = (1..PREFECTURES).filter { it != Wm6rServer.REGION_ID }
            .shuffled(Random(state.koshien.serial * 10 + round)).take(RIVAL_SHOPS)
        return regions.map { region ->
            Place.newBuilder().setPlaceId("JPN9%03d".format(region)).setShopName(data.shopName(region))
                .setRegionId(region).setCountry(Wm6rServer.COUNTRY).build()
        }
    }

    /** The koshien results of the round on now (or the last) by car, best first, with the car's counts. */
    fun koshienStandings(): List<Pair<Car, KoshienResult>> {
        val round = koshienRound() ?: KOSHIEN_NATIONAL
        return koshienResults(state.koshien.serial).filter { it.second.round == round }
            .sortedByDescending { it.second.result }.mapNotNull { (carId, r) -> carById(carId)?.let { it to r } }
    }

    private fun koshienResult(s: Events.Builder, rg: SaveGameResultRequest.GhostBattleResult, extra: CarExtra.Builder,
                              playedAt: Int) {
        if (!rg.hasKoshienId() || rg.koshienId == 0 || rg.selectionMethod != GhostSelectionMethod.GHOST_KOSHIEN) return
        val koshien = s.koshien
        if (rg.koshienId != koshienId(koshien.serial) || koshien.stage >= KOSHIEN_AFTEREVENT) return
        val result = rg.opponentsList.firstOrNull()?.result ?: return
        val index = extra.koshienResultsList.indexOfFirst { it.serial == koshien.serial && it.round == koshien.stage }
        val before = if (index >= 0) extra.getKoshienResults(index) else null
        val better = before == null || result > before.result
        val entry = KoshienResult.newBuilder().setSerial(koshien.serial).setRound(koshien.stage)
            .setResult(if (better) result else before!!.result)
            .setChallenges((before?.challenges ?: 0) + 1).setUpdates((before?.updates ?: 0) + if (better) 1 else 0)
            .setPlayedAt(playedAt).build()
        if (index < 0) extra.addKoshienResults(entry) else extra.setKoshienResults(index, entry)
    }

    /** A car's (or a player's) participant state from its results in the koshien on now. */
    private fun koshienState(koshien: EventStage, results: List<Pair<Int, KoshienResult>>): GhostKoshienParticipantState {
        val last = results.maxOfOrNull { it.second.round } ?: return GhostKoshienParticipantState.KOSHIEN_NOT_PARTICIPATED
        return when {
            last >= KOSHIEN_NATIONAL && koshien.stage == KOSHIEN_AFTEREVENT -> GhostKoshienParticipantState.KOSHIEN_WON
            last >= KOSHIEN_NATIONAL -> GhostKoshienParticipantState.KOSHIEN_PARTICIPATED
            last == KOSHIEN_REGION -> GhostKoshienParticipantState.KOSHIEN_REGION_PARTICIPATED
            last == KOSHIEN_SECOND -> GhostKoshienParticipantState.KOSHIEN_SECOND_QUALIFIED
            else -> GhostKoshienParticipantState.KOSHIEN_FIRST_QUALIFIED
        }
    }

    private fun koshienResults(serial: Int): List<Pair<Int, KoshienResult>> =
        allCars().flatMap { (_, extra) -> extra.koshienResultsList.filter { it.serial == serial }.map { extra.carId to it } }

    // ---- ghost bingo ----

    /** Car [carId]'s numbers on the current card (load_ghost_battle_info's acquired_bingo_numbers). */
    fun bingoNumbers(extra: CarExtra?): List<Int> =
        extra?.takeIf { it.bingoSerial == state.bingo.serial }?.bingoNumbersList.orEmpty()

    /** Opponents for the bingo challenge: default ghosts of [car]'s level in [area]. */
    fun bingoTargets(car: Car?, area: Int): List<GhostCar> {
        val (ramp, path) = randomPath(area)
        val level = (car?.ghostLevel ?: 1).coerceIn(1, MAX_GHOST_LEVEL)
        return pool(level, Random.Default).take(OPPONENTS).map {
            GhostCar.newBuilder().setCar(it).setArea(area).setRamp(ramp).setPath(path).setNonhuman(true).build()
        }
    }

    /**
     * The card's prizes, by lines made (1..3; the game's encoding of bingo_patterns is not known): custom frames, as
     * the game's other bingo gave (C211_1_4), picked by the card (this server's choice). The game hands bingo prizes
     * out at the terminal cabinet, which there is not: this server gives them to the car itself ([bingoResult]).
     */
    private fun bingoPrizes(serial: Int): List<BingoPrize> = (1..BINGO_LINES).map { lines ->
        val frames = data.customFrames
        BingoPrize.newBuilder().setBingoPatterns(lines).setCategory(ItemCategory.CAT_CUSTOM_FRAME)
            .setItemId(if (frames.isEmpty()) 0 else frames[((serial - 1) * BINGO_LINES + lines - 1) % frames.size]).build()
    }

    private fun bingoResult(s: Events.Builder, rg: SaveGameResultRequest.GhostBattleResult, player: Player.Builder,
                            car: LoadCarResponse.Builder, extra: CarExtra.Builder) {
        if (rg.selectionMethod == GhostSelectionMethod.GHOST_BINGO_CHALLENGE) player.bingoPlays = player.bingoPlays + 1
        val drawn = rg.opponentsList.map { it.bingoNumber }.filter { it != 0 && it in s.bingoNumbersList }
        if (drawn.isEmpty()) return
        val serial = s.bingo.serial
        val before = if (extra.bingoSerial == serial) extra.bingoNumbersList else emptyList()
        val after = (before + drawn).distinct()
        extra.bingoSerial = serial
        extra.clearBingoNumbers().addAllBingoNumbers(after)
        val prizes = bingoPrizes(serial)
        for (lines in lines(before) + 1..minOf(lines(after), BINGO_LINES)) {
            val prize = prizes[lines - 1]
            val item = CarItem.newBuilder().setCategory(prize.category).setItemId(prize.itemId).setAmount(1).build()
            if (item.itemId != 0 && !owned(car.ownedItemsList, item)) car.addOwnedItems(item)
        }
    }

    /** The lines (5 rows, 5 columns, 2 diagonals) of the current card that [numbers] fill (0x1402bacf0). */
    private fun lines(numbers: List<Int>): Int {
        val card = state.bingoNumbersList
        if (card.size < 25) return 0
        val have = numbers.toSet()
        fun full(cells: List<Int>) = cells.all { card[it] in have }
        val rows = (0 until 5).map { r -> (0 until 5).map { r * 5 + it } }
        val columns = (0 until 5).map { c -> (0 until 5).map { it * 5 + c } }
        val diagonals = listOf((0 until 5).map { it * 6 }, (0 until 5).map { it * 4 + 4 })
        return (rows + columns + diagonals).count(::full)
    }

    // ---- crowns ----

    /** Each area's crown holder: the car that took it here, else the game's default crown holder. */
    fun crowns(): List<Pair<Int, Car?>> = DefaultGhosts.CROWN_AREAS.map { area ->
        area to (state.crownsList.find { it.area == area }?.car ?: ghosts.crown(area)?.let(::played))
    }

    private fun crown(s: Events.Builder, path: Int, car: Car, playedAt: Int) {
        val area = placeOfPath(path)?.first ?: return
        val holder = CrownHolder.newBuilder().setArea(area).setCar(car).setAcquiredAt(playedAt).build()
        val index = s.crownsList.indexOfFirst { it.area == area }
        if (index < 0) s.addCrowns(holder) else s.setCrowns(index, holder)
        log.i("events: car ${car.carId} took the crown of area $area")
    }

    // ---- common ----

    /** Every saved car's extras (with its player's id). */
    private fun allCars(): List<Pair<Int, CarExtra>> = saves.all.flatMap { p -> p.carExtrasList.map { p.userId to it } }

    private fun carById(carId: Int): Car? = saves.byCar(carId)?.carsList?.find { it.car.carId == carId }?.car

    /** Default ghosts of ghost level [level] in [random] order ([played]); this server's cars when there are none. */
    private fun pool(level: Int, random: Random): List<Car> =
        ghosts.byLevel[level]?.shuffled(random)?.takeIf { it.isNotEmpty() }?.map(::played)
            ?: saves.all.flatMap { p -> p.carsList.map { it.car } }.shuffled(random)

    /**
     * Default ghost [car] as played here lately, as the game's own fill-ins are (0x140757be0, 0x140759220: this shop,
     * a day of the last week): the game refuses an event target without a last play date (PreparePlay:
     * 「InfoTarget::Impl::Swap(): no last play date」, then a network error and its own default opponent).
     */
    private fun played(car: Car): Car = car.toBuilder()
        .setLastPlayedAt(clock() - (1 + car.carId % 7) * DAY - car.carId % HOUR).setLastPlayedPlace(shop()).build()

    /** Gives [item] to car [carId] (in its items unless it has it). */
    private fun grant(carId: Int, item: CarItem) {
        val player = saves.byCar(carId)?.toBuilder() ?: return
        val car = player.carsBuilderList.first { it.car.carId == carId }
        if (owned(car.ownedItemsList, item)) return
        car.addOwnedItems(item)
        saves.save(player.build())
        log.i("events: car $carId given item ${item.category}/${item.itemId}")
    }

    /** Changes car [carId]'s extras. */
    private fun changeExtra(carId: Int, change: (CarExtra.Builder) -> Unit) {
        val player = saves.byCar(carId)?.toBuilder() ?: return
        val index = player.carExtrasList.indexOfFirst { it.carId == carId }
        val extra = (if (index >= 0) player.getCarExtras(index).toBuilder() else CarExtra.newBuilder().setCarId(carId)).also(change)
        if (index >= 0) player.setCarExtras(index, extra) else player.addCarExtras(extra)
        saves.save(player.build())
    }

    companion object {
        /** The events' state, next to the players' saves. */
        const val FILE = "events.pb"

        const val HOUR = 3600
        const val DAY = 24 * HOUR
        const val WEEK = 7 * DAY
        private const val AFTEREVENT_LENGTH = 3 * DAY

        // Competition stages; its main draw's periods; the places that win the main draw's second plate.
        const val QUALIFYING = 1
        const val MAIN_DRAW = 2
        const val RESULTS = 3
        const val MAIN_PERIODS = 3
        private const val PLACED = 3
        /** The braking point minigame's patterns (0x141226330: 8). */
        private const val MINIGAME_PATTERNS = 8

        // Expedition stages; the wanted cars' bonus (their level: 1..5, 0x1406fb860).
        const val EXPEDITION_ON = 1
        const val AFTEREVENT = 2
        private val WANTED_BONUS = listOf(2, 4, 10)
        /** The overseas countries the game knows (0x141e0f630: AUS CHN SGP IDN JPN HKG PHL THA), not this shop's. */
        private val COUNTRIES = listOf("AUS", "CHN", "SGP", "IDN", "HKG", "PHL", "THA")
        /** The item categories that are the player's, not a car's (UserItem). */
        private val USER_CATEGORIES = setOf(ItemCategory.CAT_CONSUMPTION_ITEM, ItemCategory.CAT_CAR_TICKET,
            ItemCategory.CAT_CAR_TICKET_FREE)

        // Koshien stages: its rounds (the game's round_id 0..3, 0x1407065f0), then the after-event.
        const val KOSHIEN_FIRST = 0
        const val KOSHIEN_SECOND = 1
        const val KOSHIEN_REGION = 2
        const val KOSHIEN_NATIONAL = 3
        const val KOSHIEN_AFTEREVENT = 4
        /** The area the koshien races in (the schedule's area: its use is not known; C1). */
        private const val KOSHIEN_AREA = 0
        /** The targets' ghost levels by round. */
        private val KOSHIEN_LEVELS = listOf(9, 10, 11, 11)
        /** Each koshien round's other shops (the title screen names 2), and the prefectures (JIS codes 1..47). */
        private const val RIVAL_SHOPS = 2
        private const val PREFECTURES = 47

        // Ghost bingo: its one stage, the lines that clear a card (bingo_cleared).
        const val BINGO_ON = 1
        const val BINGO_LINES = 3

        private const val MAX_GHOST_LEVEL = 11
        private const val OPPONENTS = 10
        /** The ranking's length the game reads (0x1406f8080). */
        private const val RANKING = 150
        /** The stages a calendar moves an event on at most at once (a server down for years has no more to catch up). */
        private const val MAX_CALENDAR_STEPS = 1000

        private fun stage(serial: Int, stage: Int, period: Int? = null): EventStage =
            EventStage.newBuilder().setSerial(serial).setStage(stage).apply { if (period != null) this.period = period }.build()

        /** Stage [k] of an event whose stage [current] is on: a week each, an hour apart, the current one from a day ago. */
        private fun window(k: Int, current: Int, now: Int): Pair<Int, Int> {
            val start = now - DAY + (k - current) * (WEEK + HOUR)
            return start to start + WEEK
        }

        /** Card [serial]'s 25 numbers: two-digit numbers 1..75, none twice (the game's card, 0x1402b8420). */
        private fun bingoCard(serial: Int): List<Int> = (1..75).shuffled(Random(serial)).take(25)

        private fun item(category: ItemCategory, id: Int) =
            CarItem.newBuilder().setCategory(category).setItemId(id).setAmount(1).build()

        private fun owned(items: List<CarItem>, item: CarItem) =
            items.any { it.category == item.category && it.itemId == item.itemId }

        /** Each car's best of [results] (car id, result), best first. */
        private fun best(results: List<Pair<Int, CompetitionResult>>): List<Pair<Int, Int>> =
            results.groupBy({ it.first }, { it.second.result }).map { (car, r) -> car to r.max() }.sortedByDescending { it.second }

        @JvmName("bestInts")
        private fun best(results: List<Pair<Int, Int>>): List<Pair<Int, Int>> =
            results.groupBy({ it.first }, { it.second }).map { (car, r) -> car to r.max() }.sortedByDescending { it.second }

        /** The trail id this server gives a car's trail in an area (ghost_trail's trail_id query). */
        fun trailId(carId: Int, area: Int): Long = carId.toLong() * 100 + area
    }
}
