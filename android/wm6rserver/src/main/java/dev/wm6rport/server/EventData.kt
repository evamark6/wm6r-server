package dev.wm6rport.server

import java.io.File

/**
 * What the online events (Wm6rEvents) take from the user's own game, read at run time (nothing of it in the repo;
 * work/wm6r/re/events/REPORT.md): the ghost competitions the game has content for, their areas and name plates; the
 * expeditions' meters; the koshien's name plates, meters and titles; the custom frames.
 */
class EventData(
    /** The ghost competitions by the game's id (1..), as data_jp/menu/Zenichi/ZenichiConfig.lua lists them. */
    val competitions: List<Competition>,
    /** Each expedition's meters (by the game's id 1..: ghost_expedition_sugoroku.lua's ItemTable[CAT_METER]). */
    val expeditionMeters: List<List<Int>>,
    /** The koshien mode's name plates (ZenichiConfig.lua's NAME_PLATE_INFO rows marked 「甲子園モード」). */
    val koshienPlates: List<Int>,
    /** The koshien meters (msgdb A191_5_<n>: 「第１回　湾岸甲子園」 …), by number. */
    val koshienMeters: List<Int>,
    /** The koshien titles (msgdb A061_29_<even>: 「１回甲子園激闘の地」 …), by koshien. */
    val koshienTitles: List<String>,
    /** The custom frames' item ids (Customframe.lua). */
    val customFrames: List<Int>,
    /** The prefectures' names by JIS code − 1 (msgdb B075_1_0.., 北海道 …). */
    val prefectures: List<String> = emptyList(),
    /** The game's name for a made-up shop, $1 its prefecture (msgdb B071_117_0: 「$1 未来研究所出張所」). */
    val shopNameTemplate: String = "$1",
) {
    /** A made-up shop's name in prefecture [region] (JIS code). */
    fun shopName(region: Int): String = shopNameTemplate.replace("$1", prefectures.getOrElse(region - 1) { "" }).trim()

    /** A ghost competition: its area (from its name, 「第21回 広島エリア」) and its 6 name plates (qualifying 4, main 2). */
    class Competition(val area: Int, val plates: List<Int>)

    companion object {
        /** Nothing (no game: a desktop run, tests): the events run without prizes. */
        val NONE = EventData(listOf(Competition(0, emptyList())), listOf(emptyList()), emptyList(), emptyList(),
            emptyList(), emptyList())

        /** [game]: the dump's root. Throws when a file cannot be read or does not hold what it should. */
        fun load(game: File): EventData {
            val jp = File(game, "data_jp")
            val zenichi = File(jp, "menu/Zenichi/ZenichiConfig.lua").readText(Charsets.UTF_8)
            val messages = Wm6rGameData.messages(File(jp, "msgdb/msgdb.lua"))
            val koshienMeters = messages.mapNotNull { (id, text) ->
                METER_ID.matchEntire(id)?.groupValues?.get(1)?.toInt()?.takeIf { "湾岸甲子園" in text }
            }.sorted()
            val koshienTitles = messages.mapNotNull { (id, text) ->
                KOSHIEN_TITLE_ID.matchEntire(id)?.groupValues?.get(1)?.toInt()?.takeIf { it % 2 == 0 }?.let { it to text }
            }.sortedBy { it.first }.map { it.second }
            val plates = Wm6rGameData.luaRows(File(jp, "menu/Zenichi/ZenichiConfig.lua"), "NAME_PLATE_INFO")
            return EventData(
                competitions = competitions(zenichi),
                expeditionMeters = luaGroups(File(jp, "platform_parameters/lua/ghost_expedition_sugoroku.lua")
                    .readText(Charsets.UTF_8), "[CAT_METER]"),
                koshienPlates = plates.filterValues { "甲子園" in it }.keys.sorted(),
                koshienMeters = koshienMeters,
                koshienTitles = koshienTitles,
                customFrames = Wm6rGameData.luaRows(File(jp, "menu/menuTex/Customframe/Customframe.lua"),
                    "CUSTOM_FRAME_INFO").keys.sorted(),
                prefectures = (0 until PREFECTURES).map { messages["B075_1_$it"] ?: error("msgdb: no B075_1_$it") },
                shopNameTemplate = messages["B071_117_0"] ?: "$1",
            ).also {
                require(it.competitions.isNotEmpty() && it.expeditionMeters.isNotEmpty()) { "$game: no events data" }
            }
        }

        /** ZENICH_INFO's entries: `-- 第21回 広島エリア` heads each, its `NAME_PLATE = { 230, … }` follows. */
        internal fun competitions(text: String): List<Competition> {
            val start = text.indexOf("ZENICH_INFO")
            val end = text.indexOf("NAME_PLATE_INFO")
            require(start >= 0 && end > start) { "ZenichiConfig.lua: no ZENICH_INFO" }
            return COMPETITION.findAll(text.substring(start, end)).map { m ->
                val name = m.groupValues[1]
                val area = AREA_NAMES.entries.firstOrNull { it.key in name }?.value
                    ?: error("ZenichiConfig.lua: no area in 「$name」")
                Competition(area, NUMBER.findAll(m.groupValues[2]).map { it.value.toInt() }.toList())
            }.toList()
        }

        /** A Lua table's entry [key] = { { 1, 2 }, { 3, 4 }, … }: its groups' numbers (outside comments). */
        internal fun luaGroups(text: String, key: String): List<List<Int>> {
            val start = text.indexOf("$key = {")
            require(start >= 0) { "no $key" }
            val groups = mutableListOf<List<Int>>()
            var depth = 0
            var current = StringBuilder()
            for (line in text.substring(start).lineSequence()) {
                val code = line.substringBefore("--")
                for (c in code) {
                    when (c) {
                        '{' -> { depth++; if (depth == 2) current = StringBuilder() }
                        '}' -> {
                            if (depth == 2) groups += NUMBER.findAll(current).map { it.value.toInt() }.toList()
                            depth--
                            if (depth == 0) return groups
                        }
                        else -> if (depth == 2) current.append(c)
                    }
                }
                if (depth == 2) current.append(' ')
            }
            error("$key: no end")
        }

        /** The game's area numbers by the names its data uses (GhostBattles' AREA_PATHS). */
        private val AREA_NAMES = linkedMapOf("Ｃ１" to 0, "新環状" to 1, "池袋" to 3, "渋谷" to 2, "湾岸" to 4,
            "横羽" to 5, "八重洲" to 6, "横浜" to 7, "名古屋" to 8, "大阪" to 9, "神戸" to 10, "福岡" to 11,
            "箱根" to 12, "大観山" to 13, "広島" to 18)

        private const val PREFECTURES = 47

        private val COMPETITION = Regex("""--\s*(第\d+回[^\n]*)\n.*?NAME_PLATE\s*=\s*\{(.*?)\}""", RegexOption.DOT_MATCHES_ALL)
        private val NUMBER = Regex("""\d+""")
        private val METER_ID = Regex("""A191_5_(\d+)""")
        private val KOSHIEN_TITLE_ID = Regex("""A061_29_(\d+)""")
    }
}
