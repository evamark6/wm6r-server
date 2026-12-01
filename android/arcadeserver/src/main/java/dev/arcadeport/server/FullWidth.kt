package dev.arcadeport.server

/**
 * [text] as the games' name entry keyboards enter it (IDAC's, IDZ's: their Latin letters, digits and symbols are full
 * width): trimmed, ASCII made full width, a space the ideographic space.
 */
fun fullWidth(text: String): String = text.trim().map { c ->
    when (c) {
        ' ' -> '　'
        in '!'..'~' -> c + 0xFEE0
        else -> c
    }
}.joinToString("")
