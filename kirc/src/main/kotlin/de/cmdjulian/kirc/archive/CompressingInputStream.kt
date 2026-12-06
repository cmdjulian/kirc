package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.model.DigestingInputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Compresses [input] with [compression] while it is read: a pull-based counterpart of [Compression.compress]. One
 * chunk of input is compressed at a time; what the compressor emits for it (several MiB at once for zstd, which
 * compresses its buffered windows in one go) is queued in chunks of [Compression.BUFFER_SIZE], so no array grows
 * with it (in G1, arrays of half a region or more are allocated in the old generation).
 */
internal class CompressingInputStream(private val input: InputStream, private val compression: Compression) : InputStream() {
    private val queue = ChunkQueue()

    /** The compressor writing into the queue; `internal` so tests can check it is freed on close. */
    internal val compressor = compression.compress(queue)
    private val chunk = ByteArray(Compression.BUFFER_SIZE)
    private var finished = false

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (queue.isEmpty) {
            if (finished) return -1
            val n = input.read(chunk)
            if (n < 0) {
                compressor.close()
                finished = true
            } else {
                compressor.write(chunk, 0, n)
            }
        }
        return queue.read(b, off, len)
    }

    override fun close() {
        try {
            if (!finished) compression.abort(compressor)
        } finally {
            if (!finished && input is DigestingInputStream) {
                input.abort()
            } else {
                input.close()
            }
        }
    }
}

/**
 * Bytes written to it, kept in fixed chunks of [Compression.BUFFER_SIZE] until they are read (first in, first out). A
 * few drained chunks are reused, the rest are left to the young generation.
 */
private class ChunkQueue : OutputStream() {
    private val chunks = ArrayDeque<ByteArray>()
    private val spare = ArrayDeque<ByteArray>()

    /** The read position in the first chunk. */
    private var head = 0

    /** The write position in the last chunk, [SIZE] if there is none or it is full. */
    private var tail = SIZE

    val isEmpty: Boolean get() = chunks.isEmpty() || (chunks.size == 1 && head == tail)

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        var from = off
        var remaining = len
        while (remaining > 0) {
            if (tail == SIZE) {
                chunks.addLast(spare.removeLastOrNull() ?: ByteArray(SIZE))
                tail = 0
            }
            val n = minOf(remaining, SIZE - tail)
            System.arraycopy(b, from, chunks.last(), tail, n)
            tail += n
            from += n
            remaining -= n
        }
    }

    /** Reads up to [len] bytes; the queue must not be [isEmpty]. */
    fun read(b: ByteArray, off: Int, len: Int): Int {
        val end = if (chunks.size == 1) tail else SIZE
        val n = minOf(len, end - head)
        System.arraycopy(chunks.first(), head, b, off, n)
        head += n
        if (head == end) {
            head = 0
            if (chunks.size == 1) {
                // the last chunk is drained: write into it from its start again
                tail = 0
            } else {
                val drained = chunks.removeFirst()
                if (spare.size < MAX_SPARE) spare.addLast(drained)
            }
        }
        return n
    }

    private companion object {
        const val SIZE = Compression.BUFFER_SIZE
        const val MAX_SPARE = 4
    }
}
