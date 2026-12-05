package de.cmdjulian.kirc.client

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.transport.InputStreamOpener
import de.cmdjulian.kirc.transport.RequestBody
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * The content of a blob to push with [RegistryClient.pushBlob]: bytes, a file or a stream that can be opened
 * repeatedly. Files and streams are never read into memory.
 *
 * @property size the size in bytes, `null` if unknown (then the blob is streamed with chunked transfer encoding)
 * @property digest the digest, `null` if unknown (then it is computed while uploading)
 */
public class BlobSource private constructor(
    private val bytes: ByteArray?,
    private val path: Path?,
    private val opener: InputStreamOpener?,
    private val ranged: RangeOpener?,
    public val size: Long?,
    public val digest: Digest?,
) {
    init {
        require(size == null || size >= 0) { "negative size: $size" }
    }

    /** Opens the content, skipping the first [offset] bytes. */
    internal fun open(offset: Long): InputStream = open(offset, null)

    /**
     * Opens the content from [offset]; [length] (`null` for all) is how much the caller reads at most, so a ranged
     * source can request no more. The stream may return more than [length] bytes.
     */
    internal fun open(offset: Long, length: Long?): InputStream = when {
        ranged != null -> ranged.open(offset, length)

        bytes != null -> ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())

        path != null -> {
            val channel = FileChannel.open(path, StandardOpenOption.READ)
            try {
                Channels.newInputStream(channel.position(offset))
            } catch (e: Throwable) {
                channel.close()
                throw e
            }
        }

        else -> {
            val input = opener!!.open()
            try {
                input.skipNBytes(offset)
            } catch (e: Throwable) {
                input.close()
                throw e
            }
            input
        }
    }

    /** The whole content, or [length] bytes from [offset], as a request body. */
    internal fun body(offset: Long, length: Long?): RequestBody {
        if (offset == 0L && (length == null || length == size)) {
            return when {
                bytes != null -> RequestBody.Bytes(bytes, OCTET_STREAM)
                path != null -> RequestBody.File(path, OCTET_STREAM)
                ranged != null -> RequestBody.Stream(size, { ranged.open(0, null) }, OCTET_STREAM)
                else -> RequestBody.Stream(size, opener!!, OCTET_STREAM)
            }
        }
        return RequestBody.Stream(
            length,
            { open(offset, length).let { if (length == null) it else LimitedInputStream(it, length) } },
            OCTET_STREAM,
        )
    }

    override fun toString(): String = "BlobSource(${path ?: if (bytes != null) "bytes" else "stream"}, size=$size, digest=$digest)"

    public companion object {
        internal const val OCTET_STREAM = "application/octet-stream"

        /** The blob [bytes]; the digest is computed now. The array must not be modified afterwards. */
        @JvmStatic
        public fun of(bytes: ByteArray): BlobSource = BlobSource(bytes, null, null, null, bytes.size.toLong(), Digest.of(bytes))

        /**
         * The content of [path], digest unknown. The file must not change until the push is done.
         *
         * @throws IOException if the size of the file cannot be read
         */
        @JvmStatic
        @Throws(IOException::class)
        public fun of(path: Path): BlobSource = BlobSource(null, path, null, null, Files.size(path), null)

        /**
         * The content of [path] with its known [digest]. The file must not change until the push is done.
         *
         * @throws IOException if the size of the file cannot be read
         */
        @JvmStatic
        @Throws(IOException::class)
        public fun of(path: Path, digest: Digest): BlobSource = BlobSource(null, path, null, null, Files.size(path), digest)

        /**
         * The content [opener] opens; it may be called several times (retries, resumed chunks) and must return the
         * same content each time. Size and digest unknown.
         */
        @JvmStatic
        public fun of(opener: InputStreamOpener): BlobSource = BlobSource(null, null, opener, null, null, null)

        /**
         * The content [opener] opens; it may be called several times (retries, resumed chunks) and must return the
         * same content each time.
         *
         * @param size the size in bytes, `null` if unknown
         * @param digest the digest, `null` if unknown
         */
        @JvmStatic
        public fun of(opener: InputStreamOpener, size: Long?, digest: Digest?): BlobSource =
            BlobSource(null, null, opener, null, size, digest)

        /**
         * The content [opener] opens at any offset, so chunked uploads and retries read only what they send (a file
         * seeks, a registry blob is requested with `Range`).
         */
        internal fun ranged(opener: RangeOpener, size: Long?, digest: Digest?): BlobSource =
            BlobSource(null, null, null, opener, size, digest)
    }
}

/** Opens a blob's content from an offset, see [BlobSource.ranged]. */
internal fun interface RangeOpener {
    /** Opens the content from [offset]; the caller reads at most [length] bytes (`null` for all) and closes it. */
    fun open(offset: Long, length: Long?): InputStream
}

/** Reads at most [limit] bytes of [input]. */
private class LimitedInputStream(input: InputStream, private var limit: Long) : FilterInputStream(input) {
    override fun read(): Int {
        if (limit <= 0) return -1
        return super.read().also { if (it >= 0) limit-- }
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (limit <= 0) return -1
        return super.read(b, off, minOf(len.toLong(), limit).toInt()).also { if (it > 0) limit -= it }
    }

    override fun skip(n: Long): Long = super.skip(minOf(n, limit)).also { limit -= it }

    override fun available(): Int = minOf(super.available().toLong(), limit).toInt()

    override fun markSupported(): Boolean = false
}
