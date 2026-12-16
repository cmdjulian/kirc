package de.cmdjulian.kirc.cli.supplychain.sbom

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** Raised for an rpm database or SQLite file that cannot be read. */
internal class RpmDatabaseException(message: String) : IOException(message)

/**
 * Reads the packages of an rpm `rpmdb.sqlite` database (rpm 4.16+, Fedora 33+, RHEL 9, UBI 9, Rocky/Alma 9): the header
 * blobs of its `Packages` table, parsed with [parseRpmHeader]. `gpg-pubkey` pseudo packages are left out.
 */
internal fun readRpmSqliteDatabase(file: Path, location: String): List<SbomPackage> {
    val packages = ArrayList<SbomPackage>()
    SqliteReader.open(file).use { db ->
        val root = db.tableRootPage("Packages") ?: throw RpmDatabaseException("$location has no Packages table")
        db.forEachRow(root) { _, values ->
            val blob = values.firstOrNull { it is ByteArray } as ByteArray?
            if (blob != null) parseRpmHeader(blob, location)?.takeIf { it.name != "gpg-pubkey" }?.let(packages::add)
        }
    }
    return packages
}

private const val RPMTAG_NAME = 1000
private const val RPMTAG_VERSION = 1001
private const val RPMTAG_RELEASE = 1002
private const val RPMTAG_EPOCH = 1003
private const val RPMTAG_LICENSE = 1014
private const val RPMTAG_ARCH = 1022
private const val RPMTAG_SOURCERPM = 1044
private const val RPM_INT32 = 4
private const val RPM_STRING = 6
private const val RPM_STRING_ARRAY = 8
private const val RPM_I18NSTRING = 9
private const val RPM_MAX_INDEX_ENTRIES = 1 shl 20

/**
 * Parses an rpm header blob as rpmdb stores it (no lead, no magic: the index entry count, the data size, the 16-byte
 * index entries, then the data store) into a package with name, `[epoch:]version-release`, arch, license and the
 * source rpm's name. Returns null for a malformed header or one without a name.
 */
internal fun parseRpmHeader(blob: ByteArray, location: String): SbomPackage? {
    val header = RpmHeader.parse(blob) ?: return null
    val name = header.string(RPMTAG_NAME)?.takeIf { it.isNotEmpty() } ?: return null
    val version = header.string(RPMTAG_VERSION)
    val release = header.string(RPMTAG_RELEASE)
    val epoch = header.int(RPMTAG_EPOCH)
    val full = version?.let { v -> epoch?.let { "$it:" }.orEmpty() + v + release?.let { "-$it" }.orEmpty() }
    val sourceRpm = header.string(RPMTAG_SOURCERPM)?.removeSuffix(".src.rpm")?.removeSuffix(".nosrc.rpm")
    // name-version-release: the name is all but the last two dash-separated parts
    val sourceName = sourceRpm?.split('-')?.takeIf { it.size >= 3 }?.dropLast(2)?.joinToString("-")
    return SbomPackage(
        name = name,
        version = full,
        type = PackageTypes.RPM,
        licenses = header.string(RPMTAG_LICENSE)?.takeIf { it.isNotEmpty() }?.let(::listOf).orEmpty(),
        location = location,
        arch = header.string(RPMTAG_ARCH)?.takeIf { it.isNotEmpty() },
        sourceName = sourceName,
    )
}

/** The index (tag to type and offset) and data store of an rpm header blob. */
private class RpmHeader(
    private val blob: ByteArray,
    private val tags: Map<Int, Pair<Int, Int>>,
    private val dataStart: Int,
    private val dataSize: Int,
) {
    /** The string (or first element of a string array) of [tag]. */
    fun string(tag: Int): String? {
        val (type, offset) = tags[tag] ?: return null
        if (type != RPM_STRING && type != RPM_STRING_ARRAY && type != RPM_I18NSTRING) return null
        if (offset !in 0 until dataSize) return null
        val start = dataStart + offset
        var end = start
        val limit = dataStart + dataSize
        while (end < limit && blob[end] != 0.toByte()) end++
        return String(blob, start, end - start, Charsets.UTF_8)
    }

    /** The 32-bit integer of [tag]. */
    fun int(tag: Int): Int? {
        val (type, offset) = tags[tag] ?: return null
        if (type != RPM_INT32 || offset < 0 || offset + 4 > dataSize) return null
        return ByteBuffer.wrap(blob).getInt(dataStart + offset)
    }

    companion object {
        fun parse(blob: ByteArray): RpmHeader? {
            if (blob.size < 8) return null
            val buffer = ByteBuffer.wrap(blob)
            val entries = buffer.getInt(0)
            val dataSize = buffer.getInt(4)
            if (entries !in 1..RPM_MAX_INDEX_ENTRIES || dataSize < 0) return null
            val dataStart = 8L + 16L * entries
            if (dataStart + dataSize > blob.size) return null
            val tags = HashMap<Int, Pair<Int, Int>>()
            for (i in 0 until entries) {
                val at = 8 + 16 * i
                tags.putIfAbsent(buffer.getInt(at), buffer.getInt(at + 4) to buffer.getInt(at + 8))
            }
            return RpmHeader(blob, tags, dataStart.toInt(), dataSize)
        }
    }
}

