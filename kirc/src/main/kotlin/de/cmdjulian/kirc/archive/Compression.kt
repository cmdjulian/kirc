package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.model.MediaTypes
import io.airlift.compress.zstd.ZstdInputStream
import io.airlift.compress.zstd.ZstdOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.Deflater
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * A compression of image archives (`docker save | gzip`) and layers: none, gzip (JDK) or zstd (aircompressor, pure
 * Java). When reading, kirc detects it by its magic bytes, whatever the file name or media type says.
 *
 * Compressed output is deterministic: gzip without file name and with modification time 0 at level 6 (the default of
 * gzip and Go), zstd at level 3 (the default of zstd).
 */
public enum class Compression {
    /** Not compressed. */
    NONE,

    /** gzip (RFC 1952). */
    GZIP,

    /** Zstandard (RFC 8878). */
    ZSTD,
    ;

    /** Wraps [output] so what is written to it is compressed; closing the result finishes and closes [output]. */
    internal fun compress(output: OutputStream): OutputStream = when (this) {
        NONE -> output
        GZIP -> DeterministicGzipOutputStream(output)
        ZSTD -> ZstdOutputStream(output)
    }

    /**
     * Releases what [output] (returned by [compress]) holds, e.g. the native memory of gzip's deflater, without
     * writing anything more to it: for an output that is abandoned after a failure.
     */
    internal fun abort(output: OutputStream) {
        (output as? DeterministicGzipOutputStream)?.abort()
    }

    /**
     * Wraps [input] so it is decompressed. A zstd frame whose window is larger than [maxZstdWindow] throws
     * [CorruptArchiveException] before its window is allocated.
     */
    internal fun decompress(input: InputStream, maxZstdWindow: Long): InputStream = when (this) {
        NONE -> input
        GZIP -> GZIPInputStream(input, BUFFER_SIZE)
        ZSTD -> ZstdInputStream(ZstdWindowGuard(input, maxZstdWindow))
    }

    /** The media type of a layer compressed this way, in a Docker ([docker]) or OCI manifest. */
    internal fun layerMediaType(docker: Boolean): String = when (this) {
        NONE -> if (docker) MediaTypes.DOCKER_LAYER_TAR else MediaTypes.OCI_LAYER_TAR
        GZIP -> if (docker) MediaTypes.DOCKER_LAYER_GZIP else MediaTypes.OCI_LAYER_TAR_GZIP
        // Docker schema 2 has no zstd type; Docker and containerd use the OCI one
        ZSTD -> MediaTypes.OCI_LAYER_TAR_ZSTD
    }

    internal companion object {
        const val BUFFER_SIZE = 64 * 1024

        /** The default largest zstd window accepted when decompressing: 128 MiB, the default limit of `zstd -d`. */
        const val DEFAULT_MAX_ZSTD_WINDOW: Long = 128L shl 20

        /** The number of leading bytes [sniff] needs. */
        const val MAGIC_SIZE = 4

        /**
         * The compression [head] (the first bytes of the content) starts with. A zstd stream may also start with a
         * skippable frame (`0x184D2A5?`, as `pzstd` and the seekable format write).
         */
        fun sniff(head: ByteArray): Compression {
            if (head.size >= 2 && head[0] == 0x1f.toByte() && head[1] == 0x8b.toByte()) return GZIP
            if (head.size < 4) return NONE
            val magic = (head[0].toLong() and 0xff) or ((head[1].toLong() and 0xff) shl 8) or ((head[2].toLong() and 0xff) shl 16) or ((head[3].toLong() and 0xff) shl 24)
            return if (magic == ZSTD_MAGIC || magic and 0xFFFFFFF0L == ZSTD_SKIPPABLE_MAGIC) ZSTD else NONE
        }

        private const val ZSTD_MAGIC = 0xFD2FB528L
        private const val ZSTD_SKIPPABLE_MAGIC = 0x184D2A50L

        /** Reads the first bytes of [input] (marked and reset, so it must support marks) and returns their compression. */
        fun sniff(input: InputStream): Compression {
            require(input.markSupported())
            input.mark(MAGIC_SIZE)
            val head = input.readNBytes(MAGIC_SIZE)
            input.reset()
            return sniff(head)
        }

        /** The compression a layer [mediaType] declares, `null` for other media types. */
        fun ofLayer(mediaType: String): Compression? = when (mediaType) {
            MediaTypes.DOCKER_LAYER_TAR, MediaTypes.OCI_LAYER_TAR, MediaTypes.DOCKER_FOREIGN_LAYER_TAR, MediaTypes.OCI_LAYER_NONDISTRIBUTABLE_TAR -> NONE
            MediaTypes.DOCKER_LAYER_GZIP, MediaTypes.OCI_LAYER_TAR_GZIP, MediaTypes.DOCKER_FOREIGN_LAYER_GZIP, MediaTypes.OCI_LAYER_NONDISTRIBUTABLE_TAR_GZIP -> GZIP
            MediaTypes.OCI_LAYER_TAR_ZSTD, MediaTypes.OCI_LAYER_NONDISTRIBUTABLE_TAR_ZSTD -> ZSTD
            else -> null
        }
    }
}

