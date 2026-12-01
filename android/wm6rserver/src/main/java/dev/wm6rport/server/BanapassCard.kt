package dev.wm6rport.server

import java.io.File
import java.security.SecureRandom

/**
 * The phone's Banapass card, the key of the player's data on the server: made on first use and kept in [file]
 * (`<access code> <chip id>`), so the same card comes back every game start. The access code is 20 decimal digits,
 * the chip id 32 hex digits (what the card reader library hands the game, emu/wm6r/hook); a made-up chip id avoids
 * the patterns the community servers treat as no card (zeros, the default test card 7F5C9744F11111114326...).
 */
class BanapassCard(val accessCode: String, val chipId: String) {
    companion object {
        fun loadOrCreate(file: File): BanapassCard {
            file.takeIf { it.isFile }?.readText()?.trim()?.split(' ')?.takeIf { it.size == 2 }?.let { (code, chip) ->
                if (code.length == 20 && code.all(Char::isDigit) && chip.length == 32) return BanapassCard(code, chip)
            }
            val random = SecureRandom()
            val code = "5" + (1..19).joinToString("") { random.nextInt(10).toString() }
            val chip = "1" + (1..31).joinToString("") { "%X".format(random.nextInt(16)) }
            file.parentFile?.mkdirs()
            file.writeText("$code $chip\n")
            return BanapassCard(code, chip)
        }
    }
}