/**
 * A minimal read-only reader of SQLite 3 database files: the table B-trees (interior and leaf pages, overflow chains)
 * and the record format, enough to list the rows of a table found in `sqlite_master`. Indexes, WAL files and free lists
 * are ignored. Pages are read on demand from the file, so the database is never held in memory.
 */
internal class SqliteReader private constructor(private val channel: FileChannel) : AutoCloseable {
    private val pageSize: Int
    private val usableSize: Int
    private val pageCount: Long

    init {
        val header = read(0, 100)
        if (String(header, 0, 16, Charsets.ISO_8859_1) != "SQLite format 3\u0000") throw RpmDatabaseException("not an SQLite 3 database")
        val raw = ((header[16].toInt() and 0xff) shl 8) or (header[17].toInt() and 0xff)
        pageSize = if (raw == 1) 65536 else raw
        if (pageSize < 512 || pageSize and (pageSize - 1) != 0) throw RpmDatabaseException("invalid SQLite page size $pageSize")
        usableSize = pageSize - (header[20].toInt() and 0xff)
        pageCount = channel.size() / pageSize
    }

    /** The root page of table [name] from `sqlite_master`, or null when there is no such table. */
    fun tableRootPage(name: String): Int? {
        var root: Int? = null
        forEachRow(1) { _, values ->
            if (root == null && values.getOrNull(0) == "table" && (values.getOrNull(1) as? String).equals(name, ignoreCase = true)) {
                root = (values.getOrNull(3) as? Long)?.toInt()
            }
        }
        return root
    }

    /** Calls [action] with the rowid and the column values (Long, Double, String, ByteArray or null) of each row. */
    fun forEachRow(rootPage: Int, action: (Long, List<Any?>) -> Unit) {
        val pending = ArrayDeque<Int>()
        pending.addLast(rootPage)
        var visited = 0L
        while (pending.isNotEmpty()) {
            val pageNumber = pending.removeFirst()
            if (++visited > pageCount) throw RpmDatabaseException("SQLite B-tree has a cycle")
            val page = page(pageNumber)
            val headerOffset = if (pageNumber == 1) 100 else 0
            val type = page[headerOffset].toInt() and 0xff
            val cells = u16(page, headerOffset + 3)
            when (type) {
                TABLE_INTERIOR -> {
                    for (i in 0 until cells) pending.addLast(u32(page, u16(page, headerOffset + 12 + 2 * i)))
                    pending.addLast(u32(page, headerOffset + 8))
                }

                TABLE_LEAF -> for (i in 0 until cells) {
                    val (rowid, payload) = leafCell(page, u16(page, headerOffset + 8 + 2 * i))
                    action(rowid, decodeRecord(payload))
                }

                else -> throw RpmDatabaseException("page $pageNumber is not a table B-tree page (type $type)")
            }
        }
    }

