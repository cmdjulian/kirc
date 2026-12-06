package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.image.Compression
import io.kotest.assertions.throwables.shouldThrowAny
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.OutputStream
import kotlin.random.Random

class CompressingInputStreamCloseTest {
    @Test
    fun `close before EOF frees the gzip deflater`() {
        val data = Random(17).nextBytes(4 * Compression.BUFFER_SIZE)
        val stream = CompressingInputStream(ByteArrayInputStream(data), Compression.GZIP)
        // read a little, then abandon the stream before EOF (as an aborted or retried upload does)
        stream.read(ByteArray(16))
        stream.close()

        val field = CompressingInputStream::class.java.getDeclaredField("compressor").apply { isAccessible = true }
        val compressor = field.get(stream) as OutputStream
        // a closed or ended deflater rejects further input; one still holding its native zlib state accepts it
        shouldThrowAny { compressor.write(data, 0, 1024) }
    }
}
