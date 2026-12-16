package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.AnsiLevel
import com.github.ajalt.mordant.terminal.Terminal
import de.cmdjulian.kirc.cli.service.DiffSide
import de.cmdjulian.kirc.cli.service.LayerBlobs
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.History
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.RootFs
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date
import java.util.zip.GZIPOutputStream

/** An entry of a test layer tar. */
internal data class TarItem(
    val path: String,
    val content: String = "",
    val mode: Int = 0b110_100_100,
    val uid: Int = 0,
    val mtime: Long = 0,
    val dir: Boolean = false,
    val link: String? = null,
)

internal fun file(path: String, content: String = path, mode: Int = 0b110_100_100, uid: Int = 0, mtime: Long = 0) =
    TarItem(path, content, mode, uid, mtime)

internal fun dir(path: String, mode: Int = 0b111_101_101) = TarItem(path, mode = mode, dir = true)

internal fun symlink(path: String, target: String) = TarItem(path, link = target, mode = 0b111_111_111)

internal fun whiteout(path: String): TarItem {
    val parent = path.substringBeforeLast('/', "")
    val name = path.substringAfterLast('/')
    return file(if (parent.isEmpty()) ".wh.$name" else "$parent/.wh.$name", "")
}

internal fun opaque(dir: String) = file("$dir/.wh..wh..opq", "")

/** A tar of [items]. */
internal fun tarOf(vararg items: TarItem): ByteArray {
    val out = ByteArrayOutputStream()
    TarArchiveOutputStream(out).use { tar ->
        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
        for (item in items) {
            val entry = when {
                item.dir -> TarArchiveEntry("${item.path}/")
                item.link != null -> TarArchiveEntry(item.path, TarArchiveEntry.LF_SYMLINK).also { it.linkName = item.link }
                else -> TarArchiveEntry(item.path)
            }
            val bytes = item.content.encodeToByteArray()
            entry.mode = item.mode
            entry.userId = item.uid
            entry.groupId = item.uid
            entry.modTime = Date(item.mtime * 1000)
            if (!item.dir && item.link == null) entry.size = bytes.size.toLong()
            tar.putArchiveEntry(entry)
            if (!item.dir && item.link == null) tar.write(bytes)
            tar.closeArchiveEntry()
        }
    }
    return out.toByteArray()
}

internal fun gzipped(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(bytes) } }
    .toByteArray()

/** An image for [writeDiffLayout]: its layers (tars, gzipped when written), container config and history commands. */
internal data class TestImage(
    val layers: List<ByteArray>,
    val config: ContainerConfig = ContainerConfig(),
    val commands: List<String> = layers.indices.map { "RUN step $it" },
    /** Steps without a layer (ENV, LABEL, ...), appended to the history. */
    val emptySteps: List<String> = emptyList(),
    val architecture: String = "amd64",
    val created: String? = null,
)

/** The manifest and config of [image] as written to a layout: (manifest bytes, config bytes, layer blobs). */
internal fun encodeImage(image: TestImage): Triple<ByteArray, ByteArray, List<ByteArray>> {
    val blobs = image.layers.map(::gzipped)
    val config = ImageConfig(
        architecture = image.architecture,
        os = "linux",
        created = image.created,
        config = image.config,
        rootfs = RootFs("layers", image.layers.map(Digest::of)),
        history = image.commands.map { History(createdBy = it) } + image.emptySteps.map { History(createdBy = it, emptyLayer = true) },
    ).encode()
    val manifest = ImageManifest(
        MediaTypes.OCI_MANIFEST,
        Descriptor(MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong()),
        blobs.map { Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(it), it.size.toLong()) },
    ).encode()
    return Triple(manifest, config, blobs)
}

/** Writes [images] (by tag) into one OCI layout at [layout] and returns it. */
internal fun writeDiffLayout(layout: Path, images: Map<String, TestImage>): Path {
    val blobDir = layout.resolve("blobs/sha256")
    Files.createDirectories(blobDir)
    fun blob(bytes: ByteArray): Digest = Digest.of(bytes).also { Files.write(blobDir.resolve(it.hex), bytes) }
    val entries = images.map { (tag, image) ->
        val (manifest, config, layers) = encodeImage(image)
        layers.forEach(::blob)
        blob(config)
        val digest = blob(manifest)
        """{"mediaType":"${MediaTypes.OCI_MANIFEST}","digest":"$digest","size":${manifest.size},""" +
            """"annotations":{"org.opencontainers.image.ref.name":"$tag"}}"""
    }
    Files.writeString(layout.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
    Files.writeString(layout.resolve("index.json"), """{"schemaVersion":2,"manifests":[${entries.joinToString(",")}]}""")
    return layout
}

/**
 * A [DiffSide] of [image] read from memory; [onOpen] is called for each whole layer blob opened (ranges are not counted).
 * Blobs not of the image fail as missing.
 */
internal fun testDiffSide(name: String, image: TestImage, onOpen: (Descriptor) -> Unit = {}): DiffSide {
    val (manifestBytes, configBytes, blobs) = encodeImage(image)
    val manifest = ImageManifest.parse(manifestBytes)
    val byDigest = blobs.associateBy { Digest.of(it) }
    val layerBlobs = object : LayerBlobs {
        private fun bytes(layer: Descriptor) = byDigest[layer.digest] ?: throw IOException("missing blob ${layer.digest}")

        override fun open(layer: Descriptor): InputStream {
            onOpen(layer)
            return ByteArrayInputStream(bytes(layer))
        }

        override fun range(layer: Descriptor, offset: Long, length: Int): ByteArray {
            val bytes = bytes(layer)
            return bytes.copyOfRange(offset.toInt(), minOf(bytes.size, offset.toInt() + length))
        }
    }
    val descriptor = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(manifestBytes), manifestBytes.size.toLong())
    return DiffSide(name, descriptor, manifest, ImageConfig.parse(configBytes), layerBlobs)
}

