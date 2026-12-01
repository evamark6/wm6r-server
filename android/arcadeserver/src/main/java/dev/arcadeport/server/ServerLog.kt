package dev.arcadeport.server

/** Where a server's lines go: android.util.Log under the app's tag, standard output on a desktop JVM. */
fun interface ServerLog {
    fun write(level: Level, message: String)

    enum class Level { INFO, WARN, ERROR }

    fun i(message: String) = write(Level.INFO, message)
    fun w(message: String) = write(Level.WARN, message)
    fun e(message: String) = write(Level.ERROR, message)

    companion object {
        /** Standard output, one line per message with the level's letter (desktop runs). */
        val STDOUT = ServerLog { level, message -> println("${level.name[0]} $message") }
    }
}
