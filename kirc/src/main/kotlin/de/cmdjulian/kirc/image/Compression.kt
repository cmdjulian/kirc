package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.archive.ZstdWindowGuard
import de.cmdjulian.kirc.model.MediaTypes
import io.airlift.compress.v3.MalformedInputException
import io.airlift.compress.v3.zstd.ZstdJavaInputStream
import io.airlift.compress.v3.zstd.ZstdJavaOutputStream
import java.io.BufferedInputStream
import java.io.FilterInputStream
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
 *
 * As an option it sets the compression of the whole archive of an export (`export(ref, path, Compression.GZIP)`,
 * default [NONE]) and of the uncompressed layers of an image archive while they are pushed (default [GZIP], see
 * [ImageOperations.push]).
 */
public enum class Compression :
    ExportOption,
    PushOption {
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
        ZSTD -> ZstdJavaOutputStream(output)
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
        ZSTD -> ZstdJavaInputStream(ZstdWindowGuard(input, maxZstdWindow))
    }

    /** The media type of a layer compressed this way, in a Docker ([docker]) or OCI manifest. */
    internal fun layerMediaType(docker: Boolean): String = when (this) {
        NONE -> if (docker) MediaTypes.DOCKER_LAYER_TAR else MediaTypes.OCI_LAYER_TAR

        GZIP -> if (docker) MediaTypes.DOCKER_LAYER_GZIP else MediaTypes.OCI_LAYER_TAR_GZIP

        // Docker schema 2 has no zstd type; Docker and containerd use the OCI one
        ZSTD -> MediaTypes.OCI_LAYER_TAR_ZSTD
    }

    public companion object {
        internal const val BUFFER_SIZE = 64 * 1024

        /** The default largest zstd window accepted when decompressing: 128 MiB, the default limit of `zstd -d`. */
        internal const val DEFAULT_MAX_ZSTD_WINDOW: Long = 128L shl 20

        /** The number of leading bytes [sniff] needs. */
        internal const val MAGIC_SIZE = 4

        /**
         * Wraps [input] so it is decompressed, detecting the compression from its first bytes as kirc does when it
         * reads archives and layers: gzip, zstd (also a stream that starts with skippable frames, as `pzstd` and the
         * seekable format write; skippable frames are dropped) or none. A zstd frame whose window is larger than
         * [maxZstdWindow] (default 128 MiB, the default limit of `zstd -d`) throws [CorruptArchiveException] before
         * its window is allocated, and corrupt zstd data throws [CorruptArchiveException] too. Closing the result
         * closes [input].
         */
        @JvmStatic
        @JvmOverloads
        public fun decompress(input: InputStream, maxZstdWindow: Long = DEFAULT_MAX_ZSTD_WINDOW): InputStream {
            require(maxZstdWindow > 0) { "maxZstdWindow must be positive" }
            val buffered = if (input.markSupported()) input else BufferedInputStream(input, BUFFER_SIZE)
            return when (val compression = sniff(buffered)) {
                ZSTD -> CorruptZstdMapping(compression.decompress(buffered, maxZstdWindow))
                else -> compression.decompress(buffered, maxZstdWindow)
            }
        }

        /**
         * The compression [head] (the first bytes of the content) starts with. A zstd stream may also start with a
         * skippable frame (`0x184D2A5?`, as `pzstd` and the seekable format write).
         */
        internal fun sniff(head: ByteArray): Compression {
            if (head.size >= 2 && head[0] == 0x1f.toByte() && head[1] == 0x8b.toByte()) return GZIP
            if (head.size < 4) return NONE
            val magic =
                (head[0].toLong() and 0xff) or ((head[1].toLong() and 0xff) shl 8) or ((head[2].toLong() and 0xff) shl 16) or
                    ((head[3].toLong() and 0xff) shl 24)
            return if (magic == ZSTD_MAGIC || magic and 0xFFFFFFF0L == ZSTD_SKIPPABLE_MAGIC) ZSTD else NONE
        }

        private const val ZSTD_MAGIC = 0xFD2FB528L
        private const val ZSTD_SKIPPABLE_MAGIC = 0x184D2A50L

        /** Reads the first bytes of [input] (marked and reset, so it must support marks) and returns their compression. */
        internal fun sniff(input: InputStream): Compression {
            require(input.markSupported())
            input.mark(MAGIC_SIZE)
            val head = input.readNBytes(MAGIC_SIZE)
            input.reset()
            return sniff(head)
        }

        /** The compression a layer [mediaType] declares, `null` for other media types. */
        internal fun ofLayer(mediaType: String): Compression? = when (mediaType) {
            MediaTypes.DOCKER_LAYER_TAR,
            MediaTypes.OCI_LAYER_TAR,
            MediaTypes.DOCKER_FOREIGN_LAYER_TAR,
            MediaTypes.OCI_LAYER_NONDISTRIBUTABLE_TAR,
            -> NONE

            MediaTypes.DOCKER_LAYER_GZIP,
            MediaTypes.OCI_LAYER_TAR_GZIP,
            MediaTypes.DOCKER_FOREIGN_LAYER_GZIP,
            MediaTypes.OCI_LAYER_NONDISTRIBUTABLE_TAR_GZIP,
            -> GZIP

            MediaTypes.OCI_LAYER_TAR_ZSTD, MediaTypes.OCI_LAYER_NONDISTRIBUTABLE_TAR_ZSTD -> ZSTD

            else -> null
        }
    }
}

/** Reports corrupt zstd data, which the decoder rejects with its own runtime exception, as [CorruptArchiveException]. */
private class CorruptZstdMapping(input: InputStream) : FilterInputStream(input) {
    override fun read(): Int = mapped { super.read() }

    override fun read(b: ByteArray, off: Int, len: Int): Int = mapped { super.read(b, off, len) }

    override fun skip(n: Long): Long = mapped { super.skip(n) }

    private inline fun <T> mapped(block: () -> T): T = try {
        block()
    } catch (e: MalformedInputException) {
        throw CorruptArchiveException("corrupt zstd data: ${e.message}", e)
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
