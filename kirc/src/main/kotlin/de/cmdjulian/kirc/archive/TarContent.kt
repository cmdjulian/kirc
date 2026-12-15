package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.model.ManifestResponse
import io.airlift.compress.v3.MalformedInputException
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.tar.TarUtils
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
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
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A file entry of a tar archive.
 *
 * @property name the normalized path (no leading `./` or `/`)
 * @property ordinal the position of its header among all headers of the archive, counting from 0
 * @property offset where its data starts in the (uncompressed) file, `-1` if the archive is compressed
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
 * The entries of a tar file, plain or compressed as a whole, read without extracting anything.
 *
 * An uncompressed tar is indexed once (headers only, data is skipped by seeking) and its entries are read at their
 * offsets, by several threads at once. A compressed tar cannot seek: [open] reads it once from the start (the first
 * pass) and keeps the small JSON entries (manifests, configs, `manifest.json`, …: at most 4 MiB each and
 * [maxMetadata] in total) in memory; every later [open] decompresses again from the start, or continues the
 * previous read if the wanted data comes after it (a later entry, or a later offset of the same entry, as chunked
 * uploads and retries read it), so reading entries in archive order takes one more pass.
 *
 * At most [maxEntries] file and link entries are indexed, so an archive of countless tiny entries cannot fill the heap,
 * and a GNU long name or long link or a PAX header, which is read into memory whole, may be at most
 * [MAX_METADATA_HEADER] bytes and all of them together [MAX_METADATA_HEADERS] bytes, so neither a single huge one nor
 * many large ones can either.
 */
