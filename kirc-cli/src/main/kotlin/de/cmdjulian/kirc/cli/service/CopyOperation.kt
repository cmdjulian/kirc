package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.archive.ImageArchive.ArchiveImage
import de.cmdjulian.kirc.cli.CopyOutput
import de.cmdjulian.kirc.cli.DEFAULT_PARALLELISM
import de.cmdjulian.kirc.cli.DirImageSink
import de.cmdjulian.kirc.cli.DirImageSource
import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.STDIN_STDOUT_PATH
import de.cmdjulian.kirc.cli.deleteRecursively
import de.cmdjulian.kirc.cli.displayLocation
import de.cmdjulian.kirc.cli.isOnePassPath
import de.cmdjulian.kirc.cli.openArchive
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.parseRef
import de.cmdjulian.kirc.cli.stdoutArchiveSink
import de.cmdjulian.kirc.cli.writesToStdout
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon
import de.cmdjulian.kirc.coroutines.SuspendingImageArchive
import de.cmdjulian.kirc.coroutines.SuspendingImageOperations
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.TransferResult
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Tag
import java.io.IOException
import java.io.OutputStream
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path

/** The format of an archive destination (`--format`). */
internal enum class ArchiveFormatOption(val id: String, val format: ArchiveFormat) {
    /** A Docker 25+ archive: an OCI layout plus `manifest.json` (the default). */
    DOCKER("docker", ArchiveFormat.DOCKER_25),

    /** A plain OCI layout archive. */
    OCI("oci", ArchiveFormat.OCI),

    /** A pre-Docker 25 archive: `manifest.json` and `layer.tar`, no index. */
    LEGACY("legacy", ArchiveFormat.LEGACY),
}

/** The compression of an archive destination (`--dest-compress-format`). */
internal enum class CompressionOption(val id: String, val compression: Compression) {
    /** gzip. */
    GZIP("gzip", Compression.GZIP),

    /** zstd. */
    ZSTD("zstd", Compression.ZSTD),
}

/**
 * Copies one image from [source] to [destination] (registry references, `oci:`, `dir:`, archives, `docker-daemon:`).
 * [platforms] and [all] select the platforms, [includeReferrers] also copies OCI 1.1 referrers (registry to registry).
 * [format], [destCompress] and [destCompressFormat] shape an archive destination; [verifyDiffIds] checks a source
 * archive's layers against its config. [jsonReceipt] means stdout carries the receipt, so an archive cannot go there.
 *
 * A registry source reads its blobs through [cache] (`null`: `--no-cache`): blobs the cache holds are not downloaded.
 * Downloaded blobs are added to it for a local destination (archive, `oci:`, `dir:`, `docker-daemon:`), for a registry
 * destination only with [cacheRegistryCopy] (`--cache`). [includeReferrers] copies bypass the cache.
 */
internal data class CopyRequest(
    val source: String,
    val destination: String,
    val srcAccess: RegistryAccess = RegistryAccess(),
    val destAccess: RegistryAccess = RegistryAccess(),
    val authfile: Path? = null,
    val platforms: List<String> = emptyList(),
    val all: Boolean = false,
    val includeReferrers: Boolean = false,
    val format: ArchiveFormatOption? = null,
    val destCompress: Boolean = false,
    val destCompressFormat: CompressionOption? = null,
    val verifyDiffIds: Boolean = false,
    val parallelism: Int = DEFAULT_PARALLELISM,
    val dryRun: Boolean = false,
    val jsonReceipt: Boolean = false,
    val cache: BlobCache? = null,
    val cacheRegistryCopy: Boolean = false,
)

/** A validated [CopyRequest]: its parsed locations, ready to [run][CopyOperation.run]. */
internal class PreparedCopy internal constructor(
    val request: CopyRequest,
    internal val src: ImageLocation,
    internal val dest: ImageLocation,
    internal val filter: PlatformFilter,
    internal val archiveFormat: ArchiveFormat,
) {
    /** What a progress display shows while the destination is finalized. */
    val finalizingLabel: String
        get() = when (dest) {
            is ImageLocation.Archive -> "finalizing archive..."
            is ImageLocation.DockerDaemonLoc -> "loading into daemon..."
            is ImageLocation.RegistryRefLoc -> "writing manifest..."
            is ImageLocation.OciDir, is ImageLocation.DirLoc -> "writing layout..."
        }

    /** The source as views and receipts name it, with the `latest` tag it defaulted to ([displayLocation]). */
    val sourceName: String get() = displayLocation(request.source)

    /** The destination as views and receipts name it, with the `latest` tag it defaulted to ([displayLocation]). */
    val destinationName: String get() = displayLocation(request.destination)

    /** The receipt of a dry run. */
    val dryRunReceipt: CopyOutput
        get() = CopyOutput(source = sourceName, destination = destinationName, action = "dry-run", dryRun = true)
}

