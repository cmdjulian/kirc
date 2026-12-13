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
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon
import de.cmdjulian.kirc.coroutines.SuspendingImageArchive
import de.cmdjulian.kirc.coroutines.SuspendingImageOperations
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.ImageReference
import java.nio.file.Files
import java.nio.file.Path

internal class CopyCommand : CoreSuspendingCliktCommand(name = "copy") {
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val srcTls by TlsOptions("src-")
    private val destTls by TlsOptions("dest-")
    private val platform by PlatformOptions()
    private val authfile: Path? by option("--authfile", help = "Path to Docker/containers auth file").path()
    private val all: Boolean by option("-a", "--all", help = "Copy all architectures of a multi-platform index").flag()
    private val includeReferrers: Boolean by option(
        "--include-referrers",
        help = "Copy OCI 1.1 referrers (attestations, SBOMs, signatures)",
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
    private val destCompress: Boolean by option("--dest-compress", help = "Compress destination archive layers").flag()
    private val destCompressFormat: String? by option(
        "--dest-compress-format",
        help = "Compression format for destination archive (gzip, zstd)",
    ).choice("gzip", "zstd")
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
        || ./dir / oci: | Local OCI image layout directory | ./alpine-layout |
        || dir: | Plain directory (manifest.json + blobs) | dir:/tmp/alpine-dir |
        || *.tar / archive: | Image archive (.tar, .tar.gz, .tar.zst, or - for stdio) | alpine.tar.gz |
        || docker-daemon: | Local Docker daemon via socket | docker-daemon:alpine:3.21 |
        |
        |**Formats (`-f` / `--format`)**:
        |- `docker`: Docker 25+ archive (OCI layout + manifest.json, default)
        |- `oci`: Plain OCI layout archive (no manifest.json)
        |- `legacy`: Pre-Docker 25 archive (manifest.json + layer.tar, no index)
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
        if (isJson && dest is ImageLocation.Archive && dest.path == STDIN_STDOUT_PATH) {
            throw UsageError("--json cannot be used when writing an archive to stdout ('-')")
        }
        val compression = resolveCompression()
        val archiveFormat = resolveArchiveFormat()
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
            copyWithRenderer(src, dest, filter, compression, archiveFormat, renderer, effectiveQuiet)
        }
        if (isJson) {
            println(CliJson.encodeToString(CopyOutput.serializer(), receipt))
        }
    }

    private suspend fun copyWithRenderer(
        src: ImageLocation,
        dest: ImageLocation,
        filter: PlatformFilter?,
        compression: Compression?,
        archiveFormat: ArchiveFormat,
        renderer: ProgressRenderer,
        effectiveQuiet: Boolean,
    ): CopyOutput {
        when {
            src is ImageLocation.RegistryRefLoc && dest is ImageLocation.RegistryRefLoc -> {
                createClient(srcAuth, srcTls.verifyTls, authfile).use { srcClient ->
                    createClient(destAuth, destTls.verifyTls, authfile).use { destClient ->
                        val result = srcClient.images().copy(
                            src.reference,
                            dest.reference,
                            platforms = filter,
                            parallelism = parallelism,
                            referrers = includeReferrers,
                            destinationClient = destClient,
                            progress = renderer::onEvent,
                        )
                        renderer.finish("transferred", result)
                        return CopyOutput(
                            source = sourceRaw,
                            destination = destinationRaw,
                            action = "transferred",
                            manifests = result.manifests.size,
                            blobs = result.blobs.size,
                            transferredBytes = result.transferredBytes,
                        )
                    }
                }
            }

            src is ImageLocation.RegistryRefLoc && dest is ImageLocation.OciDir -> {
                createClient(srcAuth, srcTls.verifyTls, authfile).use { client ->
                    val result = client.images().pull(
                        src.reference,
                        dest.path,
                        platforms = filter,
                        parallelism = parallelism,
                        progress = renderer::onEvent,
                    )
                    renderer.finish("pulled", result)
                    return CopyOutput(
                        source = sourceRaw,
                        destination = destinationRaw,
                        action = "pulled",
                        manifests = result.manifests.size,
                        blobs = result.blobs.size,
                        transferredBytes = result.transferredBytes,
                    )
                }
            }

            src is ImageLocation.RegistryRefLoc && dest is ImageLocation.DirLoc -> {
                createClient(srcAuth, srcTls.verifyTls, authfile).use { client ->
                    val result = client.images().pull(
                        src.reference,
                        DirImageSink(dest.path),
                        platforms = filter,
                        parallelism = parallelism,
                        progress = renderer::onEvent,
                    )
                    renderer.finish("pulled", result)
                    return CopyOutput(
                        source = sourceRaw,
                        destination = destinationRaw,
                        action = "pulled",
                        manifests = result.manifests.size,
                        blobs = result.blobs.size,
                        transferredBytes = result.transferredBytes,
                    )
                }
            }

            src is ImageLocation.RegistryRefLoc && dest is ImageLocation.Archive -> {
                val result = exportArchive(
                    src.reference,
                    dest.path,
                    archiveFormat,
                    filter,
                    resolveCompression(dest.path),
                    renderer,
                )
                return CopyOutput(
                    source = sourceRaw,
                    destination = destinationRaw,
                    action = "exported",
                    manifests = result.manifests.size,
                    blobs = result.blobs.size,
                    transferredBytes = result.transferredBytes,
                )
            }

            src is ImageLocation.RegistryRefLoc && dest is ImageLocation.DockerDaemonLoc -> {
                createClient(srcAuth, srcTls.verifyTls, authfile).use { client ->
                    SuspendingDockerDaemon.connect().use { daemon ->
                        val result = daemon.load(
                            client,
                            src.reference,
                            platforms = filter,
                            compression = compression ?: Compression.NONE,
                            progress = renderer::onEvent,
                        )
                        renderer.finish("loaded", result)
                        return CopyOutput(
                            source = sourceRaw,
                            destination = destinationRaw,
                            action = "loaded",
                            manifests = result.manifests.size,
                            blobs = result.blobs.size,
                            transferredBytes = result.transferredBytes,
                        )
                    }
                }
            }

            src is ImageLocation.OciDir && dest is ImageLocation.RegistryRefLoc -> {
                createClient(destAuth, destTls.verifyTls, authfile).use { client ->
                    val result = client.images().push(
                        dest.reference,
                        src.path,
                        platforms = filter,
                        layerCompression = compression ?: Compression.GZIP,
                        parallelism = parallelism,
                        progress = renderer::onEvent,
                    )
                    renderer.finish("pushed", result)
                    return CopyOutput(
                        source = sourceRaw,
                        destination = destinationRaw,
                        action = "pushed",
                        manifests = result.manifests.size,
                        blobs = result.blobs.size,
                        transferredBytes = result.transferredBytes,
                    )
                }
            }

            src is ImageLocation.DirLoc && dest is ImageLocation.RegistryRefLoc -> {
                createClient(destAuth, destTls.verifyTls, authfile).use { client ->
                    val result = client.images().push(
                        dest.reference,
                        DirImageSource(src.path),
                        platforms = filter,
                        layerCompression = compression ?: Compression.GZIP,
                        parallelism = parallelism,
                        progress = renderer::onEvent,
                    )
                    renderer.finish("pushed", result)
                    return CopyOutput(
                        source = sourceRaw,
                        destination = destinationRaw,
                        action = "pushed",
                        manifests = result.manifests.size,
                        blobs = result.blobs.size,
                        transferredBytes = result.transferredBytes,
                    )
                }
            }

            src is ImageLocation.Archive && dest is ImageLocation.RegistryRefLoc -> {
                createClient(destAuth, destTls.verifyTls, authfile).use { client ->
                    return withArchive(src.path) { archive ->
                        val image = if (src.tag != null) archive.image(src.tag) else archive.image()
                        val result = client.images().push(
                            dest.reference,
                            image.source(),
                            platforms = filter,
                            layerCompression = compression ?: Compression.GZIP,
                            parallelism = parallelism,
                            progress = renderer::onEvent,
                        )
                        renderer.finish("pushed", result)
                        CopyOutput(
                            source = sourceRaw,
                            destination = destinationRaw,
                            action = "pushed",
                            manifests = result.manifests.size,
                            blobs = result.blobs.size,
                            transferredBytes = result.transferredBytes,
                        )
                    }
                }
            }

            src is ImageLocation.DockerDaemonLoc && dest is ImageLocation.RegistryRefLoc -> {
                createClient(destAuth, destTls.verifyTls, authfile).use { client ->
                    SuspendingDockerDaemon.connect().use { daemon ->
                        daemon.source(src.reference).use { source ->
                            val result = client.images().push(
                                dest.reference,
                                source,
                                platforms = filter,
                                layerCompression = compression ?: Compression.GZIP,
                                parallelism = parallelism,
                                progress = renderer::onEvent,
                            )
                            renderer.finish("pushed", result)
                            return CopyOutput(
                                source = sourceRaw,
                                destination = destinationRaw,
                                action = "pushed",
                                manifests = result.manifests.size,
                                blobs = result.blobs.size,
                                transferredBytes = result.transferredBytes,
                            )
                        }
                    }
                }
            }

            src is ImageLocation.Archive && dest is ImageLocation.DockerDaemonLoc -> {
                SuspendingDockerDaemon.connect().use { daemon ->
                    if (src.path == STDIN_STDOUT_PATH) {
                        daemon.load(System.`in`)
                    } else {
                        Files.newInputStream(src.path).use { input ->
                            daemon.load(input)
                        }
                    }
                }
                if (!effectiveQuiet) {
                    System.err.println("Loaded ${src.path} into Docker daemon")
                }
                return CopyOutput(source = sourceRaw, destination = destinationRaw, action = "loaded")
            }

            src !is ImageLocation.RegistryRefLoc && dest !is ImageLocation.RegistryRefLoc -> {
                return copyLocal(src, dest, filter, archiveFormat, renderer)
            }

            else -> throw UsageError("unsupported copy combination: $sourceRaw -> $destinationRaw")
        }
    }

    private suspend fun copyLocal(
        src: ImageLocation,
        dest: ImageLocation,
        filter: PlatformFilter?,
        archiveFormat: ArchiveFormat,
        renderer: ProgressRenderer,
    ): CopyOutput {
        lateinit var receipt: CopyOutput
        withLocalSource(src) { source, ref ->
            when (dest) {
                is ImageLocation.OciDir -> {
                    val result = SuspendingImageOperations.copy(
                        source,
                        dest.path,
                        ref,
                        platforms = filter,
                        parallelism = parallelism,
                        progress = renderer::onEvent,
                    )
                    renderer.finish("copied", result)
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
                        platforms = filter,
                        parallelism = parallelism,
                        progress = renderer::onEvent,
                    )
                    renderer.finish("copied", result)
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
                    val result = exportLocalArchive(
                        source,
                        ref,
                        dest.path,
                        archiveFormat,
                        filter,
                        renderer,
                    )
                    renderer.finish("exported", result)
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
                    SuspendingDockerDaemon.connect().use { daemon ->
                        val result = daemon.load(
                            source,
                            dest.reference,
                            platforms = filter,
                            compression = resolveCompression() ?: Compression.NONE,
                            progress = renderer::onEvent,
                        )
                        renderer.finish("loaded", result)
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
                val source = if (src.tag != null) ImageSource.ociLayout(src.path, src.tag.value) else ImageSource.ociLayout(src.path)
                val ref = src.tag?.let { ImageReference.parse("localhost/local:${it.value}") } ?: fallbackRef
                block(source, ref)
            }

            is ImageLocation.DirLoc -> block(DirImageSource(src.path), fallbackRef)

            is ImageLocation.Archive -> {
                withArchive(src.path) { archive ->
                    val image = if (src.tag != null) archive.image(src.tag) else archive.image()
                    block(image.source(), image.reference ?: fallbackRef)
                }
            }

            is ImageLocation.DockerDaemonLoc -> {
                SuspendingDockerDaemon.connect().use { daemon ->
                    daemon.source(src.reference).use { source ->
                        block(source, src.reference)
                    }
                }
            }

            is ImageLocation.RegistryRefLoc -> error("unreachable")
        }
    }

    private suspend fun <T> withArchive(path: Path, block: suspend (SuspendingImageArchive) -> T): T {
        val archive = if (path == STDIN_STDOUT_PATH) {
            SuspendingImageArchive.open(System.`in`)
        } else {
            SuspendingImageArchive.open(path)
        }
        return archive.use { block(it) }
    }

    private suspend fun exportLocalArchive(
        source: ImageSource,
        ref: ImageReference,
        target: Path,
        archiveFormat: ArchiveFormat,
        filter: PlatformFilter?,
        renderer: ProgressRenderer,
    ) = if (target == STDIN_STDOUT_PATH) {
        val stdout = stdoutArchiveSink()
        SuspendingImageOperations.export(
            source,
            ref,
            stdout,
            format = archiveFormat,
            compression = resolveCompression(target),
            platforms = filter,
            progress = renderer::onEvent,
        ).also { stdout.flush() }
    } else {
        SuspendingImageOperations.export(
            source,
            ref,
            target,
            format = archiveFormat,
            compression = resolveCompression(target),
            platforms = filter,
            progress = renderer::onEvent,
        )
    }

    private suspend fun exportArchive(
        reference: ImageReference,
        target: Path,
        archiveFormat: ArchiveFormat,
        filter: PlatformFilter?,
        compression: Compression?,
        renderer: ProgressRenderer,
    ) = createClient(srcAuth, srcTls.verifyTls, authfile).use { client ->
        val result = if (target == STDIN_STDOUT_PATH) {
            val stdout = stdoutArchiveSink()
            client.images().export(
                reference,
                stdout,
                format = archiveFormat,
                compression = compression,
                platforms = filter,
                parallelism = parallelism,
                progress = renderer::onEvent,
            ).also { stdout.flush() }
        } else {
            client.images().export(
                reference,
                target,
                format = archiveFormat,
                compression = compression,
                platforms = filter,
                parallelism = parallelism,
                progress = renderer::onEvent,
            )
        }
        renderer.finish("exported", result)
        result
    }

    private fun resolveArchiveFormat(): ArchiveFormat = when (format) {
        null, "docker" -> ArchiveFormat.DOCKER_25
        "oci" -> ArchiveFormat.OCI
        "legacy" -> ArchiveFormat.LEGACY
        else -> error("unreachable")
    }

    private fun resolveCompression(target: Path? = null): Compression? {
        if (target == STDIN_STDOUT_PATH) return Compression.NONE
        return when (destCompressFormat) {
            "gzip" -> Compression.GZIP

            "zstd" -> Compression.ZSTD

            else -> when {
                destCompress -> Compression.GZIP
                target == null -> null
                target.toString().endsWith(".zst") || target.toString().endsWith(".zstd") -> Compression.ZSTD
                target.toString().endsWith(".gz") || target.toString().endsWith(".tgz") -> Compression.GZIP
                else -> null
            }
        }
    }
}
