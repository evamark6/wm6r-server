package dev.arcadeport.server

import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tests: every request and answer of a game's server in clear, `<n>-<name>.req` and `.ans` in [dir], numbered in
 * order. On when the directory exists ([at]), e.g. `files/tmp/idz-record` made by hand on the phone.
 */
class Recorder private constructor(private val dir: File) {
    private val count = AtomicInteger()

    fun record(name: String, request: ByteArray, answer: ByteArray) {
        val n = "%04d-%s".format(count.incrementAndGet(), name)
        File(dir, "$n.req").writeBytes(request)
        File(dir, "$n.ans").writeBytes(answer)
    }

    companion object {
        /** A recorder into [dir] when it exists, else null (no recording). */
        fun at(dir: File, log: ServerLog): Recorder? = dir.takeIf { it.isDirectory }?.let {
            log.i("recording every request into $it")
            Recorder(it)
        }
    }
}