/**
 * Copies images. [connectDaemon] opens the Docker daemon connection (`DOCKER_HOST`), a fake daemon in tests; [stdout]
 * is where an archive destination `-` is written.
 */
internal class CopyOperation(
    private val connectDaemon: () -> SuspendingDockerDaemon = { SuspendingDockerDaemon.connect() },
    private val stdout: () -> OutputStream = { stdoutArchiveSink() },
) {
    /** Parses and checks [request] without any I/O to registries, archives or the daemon. */
    fun prepare(request: CopyRequest): PreparedCopy {
        val src = parseImageLocation(request.source)
        val dest = parseImageLocation(request.destination, isDestination = true)
        val filter = platformFilter(request.platforms, request.all)
        if (dest is ImageLocation.Archive) {
            if (request.jsonReceipt && writesToStdout(dest.path)) {
                throw InvalidRequestException("--json cannot be used when writing an archive to stdout ('${dest.path}')")
            }
            StdioPolicy.checkWritable(dest.path)
        }
        if (request.includeReferrers && (src !is ImageLocation.RegistryRefLoc || dest !is ImageLocation.RegistryRefLoc)) {
            throw InvalidRequestException(
                "--include-referrers needs a registry source and destination, layouts and archives hold no referrers",
            )
        }
        return PreparedCopy(request, src, dest, filter, resolveArchiveFormat(request, dest))
    }

    /**
     * Runs the [prepared] copy, reporting each transfer to [progress]. An OCI layout or `dir:` destination that did not
     * exist before is deleted again when the copy fails or is cancelled.
     */
    suspend fun run(prepared: PreparedCopy, progress: OperationProgress = OperationProgress.None): CopyOutput {
        // a layout this copy creates is removed again if the copy fails or is cancelled, so no half-written layout remains
        val created = when (val dest = prepared.dest) {
            is ImageLocation.OciDir -> dest.path
            is ImageLocation.DirLoc -> dest.path
            else -> null
        }?.takeUnless(Files::exists)
        var completed = false
        try {
            return Copy(prepared, progress).run().also { completed = true }
        } finally {
            if (!completed && created != null) deleteQuietly(created)
        }
    }

    /**
     * The receipt of a dry run with what the copy would move: the source's manifests (filtered by platform like the
     * copy) and its distinct blobs with their total size, read from manifests only, no blob is downloaded. A
     * `docker-daemon:` source, which can only be exported as a whole, keeps the plain dry-run receipt.
     */
    suspend fun plan(prepared: PreparedCopy): CopyOutput = Copy(prepared, OperationProgress.None).plan()

    /** Prepares and runs [request]; a dry run only returns its receipt. */
    suspend fun copy(request: CopyRequest, progress: OperationProgress = OperationProgress.None): CopyOutput {
        val prepared = prepare(request)
        return if (request.dryRun) prepared.dryRunReceipt else run(prepared, progress)
    }

    /** The requested format, or the format a `docker-archive:` / `oci-archive:` destination fixes; the two must not disagree. */
    private fun resolveArchiveFormat(request: CopyRequest, dest: ImageLocation): ArchiveFormat {
        val requested = request.format?.format
        val transportFormat = (dest as? ImageLocation.Archive)?.format
        if (requested != null && transportFormat != null && requested != transportFormat) {
            val prefix = if (transportFormat == ArchiveFormat.OCI) "oci-archive:" else "docker-archive:"
            throw InvalidRequestException(
                "--format ${request.format.id} contradicts $prefix (use archive: to pick the format with --format)",
            )
        }
        return requested ?: transportFormat ?: ArchiveFormat.DOCKER_25
    }

    private inner class Copy(private val prepared: PreparedCopy, private val progress: OperationProgress) {
        private val request = prepared.request
        private val src = prepared.src
        private val dest = prepared.dest
        private val filter = prepared.filter
        private val archiveFormat = prepared.archiveFormat
        private val parallelism = request.parallelism
        private val finalizingLabel = prepared.finalizingLabel

        /**
         * How a registry source uses the blob cache: always read, written for a local destination or with `--cache`;
         * `null` without a cache, and for a copy with referrers (the library copies those registry to registry).
         */
        private val sourceCache: CacheUse? = request.cache?.takeUnless { request.includeReferrers }?.let { cache ->
            CacheUse(cache, write = dest !is ImageLocation.RegistryRefLoc || request.cacheRegistryCopy)
        }

        suspend fun run(): CopyOutput = when {
            src is ImageLocation.RegistryRefLoc -> transferring { copyFromRegistry(src) }

            dest is ImageLocation.RegistryRefLoc -> transferring { pushToRegistry(dest) }

            src is ImageLocation.Archive && dest is ImageLocation.DockerDaemonLoc ->
                unchangedLoad(src, dest)?.let { loadArchiveToDaemon(src, it) } ?: transferring { copyLocal() }

            else -> transferring { copyLocal() }
        }

        /** Runs [block] as the transfer step of the copy. */
        private inline fun <T> transferring(block: () -> T): T {
            progress.transfer("Copying", finalizing = finalizingLabel)
            return block()
        }

        suspend fun plan(): CopyOutput {
            val sink = PlanningSink()
            when (src) {
                is ImageLocation.RegistryRefLoc -> sourceClient(src.reference).use { client ->
                    client.images().pull(src.reference, sink, platforms = filter, parallelism = 1)
                }

                is ImageLocation.DockerDaemonLoc -> return PreparedCopy(request, src, dest, filter, archiveFormat).dryRunReceipt

                else -> withLocalSource { source, ref ->
                    SuspendingImageOperations.copy(source, sink, ref, platforms = filter, parallelism = 1)
                }
            }
            val plan = sink.plan
            return CopyOutput(
                source = prepared.sourceName,
                destination = prepared.destinationName,
                action = "dry-run",
                manifests = plan.manifests,
                blobs = plan.blobs,
                transferredBytes = plan.bytes,
                dryRun = true,
            )
        }

        private fun sourceClient(reference: ImageReference) =
            createClient(request.srcAccess, listOf(reference.registry), request.authfile, maxParallel = parallelism)

        private fun destinationClient(reference: ImageReference) =
            createClient(request.destAccess, listOf(reference.registry), request.authfile, maxParallel = parallelism)

        private suspend fun copyFromRegistry(src: ImageLocation.RegistryRefLoc): CopyOutput {
            val cache = sourceCache ?: return copyFromRegistryDirectly(src)
            // registry to registry without --cache only reads the cache: worth it only when it holds a blob
            val readOnly = dest is ImageLocation.RegistryRefLoc && !cache.write
            if (readOnly && !sourceClient(src.reference).use { cacheHoldsAnyBlob(it, src.reference, cache.cache, filter) }) {
                return copyFromRegistryDirectly(src)
            }
            return copyThroughCache(src, cache)
        }

        /** The copy of a registry image whose blobs are read through [cache], see [CachedRegistryTransfer]. */
        private suspend fun copyThroughCache(src: ImageLocation.RegistryRefLoc, cache: CacheUse): CopyOutput =
            sourceClient(src.reference).use { client ->
                val transfer = CachedRegistryTransfer(client, src.reference, cache, progress)
                when (dest) {
                    is ImageLocation.RegistryRefLoc -> destinationClient(dest.reference).use { destClient ->
                        receipt("transferred", transfer.push(destClient, dest.reference, filter, parallelism))
                    }

                    is ImageLocation.OciDir -> receipt(
                        "pulled",
                        transfer.pull(NamedSink(ImageSink.ociLayout(dest.path), dest.tag, dest.reference), filter, parallelism),
                    )

                    is ImageLocation.DirLoc -> receipt("pulled", transfer.pull(DirImageSink(dest.path), filter, parallelism))

                    is ImageLocation.Archive -> {
                        val target = dest.path
                        val savedAs = dest.tag?.let(::parseRef)
                        val compression = resolveCompression(target)
                        val result = if (target == STDIN_STDOUT_PATH) {
                            val out = stdout()
                            transfer.export(out, savedAs, archiveFormat, compression, filter, parallelism).also { out.flush() }
                        } else {
                            transfer.export(target, savedAs, archiveFormat, compression, filter, parallelism)
                        }
                        receipt("exported", result)
                    }

                    is ImageLocation.DockerDaemonLoc -> connectDaemon().use { daemon ->
                        val compression = resolveCompression() ?: Compression.NONE
                        receipt("loaded", transfer.load(daemon, dest.reference, filter, compression, parallelism))
                    }
                }
            }

        private suspend fun copyFromRegistryDirectly(src: ImageLocation.RegistryRefLoc): CopyOutput = when (dest) {
            is ImageLocation.RegistryRefLoc -> sourceClient(src.reference).use { srcClient ->
                destinationClient(dest.reference).use { destClient ->
                    val result = srcClient.images().copy(
                        src.reference,
                        dest.reference,
                        platforms = filter,
                        parallelism = parallelism,
                        referrers = request.includeReferrers,
                        destinationClient = destClient,
                        progress = progress::onEvent,
                    )
                    receipt("transferred", result)
                }
            }

            is ImageLocation.OciDir -> sourceClient(src.reference).use { client ->
                val result = client.images().pull(
                    src.reference,
                    NamedSink(ImageSink.ociLayout(dest.path), dest.tag, dest.reference),
                    platforms = filter,
                    parallelism = parallelism,
                    progress = progress::onEvent,
                )
                receipt("pulled", result)
            }

            is ImageLocation.DirLoc -> sourceClient(src.reference).use { client ->
                val result = client.images().pull(
                    src.reference,
                    DirImageSink(dest.path),
                    platforms = filter,
                    parallelism = parallelism,
                    progress = progress::onEvent,
                )
                receipt("pulled", result)
            }

            is ImageLocation.Archive -> receipt("exported", exportArchive(src.reference, dest))

            is ImageLocation.DockerDaemonLoc -> sourceClient(src.reference).use { client ->
                connectDaemon().use { daemon ->
                    val result = daemon.load(
                        client,
                        src.reference,
                        savedAs = dest.reference,
                        platforms = filter,
                        compression = resolveCompression() ?: Compression.NONE,
                        progress = progress::onEvent,
                    )
                    receipt("loaded", result)
                }
            }
        }

        private suspend fun pushToRegistry(dest: ImageLocation.RegistryRefLoc): CopyOutput =
            destinationClient(dest.reference).use { client ->
                val layerCompression = resolveCompression() ?: Compression.GZIP
                suspend fun push(source: ImageSource): CopyOutput = receipt(
                    "pushed",
                    client.images().push(
                        dest.reference,
                        source,
                        platforms = filter,
                        layerCompression = layerCompression,
                        parallelism = parallelism,
                        progress = progress::onEvent,
                    ),
                )
                when (src) {
                    is ImageLocation.OciDir -> push(ociLayoutSource(src))

                    is ImageLocation.DirLoc -> push(DirImageSource(src.path))

                    is ImageLocation.Archive -> withArchive(src.path) { archive ->
                        push((if (src.tag != null) archive.image(src.tag) else archive.image()).source())
                    }

                    is ImageLocation.DockerDaemonLoc -> connectDaemon().use { daemon ->
                        daemon.source(src.reference).use { source -> push(source) }
                    }

                    is ImageLocation.RegistryRefLoc -> error("unreachable")
                }
            }

        /**
         * The receipt counts of an archive file that can be sent to the daemon unchanged: no image selector, no
         * platform selection, and its only image already carries exactly the destination name; `null` otherwise.
         * Anything else (and stdin or a pipe, which can be read only once) goes through [copyLocal], which loads the
         * selected image and platforms under `dest.reference`. The counts never decide whether the file is sent unchanged.
         */
        private suspend fun unchangedLoad(src: ImageLocation.Archive, dest: ImageLocation.DockerDaemonLoc): UnchangedLoad? {
            val selects = src.tag != null || request.platforms.isNotEmpty() || request.all
            if (selects || isOnePassPath(src.path)) return null
            return withArchive(src.path) { archive ->
                val image = archive.images().singleOrNull()
                val named = image != null &&
                    image.reference == dest.reference &&
                    image.repoTags.all { ImageReference.parseOrNull(it) == dest.reference }
                if (!named) return@withArchive null
                try {
                    val meta = archive.metadata(image)
                    UnchangedLoad(manifests = 1, blobs = 1 + meta.imageManifest.layers.size)
                } catch (_: KircException) {
                    // no image for this machine, or metadata the daemon may still accept: the load goes ahead uncounted
                    UnchangedLoad(manifests = 0, blobs = 0)
                }
            }
        }

        /**
         * Sends the archive file to the daemon as it is. The receipt counts the manifest and the blobs (config and layers)
         * of the image for this machine, like a [copyLocal] load of the same image, or none when the archive has no image
         * for this machine; the bytes sent are the file's.
         */
        private suspend fun loadArchiveToDaemon(src: ImageLocation.Archive, counts: UnchangedLoad): CopyOutput {
            progress.step("Loading ${src.path} into the Docker daemon")
            connectDaemon().use { daemon -> Files.newInputStream(src.path).use { input -> daemon.load(input) } }
            return CopyOutput(
                source = prepared.sourceName,
                destination = prepared.destinationName,
                action = "loaded",
                manifests = counts.manifests,
                blobs = counts.blobs,
                transferredBytes = Files.size(src.path),
            )
        }

        private suspend fun copyLocal(): CopyOutput = withLocalSource { source, ref ->
            when (dest) {
                is ImageLocation.OciDir -> receipt(
                    "copied",
                    SuspendingImageOperations.copy(
                        source,
                        dest.path,
                        dest.reference ?: dest.tag?.let { ImageReference(ref.registry, ref.repository, it) } ?: ref,
                        platforms = filter,
                        parallelism = parallelism,
                        progress = progress::onEvent,
                    ),
                )

                is ImageLocation.DirLoc -> receipt(
                    "copied",
                    SuspendingImageOperations.copy(
                        source,
                        DirImageSink(dest.path),
                        ref,
                        platforms = filter,
                        parallelism = parallelism,
                        progress = progress::onEvent,
                    ),
                )

                is ImageLocation.Archive -> receipt("exported", exportLocalArchive(source, dest.tag?.let(::parseRef) ?: ref, dest.path))

                is ImageLocation.DockerDaemonLoc -> connectDaemon().use { daemon ->
                    val result = daemon.load(
                        source,
                        dest.reference,
                        platforms = filter,
                        compression = resolveCompression() ?: Compression.NONE,
                        progress = progress::onEvent,
                    )
                    receipt("loaded", result)
                }

                is ImageLocation.RegistryRefLoc -> error("unreachable")
            }
        }

        private suspend fun <T> withLocalSource(block: suspend (ImageSource, ImageReference) -> T): T {
            val fallbackRef = ImageReference.parse("localhost/local:latest")
            return when (src) {
                is ImageLocation.OciDir -> {
                    val source = ociLayoutSource(src)
                    block(source, src.reference ?: layoutName(source.root()) ?: fallbackRef)
                }

                is ImageLocation.DirLoc -> block(DirImageSource(src.path), fallbackRef)

                is ImageLocation.Archive -> withArchive(src.path) { archive ->
                    val image = if (src.tag != null) archive.image(src.tag) else archive.image()
                    block(image.source(), src.tag?.let { selectedName(image, it) } ?: image.reference ?: fallbackRef)
                }

                is ImageLocation.DockerDaemonLoc -> connectDaemon().use { daemon ->
                    daemon.source(src.reference).use { source -> block(source, src.reference) }
                }

                is ImageLocation.RegistryRefLoc -> error("unreachable")
            }
        }

        private suspend fun <T> withArchive(path: Path, block: suspend (SuspendingImageArchive) -> T): T {
            val archive = openArchive(
                path,
                { SuspendingImageArchive.open(it, verifyDiffIds = request.verifyDiffIds) },
                { SuspendingImageArchive.open(it, verifyDiffIds = request.verifyDiffIds) },
            )
            return archive.use { block(it) }
        }

        private suspend fun exportLocalArchive(source: ImageSource, ref: ImageReference, target: Path): TransferResult =
            if (target == STDIN_STDOUT_PATH) {
                val out = stdout()
                SuspendingImageOperations.export(
                    source,
                    ref,
                    out,
                    format = archiveFormat,
                    compression = resolveCompression(target),
                    platforms = filter,
                    progress = progress::onEvent,
                ).also { out.flush() }
            } else {
                SuspendingImageOperations.export(
                    source,
                    ref,
                    target,
                    format = archiveFormat,
                    compression = resolveCompression(target),
                    platforms = filter,
                    progress = progress::onEvent,
                )
            }

        private suspend fun exportArchive(reference: ImageReference, dest: ImageLocation.Archive): TransferResult =
            sourceClient(reference).use { client ->
                val target = dest.path
                val compression = resolveCompression(target)
                val savedAs = dest.tag?.let(::parseRef)
                if (target == STDIN_STDOUT_PATH) {
                    val out = stdout()
                    client.images().export(
                        reference,
                        out,
                        format = archiveFormat,
                        compression = compression,
                        platforms = filter,
                        savedAs = savedAs,
                        parallelism = parallelism,
                        progress = progress::onEvent,
                    ).also { out.flush() }
                } else {
                    client.images().export(
                        reference,
                        target,
                        format = archiveFormat,
                        compression = compression,
                        platforms = filter,
                        savedAs = savedAs,
                        parallelism = parallelism,
                        progress = progress::onEvent,
                    )
                }
            }

        private fun receipt(action: String, result: TransferResult): CopyOutput {
            progress.finish(action, result)
            return CopyOutput(
                source = prepared.sourceName,
                destination = prepared.destinationName,
                action = action,
                manifests = result.manifests.size,
                blobs = result.blobs.size,
                transferredBytes = result.transferredBytes,
            )
        }

        private fun resolveCompression(target: Path? = null): Compression? {
            if (target == STDIN_STDOUT_PATH) return Compression.NONE
            request.destCompressFormat?.let { return it.compression }
            val name = target?.toString()?.lowercase()
            return when {
                request.destCompress -> Compression.GZIP
                name == null -> null
                listOf(".zst", ".zstd", ".tzst").any(name::endsWith) -> Compression.ZSTD
                listOf(".gz", ".tgz").any(name::endsWith) -> Compression.GZIP
                else -> null
            }
        }
    }
}