    private fun leafCell(page: ByteArray, offset: Int): Pair<Long, ByteArray> {
        var at = offset
        val (payloadSize, n1) = varint(page, at)
        at += n1
        val (rowid, n2) = varint(page, at)
        at += n2
        if (payloadSize < 0 || payloadSize > MAX_PAYLOAD) throw RpmDatabaseException("SQLite cell payload of $payloadSize bytes")
        val total = payloadSize.toInt()
        val maxLocal = usableSize - 35
        val local = if (total <= maxLocal) {
            total
        } else {
            val minLocal = ((usableSize - 12) * 32 / 255) - 23
            val k = minLocal + ((total - minLocal) % (usableSize - 4))
            if (k <= maxLocal) k else minLocal
        }
        if (at + local > page.size) throw RpmDatabaseException("SQLite cell exceeds its page")
        val payload = ByteArray(total)
        System.arraycopy(page, at, payload, 0, local)
        var filled = local
        var next = if (local < total) u32(page, at + local) else 0
        var hops = 0L
        while (filled < total) {
            if (next <= 0 || ++hops > pageCount) throw RpmDatabaseException("SQLite overflow chain is broken")
            val overflow = page(next)
            val chunk = minOf(usableSize - 4, total - filled)
            System.arraycopy(overflow, 4, payload, filled, chunk)
            filled += chunk
            next = u32(overflow, 0)
        }
        return rowid to payload
    }

    private fun decodeRecord(payload: ByteArray): List<Any?> {
        val (headerSize, n) = varint(payload, 0)
        var headerAt = n
        var dataAt = headerSize.toInt()
        val values = ArrayList<Any?>()
        while (headerAt < headerSize) {
            val (serialType, m) = varint(payload, headerAt)
            headerAt += m
            val length = serialLength(serialType)
            if (dataAt + length > payload.size) throw RpmDatabaseException("SQLite record exceeds its payload")
            values += when {
                serialType == 0L -> null
                serialType in 1L..6L -> bigEndian(payload, dataAt, length)
                serialType == 7L -> Double.fromBits(bigEndian(payload, dataAt, 8))
                serialType == 8L -> 0L
                serialType == 9L -> 1L
                serialType >= 12 && serialType % 2 == 0L -> payload.copyOfRange(dataAt, dataAt + length)
                serialType >= 13 -> String(payload, dataAt, length, Charsets.UTF_8)
                else -> null
            }
            dataAt += length
        }
        return values
    }

    private fun serialLength(serialType: Long): Int = when {
        serialType in 1L..4L -> serialType.toInt()
        serialType == 5L -> 6
        serialType == 6L || serialType == 7L -> 8
        serialType >= 12 -> ((serialType - 12) / 2).toInt()
        else -> 0
    }

    private fun bigEndian(bytes: ByteArray, offset: Int, length: Int): Long {
        var value = bytes[offset].toLong() // sign-extends the first byte: SQLite integers are two's complement
        for (i in 1 until length) value = (value shl 8) or (bytes[offset + i].toLong() and 0xff)
        return value
    }

    private fun page(number: Int): ByteArray {
        if (number < 1 || number > pageCount) throw RpmDatabaseException("SQLite page $number is out of range")
        return read((number - 1).toLong() * pageSize, pageSize)
    }

    private fun read(position: Long, length: Int): ByteArray {
        val buffer = ByteBuffer.allocate(length)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, position + buffer.position()) < 0) throw RpmDatabaseException("SQLite file is truncated")
        }
        return buffer.array()
    }

    override fun close() = channel.close()

    companion object {
        private const val TABLE_INTERIOR = 0x05
        private const val TABLE_LEAF = 0x0d
        private const val MAX_PAYLOAD = 256L shl 20

        /** Opens [file] for reading. */
        fun open(file: Path): SqliteReader {
            val channel = FileChannel.open(file, StandardOpenOption.READ)
            return try {
                SqliteReader(channel)
            } catch (e: IOException) {
                channel.close()
                throw e
            }
        }

        private fun u16(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)

        private fun u32(bytes: ByteArray, offset: Int): Int = ByteBuffer.wrap(bytes, offset, 4).getInt()

        /** An SQLite varint (big-endian, 7 bits per byte, the ninth byte with all 8 bits) and its length. */
        private fun varint(bytes: ByteArray, offset: Int): Pair<Long, Int> {
            var value = 0L
            for (i in 0 until 8) {
                if (offset + i >= bytes.size) throw RpmDatabaseException("SQLite varint exceeds its page")
                val b = bytes[offset + i].toInt() and 0xff
                value = (value shl 7) or (b and 0x7f).toLong()
                if (b and 0x80 == 0) return value to i + 1
            }
            if (offset + 8 >= bytes.size) throw RpmDatabaseException("SQLite varint exceeds its page")
            return ((value shl 8) or (bytes[offset + 8].toLong() and 0xff)) to 9
        }
    }
}
