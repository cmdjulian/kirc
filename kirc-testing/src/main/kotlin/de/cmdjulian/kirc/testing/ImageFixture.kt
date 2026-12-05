package de.cmdjulian.kirc.testing

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.TransferResult
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.History
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.RootFs
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Random
import java.util.zip.GZIPOutputStream

/**
 * A small image held in memory, for tests: an image manifest with its config and layers, or an index of such images.
 * Layers are real gzip compressed tars (of random files) and the config lists their diff ids, so registries, the
 * Docker daemon and kirc accept them like any built image.
 *
 * It is an [ImageSource], so `client.images().push(reference, fixture)` pushes it; [push] is a shortcut. Create one
 * with [builder], [random], [index] or [multiPlatform]. Immutable and thread-safe.
 *
 * ```kotlin
 * val image = ImageFixture.builder().platform(Platform.LINUX_ARM64).layers(3).layerSize(4096).build()
 * image.push(registry.client(), registry.reference("team/app:1.0"))
 * ```
 */
public class ImageFixture private constructor(
    private val root: Descriptor,
    private val manifests: Map<Digest, ByteArray>,
    private val blobs: Map<Digest, ByteArray>,
) : ImageSource {
    /** The digest of the root manifest or index, which the registry reports after a push. */
    public val digest: Digest get() = root.digest

    /** The bytes of the root manifest or index. */
    public fun manifestBytes(): ByteArray = manifests.getValue(root.digest).copyOf()

    /** The digests of all blobs (configs and layers) of this image, of every platform for an index. */
    public fun blobDigests(): Set<Digest> = blobs.keys.toSet()

    /** The bytes of blob [digest]. */
    public fun blobBytes(digest: Digest): ByteArray = (blobs[digest] ?: throw NoSuchElementException("no blob $digest")).copyOf()

    /** The platform images of an index (each with only its own blobs), or this image alone if it is an image manifest. */
    public fun images(): List<ImageFixture> {
        if (!MediaTypes.isIndex(root.mediaType)) return listOf(this)
        return ImageIndex.parse(manifests.getValue(root.digest)).manifests.map { descriptor ->
            (val layers, val config) = ImageManifest.parse(manifests.getValue(descriptor.digest))
            val own = (layers + config).associate { it.digest to blobs.getValue(it.digest) }
            ImageFixture(descriptor, mapOf(descriptor.digest to manifests.getValue(descriptor.digest)), own)
        }
    }

    /** Pushes this image to [reference] (all platforms of an index), see `ImageOperations.push`. */
    @Throws(InterruptedException::class)
    public fun push(client: RegistryClient, reference: ImageReference): TransferResult = client.images().push(reference, this)

    /** Pushes this image to [reference], e.g. `localhost:5000/app:1.0`. */
    @Throws(InterruptedException::class)
    public fun push(client: RegistryClient, reference: String): TransferResult = push(client, ImageReference.parse(reference))

    /** The descriptor of the image manifest (with its platform) or index. */
    override fun root(): Descriptor = root

    override fun manifest(descriptor: Descriptor): ByteArray =
        (manifests[descriptor.digest] ?: throw NoSuchElementException("no manifest ${descriptor.digest}")).copyOf()

    override fun blob(descriptor: Descriptor): BlobSource = BlobSource.of(blobBytes(descriptor.digest))

    override fun toString(): String = "ImageFixture(${root.mediaType}, $digest)"

    /** Builds an image manifest with random layers; every option has a default. Not thread-safe. */
    public class Builder internal constructor() {
        /** A file of its own layer, added with [file]. */
        private class FixtureFile(val path: String, val content: ByteArray)

        private var platform: Platform = Platform.LINUX_AMD64
        private var layers = 1
        private var layerSize = 1024
        private var seed: Long? = null
        private var docker = false
        private val files = ArrayList<FixtureFile>()
        private val labels = LinkedHashMap<String, String>()
        private var cmd: List<String>? = null

        /** The platform of the image (config and index entry), default `linux/amd64`. */
        public fun platform(platform: Platform): Builder = apply { this.platform = platform }

        /** The platform of the image, e.g. `linux/arm64/v8`. */
        public fun platform(platform: String): Builder = platform(Platform.parse(platform))

        /** The number of random layers (each with one random file), default 1. */
        public fun layers(count: Int): Builder = apply {
            require(count >= 0) { "layer count must not be negative: $count" }
            layers = count
        }

        /** The size of the random file in each random layer, default 1 KiB. Images are held in memory: keep it small. */
        public fun layerSize(bytes: Int): Builder = apply {
            require(bytes >= 0) { "layer size must not be negative: $bytes" }
            layerSize = bytes
        }

        /** Makes the random content reproducible: the same options and seed give the same digests. Random by default. */
        public fun seed(seed: Long): Builder = apply { this.seed = seed }

        /** Docker schema 2 media types instead of OCI ones (`docker push` of a classic build), default `false`. */
        public fun docker(docker: Boolean): Builder = apply { this.docker = docker }

        /** Adds a layer containing the file [path] (relative, e.g. `etc/motd`) with [content], after the random ones. */
        public fun file(path: String, content: String): Builder = file(path, content.encodeToByteArray())

        /** Adds a layer containing the file [path] (relative, e.g. `etc/motd`) with [content], after the random ones. */
        public fun file(path: String, content: ByteArray): Builder = apply {
            require(path.isNotEmpty() && !path.startsWith("/")) { "file path must be relative: $path" }
            files += FixtureFile(path, content.copyOf())
        }

        /** Adds the label [key] = [value] to the image config. */
        public fun label(key: String, value: String): Builder = apply { labels[key] = value }

        /** The default command of the image config, e.g. `["/bin/sh"]`; none by default. */
        public fun cmd(vararg cmd: String): Builder = apply { this.cmd = cmd.toList() }

        /** Builds the image. */
        public fun build(): ImageFixture {
            val random = Random(seed ?: SecureRandom().nextLong())
            val tars = List(layers) { i -> tar("fixture/layer-$i.bin", ByteArray(layerSize).also(random::nextBytes)) } +
                files.map { (val path, val content) -> tar(path, content) }
            val layerBlobs = tars.map(::gzip)
            val config = ImageConfig(
                architecture = platform.architecture,
                os = platform.os,
                osVersion = platform.osVersion,
                variant = platform.variant,
                created = "1970-01-01T00:00:00Z",
                config = ContainerConfig(
                    cmd = cmd,
                    env = listOf("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"),
                    labels = labels,
                ),
                rootfs = RootFs(diffIds = tars.map { Digest.of(it) }),
                history = tars.map { History(created = "1970-01-01T00:00:00Z", createdBy = "kirc-testing ImageFixture") },
            ).encode()
            val layerType = if (docker) MediaTypes.DOCKER_LAYER_GZIP else MediaTypes.OCI_LAYER_TAR_GZIP
            val manifestType = if (docker) MediaTypes.DOCKER_MANIFEST else MediaTypes.OCI_MANIFEST
            val manifest = ImageManifest(
                manifestType,
                Descriptor(if (docker) MediaTypes.DOCKER_CONFIG else MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong()),
                layerBlobs.map { Descriptor(layerType, Digest.of(it), it.size.toLong()) },
            ).encode()
            val root = Descriptor(manifestType, Digest.of(manifest), manifest.size.toLong(), platform = platform)
            val blobs = layerBlobs.associateBy { Digest.of(it) } + (Digest.of(config) to config)
            return ImageFixture(root, mapOf(root.digest to manifest), blobs)
        }

        /** A tar of the regular file [path] (mode 0644, owner 0:0, mtime 0). */
        private fun tar(path: String, content: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
            TarArchiveOutputStream(out, "UTF-8").use { tar ->
                tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                tar.putArchiveEntry(
                    TarArchiveEntry(path).apply {
                        size = content.size.toLong()
                        mode = "100644".toInt(8)
                        setModTime(0)
                    },
                )
                tar.write(content)
                tar.closeArchiveEntry()
            }
        }.toByteArray()

        private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(bytes) }
        }.toByteArray()
    }

    public companion object {
        /** A builder for an image manifest with random layers. */
        @JvmStatic
        public fun builder(): Builder = Builder()

        /** A `linux/amd64` image with one random 1 KiB layer. */
        @JvmStatic
        public fun random(): ImageFixture = builder().build()

        /** A `linux/amd64` image with [layers] random layers of [layerSize] bytes each. */
        @JvmStatic
        public fun random(layers: Int, layerSize: Int): ImageFixture = builder().layers(layers).layerSize(layerSize).build()

        /** A multi-platform image: an OCI index of one random image per platform (`linux/amd64`, `linux/arm64/v8`, …). */
        @JvmStatic
        public fun multiPlatform(vararg platforms: String): ImageFixture = index(platforms.map { builder().platform(it).build() })

        /** A multi-platform image: an OCI index of one random image per platform. */
        @JvmStatic
        public fun multiPlatform(vararg platforms: Platform): ImageFixture = index(platforms.map { builder().platform(it).build() })

        /** An index of [images]; a Docker manifest list if they have Docker media types, an OCI index otherwise. */
        @JvmStatic
        public fun index(vararg images: ImageFixture): ImageFixture = index(images.toList())

        /** An index of [images]; a Docker manifest list if they have Docker media types, an OCI index otherwise. */
        @JvmStatic
        public fun index(images: List<ImageFixture>): ImageFixture {
            require(images.isNotEmpty()) { "an index needs at least one image" }
            val docker = images.all { it.root().mediaType == MediaTypes.DOCKER_MANIFEST }
            val mediaType = if (docker) MediaTypes.DOCKER_MANIFEST_LIST else MediaTypes.OCI_INDEX
            val bytes = ImageIndex(mediaType, images.map { it.root }).encode()
            val root = Descriptor(mediaType, Digest.of(bytes), bytes.size.toLong())
            val manifests = images.fold(mapOf(root.digest to bytes)) { all, image -> all + image.manifests }
            return ImageFixture(root, manifests, images.fold(emptyMap()) { all, image -> all + image.blobs })
        }
    }
}
