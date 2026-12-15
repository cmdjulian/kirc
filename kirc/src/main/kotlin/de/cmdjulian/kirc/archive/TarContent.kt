package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.image.Compression
import io.airlift.compress.v3.MalformedInputException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.tar.TarUtils
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A file entry of a tar archive.
 *
 * @property name the normalized path (no leading `./` or `/`)
 * @property ordinal the position of its header among all headers of the archive, counting from 0
 * @property offset where its data starts in the file, `-1` for a link
 * @property link the entry it links to (hard or symbolic link, resolved to an archive path), `null` for a file
 * @property head the first bytes of its data, at least [Compression.MAGIC_SIZE] if it is that large
 * @property sparse whether it is a GNU sparse file, which is indexed (so it can be named) but cannot be read
 */
@Suppress("LongParameterList") // a plain record of the tar index
internal class TarEntry(
    val name: String,
    val size: Long,
    val ordinal: Int,
    val offset: Long,
    val link: String?,
    val head: ByteArray,
    val sparse: Boolean = false,
)

/**
 * The entries of an uncompressed tar file, read without extracting anything: the file is indexed once (headers only,
 * data is skipped by seeking) and its entries are read at their offsets, by several threads at once. A compressed
 * archive is decompressed into such a file first (see [ImageArchive.open]).
 *
 * At most [maxEntries] file and link entries are indexed, so an archive of countless tiny entries cannot fill the heap,
 * and a GNU long name or long link or a PAX header, which is read into memory whole, may be at most
 * [MAX_METADATA_HEADER] bytes and all of them together [MAX_METADATA_HEADERS] bytes, so neither a single huge one nor
 * many large ones can either.
 */
