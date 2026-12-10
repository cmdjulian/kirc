package de.cmdjulian.kirc.samples.cli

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
    private val format: String? by option("-f", "--format", help = "Manifest/archive format (oci, v2s2, v2s1)").choice(
        "oci",
        "v2s2",
        "v2s1",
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
    private val sourceRaw: String by argument("SOURCE", help = "Source image location")
    private val destinationRaw: String by argument("DESTINATION", help = "Destination image location")

    override fun help(context: Context): String = "Copy a single image (tag or digest) from SOURCE to DESTINATION."

    override fun helpEpilog(context: Context): String = """
        |**Transports** (unprefixed defaults to registry):
        |
        || Prefix | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || oci: | Local OCI image layout directory | oci:/tmp/alpine-layout |
        || dir: | Plain directory (manifest.json + blobs) | dir:/tmp/alpine-dir |
        || oci-archive: | OCI archive (.tar, .tar.gz, .tar.zst, or - for stdio) | oci-archive:alpine.tar.zst |
        || docker-archive: | Docker archive (.tar, .tar.gz, .tar.zst, or - for stdio) | docker-archive:alpine.tar.gz |
        || docker-daemon: | Local Docker daemon via socket | docker-daemon:alpine:3.21 |
        |
        |**Piping (`-`)**:
        |Use `oci-archive:-` or `docker-archive:-` to stream uncompressed tar over stdout/stdin (progress stays on stderr).
        |Pipe stdout into `gzip` / `zstd` to compress in the pipeline; on stdin, tar/gzip/zstd is auto-detected.
    """.trimMargin()

    override suspend fun run() {
        val src = parseImageLocation(sourceRaw)
        val dest = parseImageLocation(destinationRaw, isDestination = true)
        val filter = platform.toFilter(all)
        val finalizingLabel = when (dest) {
            is ImageLocation.OciArchive, is ImageLocation.DockerArchive -> "finalizing archive..."
            is ImageLocation.DockerDaemonLoc -> "loading into daemon..."
            is ImageLocation.RegistryRefLoc -> "writing manifest..."
            is ImageLocation.OciDir, is ImageLocation.DirLoc -> "writing layout..."
        }
        val compression = resolveCompression()
        ProgressRenderer(quiet, finalizingLabel = finalizingLabel).use { renderer ->
            copyWithRenderer(src, dest, filter, compression, renderer)
        }
    }

    private suspend fun copyWithRenderer(
        src: ImageLocation,
        dest: ImageLocation,
        filter: PlatformFilter?,
        compression: Compression?,
        renderer: ProgressRenderer,
    ) {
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
                }
            }

            src is ImageLocation.RegistryRefLoc && dest is ImageLocation.OciArchive -> {
                exportArchive(src.reference, dest.path, ArchiveFormat.OCI, filter, resolveCompression(dest.path), renderer)
            }

            src is ImageLocation.RegistryRefLoc && dest is ImageLocation.DockerArchive -> {
                val archiveFormat = when (format) {
                    "oci" -> ArchiveFormat.OCI
                    "v2s1" -> ArchiveFormat.LEGACY
                    else -> ArchiveFormat.DOCKER_25
                }
                exportArchive(src.reference, dest.path, archiveFormat, filter, resolveCompression(dest.path), renderer)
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
                }
            }

            (src is ImageLocation.OciArchive || src is ImageLocation.DockerArchive) && dest is ImageLocation.RegistryRefLoc -> {
                val archivePath = when (src) {
                    is ImageLocation.OciArchive -> src.path
                    is ImageLocation.DockerArchive -> src.path
                }
                val tagName = when (src) {
                    is ImageLocation.OciArchive -> src.tag
                    is ImageLocation.DockerArchive -> src.tag
                }
                createClient(destAuth, destTls.verifyTls, authfile).use { client ->
                    withArchive(archivePath) { archive ->
                        val image = if (tagName != null) archive.image(tagName) else archive.image()
                        val result = client.images().push(
                            dest.reference,
                            image.source(),
                            platforms = filter,
                            layerCompression = compression ?: Compression.GZIP,
                            parallelism = parallelism,
                            progress = renderer::onEvent,
                        )
                        renderer.finish("pushed", result)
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
                        }
                    }
                }
            }

            (src is ImageLocation.OciArchive || src is ImageLocation.DockerArchive) && dest is ImageLocation.DockerDaemonLoc -> {
                val archivePath = when (src) {
                    is ImageLocation.OciArchive -> src.path
                    is ImageLocation.DockerArchive -> src.path
                }
                SuspendingDockerDaemon.connect().use { daemon ->
                    if (archivePath == STDIN_STDOUT_PATH) {
                        daemon.load(System.`in`)
                    } else {
                        Files.newInputStream(archivePath).use { input ->
                            daemon.load(input)
                        }
                    }
                }
                if (!quiet) {
                    System.err.println("Loaded $archivePath into Docker daemon")
                }
            }

            src !is ImageLocation.RegistryRefLoc && dest !is ImageLocation.RegistryRefLoc -> {
                copyLocal(src, dest, filter, renderer)
            }

            else -> throw UsageError("unsupported copy combination: $sourceRaw -> $destinationRaw")
        }
    }

    private suspend fun copyLocal(src: ImageLocation, dest: ImageLocation, filter: PlatformFilter?, renderer: ProgressRenderer) {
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
                }

                is ImageLocation.OciArchive -> {
                    val result = exportLocalArchive(
                        source,
                        ref,
                        dest.path,
                        ArchiveFormat.OCI,
                        filter,
                        renderer,
                    )
                    renderer.finish("exported", result)
                }

                is ImageLocation.DockerArchive -> {
                    val archiveFormat = when (format) {
                        "oci" -> ArchiveFormat.OCI
                        "v2s1" -> ArchiveFormat.LEGACY
                        else -> ArchiveFormat.DOCKER_25
                    }
                    val result = exportLocalArchive(
                        source,
                        ref,
                        dest.path,
                        archiveFormat,
                        filter,
                        renderer,
                    )
                    renderer.finish("exported", result)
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
                    }
                }

                is ImageLocation.RegistryRefLoc -> error("unreachable")
            }
        }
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

            is ImageLocation.OciArchive, is ImageLocation.DockerArchive -> {
                val path = if (src is ImageLocation.OciArchive) src.path else (src as ImageLocation.DockerArchive).path
                val tag = if (src is ImageLocation.OciArchive) src.tag else (src as ImageLocation.DockerArchive).tag
                withArchive(path) { archive ->
                    val image = if (tag != null) archive.image(tag) else archive.image()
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
    ) {
        createClient(srcAuth, srcTls.verifyTls, authfile).use { client ->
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
        }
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
