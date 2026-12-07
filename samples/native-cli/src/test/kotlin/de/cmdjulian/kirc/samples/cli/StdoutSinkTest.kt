package de.cmdjulian.kirc.samples.cli

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream

class StdoutSinkTest {
    private class BrokenPipe : OutputStream() {
        override fun write(b: Int): Unit = throw IOException("Broken pipe")

        override fun write(b: ByteArray, off: Int, len: Int): Unit = throw IOException("Broken pipe")
    }

    @Test
    fun `stdout archive sink surfaces write errors swallowed by PrintStream`() {
        val sink = stdoutArchiveSink(PrintStream(BrokenPipe()))

        shouldThrow<IOException> {
            sink.write(ByteArray(1024))
            sink.flush()
        }
    }

    @Test
    fun `stdout archive sink fails fast on large writes before the export finishes`() {
        val sink = stdoutArchiveSink(PrintStream(BrokenPipe()))

        shouldThrow<IOException> { sink.write(ByteArray(1024 * 1024)) }
    }

    @Test
    fun `stdout archive sink passes bytes through to stdout`() {
        val buf = ByteArrayOutputStream()
        val sink = stdoutArchiveSink(PrintStream(buf))
        sink.write("hello".toByteArray())
        sink.write('!'.code)
        sink.flush()

        buf.toString() shouldBe "hello!"
    }
}
