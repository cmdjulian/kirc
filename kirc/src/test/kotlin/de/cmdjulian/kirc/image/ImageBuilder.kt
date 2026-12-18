package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Annotations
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
import java.nio.file.Files
import java.nio.file.Path
import java.util.Date
import java.util.zip.GZIPOutputStream

/** A layer (compressed or not, as [mediaType] says), the digest of its tar (the diff id) and the [tar] itself. */
class TestLayer(val bytes: ByteArray, val diffId: Digest, val mediaType: String, val tar: ByteArray = bytes) {
    val descriptor: Descriptor get() = Descriptor(mediaType, Digest.of(bytes), bytes.size.toLong())
}

/** A manifest or index as a registry stores it: its [bytes] and the [mediaType] it was pushed with. */
class StoredManifest(val mediaType: String, val bytes: ByteArray)

/**
 * An image held in memory: the [root] manifest or index and all manifests and blobs it refers to (by digest). Built
 * with [ImageBuilder]; written to an OCI layout, pushed with the low-level client or served by a [FakeRegistry].
 */
class TestImage(val root: Descriptor, val manifests: Map<Digest, StoredManifest>, val blobs: Map<Digest, ByteArray>) {
    val digest: Digest get() = root.digest

    fun manifestBytes(digest: Digest = root.digest): ByteArray = manifests.getValue(digest).bytes

    /** This image's content plus [others]' (the root stays this one's). */
    fun with(vararg others: TestImage): TestImage =
        TestImage(root, others.fold(manifests) { m, o -> m + o.manifests }, others.fold(blobs) { b, o -> b + o.blobs })

    /** Writes an OCI image layout with this image as entry [name] (`org.opencontainers.image.ref.name`). */
    fun writeLayout(directory: Path, name: String = "latest"): Path {
        Files.createDirectories(directory)
        Files.writeString(directory.resolve("oci-layout"), """{"imageLayoutVersion":"1.0.0"}""")
        (manifests.mapValues { it.value.bytes } + blobs).forEach { [digest, bytes] ->
            val path = directory.resolve("blobs/${digest.algorithm.value}/${digest.hex}")
            Files.createDirectories(path.parent)
            Files.write(path, bytes)
        }
        val entry = root.copy(annotations = mapOf(Annotations.REF_NAME to name))
        Files.write(directory.resolve("index.json"), ImageIndex(MediaTypes.OCI_INDEX, listOf(entry)).encode())
        return directory
    }

    /** An [ImageSource] serving this image from memory. */
    fun source(): ImageSource = object : ImageSource {
        override fun root(): Descriptor = root

        override fun manifest(descriptor: Descriptor): ByteArray = manifests.getValue(descriptor.digest).bytes

        override fun blob(descriptor: Descriptor): BlobSource = BlobSource.of(blobs.getValue(descriptor.digest))
    }

    /** Pushes this image with the low-level client: blobs, manifests children first by digest, root by tag. */
    fun push(client: RegistryClient, reference: ImageReference) {
        val repository = reference.repositoryRef
        blobs.values.forEach { client.pushBlob(repository, BlobSource.of(it)) }
        for ([digest, manifest] in ordered()) {
            (val mediaType, val bytes) = manifest
            if (digest != root.digest) client.putManifest(repository.withDigest(digest), bytes, mediaType)
        }
        client.putManifest(reference, manifestBytes(), root.mediaType)
    }

    /** The manifests, children before the indexes that refer to them. */
    fun ordered(): Map<Digest, StoredManifest> {
        val result = LinkedHashMap<Digest, StoredManifest>()
        fun visit(digest: Digest) {
            if (digest in result) return
            val manifest = manifests[digest] ?: return
            (val mediaType, val bytes) = manifest
            if (MediaTypes.isIndex(mediaType)) ImageIndex.parse(bytes).manifests.forEach { visit(it.digest) }
            result[digest] = manifest
        }
        manifests.keys.forEach(::visit)
        return result
    }
}

