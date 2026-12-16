package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.ArchiveException
import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.client.BlobReader
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ContentReader
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.Resolver
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.ConfigResponse
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.DigestingInputStream
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import de.cmdjulian.kirc.model.isArtifactType
import io.airlift.compress.v3.MalformedInputException
import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.nio.channels.ClosedByInterruptException
import java.nio.file.Files
import java.nio.file.Path

/**
 * An image archive opened for reading: a tar file as `docker save` writes it (Docker 25+ or older, see
 * [ArchiveFormat]) or a plain OCI image layout tar, uncompressed or compressed as a whole with gzip or zstd (detected
 * by magic bytes). Entries may come in any order.
 *
 * Nothing is extracted: an uncompressed archive is indexed once (headers only) and its blobs are streamed from the
 * file at their offsets, by several threads at once. A compressed archive is decompressed once into a temporary tar
 * file (like `skopeo` does), which is then read the same way and deleted when the archive is closed.
 *
 * Push an image of it with [de.cmdjulian.kirc.image.ImageOperations.push] and [ArchiveImage.source]; read its
 * manifest and config offline with [metadata]. Close it when done; the temporary file of a compressed archive or of
 * [open] with an `InputStream` is deleted then. Thread-safe.
 *
 * @property format the layout of the archive
 * @property compression the compression of the archive as a whole
 */
