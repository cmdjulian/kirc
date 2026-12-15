package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.archive.ImageArchive.ArchiveImage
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
import java.nio.file.Files
import java.nio.file.Path

/** `kirc copy`; [connectDaemon] opens the Docker daemon connection (`DOCKER_HOST`), a fake daemon in tests. */
internal class CopyCommand(private val connectDaemon: () -> SuspendingDockerDaemon = { SuspendingDockerDaemon.connect() }) :
    CoreSuspendingCliktCommand(name = "copy") {
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val srcTls by TlsOptions("src-")
    private val destTls by TlsOptions("dest-")
    private val platform by PlatformOptions()
    private val authfile: Path? by option("--authfile", help = "Path to Docker/containers auth file").path()
    private val all: Boolean by option("-a", "--all", help = "Copy all architectures of a multi-platform index").flag()
    private val includeReferrers: Boolean by option(
        "--include-referrers",
        help = "Copy OCI 1.1 referrers (attestations, SBOMs, signatures); registry to registry only",
    ).flag()
    private val format: String? by option(
        "-f",
        "--format",
        help = "Archive format (docker, oci, legacy)",
    ).choice(
        "docker",
        "oci",
        "legacy",
    )
    private val destCompress: Boolean by option(
        "--dest-compress",
        help = "Compress the destination archive with gzip (like a .tar.gz name), not its layers",
    ).flag()
    private val destCompressFormat: String? by option(
        "--dest-compress-format",
        help = "Compression format for destination archive (gzip, zstd); default: by file name, see below",
    ).choice("gzip", "zstd")
    private val verifyDiffIds: Boolean by option(
        "--verify-diff-ids",
        help = "Before pushing a source archive, check every compressed layer against the diff id in its config " +
            "(decompresses each layer once more; off by default, like skopeo)",
    ).flag()
    private val parallelism: Int by option(
        "-j",
        "--parallelism",
        help = "Maximum parallel blob transfers",
    ).int().default(DEFAULT_PARALLELISM)
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress progress output").flag()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be copied without copying").flag()
    private val sourceRaw: String by argument("SOURCE", help = "Source image location")
    private val destinationRaw: String by argument("DESTINATION", help = "Destination image location")

    override fun help(context: Context): String = "Copy a single image (tag or digest) from SOURCE to DESTINATION."

    override fun helpEpilog(context: Context): String = """
        |**Locations** (unprefixed paths and registry references are auto-detected):
        |
        || Prefix / Syntax | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || ./dir / oci: | Local OCI image layout directory (oci:path:tag or oci:path:full/name:tag) | ./alpine-layout |
        || dir: | Plain directory (manifest.json + blobs) | dir:/tmp/alpine-dir |
        || *.tar / archive: | Image archive (.tar, .tar.gz/.tgz, .tar.zst/.tar.zstd/.tzst, or - for stdio) | alpine.tar.gz |
        || docker-archive: / oci-archive: | Image archive in docker / oci format (like archive: with -f) | oci-archive:alpine.tar |
        || docker-daemon: | Local Docker daemon via socket | docker-daemon:alpine:3.21 |
        |
        |**Formats (`-f` / `--format`)**:
        |- `docker`: Docker 25+ archive (OCI layout + manifest.json, default)
        |- `oci`: Plain OCI layout archive (no manifest.json)
        |- `legacy`: Pre-Docker 25 archive (manifest.json + layer.tar, no index)
        |
        |**Compression** of an archive destination: `--dest-compress-format`, otherwise by file name (`.tar.gz` / `.tgz`:
        |gzip, `.tar.zst` / `.tar.zstd` / `.tzst`: zstd, `.tar`: none). A source archive's compression is detected.
        |
        |**Piping (`-`)**:
        |Use `-` (or `archive:-`) to stream uncompressed tar over stdout/stdin (progress stays on stderr).
        |Pipe stdout into `gzip` / `zstd` to compress in the pipeline; on stdin, tar/gzip/zstd is auto-detected.
    """.trimMargin()

    override suspend fun run() {
        val src = parseImageLocation(sourceRaw)
        val dest = parseImageLocation(destinationRaw, isDestination = true)
        val filter = platform.toFilter(all)
        val isJson = json || globalConfig().json
        val effectiveQuiet = quiet || globalConfig().quiet || isJson
        if (isJson && dest is ImageLocation.Archive && writesToStdout(dest.path)) {
            throw UsageError("--json cannot be used when writing an archive to stdout ('${dest.path}')")
        }
        if (includeReferrers && (src !is ImageLocation.RegistryRefLoc || dest !is ImageLocation.RegistryRefLoc)) {
            throw UsageError("--include-referrers needs a registry source and destination, layouts and archives hold no referrers")
        }
        val compression = resolveCompression()
        val archiveFormat = resolveArchiveFormat(dest)
        if (dryRun) {
            if (isJson) {
                println(
                    CliJson.encodeToString(
                        CopyOutput.serializer(),
                        CopyOutput(source = sourceRaw, destination = destinationRaw, action = "dry-run", dryRun = true),
                    ),
                )
            } else {
                println("DRY-RUN: would copy $sourceRaw -> $destinationRaw")
            }
            return
        }
        val finalizingLabel = when (dest) {
            is ImageLocation.Archive -> "finalizing archive..."
            is ImageLocation.DockerDaemonLoc -> "loading into daemon..."
            is ImageLocation.RegistryRefLoc -> "writing manifest..."
            is ImageLocation.OciDir, is ImageLocation.DirLoc -> "writing layout..."
        }
        val receipt = ProgressRenderer(effectiveQuiet, finalizingLabel = finalizingLabel).use { renderer ->
            copyWithRenderer(src, dest, CopySettings(filter, compression, archiveFormat, renderer, effectiveQuiet))
        }
        if (isJson) {
            println(CliJson.encodeToString(CopyOutput.serializer(), receipt))
        }
    }

    private suspend fun copyWithRenderer(src: ImageLocation, dest: ImageLocation, settings: CopySettings): CopyOutput = when {
        src is ImageLocation.RegistryRefLoc ->
            copyFromRegistry(src, dest, settings)

        dest is ImageLocation.RegistryRefLoc ->
            pushToRegistry(src, dest, settings)

        src is ImageLocation.Archive && dest is ImageLocation.DockerDaemonLoc ->
            unchangedLoad(src, dest)?.let { loadArchiveToDaemon(src, it, settings.quiet) } ?: copyLocal(src, dest, settings)

        src !is ImageLocation.RegistryRefLoc && dest !is ImageLocation.RegistryRefLoc ->
            copyLocal(src, dest, settings)

        else -> throw UsageError("unsupported copy combination: $sourceRaw -> $destinationRaw")
    }

    private suspend fun copyFromRegistry(src: ImageLocation.RegistryRefLoc, dest: ImageLocation, settings: CopySettings): CopyOutput =
        when (dest) {
            is ImageLocation.RegistryRefLoc -> {
                createClient(srcAuth, srcTls, listOf(src.reference.registry), authfile, maxParallel = parallelism).use { srcClient ->
                    val destClient = createClient(destAuth, destTls, listOf(dest.reference.registry), authfile, maxParallel = parallelism)
                    destClient.use {
                        val result = srcClient.images().copy(
                            src.reference,
                            dest.reference,
                            platforms = settings.filter,
                            parallelism = parallelism,
                            referrers = includeReferrers,
                            destinationClient = destClient,
                            progress = settings.renderer::onEvent,
                        )
                        settings.renderer.finish("transferred", result)
                        copyReceipt("transferred", result)
                    }
                }
            }

            is ImageLocation.OciDir -> {
                createClient(srcAuth, srcTls, listOf(src.reference.registry), authfile, maxParallel = parallelism).use { client ->
                    val result = client.images().pull(
                        src.reference,
                        NamedSink(ImageSink.ociLayout(dest.path), dest.tag, dest.reference),
                        platforms = settings.filter,
                        parallelism = parallelism,
                        progress = settings.renderer::onEvent,
                    )
                    settings.renderer.finish("pulled", result)
                    copyReceipt("pulled", result)
                }
            }

            is ImageLocation.DirLoc -> {
                createClient(srcAuth, srcTls, listOf(src.reference.registry), authfile, maxParallel = parallelism).use { client ->
                    val result = client.images().pull(
                        src.reference,
                        DirImageSink(dest.path),
                        platforms = settings.filter,
                        parallelism = parallelism,
                        progress = settings.renderer::onEvent,
                    )
                    settings.renderer.finish("pulled", result)
                    copyReceipt("pulled", result)
                }
            }

            is ImageLocation.Archive -> {
                val result = exportArchive(src.reference, dest, resolveCompression(dest.path), settings)
                copyReceipt("exported", result)
            }

            is ImageLocation.DockerDaemonLoc -> {
                createClient(srcAuth, srcTls, listOf(src.reference.registry), authfile, maxParallel = parallelism).use { client ->
                    connectDaemon().use { daemon ->
                        val result = daemon.load(
                            client,
                            src.reference,
                            savedAs = dest.reference,
                            platforms = settings.filter,
                            compression = settings.compression ?: Compression.NONE,
                            progress = settings.renderer::onEvent,
                        )
                        settings.renderer.finish("loaded", result)
                        copyReceipt("loaded", result)
                    }
                }
            }
        }

    private suspend fun pushToRegistry(src: ImageLocation, dest: ImageLocation.RegistryRefLoc, settings: CopySettings): CopyOutput =
        createClient(destAuth, destTls, listOf(dest.reference.registry), authfile, maxParallel = parallelism).use { client ->
            val layerCompression = settings.compression ?: Compression.GZIP
            val result = when (src) {
                is ImageLocation.OciDir -> client.images().push(
                    dest.reference,
                    ociLayoutSource(src),
                    platforms = settings.filter,
                    layerCompression = layerCompression,
                    parallelism = parallelism,
                    progress = settings.renderer::onEvent,
                )

                is ImageLocation.DirLoc -> client.images().push(
                    dest.reference,
                    DirImageSource(src.path),
                    platforms = settings.filter,
                    layerCompression = layerCompression,
                    parallelism = parallelism,
                    progress = settings.renderer::onEvent,
                )

                is ImageLocation.Archive -> return@use withArchive(src.path) { archive ->
                    val image = if (src.tag != null) archive.image(src.tag) else archive.image()
                    val pushed = client.images().push(
                        dest.reference,
                        image.source(),
                        platforms = settings.filter,
                        layerCompression = layerCompression,
                        parallelism = parallelism,
                        progress = settings.renderer::onEvent,
                    )
                    settings.renderer.finish("pushed", pushed)
                    copyReceipt("pushed", pushed)
                }

                is ImageLocation.DockerDaemonLoc -> connectDaemon().use { daemon ->
                    daemon.source(src.reference).use { source ->
                        client.images().push(
                            dest.reference,
                            source,
                            platforms = settings.filter,
                            layerCompression = layerCompression,
                            parallelism = parallelism,
                            progress = settings.renderer::onEvent,
                        )
                    }
                }

                else -> throw UsageError("unsupported copy combination: $sourceRaw -> $destinationRaw")
            }
            settings.renderer.finish("pushed", result)
            copyReceipt("pushed", result)
        }

    /**
     * The receipt counts of an archive file that can be sent to the daemon unchanged: no image selector, no
     * `--platform` / `--all`, and its only image already carries exactly the destination name; `null` otherwise.
     * Anything else (and stdin or a pipe, which can be read only once) goes through [copyLocal], which loads the
     * selected image and platforms under `dest.reference`. The counts never decide whether the file is sent unchanged.
     */
    private suspend fun unchangedLoad(src: ImageLocation.Archive, dest: ImageLocation.DockerDaemonLoc): UnchangedLoad? {
        val selects = src.tag != null || platform.platforms.isNotEmpty() || all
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

    /** The manifests and blobs a receipt of an unchanged archive load reports. */
    private data class UnchangedLoad(val manifests: Int, val blobs: Int)

    /**
     * Sends the archive file to the daemon as it is. The receipt counts the manifest and the blobs (config and layers)
     * of the image for this machine, like a [copyLocal] load of the same image, or none when the archive has no image
     * for this machine; the bytes sent are the file's.
     */
    private suspend fun loadArchiveToDaemon(src: ImageLocation.Archive, counts: UnchangedLoad, effectiveQuiet: Boolean): CopyOutput {
        connectDaemon().use { daemon ->
            Files.newInputStream(src.path).use { input ->
                daemon.load(input)
            }
        }
        if (!effectiveQuiet) {
            System.err.println("Loaded ${src.path} into Docker daemon")
        }
        return CopyOutput(
            source = sourceRaw,
            destination = destinationRaw,
            action = "loaded",
            manifests = counts.manifests,
            blobs = counts.blobs,
            transferredBytes = Files.size(src.path),
        )
    }

    private fun copyReceipt(action: String, result: TransferResult): CopyOutput = CopyOutput(
        source = sourceRaw,
        destination = destinationRaw,
        action = action,
        manifests = result.manifests.size,
        blobs = result.blobs.size,
        transferredBytes = result.transferredBytes,
    )

    private suspend fun copyLocal(src: ImageLocation, dest: ImageLocation, settings: CopySettings): CopyOutput {
        lateinit var receipt: CopyOutput
        withLocalSource(src) { source, ref ->
            when (dest) {
                is ImageLocation.OciDir -> {
                    val result = SuspendingImageOperations.copy(
                        source,
                        dest.path,
                        dest.reference ?: dest.tag?.let { ImageReference(ref.registry, ref.repository, it) } ?: ref,
                        platforms = settings.filter,
                        parallelism = parallelism,
                        progress = settings.renderer::onEvent,
                    )
                    settings.renderer.finish("copied", result)
                    receipt = CopyOutput(
                        source = sourceRaw,
                        destination = destinationRaw,
                        action = "copied",
                        manifests = result.manifests.size,
                        blobs = result.blobs.size,
                        transferredBytes = result.transferredBytes,
                    )
                }

                is ImageLocation.DirLoc -> {
                    val result = SuspendingImageOperations.copy(
                        source,
                        DirImageSink(dest.path),
                        ref,
                        platforms = settings.filter,
                        parallelism = parallelism,
                        progress = settings.renderer::onEvent,
                    )
                    settings.renderer.finish("copied", result)
                    receipt = CopyOutput(
                        source = sourceRaw,
                        destination = destinationRaw,
                        action = "copied",
                        manifests = result.manifests.size,
                        blobs = result.blobs.size,
                        transferredBytes = result.transferredBytes,
                    )
                }

                is ImageLocation.Archive -> {
                    val result = exportLocalArchive(source, dest.tag?.let(::parseRef) ?: ref, dest.path, settings)
                    settings.renderer.finish("exported", result)
                    receipt = CopyOutput(
                        source = sourceRaw,
                        destination = destinationRaw,
                        action = "exported",
                        manifests = result.manifests.size,
                        blobs = result.blobs.size,
                        transferredBytes = result.transferredBytes,
                    )
                }

                is ImageLocation.DockerDaemonLoc -> {
                    connectDaemon().use { daemon ->
                        val result = daemon.load(
                            source,
                            dest.reference,
                            platforms = settings.filter,
                            compression = resolveCompression() ?: Compression.NONE,
                            progress = settings.renderer::onEvent,
                        )
                        settings.renderer.finish("loaded", result)
                        receipt = CopyOutput(
                            source = sourceRaw,
                            destination = destinationRaw,
                            action = "loaded",
                            manifests = result.manifests.size,
                            blobs = result.blobs.size,
                            transferredBytes = result.transferredBytes,
                        )
                    }
                }

                is ImageLocation.RegistryRefLoc -> error("unreachable")
            }
        }
        return receipt
    }

    private suspend fun withLocalSource(src: ImageLocation, block: suspend (ImageSource, ImageReference) -> Unit) {
        val fallbackRef = ImageReference.parse("localhost/local:latest")
        when (src) {
            is ImageLocation.OciDir -> {
                val source = ociLayoutSource(src)
                block(source, src.reference ?: layoutName(source.root()) ?: fallbackRef)
            }

            is ImageLocation.DirLoc -> block(DirImageSource(src.path), fallbackRef)

            is ImageLocation.Archive -> {
                withArchive(src.path) { archive ->
                    val image = if (src.tag != null) archive.image(src.tag) else archive.image()
                    block(image.source(), src.tag?.let { selectedName(image, it) } ?: image.reference ?: fallbackRef)
                }
            }

            is ImageLocation.DockerDaemonLoc -> {
                connectDaemon().use { daemon ->
                    daemon.source(src.reference).use { source ->
                        block(source, src.reference)
                    }
                }
            }

            is ImageLocation.RegistryRefLoc -> error("unreachable")
        }
    }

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

    private fun ociLayoutSource(src: ImageLocation.OciDir): ImageSource =
        src.selector?.let { ImageSource.ociLayout(src.path, it) } ?: ImageSource.ociLayout(src.path)

    private suspend fun <T> withArchive(path: Path, block: suspend (SuspendingImageArchive) -> T): T {
        val archive = openArchive(
            path,
            { SuspendingImageArchive.open(it, verifyDiffIds = verifyDiffIds) },
            { SuspendingImageArchive.open(it, verifyDiffIds = verifyDiffIds) },
        )
        return archive.use { block(it) }
    }

    private suspend fun exportLocalArchive(source: ImageSource, ref: ImageReference, target: Path, settings: CopySettings) =
        if (target == STDIN_STDOUT_PATH) {
            val stdout = stdoutArchiveSink()
            SuspendingImageOperations.export(
                source,
                ref,
                stdout,
                format = settings.archiveFormat,
                compression = resolveCompression(target),
                platforms = settings.filter,
                progress = settings.renderer::onEvent,
            ).also { stdout.flush() }
        } else {
            SuspendingImageOperations.export(
                source,
                ref,
                target,
                format = settings.archiveFormat,
                compression = resolveCompression(target),
                platforms = settings.filter,
                progress = settings.renderer::onEvent,
            )
        }

    private suspend fun exportArchive(
        reference: ImageReference,
        dest: ImageLocation.Archive,
        compression: Compression?,
        settings: CopySettings,
    ) = createClient(srcAuth, srcTls, listOf(reference.registry), authfile, maxParallel = parallelism).use { client ->
        val target = dest.path
        val savedAs = dest.tag?.let(::parseRef)
        val result = if (target == STDIN_STDOUT_PATH) {
            val stdout = stdoutArchiveSink()
            client.images().export(
                reference,
                stdout,
                format = settings.archiveFormat,
                compression = compression,
                platforms = settings.filter,
                savedAs = savedAs,
                parallelism = parallelism,
                progress = settings.renderer::onEvent,
            ).also { stdout.flush() }
        } else {
            client.images().export(
                reference,
                target,
                format = settings.archiveFormat,
                compression = compression,
                platforms = settings.filter,
                savedAs = savedAs,
                parallelism = parallelism,
                progress = settings.renderer::onEvent,
            )
        }
        settings.renderer.finish("exported", result)
        result
    }

    /** `--format`, or the format a `docker-archive:` / `oci-archive:` destination fixes; the two must not disagree. */
    private fun resolveArchiveFormat(dest: ImageLocation): ArchiveFormat {
        val requested = when (format) {
            null -> null
            "docker" -> ArchiveFormat.DOCKER_25
            "oci" -> ArchiveFormat.OCI
            "legacy" -> ArchiveFormat.LEGACY
            else -> error("unreachable")
        }
        val transportFormat = (dest as? ImageLocation.Archive)?.format
        if (requested != null && transportFormat != null && requested != transportFormat) {
            val prefix = if (transportFormat == ArchiveFormat.OCI) "oci-archive:" else "docker-archive:"
            throw UsageError("--format $format contradicts $prefix (use archive: to pick the format with --format)")
        }
        return requested ?: transportFormat ?: ArchiveFormat.DOCKER_25
    }

    private fun resolveCompression(target: Path? = null): Compression? {
        if (target == STDIN_STDOUT_PATH) return Compression.NONE
        return when (destCompressFormat) {
            "gzip" -> Compression.GZIP

            "zstd" -> Compression.ZSTD

            else -> {
                val name = target?.toString()?.lowercase()
                when {
                    destCompress -> Compression.GZIP
                    name == null -> null
                    listOf(".zst", ".zstd", ".tzst").any(name::endsWith) -> Compression.ZSTD
                    listOf(".gz", ".tgz").any(name::endsWith) -> Compression.GZIP
                    else -> null
                }
            }
        }
    }
}

/** What every copy path of [CopyCommand] takes from the command line, and the renderer of its progress. */
private class CopySettings(
    val filter: PlatformFilter?,
    val compression: Compression?,
    val archiveFormat: ArchiveFormat,
    val renderer: ProgressRenderer,
    val quiet: Boolean,
)

/**
 * [delegate] that records the image as [name] (the full name of an `oci:path:name` destination) or as [tag] (the tag of
 * an `oci:path:tag` destination) instead of the pulled reference; without either, it records the pulled reference.
 */
private class NamedSink(private val delegate: ImageSink, private val tag: Tag?, private val name: ImageReference?) :
    ImageSink by delegate {
    override fun finish(reference: ImageReference, root: Descriptor) = delegate.finish(
        name ?: if (tag != null) ImageReference(reference.registry, reference.repository, tag) else reference,
        root,
    )
}