/** Builds small, deterministic test images. */
object ImageBuilder {
    /**
     * A tar layer of [files] (path to content, executable if the path ends with `.sh`), gzip compressed unless
     * [compression] says otherwise ([mediaType] must fit).
     */
    fun layer(
        files: Map<String, String>,
        mediaType: String = MediaTypes.OCI_LAYER_TAR_GZIP,
        compression: Compression = Compression.GZIP,
    ): TestLayer {
        val tar = ByteArrayOutputStream()
        TarArchiveOutputStream(tar).use { out ->
            out.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            for ([name, content] in files.toSortedMap()) {
                val bytes = content.encodeToByteArray()
                val entry = TarArchiveEntry(name)
                entry.size = bytes.size.toLong()
                entry.mode = if (name.endsWith(".sh")) "100755".toInt(8) else "100644".toInt(8)
                entry.modTime = Date(0)
                out.putArchiveEntry(entry)
                out.write(bytes)
                out.closeArchiveEntry()
            }
        }
        val compressed = ByteArrayOutputStream()
        if (compression == Compression.GZIP) {
            GZIPOutputStream(compressed).use { it.write(tar.toByteArray()) }
        } else {
            compression.compress(compressed).use { it.write(tar.toByteArray()) }
        }
        return TestLayer(compressed.toByteArray(), Digest.of(tar.toByteArray()), mediaType, tar.toByteArray())
    }

    /** A layer with one file whose content names [name]. */
    fun layer(name: String, mediaType: String = MediaTypes.OCI_LAYER_TAR_GZIP): TestLayer =
        layer(mapOf("$name.txt" to "layer $name\n"), mediaType)

    /** A layer with one file whose content names [name], compressed with [compression] (OCI media type). */
    fun layer(name: String, compression: Compression): TestLayer =
        layer(mapOf("$name.txt" to "layer $name\n"), compression.layerMediaType(docker = false), compression)

    /** An image manifest for [platform] with [layers]; Docker schema 2 media types if [docker]. */
    @JvmOverloads
    fun image(
        platform: Platform,
        layers: List<TestLayer> = listOf(layer(platform.format())),
        docker: Boolean = false,
        cmd: List<String>? = null,
        configPlatform: Boolean = true,
        subject: Descriptor? = null,
    ): TestImage {
        val config = ImageConfig(
            architecture = if (configPlatform) platform.architecture else "",
            os = if (configPlatform) platform.os else "",
            variant = platform.variant.takeIf { configPlatform },
            created = "1970-01-01T00:00:00Z",
            config = ContainerConfig(cmd = cmd, env = listOf("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")),
            rootfs = RootFs(diffIds = layers.map { it.diffId }),
            history = layers.map { History(created = "1970-01-01T00:00:00Z", createdBy = "kirc test") },
        ).encode()
        val configType = if (docker) MediaTypes.DOCKER_CONFIG else MediaTypes.OCI_CONFIG
        val manifestType = if (docker) MediaTypes.DOCKER_MANIFEST else MediaTypes.OCI_MANIFEST
        val dockerTypes =
            mapOf(MediaTypes.OCI_LAYER_TAR to MediaTypes.DOCKER_LAYER_TAR, MediaTypes.OCI_LAYER_TAR_GZIP to MediaTypes.DOCKER_LAYER_GZIP)
        val layerDescriptors =
            layers.map { if (docker) it.descriptor.copy(mediaType = dockerTypes[it.mediaType] ?: it.mediaType) else it.descriptor }
        val manifest = ImageManifest(
            mediaType = manifestType,
            config = Descriptor(configType, Digest.of(config), config.size.toLong()),
            layers = layerDescriptors,
            subject = subject,
        ).encode()
        val blobs = layers.associate { Digest.of(it.bytes) to it.bytes } + (Digest.of(config) to config)
        val root = Descriptor(manifestType, Digest.of(manifest), manifest.size.toLong(), platform = platform)
        return TestImage(root, mapOf(root.digest to StoredManifest(manifestType, manifest)), blobs)
    }

