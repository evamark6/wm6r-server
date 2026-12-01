package dev.wm6rport.server

import java.io.File

/** One unlockable item: its id (CarItem's item_id) and the game's name for it (or none). */
class Wm6rItem(val id: Int, val name: String?)

/**
 * What 改卡 needs from the user's own Wangan 6RR, read from its files at run time (nothing of it in the repo): the
 * titles, the items' names, the name entry's keyboard (docs/wm6r/w5-server.md「改卡」). Throws when a file cannot be read.
 */
class Wm6rGameData private constructor(
    /** Every title the game has, once each (a card keeps titles as their text). */
    val titles: List<String>,
    private val items: Map<Wm6rStock, List<Wm6rItem>>,
    /** What the car name entry's keyboard enters. */
    val nameChars: Set<Char>,
) {
    fun items(stock: Wm6rStock): List<Wm6rItem> = items.getValue(stock)

    companion object {
        /** [game]: the dump's root (wmn6r.exe, data_jp/ and the rest). */
        fun load(game: File): Wm6rGameData {
            val messages = messages(File(game, "data_jp/msgdb/msgdb.lua"))
            val menu = File(game, "data_jp/menu")
            val listed = mapOf(
                Wm6rStock.CUSTOM_FRAME to luaRows(File(menu, "menuTex/Customframe/Customframe.lua"), "CUSTOM_FRAME_INFO"),
                Wm6rStock.NAME_PLATE to luaRows(File(menu, "Zenichi/ZenichiConfig.lua"), "NAME_PLATE_INFO"),
            )
            val items = Wm6rStock.entries.associateWith { stock ->
                val names = listed[stock] ?: stock.messages?.let { prefix -> stock.ids.associateWith { messages["${prefix}_$it"] } }
                val ids = listed[stock]?.keys?.filter { it in stock.ids } ?: stock.ids
                ids.map { Wm6rItem(it, names?.get(it)) }
            }
            return Wm6rGameData(titles(messages), items, nameChars(File(game, "wmn6r.exe")))
        }

        /**
         * The titles: msgdb's A061_<group>_<even n> (the odd ones are each title's empty second line, 「（２行目）」),
         * by group and number; honor.bin, which the game looks titles up in, has 24 of its 29 groups in the same order.
         */
        internal fun titles(messages: Map<String, String>): List<String> = messages.entries
            .mapNotNull { (id, text) ->
                TITLE_ID.matchEntire(id)?.groupValues?.let { (_, group, n) -> Triple(group.toInt(), n.toInt(), text) }
            }
            .filter { it.second % 2 == 0 && it.third.isNotBlank() && "（２行目）" !in it.third }
            .sortedWith(compareBy({ it.first }, { it.second }))
            .map { it.third }.distinct()

        /** A Lua table [name]'s rows `{ id, … }, -- name` (the frames', the name plates'): id to the comment's name. */
        internal fun luaRows(file: File, name: String): Map<Int, String> {
            val text = file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            val start = text.indexOf("$name\t").takeIf { it >= 0 } ?: text.indexOf("$name ")
            require(start >= 0) { "$file: no $name" }
            val out = LinkedHashMap<Int, String>()
            for (line in text.substring(start).lineSequence().drop(1)) {
                if (line.trim() == "}") break
                val m = LUA_ROW.find(line) ?: continue
                out[m.groupValues[1].toInt()] = m.groupValues[2].trim()
            }
            require(out.isNotEmpty()) { "$file: $name has no rows" }
            return out
        }

        /**
         * The car name entry's keyboard (0x1411e35d0, file offset 0x11e1bd0 in this build: the import checks its
         * SHA-1): 8 tables of 64 UTF-16 (60 keys): katakana, its voiced and half-voiced forms, hiragana and its, upper
         * and lower case letters (with digits and symbols). ゛ and ゜ change the previous kana; U+3000 marks a key
         * without a voiced form, 0 the padding.
         */
        internal fun nameChars(exe: File): Set<Char> {
            val bytes = ByteArray(KEYBOARD_LEN)
            java.io.RandomAccessFile(exe, "r").use { it.seek(KEYBOARD_AT); it.readFully(bytes) }
            val keys = String(bytes, Charsets.UTF_16LE)
            require(keys.startsWith("アイウエオ")) { "$exe: no name entry keyboard at ${"%#x".format(KEYBOARD_AT)}" }
            return keys.filter { it != '\u0000' && it != '\u3000' && it != '゛' && it != '゜' }.toSet()
        }

        private const val KEYBOARD_AT = 0x11e1bd0L
        private const val KEYBOARD_LEN = 8 * 64 * 2

        /** data_jp/msgdb/msgdb.lua: `{ MessageID = "…", Message = "…" }` entries (UTF-8 with a BOM). */
        internal fun messages(file: File): Map<String, String> {
            val text = file.readText(Charsets.UTF_8).removePrefix("\uFEFF")
            val out = LinkedHashMap<String, String>()
            for (m in MESSAGE.findAll(text)) out[m.groupValues[1]] = unescape(m.groupValues[2])
            require(out.isNotEmpty()) { "$file: no messages" }
            return out
        }

        private fun unescape(s: String) = if ('\\' !in s) s else s.replace(ESCAPE) { m ->
            when (val c = m.groupValues[1]) {
                "n" -> "\n"
                "t" -> "\t"
                else -> c
            }
        }

        private val MESSAGE = Regex("""MessageID = "([^"]*)",\s*Message = "((?:[^"\\]|\\.)*)"""")
        private val ESCAPE = Regex("""\\(.)""")
        private val TITLE_ID = Regex("""A061_(\d+)_(\d+)""")
        // (Android's ICU regex wants a } escaped, the desktop's does not.)
        private val LUA_ROW = Regex("""^\s*\{\s*(\d+)\s*,.*\},?\s*--\s*(.+)$""")
    }
}