public class ImageArchive private constructor(
    private val content: TarContent,
    private val options: ArchiveSettings,
    public val compression: Compression,
) : AutoCloseable {
    /** How messages name the archive: its path, or [STREAM_LABEL] for the spool of [open] with an `InputStream`. */
    private val file: String = content.label
    public val format: ArchiveFormat
    private val images: List<ArchiveImage>

    /** Manifests generated for [ArchiveFormat.LEGACY] images (they have none), by digest. */
    private val generated = HashMap<Digest, ByteArray>()

    /** Paths of blobs not at `blobs/<algorithm>/<hex>`, by digest. */
    private val paths = HashMap<Digest, String>()

    internal val resolver = Resolver(Reader())

    init {
        val manifestJson = content.entry(MANIFEST_JSON)?.let {
            ArchiveJson.manifest(content.read(it, ManifestResponse.MAX_SIZE, MANIFEST_JSON), file)
        }
        val index = content.entry(INDEX_JSON)?.let { readIndex(it) }
        when {
            index != null && (index.manifests.isNotEmpty() || manifestJson.isNullOrEmpty()) -> {
                format = if (manifestJson == null) ArchiveFormat.OCI else ArchiveFormat.DOCKER_25
                checkLayout()
                images = layoutImages(index, manifestJson.orEmpty())
            }

            manifestJson != null -> {
                format = ArchiveFormat.LEGACY
                images = manifestJson.map(::legacyImage)
            }

            else -> ArchiveErrors.corrupt("$file is no image archive: it has neither $MANIFEST_JSON nor $INDEX_JSON")
        }
    }

    /** The images of the archive, in the order of its `index.json` (or `manifest.json` for [ArchiveFormat.LEGACY]). */
    public fun images(): List<ArchiveImage> = images

    /** The repository tags of all images, e.g. `busybox:1.37.0`. */
    public fun repoTags(): List<String> = images.flatMap { it.repoTags }.distinct()

    /**
     * The only image of the archive.
     *
     * @throws ArchiveException if the archive holds several images (or none); choose with [image] by name
     */
    public fun image(): ArchiveImage = images.singleOrNull()
        ?: throw ArchiveException("$file holds ${images.size} images, name the one to use: ${names()}")

    /**
     * The image named [name]: a repository tag (`busybox:1.37.0`, compared normalized, so
     * `docker.io/library/busybox:1.37.0` matches too) or an `org.opencontainers.image.ref.name` of an OCI layout
     * (e.g. `latest`; any of them if the image is listed once per tag).
     *
     * A repository tag of a single image wins; otherwise a name that matches several images (e.g. the ref name
     * `latest` of images of several repositories) is ambiguous.
     *
     * @throws ArchiveException if there is no such image, or several
     */
    public fun image(name: String): ArchiveImage {
        val normalized = ImageReference.parseOrNull(name)
        val tagged = images.filter { image ->
            image.repoTags.any { it == name || (normalized != null && ImageReference.parseOrNull(it) == normalized) }
        }
        tagged.singleOrNull()?.let { return it }
        val matches = images.filter { it in tagged || name in it.refNames }
        return when (matches.size) {
            0 -> throw ArchiveException("no image named $name in $file, available: ${names()}")
            1 -> matches.single()
            else -> throw ArchiveException("$name names ${matches.size} images in $file, name the one to use: ${names(matches)}")
        }
    }

    /** Every name of the images [of]: their repository tags, else their ref names, else their digest. */
    private fun names(of: List<ArchiveImage> = images): String = of.flatMap { image ->
        image.repoTags.ifEmpty { image.refNames }.ifEmpty { listOf(image.root.digest.toString()) }
    }.joinToString()

    /** The metadata of the only image for this machine, see [ArchiveImage.metadata]. */
    @Throws(IOException::class)
    public fun metadata(): ArchiveMetadata = image().metadata()

    /** The metadata of the only image for [platform], see [ArchiveImage.metadata]. */
    @Throws(IOException::class)
    public fun metadata(platform: Platform): ArchiveMetadata = image().metadata(platform)

    /** The metadata of the only image for the platform [matcher] prefers, see [ArchiveImage.metadata]. */
    @Throws(IOException::class)
    public fun metadata(matcher: PlatformMatcher): ArchiveMetadata = image().metadata(matcher)

    /** The only image as source of a push, see [ArchiveImage.source]. */
    public fun source(): ImageSource = image().source()

    /**
     * Streams blob [digest] (a layer, config or manifest) to [reader], verified: reading its end throws
     * [DigestMismatchException] if it does not match. The stream is closed after [reader] returns.
     *
     * @throws CorruptArchiveException if the archive does not have the blob
     */
    @Throws(IOException::class)
    public fun <T> blob(digest: Digest, reader: BlobReader<T>): T {
        generated[digest]?.let { return reader.read(it.inputStream()) }
        val entry = blobEntry(digest)
        val stream = DigestingInputStream(content.open(entry), digest, entry.size)
        var ok = false
        try {
            val result = reader.read(stream)
            ok = true
            return result
        } finally {
            if (ok) stream.close() else stream.abort()
        }
    }

    /**
     * Checks every layer of every image (all platforms) against its digest and the diff id its config lists, by
     * reading and decompressing it.
     *
     * @throws DigestMismatchException if a layer does not match
     * @throws CorruptArchiveException if the archive is malformed or incomplete
     * @throws IllegalStateException if the archive is (or gets) closed
     */
    @Throws(IOException::class)
    public fun verify() {
        val layers = LinkedHashSet<LayerDiffId>()
        images.forEach { image -> layers += diffIds(image.graph()) }
        verifyLayers(layers.toList())
    }

    override fun close() {
        content.close()
    }

    override fun toString(): String = "ImageArchive($file, $format, $compression)"

    // ---------------------------------------------------------------------------------------------- internal access

    internal val verifyDiffIds: Boolean get() = options.verifyDiffIds

    /** The decompressed temporary copy of a compressed archive (or of a stream) that is read, `null` for a plain file. */
    internal val spoolFile: Path? get() = content.file.takeIf { content.deleteOnClose }

    /** The bytes of all entry streams opened so far; for tests. */
    internal val openedBytes: Long get() = content.openedBytes.get()

    /** The entry holding blob [digest]. */
    internal fun blobEntry(digest: Digest): TarEntry = content.entry(paths[digest] ?: "blobs/${digest.algorithm.value}/${digest.hex}")
        ?: ArchiveErrors.corrupt("blob $digest missing in $file")

    /** The position of blob [digest] in the archive, for reading blobs in archive order. */
    internal fun ordinal(digest: Digest): Int = if (digest in generated) -1 else blobEntry(digest).ordinal

    /** Opens blob [digest] at [offset], unverified. */
    internal fun open(digest: Digest, offset: Long = 0): InputStream =
        generated[digest]?.let { it.inputStream().apply { skipNBytes(offset) } } ?: content.open(blobEntry(digest), offset)

    /** The compression blob [digest] starts with (magic bytes). */
    internal fun compressionOf(digest: Digest): Compression =
        generated[digest]?.let { Compression.NONE } ?: Compression.sniff(blobEntry(digest).head)

    /** The layers of the image manifests of [graph] with the diff ids their configs list. */
    internal fun diffIds(graph: List<Descriptor>): List<LayerDiffId> = graph.flatMap { descriptor ->
        if (descriptor.mediaType == MediaTypes.OCI_INDEX || descriptor.mediaType == MediaTypes.DOCKER_MANIFEST_LIST) {
            return@flatMap emptyList()
        }
        val parsedManifest = resolver.manifest(descriptor).parsed as? ImageManifest ?: return@flatMap emptyList()
        val config = parsedManifest.config
        val layers1 = parsedManifest.layers
        if (config.mediaType != MediaTypes.OCI_CONFIG && config.mediaType != MediaTypes.DOCKER_CONFIG) return@flatMap emptyList()
        val layers = layers1.filter { Compression.ofLayer(it.mediaType) != null }
        if (layers.size != layers1.size) return@flatMap emptyList()
        val diffIds = resolver.config(config).parsed.rootfs.diffIds
        if (diffIds.size != layers.size) {
            ArchiveErrors.corrupt(
                "image ${descriptor.digest} in $file has ${layers.size} layers but its config lists ${diffIds.size} diff ids",
            )
        }
        layers.zip(diffIds, ::LayerDiffId).filterNot { MediaTypes.isNonDistributable(it.layer.mediaType) }
    }

    /**
     * Reads every layer of [layers] (with its expected diff id) in archive order, checking its digest and the digest
     * of its decompressed content. A close of the archive during the read surfaces as [IllegalStateException], not as
     * a corrupt layer.
     */
    internal fun verifyLayers(layers: List<LayerDiffId>) {
        for ((layer, diffId) in layers.sortedBy { ordinal(it.layer.digest) }) {
            val entry = blobEntry(layer.digest)
            if (entry.size != layer.size) {
                throw DigestMismatchException(
                    layer.digest,
                    null,
                    "size mismatch for layer ${layer.digest} in $file: expected ${layer.size} bytes, got ${entry.size}",
                )
            }
            DigestingInputStream(content.open(entry), layer.digest, layer.size).use { raw ->
                val compression = Compression.sniff(entry.head)
                val actual = try {
                    compression.decompress(raw, options.maxZstdWindow).use { Digest.compute(it, diffId.algorithm) }
                } catch (e: ClosedByInterruptException) {
                    throw ArchiveErrors.interrupted(e)
                } catch (e: IOException) {
                    ArchiveErrors.corrupt("layer ${layer.digest} in $file cannot be decompressed ($compression): ${e.message}", e)
                } catch (e: MalformedInputException) {
                    ArchiveErrors.corrupt("layer ${layer.digest} in $file cannot be decompressed ($compression): ${e.message}", e)
                } catch (e: IllegalArgumentException) {
                    ArchiveErrors.corrupt("layer ${layer.digest} in $file cannot be decompressed ($compression): ${e.message}", e)
                } catch (e: IllegalStateException) {
                    // a concurrent close aborts the read of a compressed archive: that is not a broken layer
                    if (content.closed) throw e
                    ArchiveErrors.corrupt("layer ${layer.digest} in $file cannot be decompressed ($compression): ${e.message}", e)
                }
                if (actual != diffId) {
                    throw DigestMismatchException(
                        diffId,
                        actual,
                        "diff id mismatch for layer ${layer.digest} in $file: its config lists $diffId, the content is $actual",
                    )
                }
            }
        }
    }

    // --------------------------------------------------------------------------------------------------- the layout

    private fun readIndex(entry: TarEntry): ImageIndex = try {
        ImageIndex.parse(content.read(entry, ManifestResponse.MAX_SIZE, INDEX_JSON))
    } catch (e: InvalidManifestException) {
        ArchiveErrors.corrupt("invalid $INDEX_JSON in $file: ${e.message}", e)
    }

    private fun checkLayout() {
        val layout = content.entry(OCI_LAYOUT) ?: return
        val text = content.read(layout, 4096, OCI_LAYOUT).decodeToString()
        val version = Regex("\"imageLayoutVersion\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
        if (version == null ||
            !version.startsWith("1.")
        ) {
            ArchiveErrors.corrupt("unsupported $OCI_LAYOUT in $file: image layout version $version")
        }
    }

    /** The images of an OCI layout, one per distinct root (Docker writes one entry per tag), named by its annotations. */
    private fun layoutImages(index: ImageIndex, manifestJson: List<ManifestJsonEntry>): List<ArchiveImage> {
        val byDigest = index.manifests.groupBy { it.digest }
        return byDigest.values.map { entries ->
            val first = entries.first()
            val root = available(first.copy(annotations = first.annotations - Annotations.CONTAINERD_IMAGE_NAME - Annotations.REF_NAME))
            val names = entries.mapNotNull { it.annotations[Annotations.CONTAINERD_IMAGE_NAME] }
            val tags =
                names.mapNotNull { ImageReference.parseOrNull(it) }.filter { it.tag != null && it.digest == null }.map { it.familiarString }
            val refNames = entries.mapNotNull { it.annotations[Annotations.REF_NAME] }.distinct()
            val image = ArchiveImage(root, tags, names.firstOrNull(), refNames.firstOrNull(), refNames)
            if (manifestJson.isEmpty()) return@map image
            // Docker also lists the tags in manifest.json, per config
            val configs = configsOf(root)
            val listed =
                manifestJson.filter { entry -> configs.any { "${it.algorithm.value}/${it.hex}" == entry.config.removePrefix("blobs/") } }
            ArchiveImage(root, (tags + listed.flatMap { it.repoTags.orEmpty() }).distinct(), image.name, image.refName, refNames)
        }
    }

    private fun configsOf(root: Descriptor): List<Digest> = try {
        val manifest = resolver.manifest(root)
        if (manifest.isIndex) {
            resolver.candidates(manifest).map { (resolver.manifest(it.descriptor).parsed as ImageManifest).config.digest }
        } else {
            listOfNotNull((manifest.parsed as? ImageManifest)?.config?.digest)
        }
    } catch (e: InvalidManifestException) {
        ArchiveErrors.corrupt("${e.message} in $file", e)
    }

    /** Whether the archive has the manifest or blob [digest]. */
    private fun has(digest: Digest): Boolean =
        digest in generated || content.entry(paths[digest] ?: "blobs/${digest.algorithm.value}/${digest.hex}") != null

    /**
     * The part of the image [root] the archive has. `docker save` with the containerd image store keeps the index of
     * an image that was pulled for one platform only, but writes only the blobs it has (containerd's
     * `WithSkipMissing`), so the manifests of the other platforms and the attestations are missing. Like `docker push`
     * of such an image, the image is then the one platform the archive has (attestations dropped), or a new index of
     * the platforms it has (with their attestations) if there are several. A complete index stays as it is.
     */
    private fun available(root: Descriptor): Descriptor {
        if (!MediaTypes.isIndex(root.mediaType) || !has(root.digest)) return root
        val images = ArrayList<Descriptor>()
        val attestations = ArrayList<Descriptor>()
        val index = resolver.manifest(root)
        if (collectAvailable(index, 0, images, attestations)) return root
        if (images.isEmpty()) {
            ArchiveErrors.corrupt(
                "$file has no platform image of ${root.digest}: the manifests its index lists are missing",
            )
        }
        if (images.size == 1) return images.single()
        val digests = images.map { it.digest.toString() }.toSet()
        val entries = images + attestations.filter { it.annotations[Annotations.DOCKER_REFERENCE_DIGEST] in digests }
        val parsedIndex = index.parsed as ImageIndex
        val artifactType = parsedIndex.artifactType
        val annotations = parsedIndex.annotations
        val bytes = ImageIndex(2, root.mediaType, artifactType, entries, null, annotations).encode()
        val digest = Digest.of(bytes)
        generated[digest] = bytes
        return Descriptor(root.mediaType, digest, bytes.size.toLong(), annotations = root.annotations)
    }

    /**
     * Collects the image manifests (with their platform) and attestations of [index] that are in the archive, nested
     * indexes flattened; returns whether the archive has everything the index lists.
     */
    private fun collectAvailable(
        index: ManifestResponse,
        depth: Int,
        images: MutableList<Descriptor>,
        attestations: MutableList<Descriptor>,
    ): Boolean {
        if (depth > MAX_DEPTH) ArchiveErrors.corrupt("image indexes nested deeper than $MAX_DEPTH levels at ${index.digest} in $file")
        val parsed = index.parsed as? ImageIndex ?: ArchiveErrors.corrupt("${index.digest} in $file is not an image index")
        var complete = true
        for (entry in parsed.manifests) {
            if (!has(entry.digest)) {
                complete = false
                continue
            }
            when {
                MediaTypes.isIndex(entry.mediaType) ->
                    complete =
                        collectAvailable(resolver.manifest(entry), depth + 1, images, attestations) && complete

                entry.isAttestation || entry.platform?.let(::isUnknown) == true -> attestations += entry

                MediaTypes.isImageManifest(entry.mediaType) && !isArtifactType(entry.artifactType) -> {
                    val image = resolver.manifest(entry).parsed as? ImageManifest ?: continue
                    val platform = entry.platform ?: resolver.config(image.config).parsed.platform
                    if (isUnknown(platform)) attestations += entry else images += entry.copy(platform = platform)
                }
            }
        }
        return complete
    }

    private fun isUnknown(platform: Platform) = platform.os == "unknown" && platform.architecture == "unknown"

    /** An image of a `docker save` archive before Docker 25: its manifest is generated from `manifest.json`. */
    private fun legacyImage(entry: ManifestJsonEntry): ArchiveImage {
        val configEntry = content.entry(entry.config) ?: ArchiveErrors.corrupt("config ${entry.config} of $MANIFEST_JSON missing in $file")
        val configBytes = content.read(configEntry, ManifestResponse.MAX_SIZE, "config")
        val configDigest = Digest.of(configBytes)
        val config = try {
            ImageConfig.parse(configBytes)
        } catch (e: InvalidManifestException) {
            ArchiveErrors.corrupt("invalid config ${entry.config} in $file: ${e.message}", e)
        }
        val diffIds = config.rootfs.diffIds
        if (diffIds.size != entry.layers.size) {
            ArchiveErrors.corrupt(
                "image ${entry.config} in $file has ${entry.layers.size} layers but its config lists ${diffIds.size} diff ids",
            )
        }
        paths[configDigest] = configEntry.name
        val layerEntries = entry.layers.mapIndexed { i, path ->
            val source = entry.layerSources?.get(diffIds[i])
            if (source != null && MediaTypes.isNonDistributable(source.mediaType)) {
                null
            } else {
                content.entry(path) ?: ArchiveErrors.corrupt("layer $path of $MANIFEST_JSON missing in $file")
            }
        }
        val compressions = layerEntries.map { layerEntry -> layerEntry?.let { Compression.sniff(it.head) } }
        // Docker schema 2 has no zstd media type: like containerd, such an image gets an OCI manifest
        val docker = Compression.ZSTD !in compressions
        val layers = layerEntries.mapIndexed { i, layer ->
            val diffId = diffIds[i]
            val source = entry.layerSources?.get(diffId)
            if (source != null && MediaTypes.isNonDistributable(source.mediaType)) return@mapIndexed source
            layer!!
            val compression = compressions[i]!!
            val digest = when {
                // written by Docker 25+ and kirc: the descriptor of the file
                source != null && source.size == layer.size && Compression.ofLayer(source.mediaType) == compression -> source.digest

                compression == Compression.NONE -> diffId

                else -> digestOfPath(entry.layers[i]) ?: content.open(layer).use { Digest.compute(it) }
            }
            paths[digest] = layer.name
            Descriptor(compression.layerMediaType(docker), digest, layer.size)
        }
        val manifest = ImageManifest(
            if (docker) MediaTypes.DOCKER_MANIFEST else MediaTypes.OCI_MANIFEST,
            Descriptor(if (docker) MediaTypes.DOCKER_CONFIG else MediaTypes.OCI_CONFIG, configDigest, configBytes.size.toLong()),
            layers,
        ).encode()
        val digest = Digest.of(manifest)
        generated[digest] = manifest
        val platform = config.platform.takeIf { it.os.isNotEmpty() && it.architecture.isNotEmpty() }
        val root =
            Descriptor(
                if (docker) MediaTypes.DOCKER_MANIFEST else MediaTypes.OCI_MANIFEST,
                digest,
                manifest.size.toLong(),
                platform = platform,
            )
        val tags = entry.repoTags.orEmpty()
        return ArchiveImage(root, tags, tags.firstOrNull(), null)
    }

    /** The digest a path like `blobs/sha256/<hex>` names, `null` for other paths. */
    private fun digestOfPath(path: String): Digest? {
        val parts = TarContent.normalize(path).split('/')
        if (parts.size != 3 || parts[0] != "blobs") return null
        return Digest.parseOrNull("${parts[1]}:${parts[2]}")
    }

    // ------------------------------------------------------------------------------------------------------- images

    /**
     * One image of an archive: an image manifest or an index (several platforms).
     *
     * @property root the descriptor of its manifest or index. [ArchiveFormat.LEGACY] archives have no manifests: kirc
     *   generates a Docker schema 2 manifest (an OCI manifest if a layer is zstd compressed) from `manifest.json` and
     *   the config, describing every layer file as it is in the archive. An index whose platforms are not all in the
     *   archive (`docker save` with the containerd image store of an image pulled for one platform) is reduced to
     *   what the archive has, like `docker push` does: the manifest of the one platform it has, or a new index of
     *   the platforms it has.
     * @property repoTags its repository tags, e.g. `busybox:1.37.0`, from `manifest.json` or the
     *   `io.containerd.image.name` annotations; empty if it has none
     * @property refName the `org.opencontainers.image.ref.name` annotation of an OCI layout, e.g. `latest`; the first
     *   one if the image is listed several times (`docker save` writes one entry per tag)
     */
    public inner class ArchiveImage internal constructor(
        public val root: Descriptor,
        public val repoTags: List<String>,
        internal val name: String?,
        public val refName: String?,
        /** Every `org.opencontainers.image.ref.name` of the image, [refName] first. */
        internal val refNames: List<String> = listOfNotNull(refName),
    ) {
        /**
         * The reference the image was saved as: its first repository tag or `io.containerd.image.name`, normalized
         * (`busybox:1.37.0` → `docker.io/library/busybox:1.37.0`); `null` if it has none.
         */
        public val reference: ImageReference? get() = name?.let(ImageReference::parseOrNull)

        /**
         * The image for this machine, chosen like `docker pull` ([PlatformFilter.current]): from an index, the best
         * match of [PlatformMatcher.current], nested indexes followed and attestations skipped; a single image manifest
         * whatever its platform. Reads nothing but the archive's JSON.
         *
         * @throws PlatformNotFoundException if an index has no manifest for this machine
         * @throws CorruptArchiveException if the archive is malformed or incomplete
         */
        @Throws(IOException::class)
        public fun metadata(): ArchiveMetadata = metadata(PlatformFilter.current())

        /**
         * The image for [platform], see [metadata]; a single image manifest must match too. Matching is lenient
         * ([PlatformMatcher.only], like containerd's `platforms.Only`); use `metadata(PlatformMatcher.onlyStrict(platform))`
         * for exact validation.
         */
        @Throws(IOException::class)
        public fun metadata(platform: Platform): ArchiveMetadata = metadata(PlatformFilter.single(platform))

        /** The image for the platform [matcher] prefers, see [metadata]; a single image manifest must match too. */
        @Throws(IOException::class)
        public fun metadata(matcher: PlatformMatcher): ArchiveMetadata = metadata(PlatformFilter.single(matcher))

        private fun metadata(filter: PlatformFilter): ArchiveMetadata {
            val top = resolver.manifest(root)
            val (index, manifest) = if (top.isIndex) {
                val chosen = try {
                    resolver.select(resolver.candidates(top), filter).descriptor
                } catch (e: InvalidManifestException) {
                    ArchiveErrors.corrupt("${e.message} in $file", e)
                }
                top to resolver.manifest(chosen)
            } else {
                null to top
            }
            val image = manifest.parsed as? ImageManifest ?: ArchiveErrors.corrupt("${manifest.digest} in $file is not an image manifest")
            val config = resolver.config(image.config)
            val platform = config.parsed.platform
            if (index == null && filter.strict &&
                filter.matcher?.matches(platform) == false
            ) {
                throw Resolver.notFound(filter, listOf(platform))
            }
            return ArchiveMetadata(index, manifest, config, platform, repoTags)
        }

        /**
         * This image as the source of a push ([de.cmdjulian.kirc.image.ImageOperations.push]): config and manifests
         * are pushed unchanged, compressed layers as they are; uncompressed layers (`docker save` before Docker 25,
         * or Docker 25+ without the containerd image store) are compressed while they are uploaded (gzip unless
         * a [Compression] option of the push says otherwise) and the manifest is rebuilt with
         * their new digests, like `docker push` does. The archive must stay open until the push is done.
         *
         * Pass the returned source to `push` as it is: the compression of layers and the diff id checks are done by
         * the push for this source only; a wrapper around it is pushed like any other [ImageSource] (blobs as they
         * are in the archive).
         */
        public fun source(): ImageSource = ArchiveImageSource(this@ImageArchive, this)

        /** The manifests of this image, all platforms (children before the indexes listing them). */
        internal fun graph(): List<Descriptor> {
            val result = LinkedHashMap<Digest, Descriptor>()
            fun visit(descriptor: Descriptor, depth: Int) {
                if (descriptor.digest in result || depth > 8) return
                val manifest = resolver.manifest(descriptor)
                (manifest.parsed as? ImageIndex)?.manifests?.forEach { visit(it, depth + 1) }
                result[descriptor.digest] = descriptor
            }
            visit(root, 0)
            return result.values.toList()
        }

        override fun toString(): String = "ArchiveImage(${repoTags.firstOrNull() ?: refName ?: root.digest}, ${root.digest})"
    }

    /** Reads manifests and configs from the archive, verifying their digests. */
    private inner class Reader : ContentReader {
        override fun manifest(descriptor: Descriptor): ManifestResponse {
            val bytes = generated[descriptor.digest] ?: content.read(blobEntry(descriptor.digest), ManifestResponse.MAX_SIZE, "manifest")
            return wrapInvalid { ManifestResponse(bytes, descriptor.mediaType, descriptor.digest).also { it.parsed } }
        }

        override fun config(descriptor: Descriptor): ConfigResponse = wrapInvalid {
            descriptor.decodeData()?.let { return@wrapInvalid ConfigResponse(it, descriptor.digest).also { c -> c.parsed } }
            ConfigResponse(content.read(blobEntry(descriptor.digest), ManifestResponse.MAX_SIZE, "config"), descriptor.digest).also {
                it.parsed
            }
        }

        private inline fun <T> wrapInvalid(block: () -> T): T = try {
            block()
        } catch (e: InvalidManifestException) {
            ArchiveErrors.corrupt("${e.message} in $file", e)
        }
    }

    public companion object {
        private const val MANIFEST_JSON = "manifest.json"
        private const val INDEX_JSON = "index.json"
        private const val OCI_LAYOUT = "oci-layout"
        private const val MAX_DEPTH = 8

        /** How messages name an archive read from an `InputStream`: its spool file is temporary. */
        private const val STREAM_LABEL = "<stream>"

        /**
         * Opens the archive [path] (a tar file, plain, gzip or zstd compressed). A plain tar is indexed in place; a
         * compressed one is decompressed once into a temporary file (in `java.io.tmpdir`), so its blobs can be read in
         * parallel, which is deleted when the archive is closed. Without [options] the defaults apply, see
         * [ArchiveOption].
         *
         * @throws CorruptArchiveException if it is no image archive or malformed
         * @throws java.nio.file.NoSuchFileException if it does not exist
         * @throws IllegalArgumentException if [options] holds an option kind twice
         */
        @JvmStatic
        @Throws(IOException::class)
        public fun open(path: Path, vararg options: ArchiveOption): ImageArchive {
            val settings = ArchiveSettings.of(options)
            require(!Files.isDirectory(path)) { "$path is a directory; for an OCI layout directory use ImageSource.ociLayout" }
            val compression = Files.newInputStream(path).use { Compression.sniff(it.readNBytes(Compression.MAGIC_SIZE)) }
            if (compression == Compression.NONE) return create(TarContent.open(path, settings, false), settings, compression)
            return Files.newInputStream(path).use { spool(it, settings, path.toString()) }
        }

        /**
         * Reads the archive [input] (plain, gzip or zstd compressed) to its end into one temporary file (decompressed,
         * so its blobs can be read in parallel), which is deleted when the archive is closed. [input] is not closed.
         * Error messages name the archive `<stream>`, not the temporary file.
         * The JSON a compressed [input] has read into memory is bounded by [ArchiveOption.maxMetadata] as for a
         * compressed file.
         * Without [options] the defaults apply, see [ArchiveOption].
         *
         * @throws CorruptArchiveException if it is no image archive or malformed
         * @throws IllegalArgumentException if [options] holds an option kind twice
         */
        @JvmStatic
        @Throws(IOException::class)
        public fun open(input: InputStream, vararg options: ArchiveOption): ImageArchive =
            spool(input, ArchiveSettings.of(options), STREAM_LABEL)

        /**
         * Decompresses [input] to its end into a temporary tar file, indexed and deleted on close; messages name the
         * archive [label].
         */
        private fun spool(input: InputStream, settings: ArchiveSettings, label: String): ImageArchive {
            val what = if (label == STREAM_LABEL) "the archive" else "archive $label"
            val spool = Files.createTempFile("kirc-archive-", ".tar")
            try {
                val buffered = BufferedInputStream(input, Compression.BUFFER_SIZE)
                val compression = Compression.sniff(buffered)
                var inputFailure: IOException? = null
                var spoolFailure: IOException? = null
                val trackedInput = object : FilterInputStream(buffered) {
                    override fun read(): Int = try {
                        super.read()
                    } catch (e: IOException) {
                        inputFailure = e
                        throw e
                    }

                    override fun read(b: ByteArray, off: Int, len: Int): Int = try {
                        super.read(b, off, len)
                    } catch (e: IOException) {
                        inputFailure = e
                        throw e
                    }
                }
                try {
                    Files.newOutputStream(spool).use { rawOut ->
                        val trackedOut = object : FilterOutputStream(rawOut) {
                            override fun write(b: Int) = try {
                                rawOut.write(b)
                            } catch (e: IOException) {
                                spoolFailure = e
                                throw e
                            }

                            override fun write(b: ByteArray, off: Int, len: Int) = try {
                                rawOut.write(b, off, len)
                            } catch (e: IOException) {
                                spoolFailure = e
                                throw e
                            }
                        }
                        compression.decompress(trackedInput, settings.maxZstdWindow).copyTo(trackedOut, Compression.BUFFER_SIZE)
                    }
                } catch (e: ClosedByInterruptException) {
                    throw ArchiveErrors.interrupted(e)
                } catch (e: IOException) {
                    // a bare interrupt, not a timeout: type and message together, which catch blocks cannot express
                    @Suppress("InstanceOfCheckForException")
                    val interruptedIo = e is InterruptedIOException &&
                        e !is SocketTimeoutException &&
                        (e.message == null || e.message.equals("interrupted", ignoreCase = true))
                    if (Thread.interrupted() || interruptedIo) throw ArchiveErrors.interrupted(e)
                    inputFailure?.let { throw it }
                    spoolFailure?.let { throw it }
                    ArchiveErrors.corrupt("cannot decompress $what ($compression): ${e.message}", e)
                } catch (e: MalformedInputException) {
                    ArchiveErrors.corrupt("cannot decompress $what ($compression): ${e.message}", e)
                } catch (e: IllegalArgumentException) {
                    ArchiveErrors.corrupt("cannot decompress $what ($compression): ${e.message}", e)
                } catch (e: IllegalStateException) {
                    ArchiveErrors.corrupt("cannot decompress $what ($compression): ${e.message}", e)
                }
                // the spool of a compressed stream keeps the stream's metadata bound
                val boundReads = compression != Compression.NONE
                return create(TarContent.open(spool, settings, true, boundReads, label), settings, compression)
            } catch (e: Throwable) {
                Files.deleteIfExists(spool)
                throw e
            }
        }

        private fun create(content: TarContent, settings: ArchiveSettings, compression: Compression): ImageArchive = try {
            ImageArchive(content, settings, compression)
        } catch (e: Throwable) {
            content.close()
            throw e
        }
    }
}

/** A [layer] of an image manifest with the [diffId] (digest of its uncompressed content) its config lists for it. */
internal data class LayerDiffId(val layer: Descriptor, val diffId: Digest)