    /** A BuildKit style attestation manifest for [image]: an in-toto layer, listed as `unknown/unknown` in indexes. */
    fun attestation(image: TestImage): TestImage {
        val statement =
            """{"_type":"https://in-toto.io/Statement/v0.1","subject":[{"digest":{"sha256":"${image.digest.hex}"}}]}""".encodeToByteArray()
        val rootfs = """{"type":"layers","diff_ids":["${Digest.of(statement)}"]}"""
        val config = """{"architecture":"unknown","os":"unknown","config":{},"rootfs":$rootfs}""".encodeToByteArray()
        val manifest = ImageManifest(
            mediaType = MediaTypes.OCI_MANIFEST,
            config = Descriptor(MediaTypes.OCI_CONFIG, Digest.of(config), config.size.toLong()),
            layers = listOf(
                Descriptor(
                    MediaTypes.IN_TOTO,
                    Digest.of(statement),
                    statement.size.toLong(),
                    annotations = mapOf("in-toto.io/predicate-type" to "https://slsa.dev/provenance/v0.2"),
                ),
            ),
        ).encode()
        val root = Descriptor(
            MediaTypes.OCI_MANIFEST,
            Digest.of(manifest),
            manifest.size.toLong(),
            annotations = mapOf(
                Annotations.DOCKER_REFERENCE_TYPE to Annotations.ATTESTATION_MANIFEST,
                Annotations.DOCKER_REFERENCE_DIGEST to image.digest.toString(),
            ),
            platform = Platform("unknown", "unknown"),
        )
        return TestImage(
            root,
            mapOf(root.digest to StoredManifest(MediaTypes.OCI_MANIFEST, manifest)),
            mapOf(Digest.of(statement) to statement, Digest.of(config) to config),
        )
    }

    /**
     * An index of [entries] (their roots, with platform unless [withPlatforms] is false); Docker manifest list if
     * [docker].
     */
    fun index(
        entries: List<TestImage>,
        docker: Boolean = false,
        withPlatforms: Boolean = true,
        annotations: Map<String, String> = emptyMap(),
    ): TestImage {
        val mediaType = if (docker) MediaTypes.DOCKER_MANIFEST_LIST else MediaTypes.OCI_INDEX
        val descriptors = entries.map { if (withPlatforms || it.root.platform?.os == "unknown") it.root else it.root.copy(platform = null) }
        val bytes = ImageIndex(2, mediaType, null, descriptors, null, annotations).encode()
        val root = Descriptor(mediaType, Digest.of(bytes), bytes.size.toLong())
        return TestImage(root, mapOf(root.digest to StoredManifest(mediaType, bytes)), emptyMap()).with(*entries.toTypedArray())
    }

    /** A multi-platform image like buildx builds it: amd64, arm64 and arm/v7, each with an attestation manifest. */
    fun multiPlatform(docker: Boolean = false, attestations: Boolean = true): TestImage {
        val images = listOf(Platform("linux", "amd64"), Platform("linux", "arm64"), Platform("linux", "arm", "v7"))
            .map { image(it, layers = listOf(layer("base"), layer(it.format())), docker = docker) }
        val entries = if (attestations) images + images.map { attestation(it) } else images
        return index(entries, docker = docker)
    }

    /**
     * [multiPlatform] that also has the platform of the host the tests run on, so the operations that default to it
     * (`pull`, `export`, ...) find an image on a macOS or Windows host too (`darwin/arm64` is not one of the Linux ones).
     */
    fun multiPlatformWithHost(docker: Boolean = false, attestations: Boolean = true): TestImage {
        val linux = listOf(Platform("linux", "amd64"), Platform("linux", "arm64"), Platform("linux", "arm", "v7"))
        val platforms = (linux + Platform.current()).distinct()
        val images = platforms.map { image(it, layers = listOf(layer("base"), layer(it.format())), docker = docker) }
        val entries = if (attestations) images + images.map { attestation(it) } else images
        return index(entries, docker = docker)
    }

    /** An OCI artifact (e.g. a signature) of [artifactType] referring to [subject]. */
    fun artifact(subject: Descriptor, artifactType: String, content: String = "signature of ${subject.digest}"): TestImage {
        val payload = content.encodeToByteArray()
        val manifest = ImageManifest(
            mediaType = MediaTypes.OCI_MANIFEST,
            artifactType = artifactType,
            config = Descriptor.EMPTY,
            layers = listOf(Descriptor("application/octet-stream", Digest.of(payload), payload.size.toLong())),
            subject = Descriptor(subject.mediaType, subject.digest, subject.size),
            annotations = mapOf("org.opencontainers.image.created" to "1970-01-01T00:00:00Z"),
        ).encode()
        val root = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(manifest), manifest.size.toLong(), artifactType = artifactType)
        return TestImage(
            root,
            mapOf(root.digest to StoredManifest(MediaTypes.OCI_MANIFEST, manifest)),
            mapOf(Digest.of(payload) to payload, Descriptor.EMPTY.digest to "{}".encodeToByteArray()),
        )
    }
}
