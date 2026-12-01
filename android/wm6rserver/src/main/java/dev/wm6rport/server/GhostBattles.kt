package dev.wm6rport.server

import dev.wm6rport.proto.wm.ErrorCode
import dev.wm6rport.proto.wm.GhostCar
import dev.wm6rport.proto.wm.GhostType
import dev.wm6rport.proto.wm.PathSelectionMethod
import dev.wm6rport.proto.wm.SearchCarsByLevelRequest
import dev.wm6rport.proto.wm.SearchCarsByLevelResponse
import dev.wm6rport.proto.wm.SearchCarsRequest
import dev.wm6rport.proto.wm.SearchCarsResponse

/**
 * Ghost battle opponents on a server where this player is the only one (docs/wm6r/w5-server.md). The game asks for
 * opponents (search_cars: by place, region, manufacturer, ...; search_cars_by_level) and waits until it gets some:
 * an answer without any leaves it at 「ただいま通信中です」. As the community server Bayshore answers: the cars on
 * this server (the player's own too), of the manufacturer asked for if there are any, at most [OPPONENTS] in random
 * order; one with a saved trail in the area races it (a human ghost), the others the game drives itself (nonhuman,
 * GHOST_DEFAULT). The race starts on one of the area's ramps and paths ([AREA_PATHS]), the trail's own if an
 * opponent has one (a trail follows its path).
 */
fun GameApi.ghostBattles(saves: Wm6rSaves) {
    method("search_cars", SearchCarsRequest.parser()) { q ->
        saves.locked {
            val found = opponents(saves, q.area, q.selectManufacturer.takeIf { q.hasSelectManufacturer() })
            SearchCarsResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS).setRamp(found.ramp).setPath(found.path)
                .addAllGhosts(found.ghosts).setSelectionMethod(PathSelectionMethod.PATH_NORMAL)
        }
    }
    method("search_cars_by_level", SearchCarsByLevelRequest.parser()) { q ->
        saves.locked {
            val found = opponents(saves, q.area, null)
            SearchCarsByLevelResponse.newBuilder().setError(ErrorCode.ERR_SUCCESS).setRamp(found.ramp)
                .setPath(found.path).addAllGhosts(found.ghosts).setSelectionMethod(PathSelectionMethod.PATH_NORMAL)
        }
    }
}

private class Opponents(val ramp: Int, val path: Int, val ghosts: List<GhostCar>)

private fun opponents(saves: Wm6rSaves, area: Int, manufacturer: Int?): Opponents {
    val cars = saves.all.flatMap { player -> player.carsList.map { it.car } }
    val pool = manufacturer?.let { m -> cars.filter { it.manufacturer == m } }?.ifEmpty { null } ?: cars
    val chosen = pool.shuffled().take(OPPONENTS)
    val trails = chosen.associate { it.carId to saves.ghost(it.carId, area) }
    val (ramp, path) = trails.values.filterNotNull().firstOrNull()?.let { it.ramp to it.path } ?: randomPath(area)
    val ghosts = chosen.map { car ->
        val ghost = GhostCar.newBuilder().setCar(car).setArea(area).setRamp(ramp).setPath(path)
        val trail = trails[car.carId]?.takeIf { it.path == path }
        if (trail != null) {
            ghost.setNonhuman(false).setType(GhostType.GHOST_NORMAL).setTrailId(car.carId.toLong() * 100 + area)
        } else {
            ghost.setNonhuman(true).setType(GhostType.GHOST_DEFAULT)
        }
        ghost.build()
    }
    return Opponents(ramp, path, ghosts)
}

/** A ramp of [area] (C1 for an area that is not raced) and a path from it, at random ([random]). */
internal fun randomPath(area: Int, random: kotlin.random.Random = kotlin.random.Random): Pair<Int, Int> {
    val ramps = AREA_PATHS[area] ?: AREA_PATHS.getValue(0)
    val ramp = ramps.keys.sorted().random(random)
    return ramp to ramps.getValue(ramp).random(random)
}

/** The area and ramp [path] starts from; null for a path no area has. */
internal fun placeOfPath(path: Int): Pair<Int, Int>? {
    for ((area, ramps) in AREA_PATHS) for ((ramp, paths) in ramps) if (path in paths) return area to ramp
    return null
}

/** The areas ghost battles race in (0..13 and 18). */
internal val GHOST_AREAS: Set<Int> get() = AREA_PATHS.keys

/** The opponents the game takes at most (its list of 10). */
private const val OPPONENTS = 10

/**
 * Each ghost battle area's ramps and their paths, by the game's numbering (as the community server Bayshore lists
 * them, util/ghost/ghost_area.ts; areas 14-17 are not raced).
 */
private val AREA_PATHS: Map<Int, Map<Int, IntRange>> = mapOf(
    0 to mapOf(0 to 0..2, 1 to 3..3, 2 to 4..6, 3 to 7..9), // C1
    1 to mapOf(4 to 10..12, 5 to 13..15), // New Belt Line
    2 to mapOf(6 to 16..16, 7 to 17..17), // Shibuya, Shinjuku
    3 to mapOf(8 to 18..18, 9 to 19..19), // Ikebukuro
    4 to mapOf(10 to 20..22, 11 to 23..23, 12 to 24..24, 13 to 25..26), // Wangan
    5 to mapOf(14 to 27..27, 15 to 28..29, 16 to 30..31, 17 to 32..33), // Yokohane
    6 to mapOf(18 to 34..35, 19 to 36..36, 20 to 37..37), // Yaesu
    7 to mapOf(21 to 38..39, 22 to 40..42, 23 to 43..45, 24 to 46..48), // Yokohama
    8 to mapOf(25 to 49..49), // Nagoya
    9 to mapOf(26 to 50..53), // Osaka
    10 to mapOf(27 to 54..54, 28 to 55..55), // Kobe
    11 to mapOf(29 to 58..58, 30 to 59..59, 31 to 60..60, 32 to 61..61), // Fukuoka
    12 to mapOf(33 to 62..62, 34 to 63..63), // Hakone
    13 to mapOf(35 to 64..64, 36 to 65..65), // Mt. Taikan
    18 to mapOf(37 to 56..56, 38 to 57..57), // Hiroshima
)
