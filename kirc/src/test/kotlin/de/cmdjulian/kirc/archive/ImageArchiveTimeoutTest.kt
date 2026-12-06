package de.cmdjulian.kirc.archive

import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldNotBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.InputStream
import java.io.InterruptedIOException

/** F42: a plain InterruptedIOException timeout from the caller's stream (e.g. OkHttp callTimeout) is no interrupt. */
class ImageArchiveTimeoutTest {
    @Test
    fun `a stream timeout is not reported as an interrupt`() {
        // like OkHttp's RealCall.timeoutExit: InterruptedIOException("timeout"), not a SocketTimeoutException
        val timingOut = object : InputStream() {
            private var served = 0

            override fun read(): Int = throw InterruptedIOException("timeout")

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (served >= 1024) throw InterruptedIOException("timeout")
                val n = minOf(len, 1024 - served)
                b.fill(0, off, off + n)
                served += n
                return n
            }
        }
        Thread.interrupted() // start clean
        val thrown = runCatching { ImageArchive.open(timingOut) }.exceptionOrNull()
        val interruptedAfter = Thread.interrupted() // also clears it so later tests are unaffected

        thrown.shouldNotBeNull()
        thrown.shouldNotBeInstanceOf<InterruptedException>()
        interruptedAfter shouldBe false
    }
}
