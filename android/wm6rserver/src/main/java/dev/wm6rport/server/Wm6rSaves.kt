package dev.wm6rport.server

import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Message
import dev.arcadeport.server.ServerLog
import dev.arcadeport.server.writeAtomically
import dev.wm6rport.proto.wm.GhostTrail
import dev.wm6rport.proto.wm.TutorialType
import dev.wm6rport.server.save.Events
import dev.wm6rport.server.save.Player
import java.io.File

/**
 * The players' saves in [root] (docs/wm6r/w5-server.md):
 *  - `players/<user id>.pb`: one file per player (wm6r_save.proto's Player), read at start and kept in memory,
 *    rewritten whole on every change;
 *  - `ghosts/<car id>-<area>.pb`: each car's latest ghost trail per area (the game's GhostTrail), read when asked
 *    for (tens of kB each: kept out of the player's file).
 * Every write is atomic (writeAtomically: a crash leaves the old or the new file, never a cut one). A player's file
 * that does not parse is kept aside (`.bad`) rather than overwritten. User and user item ids count up from the
 * highest saved (0 is the game's "none"), car ids from above [FIRST_CAR_ID] (saves from before are moved there on
 * opening: [moveCarIds]). A request's lookup, change and save run together under [locked]: the game sends requests
 * over several connections at once.
 * Every car is kept normalized ([normalized]: on reading and on saving), so whatever gives the game a car (load_user,
 * load_car, ghost opponents) gives it a region and a country, and its ghost battle score.
 */
class Wm6rSaves(private val root: File, private val log: ServerLog) {
    private val dir = File(root, "players")
    private val ghostDir = File(root, "ghosts")
    private val players = mutableMapOf<Int, Player>()
    private var nextUserId: Int
    private var nextCarId: Int
    private var nextUserItemId: Int

    init {
        dir.mkdirs()
        ghostDir.mkdirs()
        for (file in dir.listFiles { f -> f.name.endsWith(".pb") }.orEmpty()) {
            val player = runCatching { Player.parseFrom(file.readBytes()) }.getOrNull()
            if (player == null) {
                log.e("saves: $file does not parse, kept as .bad")
                file.renameTo(File(dir, "${file.name}.bad"))
                continue
            }
            players[player.userId] = normalized(player)
        }
        moveCarIds()
        nextUserId = (players.keys.maxOrNull() ?: 0) + 1
        nextCarId = maxOf(players.values.flatMap { it.carsList }.maxOfOrNull { it.car.carId } ?: 0, FIRST_CAR_ID) + 1
        nextUserItemId = (players.values.flatMap { it.itemsList }.maxOfOrNull { it.userItemId } ?: 0) + 1
        log.i("saves: ${players.size} players in $dir")
    }

    fun <T> locked(block: () -> T): T = synchronized(this, block)

    val all: Collection<Player> get() = players.values

    fun byUser(userId: Int): Player? = players[userId]

    fun byCard(chipId: String, accessCode: String): Player? =
        players.values.find { it.chipId == chipId && it.accessCode == accessCode }

    fun byCar(carId: Int): Player? = players.values.find { player -> player.carsList.any { it.car.carId == carId } }

    /** A new player for this card (every tutorial still to show), not saved yet. */
    fun newPlayer(chipId: String, accessCode: String): Player =
        Player.newBuilder().setUserId(nextUserId++).setChipId(chipId).setAccessCode(accessCode)
            .addAllTutorials(List(TUTORIALS) { false }).build()

    fun newCarId(): Int = nextCarId++

    fun newUserItemId(): Int = nextUserItemId++

    fun save(player: Player) {
        val normalized = normalized(player)
        players[normalized.userId] = normalized
        File(dir, "${normalized.userId}.pb").writeAtomically(normalized.toByteArray())
    }

    fun saveGhost(trail: GhostTrail) = ghostFile(trail.carId, trail.area).writeAtomically(trail.toByteArray())

    /** Car [carId]'s ghost trail in [area], if it has one that parses. */
    fun ghost(carId: Int, area: Int): GhostTrail? {
        val file = ghostFile(carId, area)
        if (!file.exists()) return null
        return runCatching { GhostTrail.parseFrom(file.readBytes()) }.getOrNull()
            ?: null.also { log.e("saves: $file does not parse") }
    }

    /** Car [carId]'s ghost trails, one per area it has one in (that parses). */
    fun ghosts(carId: Int): List<GhostTrail> =
        ghostDir.listFiles { f -> f.name.startsWith("$carId-") && f.name.endsWith(".pb") }.orEmpty().sortedBy { it.name }
            .mapNotNull { runCatching { GhostTrail.parseFrom(it.readBytes()) }.getOrNull()?.takeIf { t -> t.carId == carId } }

    fun deleteGhosts(carId: Int) {
        ghostDir.listFiles { f -> f.name.startsWith("$carId-") }.orEmpty().forEach(File::delete)
    }