internal class TarContent private constructor(
    val file: Path,
    /** How messages name the archive: [file], or the original archive for the decompressed spool of one. */
    val label: String,
    settings: ArchiveSettings,
    val deleteOnClose: Boolean,
    private val boundReads: Boolean,
) : Closeable {
    private val maxMetadata: Long = settings.maxMetadata
    private val maxEntries: Int = settings.maxEntries
    private val entries = LinkedHashMap<String, TarEntry>()

    /** With [boundReads], the entries [read] returned so far and their total size, held to [maxMetadata]. */
    private val readNames = HashSet<String>()
    private var readBytes = 0L
    private val lock = ReentrantLock()

    /** Whether [close] was called; reads after it, also of streams opened before, throw [IllegalStateException]. */
    @Volatile
    var closed = false
        private set

    /** The bytes of all entry streams [open] returned so far (what they would read to their end); for tests. */
    val openedBytes = AtomicLong()

    /** The bytes read from the file to index it; for tests. */
    @Volatile
    var indexedBytes: Long = 0
        private set

    /** The file and link entries by name, in archive order. */
    val names: Set<String> get() = entries.keys

    /** The file entry [name] refers to (links followed), `null` if there is none. */
    fun entry(name: String): TarEntry? {
        var entry = entries[normalize(name)] ?: return null
        repeat(MAX_LINKS) {
            val target = entry.link ?: return entry
            entry = entries[target] ?: return null
        }
        ArchiveErrors.corrupt("$label: too many links at $name")
    }

    /** The content of [entry], which must be at most [limit] bytes ([what] names it in errors). */
    fun read(entry: TarEntry, limit: Int, what: String): ByteArray {
        if (entry.size >
            limit
        ) {
            ArchiveErrors.corrupt("$what ${entry.name} in $label is too large: ${entry.size} bytes, at most $limit are allowed")
        }
        if (boundReads) countRead(entry)
        return open(entry).use { it.readNBytes(entry.size.toInt()) }
    }

    /** Counts [entry] (once) against [maxMetadata]: callers keep what [read] returns, so it must stay bounded. */
    private fun countRead(entry: TarEntry) = lock.withLock {
        if (readNames.add(entry.name)) {
            readBytes += entry.size
            if (readBytes > maxMetadata) ArchiveErrors.corrupt("the archive has more than ${maxMetadata shr 20} MiB of JSON metadata")
        }
    }

    /** Opens the content of [entry] from [offset]; the stream must be closed. */
    fun open(entry: TarEntry, offset: Long = 0): InputStream {
        require(offset in 0..entry.size) { "offset $offset outside of ${entry.name} (${entry.size} bytes)" }
        if (entry.sparse) ArchiveErrors.corrupt("entry ${entry.name} in $label is a sparse file, which is not supported")
        check(!closed) { "archive $label is closed" }
        val channel = try {
            FileChannel.open(file, StandardOpenOption.READ)
        } catch (e: ClosedByInterruptException) {
            throw ArchiveErrors.interrupted(e)
        }
        openedBytes.addAndGet(entry.size - offset)
        return ChannelStream(channel, entry.offset + offset, entry.size - offset)
    }

    override fun close() {
        closed = true
        if (deleteOnClose) Files.deleteIfExists(file)
    }

    override fun toString(): String = "TarContent($label)"

    // ------------------------------------------------------------------------------------------------------ indexing

    private fun index() {
        try {
            indexRandomAccess()
        } catch (e: Throwable) {
            throw readError(e)
        }
    }

    private fun indexRandomAccess() {
        val fileSize = Files.size(file)
        FileChannel.open(file, StandardOpenOption.READ).use { channel ->
            // the file position is kept below the tar stream: its own bytesRead counts the expanded size of sparse
            // entries, not the bytes they take in the file
            val raw = SeekingStream(channel, fileSize)
            BoundedTarInputStream(raw, raw).use { tar ->
                var ordinal = 0
                while (true) {
                    val entry = tar.nextEntry ?: break
                    indexRandomAccessEntry(tar, entry, raw.position, fileSize, ordinal)
                    // the rest of the entry's data and its padding are skipped by moving the position, not read
                    raw.discard = true
                    ordinal++
                }
                indexedBytes = raw.bytesRead
            }
        }
    }

    private fun indexRandomAccessEntry(
        tar: TarArchiveInputStream,
        entry: TarArchiveEntry,
        dataOffset: Long,
        fileSize: Long,
        ordinal: Int,
    ) {
        val name = normalize(entry.name)
        if (exceedsEntryLimit(entry)) tooManyEntries()
        when {
            entry.isSymbolicLink || entry.isLink -> entries[name] =
                TarEntry(name, 0, ordinal, -1, linkTarget(entry, name), EMPTY)

            entry.isFile && entry.isSparse -> entries[name] = sparseEntry(name, entry, ordinal)

            entry.isFile -> {
                if (dataOffset + entry.size > fileSize) {
                    ArchiveErrors.corrupt("$label is truncated: entry $name ends after the end of the file")
                }
                val head = tar.readNBytes(minOf(entry.size, HEAD_SIZE.toLong()).toInt())
                if (head.size.toLong() != minOf(entry.size, HEAD_SIZE.toLong())) {
                    ArchiveErrors.corrupt("$label is truncated in entry $name")
                }
                entries[name] = TarEntry(name, entry.size, ordinal, dataOffset, null, head)
            }
        }
    }

    /**
     * A sparse file: its stored bytes are not its content (the holes are left out), so neither a head nor an offset is
     * kept and [open] refuses it. Image archives never hold sparse files, but other entries of the tar stay readable.
     */
    private fun sparseEntry(name: String, entry: TarArchiveEntry, ordinal: Int) =
        TarEntry(name, entry.realSize, ordinal, -1, null, EMPTY, sparse = true)

    private fun exceedsEntryLimit(entry: TarArchiveEntry): Boolean =
        entries.size >= maxEntries && (entry.isFile || entry.isLink || entry.isSymbolicLink)

    private fun tooManyEntries(): Nothing = ArchiveErrors.corrupt("$label has more than $maxEntries entries")

    private fun linkTarget(entry: TarArchiveEntry, name: String): String {
        val target = entry.linkName
        // hard links name an archive path, symbolic links a path relative to their directory
        if (entry.isLink || target.startsWith("/")) return normalize(target)
        val directory = name.substringBeforeLast('/', "")
        val parts = ArrayDeque<String>()
        (if (directory.isEmpty()) target else "$directory/$target").split('/').forEach {
            when (it) {
                "", "." -> Unit
                ".." -> parts.removeLastOrNull()
                else -> parts.addLast(it)
            }
        }
        return parts.joinToString("/")
    }

    private fun readError(e: Throwable): Throwable = when (e) {
        is CorruptArchiveException, is NoSuchFileException, is InterruptedException, is Error -> e

        // reading a file channel on an interrupted thread closes it: that is an interrupt, not a broken archive
        is ClosedByInterruptException -> ArchiveErrors.interrupted(e)

        is IOException, is IllegalArgumentException, is IllegalStateException, is MalformedInputException -> CorruptArchiveException(
            "cannot read archive $label: ${e.message}",
            e,
        )

        else -> e
    }

    /**
     * A tar stream that refuses a GNU long name or long link (`L`, `K`) or a PAX header (`x`, `X`, `g`) larger than
     * [MAX_METADATA_HEADER]: commons-compress reads their data whole into memory, as large as the header declares. Each
     * header record is checked when it is read, before the stream parses it and buffers its data. Together they may hold
     * at most [MAX_METADATA_HEADERS] bytes, as the names are kept for every entry and global PAX headers for the rest of
     * the stream.
     */
    private inner class BoundedTarInputStream(input: InputStream, private val seeking: SeekingStream? = null) :
        TarArchiveInputStream(input) {
        private var metadataBytes = 0L

        override fun readRecord(): ByteArray? {
            // a header is read for real: what is skipped before it (entry data, padding) is not
            seeking?.discard = false
            return super.readRecord()?.also(::checkMetadataHeader)
        }

        private fun checkMetadataHeader(record: ByteArray) {
            val type = record[TYPE_OFFSET]
            if (type !in METADATA_TYPES) return
            // a size the stream cannot parse is left to it to report
            val size = try {
                TarUtils.parseOctalOrBinary(record, SIZE_OFFSET, SIZE_LENGTH)
            } catch (_: IllegalArgumentException) {
                return
            }
            if (size > MAX_METADATA_HEADER) {
                ArchiveErrors.corrupt(
                    "$label has a metadata header (type '${type.toInt().toChar()}') of $size bytes, at most $MAX_METADATA_HEADER are allowed",
                )
            }
            metadataBytes += size
            if (metadataBytes > MAX_METADATA_HEADERS) {
                ArchiveErrors.corrupt("$label has more than ${MAX_METADATA_HEADERS shr 20} MiB of metadata headers")
            }
        }
    }

    /**
     * [channel] (of [size] bytes) read through a buffer from the start, at its [position]. While [discard] is set,
     * reads move the position without reading the file: commons-compress skips the rest of an entry and its padding
     * by reading (into a scratch buffer it never looks at), which would otherwise read every byte of the archive. The
     * end of the file ends a discarding read just like a real one, so a cut archive is still noticed.
     */
    private class SeekingStream(private val channel: FileChannel, private val size: Long) : InputStream() {
        private val buffer = ByteArray(Compression.BUFFER_SIZE)

        /** The file position of `buffer[0]`. */
        private var bufferStart = 0L
        private var bufferEnd = 0
        private var bufferPosition = 0

        /** Whether reads skip instead of reading. */
        var discard = false

        /** The bytes read from [channel]. */
        var bytesRead = 0L
            private set

        /** The file position of the next byte. */
        val position: Long get() = bufferStart + bufferPosition

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (discard) return skipBy(len)
            if (bufferPosition == bufferEnd && !fill()) return -1
            val n = minOf(len, bufferEnd - bufferPosition)
            System.arraycopy(buffer, bufferPosition, b, off, n)
            bufferPosition += n
            return n
        }

        private fun skipBy(len: Int): Int {
            val n = minOf(len.toLong(), size - position).toInt()
            if (n <= 0) return -1
            if (n <= bufferEnd - bufferPosition) {
                bufferPosition += n
            } else {
                bufferStart = position + n
                bufferEnd = 0
                bufferPosition = 0
            }
            return n
        }

        private fun fill(): Boolean {
            bufferStart = position
            bufferEnd = 0
            bufferPosition = 0
            val n = channel.read(ByteBuffer.wrap(buffer), bufferStart)
            if (n <= 0) return false
            bytesRead += n
            bufferEnd = n
            return true
        }

        override fun markSupported(): Boolean = false
    }

    /**
     * [remaining] bytes of [channel] from [position], read with positional reads. A read after [close] of the archive
     * throws [IllegalStateException]: a deleted spool file stays readable through an open channel, and a closed
     * archive must abort its running reads.
     */
    private inner class ChannelStream(private val channel: FileChannel, private var position: Long, private var remaining: Long) :
        InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0) return -1
            check(!closed) { "archive $label is closed" }
            val n = try {
                channel.read(ByteBuffer.wrap(b, off, minOf(len.toLong(), remaining).toInt()), position)
            } catch (e: ClosedByInterruptException) {
                throw ArchiveErrors.interrupted(e)
            }
            if (n < 0) throw CorruptArchiveException("archive ends early")
            position += n
            remaining -= n
            return n
        }

        override fun skip(n: Long): Long {
            val skipped = minOf(maxOf(n, 0), remaining)
            position += skipped
            remaining -= skipped
            return skipped
        }

        override fun available(): Int = minOf(remaining, Int.MAX_VALUE.toLong()).toInt()

        override fun close() = channel.close()
    }

    companion object {
        private const val MAX_LINKS = 8
        private const val HEAD_SIZE = 16
        private val EMPTY = ByteArray(0)
        private const val SIZE_OFFSET = 124
        private const val SIZE_LENGTH = 12
        private const val TYPE_OFFSET = 156
        private val METADATA_TYPES = setOf(
            TarConstants.LF_GNUTYPE_LONGNAME,
            TarConstants.LF_GNUTYPE_LONGLINK,
            TarConstants.LF_PAX_EXTENDED_HEADER_LC,
            TarConstants.LF_PAX_EXTENDED_HEADER_UC,
            TarConstants.LF_PAX_GLOBAL_EXTENDED_HEADER,
        )

        /** The default limit of JSON metadata read from the decompressed spool of a compressed archive. */
        const val DEFAULT_MAX_METADATA: Long = 64L shl 20

        /** The largest GNU long name or long link (`L`, `K`) or PAX header (`x`, `X`, `g`) an archive may hold, in bytes. */
        const val MAX_METADATA_HEADER: Long = 1L shl 20

        /**
         * The most bytes all GNU long names and long links and PAX headers of an archive may hold together: the names
         * are kept for every indexed entry and global PAX headers for the rest of the stream.
         */
        const val MAX_METADATA_HEADERS: Long = 64L shl 20

        /** The default limit of entries of an archive. */
        const val DEFAULT_MAX_ENTRIES: Int = 100_000

        /**
         * Indexes the uncompressed tar [file]. With [boundReads] (the decompressed spool of a compressed archive), the
         * entries [read] returns count against [ArchiveSettings.maxMetadata]. Messages name the archive [label].
         */
        @Suppress("LongParameterList") // the file, how it is read and how messages name it
        fun open(
            file: Path,
            options: ArchiveSettings,
            deleteOnClose: Boolean,
            boundReads: Boolean = false,
            label: String = file.toString(),
        ): TarContent {
            val content = TarContent(file, label, options, deleteOnClose, boundReads)
            try {
                content.index()
            } catch (e: Throwable) {
                content.close()
                throw e
            }
            return content
        }

        fun normalize(name: String): String {
            var result = name
            while (result.startsWith("./") || result.startsWith("/")) result = result.removePrefix("./").removePrefix("/")
            return result.removeSuffix("/")
        }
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
