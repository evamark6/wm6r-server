package dev.arcadeport.server

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Replaces this file with [bytes] so that a crash or a power loss leaves the old or the new contents, never a cut
 * file (as ID5's saves, emu/saves): written whole as `<name>.tmp` next to it, synced to the disk, closed, then renamed
 * over it. The directory must exist (the caller creates it).
 */
fun File.writeAtomically(bytes: ByteArray) {
    val tmp = File(parentFile, "$name.tmp")
    FileOutputStream(tmp).use { out ->
        out.write(bytes)
        out.fd.sync()
    }
    Files.move(tmp.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}
