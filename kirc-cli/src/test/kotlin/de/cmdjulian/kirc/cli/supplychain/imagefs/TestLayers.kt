package de.cmdjulian.kirc.cli.supplychain.imagefs

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream

/** Builds an uncompressed layer tar in memory. */
internal class TarLayerBuilder {
    private val out = ByteArrayOutputStream()
    private val tar = TarArchiveOutputStream(out).apply { setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX) }

    fun dir(path: String, mode: Int = 0b111_101_101): TarLayerBuilder = apply {
        val entry = TarArchiveEntry(if (path.endsWith("/")) path else "$path/")
        entry.mode = mode or 0b100_000_000_000_000
        tar.putArchiveEntry(entry)
        tar.closeArchiveEntry()
    }

    fun file(path: String, content: ByteArray, mode: Int = 0b110_100_100): TarLayerBuilder = apply {
        val entry = TarArchiveEntry(path)
        entry.size = content.size.toLong()
        entry.mode = mode or 0b1_000_000_000_000_000
        tar.putArchiveEntry(entry)
        tar.write(content)
        tar.closeArchiveEntry()
    }

    fun file(path: String, content: String, mode: Int = 0b110_100_100): TarLayerBuilder = file(path, content.toByteArray(), mode)

    fun symlink(path: String, target: String): TarLayerBuilder = apply {
        val entry = TarArchiveEntry(path, TarConstants.LF_SYMLINK)
        entry.linkName = target
        tar.putArchiveEntry(entry)
        tar.closeArchiveEntry()
    }

    fun hardlink(path: String, target: String): TarLayerBuilder = apply {
        val entry = TarArchiveEntry(path, TarConstants.LF_LINK)
        entry.linkName = target
        tar.putArchiveEntry(entry)
        tar.closeArchiveEntry()
    }

    /** A whiteout removing [path] from the lower layers. */
    fun whiteout(path: String): TarLayerBuilder {
        val parent = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        return file(if (parent.isEmpty()) ".wh.$name" else "$parent/.wh.$name", ByteArray(0))
    }

    /** An opaque marker hiding the lower contents of [dir]. */
    fun opaque(dir: String): TarLayerBuilder = file("$dir/.wh..wh..opq", ByteArray(0))

    fun build(): ByteArray {
        tar.finish()
        tar.close()
        return out.toByteArray()
    }
}

/** A layer over [bytes] that records how often it was opened, how much of it was read and whether it was closed. */
internal class TrackedLayer(val bytes: ByteArray, digest: String) {
    var opens = 0
        private set
    var bytesRead = 0L
        private set
    var closed = false
        private set

    val source = LayerSource(digest) {
        opens++
        object : FilterInputStream(ByteArrayInputStream(bytes)) {
            override fun read(): Int = super.read().also { if (it >= 0) bytesRead++ }

            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) bytesRead += it }

            override fun close() {
                closed = true
                super.close()
            }
        }
    }
}

/** Layers built from [builders], index 0 the base, with digests `sha256:<index repeated>`. */
internal fun trackedLayers(vararg builders: TarLayerBuilder): List<TrackedLayer> =
    builders.mapIndexed { i, builder -> TrackedLayer(builder.build(), "sha256:" + "$i".repeat(64)) }

/** The [LayerSource]s of [layers]. */
internal fun List<TrackedLayer>.sources(): List<LayerSource> = map { it.source }