/** gzip with a fixed header (no name, modification time 0) at level 6, so equal input gives equal output. */
private class DeterministicGzipOutputStream(output: OutputStream) : GZIPOutputStream(output, Compression.BUFFER_SIZE) {
    init {
        def.setLevel(Deflater.DEFAULT_COMPRESSION)
    }

    /** Frees the deflater; nothing can be written afterwards. */
    fun abort() = def.end()
}

/**
 * Follows the frame structure of a zstd stream as it passes (RFC 8878: frame headers, block headers, checksums and
 * skippable frames) and throws [CorruptArchiveException] as soon as a frame header announces a window larger than
 * [maxWindow], before the decoder sees it and allocates the window. Skippable frames (e.g. the table of contents of
 * `zstd:chunked` layers) are dropped, because the decoder does not support them. Streams it cannot follow pass
 * unchanged; the decoder rejects them.
 */
internal class ZstdWindowGuard(private val input: InputStream, private val maxWindow: Long) : InputStream() {
    private enum class State { MAGIC, SKIPPABLE_SIZE, DESCRIPTOR, HEADER, BLOCK, CHECKSUM, SKIP, DROP, PASS }

    private var state = State.MAGIC
    private val header = ByteArray(16)
    private var have = 0
    private var need = 4
    private var skip = 0L
    private var afterSkip = State.MAGIC
    private var descriptor = 0
    private var checksum = false

