package dev.wm6rport.server

import dev.wm6rport.proto.wm.Car
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The game's own default ghosts, read at run time from the user's game (data/ghost/, nothing of it in the repo): the
 * cars the game fills a ghost list with by level (default_ghost_jp.bin, 34166 cars) and its default shop crowns
 * (default_ghost_jp_crown.bin, 15). This server races them as the events' other players, driven by the game (no
 * trail: the files hold none). Each record is [RECORD] bytes, read the way the game's DefaultGhost::Load (0x1406bee20)
 * fills a Car with it (work/wm6r/re/events/REPORT.md「E」); the Japanese files, as the game picks for this shop's region.
 *
 * The game's ids for them (1.., 901..) are those of this server's own cars too, so each keeps its own plus [ID_BASE]:
 * a car id says whose it is.
 */
class DefaultGhosts(
    /** By level, as the game draws them (default_ghost_jp.bin). */
    val cars: List<Car>,
    /** The game's default crown holders (default_ghost_jp_crown.bin). */
    val crowns: List<Car>,
) {
    /** [cars] by ghost level (1..11), as the game draws them for a car of that level (GetGhostsFromLevel). */
    val byLevel: Map<Int, List<Car>> = cars.groupBy { it.ghostLevel }

    /**
     * The game's default crown holder of [area]: the file lists one per area, each title naming it (「Ｃ１の強者」 …),
     * in the order of [CROWN_AREAS].
     */
    fun crown(area: Int): Car? = crowns.getOrNull(CROWN_AREAS.indexOf(area))

    companion object {
        /** Added to a default ghost's own id. */
        const val ID_BASE = 800_000_000

        /** No default ghosts (no game to read them from: a desktop run, the tests that do not need them). */
        val NONE = DefaultGhosts(emptyList(), emptyList())

        /** [game]: the dump's root (data/ghost/ in it). Throws when a file cannot be read. */
        fun load(game: File): DefaultGhosts {
            val dir = File(game, "data/ghost")
            return DefaultGhosts(read(File(dir, "default_ghost_jp.bin").readBytes()),
                read(File(dir, "default_ghost_jp_crown.bin").readBytes()))
        }

        fun isDefault(carId: Int): Boolean = carId > ID_BASE

        /** The areas of default_ghost_jp_crown.bin's records in turn (by their titles: Hiroshima before Fukuoka). */
        val CROWN_AREAS = listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 18, 11, 12, 13)

        /** The records of one file, each a Car with every field the game's loader sets (and this shop's country). */
        internal fun read(bytes: ByteArray): List<Car> {
            require(bytes.size % RECORD == 0) { "default ghosts: ${bytes.size} bytes, not records of $RECORD" }
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return (0 until bytes.size / RECORD).map { i ->
                val at = i * RECORD
                fun u32(offset: Int) = b.getInt(at + offset)
                fun text(offset: Int, end: Int): String {
                    val stop = (at + offset until at + end).firstOrNull { bytes[it] == 0.toByte() } ?: (at + end)
                    return String(bytes, at + offset, stop - at - offset, Charsets.UTF_8)
                }
                Car.newBuilder().setCarId(ID_BASE + u32(0x00)).setRegionId(u32(0x04)).setName(text(0x08, 0x18))
                    .setManufacturer(u32(0x18)).setModel(u32(0x1c)).setVisualModel(u32(0x20))
                    .setDefaultColor(u32(0x24)).setCustomColor(u32(0x28)).setWheel(u32(0x2c)).setWheelColor(u32(0x30))
                    .setAero(u32(0x34)).setBonnet(u32(0x3c)).setWing(u32(0x40)).setMirror(u32(0x44))
                    .setNeon(u32(0x4c)).setTrunk(u32(0x50)).setTunePower(u32(0x54)).setTuneHandling(u32(0x58))
                    .setGhostLevel(u32(0x5c)).setTitle(text(0x60, 0x7c)).setLevel(u32(0x7c))
                    .setPlate(0).setPlateColor(0).setPlateNumber(0).setCountry(Wm6rServer.COUNTRY)
                    .build()
            }
        }

        /** One record's size (0x88). */
        private const val RECORD = 136
    }
}