internal class TarContent private constructor(
    val file: Path,
    /** How messages name the archive: [file], or e.g. `<stream>` for the spool of a stream. */
    val label: String,
    val compression: Compression,
    settings: ArchiveSettings,
    private val deleteOnClose: Boolean,
    private val boundReads: Boolean,
) : Closeable {
    private val maxZstdWindow: Long = settings.maxZstdWindow
    private val maxMetadata: Long = settings.maxMetadata
    private val maxEntries: Int = settings.maxEntries
    private val entries = LinkedHashMap<String, TarEntry>()
    private val metadata = HashMap<String, ByteArray>()

    /** With [boundReads], the entries [read] returned so far and their total size, held to [maxMetadata]. */
    private val readNames = HashSet<String>()
    private var readBytes = 0L
    private val lock = ReentrantLock()
    private var cursor: Pass? = null
    private val passes = HashSet<Pass>()

    /**
     * Whether [close] was called; reads of a closed compressed archive throw [IllegalStateException], which callers
     * that classify read errors must pass on rather than report as corruption.
     */
    @Volatile
    var closed = false
        private set

    /** The number of passes started over a compressed archive, the first one (indexing) included; for tests. */
    @Volatile
    var passCount: Int = 0
        private set

    /** The bytes read from the file to index an uncompressed tar; for tests. */
    @Volatile
    var indexedBytes: Long = 0
        private set

    /** Whether entries are read at their offset (an uncompressed tar), so in any order and in parallel. */
    val randomAccess: Boolean get() = compression == Compression.NONE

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

    /**
     * The content of [entry], which must be at most [limit] bytes ([what] names it in errors). For compressed archives
     * only entries kept by the first pass can be read this way.
     */
    fun read(entry: TarEntry, limit: Int, what: String): ByteArray {
        if (entry.size >
            limit
        ) {
            ArchiveErrors.corrupt("$what ${entry.name} in $label is too large: ${entry.size} bytes, at most $limit are allowed")
        }
        if (!randomAccess) {
            return metadata[entry.name]
                ?: ArchiveErrors.corrupt("$what ${entry.name} in $label is not JSON or exceeds the metadata kept in memory")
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
        if (randomAccess) return ChannelStream(FileChannel.open(file, StandardOpenOption.READ), entry.offset + offset, entry.size - offset)
        metadata[entry.name]?.let { bytes ->
            check(!closed) { "archive $label is closed" }
            return ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
        }
        val previous = lock.withLock {
            check(!closed) { "archive $label is closed" }
            cursor.also { cursor = null }
        }
        val pass = try {
            if (canReusePass(previous, entry, offset)) {
                previous!!
            } else {
                // the wanted data is behind the cursor: start over
                previous?.close()
                newPass()
            }
        } catch (e: Throwable) {
            if (closed) throw IllegalStateException("archive $label is closed", e)
            throw readError(e)
        }
        try {
            pass.seek(entry, offset)
        } catch (e: Throwable) {
            pass.close()
            if (closed) throw IllegalStateException("archive $label is closed", e)
            throw readError(e)
        }
        return PassStream(pass, entry.size - offset)
    }

    private fun newPass(): Pass = lock.withLock {
        check(!closed) { "archive $label is closed" }
        Pass().also { passes += it }
    }

    /** Keeps [pass] as the cursor for the next [open] (closing the previous cursor), or closes it if it failed. */
    private fun release(pass: Pass) {
        val replaced = lock.withLock {
            if (!closed && !pass.failed) {
                cursor.also { cursor = pass }
            } else {
                pass
            }
        }
        replaced?.close()
    }

    override fun close() {
        val open = lock.withLock {
            closed = true
            cursor = null
            passes.toList()
        }
        open.forEach { it.close() }
        if (deleteOnClose) Files.deleteIfExists(file)
    }

    override fun toString(): String = "TarContent($label, $compression)"

    // ------------------------------------------------------------------------------------------------------ indexing

    private fun index() {
        try {
            if (randomAccess) indexRandomAccess() else indexSequential()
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

    private fun indexSequential() {
        var kept = 0L
        Pass().use { pass ->
            while (true) {
                val entry = pass.next() ?: break
                kept = indexSequentialEntry(pass, entry, kept)
            }
            // the end of the tar must also be the end of the compressed stream, else the archive was cut
            drain(pass.decompressed)
        }
    }

    private fun indexSequentialEntry(pass: Pass, entry: TarArchiveEntry, initialKept: Long): Long {
        var kept = initialKept
        val name = normalize(entry.name)
        if (exceedsEntryLimit(entry)) tooManyEntries()
        // a name written again (tar append semantics) means its last entry: drop what an earlier one kept
        if (entry.isFile || entry.isLink || entry.isSymbolicLink) metadata.remove(name)?.let { kept -= it.size }
        when {
            entry.isSymbolicLink || entry.isLink -> entries[name] =
                TarEntry(name, 0, pass.ordinal, -1, linkTarget(entry, name), EMPTY)

            entry.isFile && entry.isSparse -> entries[name] = sparseEntry(name, entry, pass.ordinal)

            entry.isFile -> {
                val head = pass.tar.readNBytes(minOf(entry.size, HEAD_SIZE.toLong()).toInt())
                if (head.size.toLong() !=
                    minOf(entry.size, HEAD_SIZE.toLong())
                ) {
                    ArchiveErrors.corrupt("$label is truncated in entry $name")
                }
                entries[name] = TarEntry(name, entry.size, pass.ordinal, -1, null, head)
                if (entry.size <= ManifestResponse.MAX_SIZE && (name in WELL_KNOWN || looksLikeJson(head))) {
                    val rest = pass.tar.readNBytes((entry.size - head.size).toInt())
                    if (head.size + rest.size < entry.size) ArchiveErrors.corrupt("$label is truncated in entry $name")
                    kept += entry.size
                    if (kept > maxMetadata) ArchiveErrors.corrupt("$label has more than ${maxMetadata shr 20} MiB of JSON metadata")
                    metadata[name] = head + rest
                }
            }
        }
        return kept
    }

    /**
     * A sparse file: its stored bytes are not its content (the holes are left out), so neither a head nor an offset is
     * kept and [open] refuses it. Image archives never hold sparse files, but other entries of the tar stay readable.
     */
    private fun sparseEntry(name: String, entry: TarArchiveEntry, ordinal: Int) =
        TarEntry(name, entry.realSize, ordinal, -1, null, EMPTY, sparse = true)

    private fun canReusePass(previous: Pass?, entry: TarEntry, offset: Long): Boolean {
        if (previous == null) return false
        return previous.ordinal < entry.ordinal || (previous.ordinal == entry.ordinal && previous.position <= offset)
    }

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

    // -------------------------------------------------------------------------------------------------------- passes

    /** One sequential read of a compressed archive from its start. */
    private inner class Pass : Closeable {
        private val passLock = ReentrantLock()

        @Volatile
        private var passClosed = false

        val decompressed: InputStream = run {
            val raw = BufferedInputStream(Files.newInputStream(file), Compression.BUFFER_SIZE)
            try {
                compression.decompress(raw, maxZstdWindow)
            } catch (t: Throwable) {
                try {
                    raw.close()
                } catch (_: Throwable) {
                }
                throw t
            }
        }
        val tar: TarArchiveInputStream = BoundedTarInputStream(decompressed)

        /** The ordinal of the current entry, `-1` before the first one. */
        var ordinal = -1

        /** How much of the current entry's data was read. */
        var position = 0L
        var failed = false

        init {
            passCount++
        }

        inline fun <T> withOpenTar(block: () -> T): T = passLock.withLock {
            check(!closed && !passClosed) { "archive $label is closed" }
            block()
        }

        fun next(): TarArchiveEntry? = tar.nextEntry?.also {
            ordinal++
            position = 0
        }

        /** Moves to byte [offset] of [entry], which must not be behind the current position. */
        fun seek(entry: TarEntry, offset: Long) = withOpenTar {
            while (ordinal < entry.ordinal) next() ?: ArchiveErrors.corrupt("$label changed: entry ${entry.name} not found again")
            check(ordinal == entry.ordinal && position <= offset) { "cannot seek back to $offset in ${entry.name}" }
            tar.skipNBytes(offset - position)
            position = offset
        }

        override fun close() {
            lock.withLock { passes -= this }
            passLock.withLock {
                if (!passClosed) {
                    passClosed = true
                    tar.close()
                }
            }
        }
    }

    /** The data of the current entry of [pass]; closing it hands the pass back for the next [open]. */
    private inner class PassStream(private val pass: Pass, private var remaining: Long) : InputStream() {
        private var done = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0) return -1
            val n = guarded { pass.tar.read(b, off, minOf(len.toLong(), remaining).toInt()) }
            if (n < 0) {
                pass.failed = true
                ArchiveErrors.corrupt("$label is truncated")
            }
            remaining -= n
            pass.position += n
            return n
        }

        override fun available(): Int = minOf(remaining, guarded { pass.tar.available() }.toLong()).toInt()

        private inline fun <T> guarded(block: () -> T): T = try {
            pass.withOpenTar { block() }
        } catch (e: Throwable) {
            pass.failed = true
            if (closed) throw IllegalStateException("archive $label is closed", e)
            throw readError(e)
        }

        override fun close() {
            if (done) return
            done = true
            release(pass)
        }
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

    /** [remaining] bytes of [channel] from [position], read with positional reads. */
    private class ChannelStream(private val channel: FileChannel, private var position: Long, private var remaining: Long) : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0) return -1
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
        private val WELL_KNOWN = setOf("manifest.json", "index.json", "oci-layout", "repositories")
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

        /** The default limit of JSON metadata a compressed archive keeps in memory. */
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
         * Indexes [file], whose [compression] was sniffed already. With [boundReads] (an uncompressed spool of a
         * compressed stream), the entries [read] returns count against [ArchiveSettings.maxMetadata] like the metadata
         * a compressed archive keeps. Messages name the archive [label].
         */
        @Suppress("LongParameterList") // the file, how it is read and how messages name it
        fun open(
            file: Path,
            compression: Compression,
            options: ArchiveSettings,
            deleteOnClose: Boolean,
            boundReads: Boolean = false,
            label: String = file.toString(),
        ): TarContent {
            val content = TarContent(file, label, compression, options, deleteOnClose, boundReads)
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

        /** Whether [head] starts (after whitespace) like a JSON object or array. */
        private fun looksLikeJson(head: ByteArray): Boolean {
            val first =
                head.firstOrNull {
                    it != ' '.code.toByte() && it != '\n'.code.toByte() && it != '\r'.code.toByte() && it != '\t'.code.toByte()
                }
            return first == '{'.code.toByte() || first == '['.code.toByte()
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