/** A base layer both test images share. */
internal val BASE_LAYER: ByteArray = tarOf(
    dir("etc"),
    file("etc/os-release", "ID=test"),
    file("etc/passwd", "root:x:0:0"),
    dir("usr"),
    dir("usr/bin"),
    file("usr/bin/tool", "tool-v1", mode = 0b111_101_101),
    dir("usr/share/doc"),
    file("usr/share/doc/a.txt", "doc a"),
    file("usr/share/doc/b.txt", "doc b"),
    symlink("usr/bin/link", "tool"),
)

/** Image A of the test diffs: the base layer and one more. */
internal val IMAGE_A = TestImage(
    layers = listOf(BASE_LAYER, tarOf(file("app/old.txt", "old"), file("app/keep.txt", "keep", mtime = 1))),
    config = ContainerConfig(user = "root", env = listOf("PATH=/usr/bin", "OLD=1"), labels = mapOf("version" to "1"), cmd = listOf("run")),
    commands = listOf("ADD base", "COPY app"),
)

/** Image B: the same base layer, a changed app layer that deletes docs, edits files and adds a directory. */
internal val IMAGE_B = TestImage(
    layers = listOf(
        BASE_LAYER,
        tarOf(
            file("app/keep.txt", "keep", mtime = 2),
            file("app/new.txt", "new file"),
            dir("app/data"),
            file("app/data/one", "1"),
            file("app/data/two", "22"),
            whiteout("usr/share/doc"),
            file("usr/bin/tool", "tool-v2-longer", mode = 0b111_101_101),
            file("etc/passwd", "root:x:0:0", mode = 0b110_000_000),
            symlink("usr/bin/link", "other"),
        ),
    ),
    config = ContainerConfig(user = "app", env = listOf("PATH=/usr/bin", "NEW=2"), labels = mapOf("version" to "2"), cmd = listOf("run")),
    commands = listOf("ADD base", "COPY app"),
    emptySteps = listOf("USER app"),
)

/** A terminal without colors of [width] columns, for rendering reports in tests. */
internal fun testTerminal(width: Int = 100): Terminal =
    Terminal(ansiLevel = AnsiLevel.NONE, width = width, height = 40, interactive = false)

/** An apk database of [packages] (name to version). */
internal fun apkDatabase(vararg packages: Pair<String, String>): TarItem =
    file("lib/apk/db/installed", packages.joinToString("") { (name, version) -> "P:$name\nV:$version\nA:x86_64\n\n" })

/** Image A of the package diffs: Alpine with three apk packages and an npm module. */
internal val PACKAGES_A = TestImage(
    layers = listOf(
        tarOf(
            file("etc/os-release", "ID=alpine\nVERSION_ID=3.20.0\nPRETTY_NAME=\"Alpine Linux v3.20\"\n"),
            apkDatabase("musl" to "1.2.4-r2", "busybox" to "1.36.1-r29", "tzdata" to "2024a-r0"),
            file("app/node_modules/left-pad/package.json", """{"name":"left-pad","version":"1.3.0"}"""),
        ),
    ),
    commands = listOf("ADD alpine"),
)

/** Image B: musl upgraded, busybox downgraded, tzdata removed, an npm module added. */
internal val PACKAGES_B = TestImage(
    layers = listOf(
        tarOf(
            file("etc/os-release", "ID=alpine\nVERSION_ID=3.21.0\nPRETTY_NAME=\"Alpine Linux v3.21\"\n"),
            apkDatabase("musl" to "1.2.5-r0", "busybox" to "1.36.1-r2"),
            file("app/node_modules/left-pad/package.json", """{"name":"left-pad","version":"1.3.0"}"""),
            file("app/node_modules/is-odd/package.json", """{"name":"is-odd","version":"3.0.1"}"""),
        ),
    ),
    commands = listOf("ADD alpine"),
)