/** The manifests and blobs a receipt of an unchanged archive load reports. */
private data class UnchangedLoad(val manifests: Int, val blobs: Int)

private fun ociLayoutSource(src: ImageLocation.OciDir): ImageSource =
    src.selector?.let { ImageSource.ociLayout(src.path, it) } ?: ImageSource.ociLayout(src.path)

/**
 * The name an OCI layout records for its image [root]: its `io.containerd.image.name`, else its
 * `org.opencontainers.image.ref.name` as the tag of `localhost/local`; `null` if it records neither.
 */
private fun layoutName(root: Descriptor): ImageReference? {
    root.annotations[Annotations.CONTAINERD_IMAGE_NAME]
        ?.let(ImageReference::parseOrNull)
        ?.takeIf { it.tag != null && it.digest == null }
        ?.let { return it }
    val refName = root.annotations[Annotations.REF_NAME] ?: return null
    return ImageReference.parseOrNull("localhost/local:$refName")?.takeIf { it.tag?.value == refName }
}

/**
 * The name [selector] (of `archive:path:selector`) gives [image]: the repository tag it names, normalized, or for
 * an OCI ref name (`v1`) the image's repository with that tag; `null` if it names the image otherwise.
 */
private fun selectedName(image: ArchiveImage, selector: String): ImageReference? {
    if (image.refName == selector) {
        val repository = image.reference?.let { "${it.registry}/${it.repository}" } ?: "localhost/local"
        return ImageReference.parseOrNull("$repository:$selector")?.takeIf { it.tag?.value == selector }
    }
    val named = ImageReference.parseOrNull(selector) ?: return null
    return named.takeIf { image.repoTags.any { tag -> ImageReference.parseOrNull(tag) == named } }
}

/**
 * [delegate] that records the image as [name] (the full name of an `oci:path:name` destination) or as [tag] (the tag of
 * an `oci:path:tag` destination) instead of the pulled reference; without either, it records the pulled reference.
 */
private class NamedSink(private val delegate: ImageSink, private val tag: Tag?, private val name: ImageReference?) : ImageSink by delegate {
    override fun finish(reference: ImageReference, root: Descriptor) = delegate.finish(
        name ?: if (tag != null) ImageReference(reference.registry, reference.repository, tag) else reference,
        root,
    )
}

/** Deletes [path] recursively; a failure to clean up must not hide the failure of the copy. */
private fun deleteQuietly(path: Path) {
    try {
        deleteRecursively(path)
    } catch (_: IOException) {
        // best effort: the copy's own failure is what the caller sees
    } catch (_: UncheckedIOException) {
        // Files.walk wraps I/O failures while iterating
    }
}
