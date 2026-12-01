package dev.wm6rport.server

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The game's files read for 改卡 (Wm6rGameData): a made-up msgdb, and the user's own game when it is there. */
class Wm6rGameDataTest {
    @Test
    fun titlesAreTheEvenOnesOfA061OnceEach() {
        val dir = Files.createTempDirectory("wm6r-game").toFile()
        File(dir, "data_jp/msgdb").mkdirs()
        File(dir, "data_jp/msgdb/msgdb.lua").writeText("﻿MessageList = {\n" + listOf(
            "A061_2_0" to "称号Ｃ", "A061_2_1" to "称号Ｃ（２行目）", "A061_1_0" to "称号Ａ",
            "A061_1_1" to "称号Ａ（２行目）", "A061_1_2" to "\\\"Ｒ\\\"の称号", "A061_3_0" to "称号Ａ", "B061_8_0" to "第1話",
        ).joinToString("") { (id, text) -> "\t{\n\t\tMessageID = \"$id\",\n\t\tMessage = \"$text\",\n\t},\n" } + "}\n")
        assertEquals(listOf("称号Ａ", "\"Ｒ\"の称号", "称号Ｃ"),
            Wm6rGameData.titles(Wm6rGameData.messages(File(dir, "data_jp/msgdb/msgdb.lua"))))
    }

    /** work/ (not in the repo): skipped without the user's game. */
    @Test
    fun theUsersGame() {
        val game = File("../../work/wm6r/game")
        assumeTrue(File(game, "data_jp/msgdb/msgdb.lua").exists(), "no game in $game")
        val data = Wm6rGameData.load(game)
        assertEquals(9446, data.titles.size)
        assertTrue(data.titles.none { it.isBlank() || "（２行目）" in it })
        assertEquals(mapOf(Wm6rStock.AURA_MOTIF to 47, Wm6rStock.METER to 49, Wm6rStock.BGM to 6, Wm6rStock.NAME_PLATE to 276,
            Wm6rStock.CUSTOM_FRAME to 183, Wm6rStock.WINDOW_DECORATION to 60, Wm6rStock.RIVAL_MARKER to 83, Wm6rStock.STAMP to 179,
            Wm6rStock.TERMINAL_BACKGROUND to 25), Wm6rStock.entries.associateWith { data.items(it).size })
        for (stock in listOf(Wm6rStock.CUSTOM_FRAME, Wm6rStock.NAME_PLATE, Wm6rStock.METER, Wm6rStock.WINDOW_DECORATION, Wm6rStock.RIVAL_MARKER, Wm6rStock.STAMP, Wm6rStock.TERMINAL_BACKGROUND)) {
            assertTrue(data.items(stock).all { it.name != null }, "$stock: an item without a name")
        }
        assertTrue("アヴがぱＡｚ０－＿★’。".all { it in data.nameChars })
        assertTrue("ー　漢 ゛".none { it in data.nameChars })
    }
}