    private val chunk = ByteArray(Compression.BUFFER_SIZE)
    private val output = ByteArray(Compression.BUFFER_SIZE + 4)
    private var outputStart = 0
    private var outputEnd = 0
    private var eof = false

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (outputStart == outputEnd) {
            if (eof) return -1
            outputStart = 0
            outputEnd = 0
            val n = input.read(chunk)
            if (n < 0) {
                eof = true
                // an incomplete magic number: hand it on, the decoder reports it
                if (state == State.MAGIC) emit(header, 0, have)
            } else {
                inspect(n)
            }
        }
        val n = minOf(len, outputEnd - outputStart)
        System.arraycopy(output, outputStart, b, off, n)
        outputStart += n
        return n
    }

    override fun available(): Int = outputEnd - outputStart

    override fun close() = input.close()

    private fun emit(bytes: ByteArray, from: Int, count: Int) {
        System.arraycopy(bytes, from, output, outputEnd, count)
        outputEnd += count
    }

    private fun inspect(len: Int) {
        var i = 0
        while (i < len) {
            when (state) {
                State.PASS -> {
                    emit(chunk, i, len - i)
                    i = len
                }
                State.SKIP, State.DROP -> {
                    val n = minOf(skip, (len - i).toLong()).toInt()
                    if (state == State.SKIP) emit(chunk, i, n)
                    i += n
                    skip -= n
                    if (skip == 0L) next(afterSkip)
                }
                else -> {
                    val b = chunk[i++]
                    header[have++] = b
                    // the magic number is held back until it shows whether the frame is skippable
                    if (state != State.MAGIC && state != State.SKIPPABLE_SIZE) emit(chunk, i - 1, 1)
                    if (have == need) {
                        have = 0
                        complete()
                    }
                }
            }
        }
    }

    private fun next(state: State, need: Int = this.need) {
        this.state = state
        this.need = need
    }

    private fun skipThen(count: Long, drop: Boolean, then: State, thenNeed: Int) {
        need = thenNeed
        if (count == 0L) {
            state = then
        } else {
            skip = count
            afterSkip = then
            state = if (drop) State.DROP else State.SKIP
        }
    }

    private fun complete() {
        when (state) {
            State.MAGIC -> {
                val magic = le(0, 4)
                when {
                    magic and 0xFFFFFFF0L == SKIPPABLE_MAGIC -> next(State.SKIPPABLE_SIZE, 4)
                    magic == ZSTD_MAGIC -> {
                        emit(header, 0, 4)
                        next(State.DESCRIPTOR, 1)
                    }
                    else -> {
                        emit(header, 0, 4)
                        next(State.PASS)
                    }
                }
            }
            State.SKIPPABLE_SIZE -> skipThen(le(0, 4), true, State.MAGIC, 4)
            State.DESCRIPTOR -> {
                descriptor = header[0].toInt() and 0xff
                checksum = descriptor and 0x04 != 0
                val singleSegment = descriptor and 0x20 != 0
                val dictionary = DICTIONARY_SIZES[descriptor and 0x03]
                val contentSize = when (descriptor ushr 6) {
                    0 -> if (singleSegment) 1 else 0
                    1 -> 2
                    2 -> 4
                    else -> 8
                }
                val rest = (if (singleSegment) 0 else 1) + dictionary + contentSize
                if (rest == 0) frameHeader() else next(State.HEADER, rest)
            }
            State.HEADER -> frameHeader()
            State.BLOCK -> {
                val block = le(0, 3).toInt()
                val last = block and 1 != 0
                val size = (block ushr 3).toLong()
                val content = when ((block ushr 1) and 3) {
                    0, 2 -> size
                    1 -> 1L
                    else -> return next(State.PASS)
                }
                when {
                    !last -> skipThen(content, false, State.BLOCK, 3)
                    checksum -> skipThen(content, false, State.CHECKSUM, 4)
                    else -> skipThen(content, false, State.MAGIC, 4)
                }
            }
            State.CHECKSUM -> next(State.MAGIC, 4)
            State.SKIP, State.DROP, State.PASS -> Unit
        }
    }

    /** The frame header is complete (in [header], after the descriptor byte): checks its window. */
    private fun frameHeader() {
        val window = if (descriptor and 0x20 != 0) {
            // single segment: the window is the content size
            val dictionary = DICTIONARY_SIZES[descriptor and 0x03]
            when (descriptor ushr 6) {
                0 -> header[dictionary].toLong() and 0xff
                1 -> le(dictionary, 2) + 256
                2 -> le(dictionary, 4)
                else -> le(dictionary, 8)
            }
        } else {
            val windowDescriptor = header[0].toInt() and 0xff
            val base = 1L shl (10 + (windowDescriptor ushr 3))
            base + (base / 8) * (windowDescriptor and 7)
        }
        if (window > maxWindow || window < 0) {
            throw CorruptArchiveException("zstd window of ${window shr 20} MiB exceeds the limit of ${maxWindow shr 20} MiB")
        }
        next(State.BLOCK, 3)
    }

    private fun le(from: Int, count: Int): Long {
        var value = 0L
        for (i in count - 1 downTo 0) value = (value shl 8) or (header[from + i].toLong() and 0xff)
        return value
    }

    private companion object {
        const val ZSTD_MAGIC = 0xFD2FB528L
        const val SKIPPABLE_MAGIC = 0x184D2A50L
        val DICTIONARY_SIZES = intArrayOf(0, 1, 2, 4)
    }
}

/**
 * Compresses [input] with [compression] while it is read: a pull-based counterpart of [Compression.compress]. One
 * chunk of input is compressed at a time; what the compressor emits for it (several MiB at once for zstd, which
 * compresses its buffered windows in one go) is queued in chunks of [Compression.BUFFER_SIZE], so no array grows
 * with it (in G1, arrays of half a region or more are allocated in the old generation).
 */
internal class CompressingInputStream(private val input: InputStream, compression: Compression) : InputStream() {
    private val queue = ChunkQueue()
    private val compressor = compression.compress(queue)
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
        input.close()
    }
}

/**
 * Bytes written to it, kept in fixed chunks of [Compression.BUFFER_SIZE] until they are read (first in, first out). A
 * few drained chunks are reused, the rest are left to the young generation.
 */
private class ChunkQueue : java.io.OutputStream() {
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

/** Reads [input] to its end, discarding what it reads; returns the number of bytes. */
@Throws(IOException::class)
internal fun drain(input: InputStream): Long {
    val buffer = ByteArray(Compression.BUFFER_SIZE)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) return total
        total += n
    }
}