    private fun ghostFile(carId: Int, area: Int) = File(ghostDir, "$carId-$area.pb")

    /**
     * Cars saved before car ids started above [FIRST_CAR_ID] (they counted from 1, as the game's own default ghosts
     * do) moved there: id + FIRST_CAR_ID, in the players' files, the events' state and the ghost trails (their files
     * renamed). Only the players' car ids are changed; any other number (a default ghost raced) stays. The players'
     * files go last, so an opening cut short is finished by the next: its map comes from the players' files still
     * holding old ids, and an id already moved is not in it.
     */
    private fun moveCarIds() {
        val old = players.values.flatMap { player -> player.carsList.map { it.car.carId } }.filter { it < FIRST_CAR_ID }.toSet()
        if (old.isEmpty()) return
        val moved = { id: Int -> if (id in old) id + FIRST_CAR_ID else id }
        val events = File(root, Wm6rEvents.FILE)
        if (events.exists()) {
            runCatching { Events.parseFrom(events.readBytes()) }.getOrNull()
                ?.let { events.writeAtomically(withCarIds(it, moved).toByteArray()) }
                ?: log.e("saves: $events does not parse, its car ids not moved")
        }
        for (file in ghostDir.listFiles { f -> f.name.endsWith(".pb") }.orEmpty()) {
            val trail = runCatching { GhostTrail.parseFrom(file.readBytes()) }.getOrNull() ?: continue
            if (trail.carId !in old) continue
            saveGhost(withCarIds(trail, moved))
            file.delete()
        }
        for (player in players.values.toList()) {
            if (player.carsList.any { it.car.carId in old }) save(withCarIds(player, moved))
        }
        log.i("saves: ${old.size} cars moved to ids above $FIRST_CAR_ID")
    }

    /**
     * [player] with every car in this shop's region and country where the car has none: the game's create_car sends
     * neither a country (its plate then reads FRA once the car comes back without one, not the region's 東京) nor
     * always a region (beating a ghost of region 0 crashes the game, per the community server Bayshore). And with
     * each car's ghost battle score (rg_score) its wins, for saves from before the server kept it: the game counts the
     * wins still needed for the expedition from it (「あと(50−rg_score)撃破」, docs/wm6r/w5-server.md「活动」).
     */
    private fun normalized(player: Player): Player {
        if (player.carsList.all { it.car.regionId != 0 && it.car.hasCountry() && it.rgScore >= it.rgWinCount }) {
            return player
        }
        val builder = player.toBuilder()
        for (saved in builder.carsBuilderList) {
            val car = saved.carBuilder
            if (car.regionId == 0) car.regionId = Wm6rServer.REGION_ID
            if (!car.hasCountry()) car.country = Wm6rServer.COUNTRY
            if (saved.rgScore < saved.rgWinCount) saved.rgScore = saved.rgWinCount
        }
        return builder.build()
    }

    companion object {
        /**
         * Car ids this server gives start above this: clear of the game's own default ghosts (car ids up to 167980
         * in 3.05.03's data/ghost/default_ghost_{jp,en,cn}{,_crown,_fixed}.bin; jp up to 133605), which the game
         * takes for AI cars by their id (IsDefaultGhost 0x1406c0000, docs/wm6r/w5-server.md「车号」), and below the
         * ones this server gives the default ghosts it sends (DefaultGhosts.ID_BASE).
         */
        const val FIRST_CAR_ID = 1_000_000

        /** The fields that hold a car id, in the saves' messages at any depth (wm6r_save.proto, wm.proto). */
        internal val CAR_ID_FIELDS = setOf("car_id", "afterevent_cars")

        /** TutorialType's highest number + 1. */
        private val TUTORIALS = TutorialType.getDescriptor().values.maxOf { it.number } + 1

        /** [message] with every car id in it ([CAR_ID_FIELDS], at any depth) mapped by [moved]. */
        @Suppress("UNCHECKED_CAST")
        internal fun <T : Message> withCarIds(message: T, moved: (Int) -> Int): T {
            val builder = message.toBuilder()
            for ((field, value) in message.allFields) {
                when {
                    field.javaType == FieldDescriptor.JavaType.MESSAGE -> if (field.isRepeated) {
                        (value as List<Message>).forEachIndexed { i, m -> builder.setRepeatedField(field, i, withCarIds(m, moved)) }
                    } else {
                        builder.setField(field, withCarIds(value as Message, moved))
                    }
                    field.name in CAR_ID_FIELDS -> if (field.isRepeated) {
                        (value as List<Int>).forEachIndexed { i, id -> builder.setRepeatedField(field, i, moved(id)) }
                    } else {
                        builder.setField(field, moved(value as Int))
                    }
                }
            }
            return builder.build() as T
        }
    }
}
