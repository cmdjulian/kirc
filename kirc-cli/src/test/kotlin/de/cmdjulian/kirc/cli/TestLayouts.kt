package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.model.Digest
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.GZIPOutputStream

/** One entry of a test layer: a file, a directory, a symlink or a whiteout. */
internal sealed interface TestEntry {
    /** The tar path of the entry. */
    val path: String

    /** A regular file with [content] and [mode]. */
    data class File(override val path: String, val content: ByteArray, val mode: Int = DEFAULT_FILE_MODE) : TestEntry

    /** A directory. */
    data class Dir(override val path: String) : TestEntry

    /** A symbolic link to [target]. */
    data class Link(override val path: String, val target: String) : TestEntry

    private companion object {
        const val DEFAULT_FILE_MODE = 0b110_100_100 // 0644
    }
}

/** Builds the entries of one layer. */
internal class TestLayerBuilder {
    internal val entries = mutableListOf<TestEntry>()

    fun file(path: String, content: String, mode: Int = 0b110_100_100) {
        entries += TestEntry.File(path, content.encodeToByteArray(), mode)
    }

    fun file(path: String, content: ByteArray) {
        entries += TestEntry.File(path, content)
    }

    fun dir(path: String) {
        entries += TestEntry.Dir(path)
    }

    fun symlink(path: String, target: String) {
        entries += TestEntry.Link(path, target)
    }

    /** Deletes [path] of the layers below (`.wh.<name>`). */
    fun whiteout(path: String) {
        val parent = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        entries += TestEntry.File(if (parent.isEmpty()) ".wh.$name" else "$parent/.wh.$name", ByteArray(0))
    }

    /** Hides everything the layers below hold in directory [path]. */
    fun opaque(path: String) {
        entries += TestEntry.File("${path.trimEnd('/')}/.wh..wh..opq", ByteArray(0))
    }
}

/** Builds an OCI layout with one image: its layers (bottom first), its config and the platform. */
internal class TestImageBuilder {
    internal val layers = mutableListOf<List<TestEntry>>()
    var architecture: String = "amd64"
    var os: String = "linux"
    var user: String? = null
    var env: List<String> = emptyList()
    var entrypoint: List<String>? = null
    var cmd: List<String>? = null
    var labels: Map<String, String> = emptyMap()
    var tag: String = "v1"
    var history: List<String> = emptyList()

    /** Stores the layers gzip compressed (`+gzip` media type) instead of as plain tars. */
    var gzip: Boolean = false

    fun layer(block: TestLayerBuilder.() -> Unit) {
        layers += TestLayerBuilder().apply(block).entries.toList()
    }
}

private const val REGULAR_FILE_TYPE = 0x8000 // S_IFREG

/** The uncompressed tar of [entries]. */
internal fun testTar(entries: List<TestEntry>): ByteArray {
    val out = ByteArrayOutputStream()
    TarArchiveOutputStream(out).use { tar ->
        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
        for (entry in entries) {
            val tarEntry = when (entry) {
                is TestEntry.File -> TarArchiveEntry(entry.path).also {
                    it.size = entry.content.size.toLong()
                    it.mode = REGULAR_FILE_TYPE or entry.mode
                }

                is TestEntry.Dir -> TarArchiveEntry(entry.path.trimEnd('/') + "/")

                is TestEntry.Link -> TarArchiveEntry(entry.path, TarConstants.LF_SYMLINK).also { it.linkName = entry.target }
            }
            tar.putArchiveEntry(tarEntry)
            if (entry is TestEntry.File) tar.write(entry.content)
            tar.closeArchiveEntry()
        }
    }
    return out.toByteArray()
}

/** Writes the OCI layout of the image [block] describes to [layout] and returns [layout]. */
internal fun writeTestLayout(layout: Path, block: TestImageBuilder.() -> Unit = { layer { file("hello.txt", "hello") } }): Path {
    val image = TestImageBuilder().apply(block)
    Files.createDirectories(layout.resolve("blobs/sha256"))
    fun blob(bytes: ByteArray): String {
        val digest = Digest.of(bytes)
        Files.write(layout.resolve("blobs/sha256/${digest.hex}"), bytes)
        return digest.toString()
    }
    val tars = image.layers.map(::testTar)
    val diffIds = tars.joinToString(",") { "\"${Digest.of(it)}\"" }
    val layers = tars.map { if (image.gzip) gzip(it) else it }.map { it to blob(it) }
    val layerType = if (image.gzip) "application/vnd.oci.image.layer.v1.tar+gzip" else "application/vnd.oci.image.layer.v1.tar"
    val container = buildList {
        image.user?.let { add("\"User\":${json(it)}") }
        if (image.env.isNotEmpty()) add("\"Env\":[${image.env.joinToString(",", transform = ::json)}]")
        image.entrypoint?.let { add("\"Entrypoint\":[${it.joinToString(",", transform = ::json)}]") }
        image.cmd?.let { add("\"Cmd\":[${it.joinToString(",", transform = ::json)}]") }
        if (image.labels.isNotEmpty()) {
            add("\"Labels\":{${image.labels.entries.joinToString(",") { "${json(it.key)}:${json(it.value)}" }}}")
        }
    }.joinToString(",")
    val history = image.history.joinToString(",") { "{\"created_by\":${json(it)}}" }
    val config = (
        """{"architecture":"${image.architecture}","os":"${image.os}","rootfs":{"type":"layers","diff_ids":[$diffIds]},""" +
            """"config":{$container},"history":[$history]}"""
        ).encodeToByteArray()
    val configDigest = blob(config)
    val layerDescriptors = layers.joinToString(",") { (bytes, digest) ->
        """{"mediaType":"$layerType","digest":"$digest","size":${bytes.size}}"""
    }
    val manifest = (
        """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json",""" +
            """"config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"$configDigest","size":${config.size}},""" +
            """"layers":[$layerDescriptors]}"""
        ).encodeToByteArray()
    val manifestDigest = blob(manifest)
    Files.writeString(layout.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
    Files.writeString(
        layout.resolve("index.json"),
        """{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.oci.image.manifest.v1+json",""" +
            """"digest":"$manifestDigest","size":${manifest.size},"annotations":{"org.opencontainers.image.ref.name":"${image.tag}"}}]}""",
    )
    return layout
}

/** [bytes] gzip compressed. */
internal fun gzip(bytes: ByteArray): ByteArray =
    ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }.toByteArray()

private fun json(value: String): String = buildString {
    append('"')
    for (c in value) {
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            else -> append(c)
        }
    }
    append('"')
}
