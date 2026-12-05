package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.completion.SuspendingCompletionCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.output.MordantMarkdownHelpFormatter
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.KircVersion
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon
import de.cmdjulian.kirc.coroutines.SuspendingImageArchive
import de.cmdjulian.kirc.coroutines.SuspendingImageOperations
import de.cmdjulian.kirc.coroutines.suspending
import de.cmdjulian.kirc.docker.CredentialHelper
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import de.cmdjulian.kirc.transport.JdkHttpTransport
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.nio.file.Files
import java.nio.file.Path

private val DEFAULT_PARALLELISM: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
private val STDIN_STDOUT_PATH: Path = Path.of("-")

internal class KircCli : CoreSuspendingCliktCommand(name = "kirc") {
    private val debug: Boolean by option("--debug", help = "Enable HTTP debug logging").flag()

    init {
        context {
            helpFormatter = { MordantMarkdownHelpFormatter(it, showDefaultValues = true) }
        }
        subcommands(
            CopyCommand(),
            DeleteCommand(),
            InspectCommand(),
            LsCommand(),
            TagCommand(),
            MutateCommand(),
            IndexCommand(),
            LoginCommand(),
            LogoutCommand(),
            SyncCommand(),
            VersionCommand(),
            SuspendingCompletionCommand(name = "completion"),
        )
    }

    override fun aliases(): Map<String, List<String>> = mapOf(
        "list-tags" to listOf("ls", "--json"),
    )

    override fun help(context: Context): String = "OCI / Docker container image registry CLI powered by kirc."

    override suspend fun run() {
        if (debug) {
            System.setProperty("org.slf4j.simpleLogger.log.de.cmdjulian.kirc.http", "debug")
        }
    }
}

private class CopyCommand : CoreSuspendingCliktCommand(name = "copy") {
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
        val dest = parseImageLocation(destinationRaw)
        val filter = platform.toFilter(all)
        val renderer = ProgressRenderer(quiet)
        val compression = resolveCompression()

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
                            layerCompression = compression ?: Compression.NONE,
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
                            layerCompression = resolveCompression() ?: Compression.NONE,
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
        SuspendingImageOperations.export(
            source,
            ref,
            System.out,
            format = archiveFormat,
            compression = resolveCompression(target),
            platforms = filter,
            progress = renderer::onEvent,
        ).also { System.out.flush() }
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
                client.images().export(
                    reference,
                    System.out,
                    format = archiveFormat,
                    compression = compression,
                    platforms = filter,
                    progress = renderer::onEvent,
                ).also { System.out.flush() }
            } else {
                client.images().export(
                    reference,
                    target,
                    format = archiveFormat,
                    compression = compression,
                    platforms = filter,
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

private class DeleteCommand : CoreSuspendingCliktCommand(name = "delete") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val targetRaw: String by argument("IMAGE", help = "Image to delete")

    override fun help(context: Context): String = "Delete an image from a registry or the Docker daemon."

    override fun helpEpilog(context: Context): String = """
        |**Transports** (unprefixed defaults to registry):
        |
        || Prefix | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || docker-daemon: | Local Docker daemon via socket | docker-daemon:alpine:3.21 |
    """.trimMargin()

    override suspend fun run() {
        when (val target = parseImageLocation(targetRaw)) {
            is ImageLocation.RegistryRefLoc -> createClient(auth, tls.verifyTls).use { client ->
                client.images().deleteManifest(target.reference)
            }

            is ImageLocation.DockerDaemonLoc -> SuspendingDockerDaemon.connect().use { daemon ->
                daemon.remove(target.reference)
            }

            else -> throw UsageError("delete only supports registry or docker-daemon: targets")
        }
    }
}

private class InspectCommand : CoreSuspendingCliktCommand(name = "inspect") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions()
    private val jsonOutput: Boolean by option("--json", help = "Output Skopeo-compatible JSON").flag()
    private val plain: Boolean by option("--plain", help = "Output plain key-value lines").flag()
    private val raw: Boolean by option("--raw", help = "Output raw manifest JSON").flag()
    private val configOnly: Boolean by option("--config", help = "Output raw image configuration JSON").flag()
    private val digestOnly: Boolean by option("--digest", help = "Print only the manifest sha256 digest").flag()
    private val referrersOnly: Boolean by option("--referrers", help = "List OCI 1.1 referrers and BuildKit attestations").flag()
    private val noTags: Boolean by option("-n", "--no-tags", help = "Do not list repository tags").flag()
    private val targetRaw: String by argument("IMAGE", help = "Image to inspect")

    override fun help(context: Context): String = "Inspect low-level information about an image."

    override fun helpEpilog(context: Context): String = """
        |**Transports:**
        |
        || Prefix | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || oci-archive: | OCI archive (.tar, .tar.gz, .tar.zst, or - for stdin) | oci-archive:alpine.tar.zst |
        || docker-archive: | Docker archive (.tar, .tar.gz, .tar.zst, or - for stdin) | docker-archive:alpine.tar.gz |
    """.trimMargin()

    override suspend fun run() {
        if (listOf(jsonOutput, plain, raw, configOnly, digestOnly, referrersOnly).count { it } > 1) {
            throw UsageError("--json, --plain, --raw, --config, --digest, and --referrers exclude each other")
        }
        val selected = platform.selectedPlatform()
        when (val target = parseImageLocation(targetRaw)) {
            is ImageLocation.RegistryRefLoc -> createClient(auth, tls.verifyTls).use { client ->
                val resolved = if (selected != null) {
                    client.images().resolve(target.reference, selected)
                } else {
                    client.images().resolve(target.reference)
                }
                if (digestOnly) {
                    println(resolved.digest)
                    return
                }
                if (referrersOnly) {
                    val entries = client.referrers(target.reference.repositoryRef, resolved.digest).map { ref ->
                        ReferrerEntry(ref.digest.toString(), ref.mediaType, ref.size, ref.artifactType, ref.annotations)
                    }
                    println(CliJson.encodeToString(ReferrersOutput.serializer(), ReferrersOutput(resolved.digest.toString(), entries)))
                    return
                }
                if (raw) {
                    println(resolved.manifest.text())
                    return
                }
                if (configOnly) {
                    println(resolved.config.text())
                    return
                }
                val tags = if (noTags) {
                    emptyList()
                } else {
                    runCatching { sortTagsNewestFirst(client.tags(target.reference.repositoryRef)) }.getOrDefault(
                        emptyList(),
                    )
                }
                val manifest = resolved.manifest.parsed as ImageManifest
                val config = resolved.config.parsed
                if (jsonOutput) {
                    val output = buildInspectOutput(
                        name = target.reference.repositoryRef.toString(),
                        digest = resolved.digest,
                        manifest = manifest,
                        config = config,
                        repoTags = tags,
                    )
                    println(CliJson.encodeToString(InspectOutput.serializer(), output))
                    return
                }
                val topLevel = runCatching { client.manifest(target.reference) }.getOrNull()
                val index = topLevel?.parsed as? ImageIndex
                val platformRows = index?.manifests.orEmpty().map { desc ->
                    val isAttestation = desc.annotations["vnd.docker.reference.type"] == "attestation-manifest" ||
                        (desc.platform?.os == "unknown" && desc.platform?.architecture == "unknown")
                    val plat = if (isAttestation) {
                        val refDigest = desc.annotations["vnd.docker.reference.digest"]?.removePrefix("sha256:")?.take(12)
                        if (refDigest != null) "attestation ($refDigest)" else "attestation"
                    } else {
                        desc.platform?.let { "${it.os}/${it.architecture}${it.variant?.let { v -> "/$v" }.orEmpty()}" } ?: "unknown"
                    }
                    val media = if (isAttestation) "BuildKit attestation" else desc.mediaType.orEmpty()
                    PlatformRow(plat, desc.digest.toString(), desc.size, media)
                }
                val annotations = (index?.annotations.orEmpty()) + manifest.annotations
                val platformSelection = if (selected != null) "selected via --platform" else "auto-selected"
                val viewData = buildViewData(
                    repository = target.reference.repositoryRef.toString(),
                    reference = target.reference.familiarString,
                    digest = (topLevel?.digest ?: resolved.digest).toString(),
                    selectedManifestDigest = resolved.manifest.digest.toString(),
                    isIndex = index != null,
                    mediaType = (topLevel?.mediaType ?: manifest.mediaType).orEmpty(),
                    platformSelection = platformSelection,
                    manifest = manifest,
                    config = config,
                    repoTags = tags,
                    platforms = platformRows,
                    annotations = annotations,
                )
                if (plain) {
                    CliTables.renderInspectPlain(viewData)
                } else {
                    CliTables.renderInspect(viewData)
                }
            }

            is ImageLocation.OciArchive, is ImageLocation.DockerArchive -> {
                val path = when (target) {
                    is ImageLocation.OciArchive -> target.path
                    is ImageLocation.DockerArchive -> target.path
                }
                val tag = when (target) {
                    is ImageLocation.OciArchive -> target.tag
                    is ImageLocation.DockerArchive -> target.tag
                }
                val archive = if (path == STDIN_STDOUT_PATH) {
                    SuspendingImageArchive.open(System.`in`)
                } else {
                    SuspendingImageArchive.open(path)
                }
                archive.use { opened ->
                    val image = if (tag != null) opened.image(tag) else opened.image()
                    val meta = if (selected != null) {
                        opened.metadata(image, selected)
                    } else {
                        opened.metadata(image)
                    }
                    when {
                        raw -> println(meta.manifest.text())

                        configOnly -> println(meta.config.text())

                        jsonOutput -> {
                            val manifest = meta.imageManifest
                            val output = buildInspectOutput(
                                name = image.reference?.repositoryRef?.toString() ?: path.toString(),
                                digest = meta.manifest.digest,
                                manifest = manifest,
                                config = meta.config.parsed,
                                repoTags = meta.repoTags,
                            )
                            println(CliJson.encodeToString(InspectOutput.serializer(), output))
                        }

                        else -> {
                            val manifest = meta.imageManifest
                            val platformSelection = if (selected != null) "selected via --platform" else "auto-selected"
                            val viewData = buildViewData(
                                repository = image.reference?.repositoryRef?.toString() ?: path.toString(),
                                reference = image.reference?.familiarString ?: path.toString(),
                                digest = meta.manifest.digest.toString(),
                                selectedManifestDigest = meta.manifest.digest.toString(),
                                isIndex = false,
                                mediaType = manifest.mediaType.orEmpty(),
                                platformSelection = platformSelection,
                                manifest = manifest,
                                config = meta.config.parsed,
                                repoTags = meta.repoTags,
                                platforms = emptyList(),
                                annotations = manifest.annotations,
                            )
                            if (plain) {
                                CliTables.renderInspectPlain(viewData)
                            } else {
                                CliTables.renderInspect(viewData)
                            }
                        }
                    }
                }
            }

            else -> throw UsageError("inspect currently supports registry, oci-archive:, and docker-archive: targets")
        }
    }

    private fun buildViewData(
        repository: String,
        reference: String,
        digest: String,
        selectedManifestDigest: String,
        isIndex: Boolean,
        mediaType: String,
        platformSelection: String,
        manifest: ImageManifest,
        config: de.cmdjulian.kirc.model.ImageConfig,
        repoTags: List<String>,
        platforms: List<PlatformRow>,
        annotations: Map<String, String>,
    ): InspectViewData {
        val layers = manifest.layers.mapIndexed { idx, layer ->
            LayerRow(idx + 1, layer.digest.toString(), layer.mediaType.orEmpty(), layer.size)
        }
        val history = config.history.mapIndexed { idx, h ->
            HistoryRow(idx + 1, h.created.orEmpty(), h.emptyLayer, h.createdBy.orEmpty())
        }
        val totalSize = manifest.config.size + manifest.layers.sumOf { it.size }
        val container = config.config
        return InspectViewData(
            repository = repository,
            reference = reference,
            digest = digest,
            selectedManifestDigest = selectedManifestDigest,
            isIndex = isIndex,
            mediaType = mediaType,
            configDigest = manifest.config.digest.toString(),
            configSizeBytes = manifest.config.size,
            architecture = config.architecture,
            os = config.os,
            platformSelection = platformSelection,
            created = config.created.orEmpty(),
            totalSizeBytes = totalSize,
            layers = layers,
            history = history,
            repoTags = repoTags,
            platforms = platforms,
            labels = container?.labels.orEmpty(),
            annotations = annotations,
            env = container?.env.orEmpty(),
            entrypoint = container?.entrypoint.orEmpty(),
            cmd = container?.cmd.orEmpty(),
            workingDir = container?.workingDir,
            user = container?.user,
            exposedPorts = container?.exposedPorts?.sorted().orEmpty(),
        )
    }
}

private class LsCommand : CoreSuspendingCliktCommand(name = "ls") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val json: Boolean by option("--json", help = "Output JSON (Skopeo list-tags format)").flag()
    private val plain: Boolean by option("-1", "--plain", help = "Output one entry per line (no metadata fetches)").flag()
    private val wide: Boolean by option("-w", "--wide", help = "Include labels, annotations, and env vars in table output").flag()
    private val limit: Int by option("--limit", help = "Maximum tags to fetch metadata for in table mode").int().default(DEFAULT_LS_LIMIT)
    private val all: Boolean by option("--all", help = "Fetch metadata for all tags (overrides --limit)").flag()
    private val parallelism: Int by option(
        "-j",
        "--parallelism",
        help = "Maximum concurrent tag metadata fetches",
    ).int().default(DEFAULT_PARALLELISM)
    private val targetRaw: String by argument(
        "TARGET",
        help = "Registry host (catalog, e.g. ghcr.io) or repository (tags, e.g. ghcr.io/org/app)",
    )

    override fun help(context: Context): String = "List repositories of a registry or tags of a repository."

    override fun helpEpilog(context: Context): String = """
        |**Examples:**
        |
        || Target | Command | Description |
        ||---|---|---|
        || Registry | `kirc ls ghcr.io` | List repositories in registry (with tag counts) |
        || Repository | `kirc ls ghcr.io/org/app` | List newest tags with platforms, size, and layers |
        || Wide | `kirc ls ghcr.io/org/app --wide` | Include labels, annotations, and env vars |
    """.trimMargin()

    override suspend fun run() {
        if (json && plain) throw UsageError("--json and --plain exclude each other")
        val clean = targetRaw.removePrefix("docker://").trimEnd('/')
        createClient(auth, tls.verifyTls).use { client ->
            if ('/' !in clean) {
                val registry = Registry(clean)
                val repos = client.catalog(registry)
                when {
                    json -> println(CliJson.encodeToString(CatalogOutput.serializer(), CatalogOutput(registry.value, repos)))

                    plain -> repos.forEach(::println)

                    else -> {
                        val selectedRepos = if (all) repos else repos.take(limit)
                        val semaphore = Semaphore(parallelism.coerceAtLeast(1))
                        val rows = coroutineScope {
                            selectedRepos.mapIndexed { idx, repoName ->
                                async {
                                    semaphore.withPermit {
                                        val repoRef = RepositoryRef(registry, Repository(repoName))
                                        val tags = runCatching {
                                            sortTagsNewestFirst(client.tags(repoRef))
                                        }.getOrNull()
                                        val newest = if (wide && !tags.isNullOrEmpty()) {
                                            fetchTagRow(client, repoRef, tags.first())
                                        } else {
                                            null
                                        }
                                        CatalogRow(
                                            index = idx + 1,
                                            repository = repoName,
                                            tagCount = tags?.size,
                                            sampleTags = tags.orEmpty().take(if (wide) 6 else 3),
                                            latestDigest = newest?.digest.orEmpty(),
                                            latestPlatforms = newest?.platforms.orEmpty(),
                                            latestSizeBytes = newest?.sizeBytes,
                                            latestCreated = newest?.created.orEmpty(),
                                        )
                                    }
                                }
                            }.awaitAll()
                        }
                        CliTables.renderCatalogTable(registry.value, rows, wide, repos.size)
                    }
                }
            } else {
                val repo = parseRepo(clean)
                val tags = sortTagsNewestFirst(client.tags(repo))
                when {
                    json -> println(CliJson.encodeToString(ListTagsOutput.serializer(), ListTagsOutput(repo.toString(), tags)))

                    plain -> tags.forEach(::println)

                    else -> {
                        val selectedTags = if (all) tags else tags.take(limit)
                        val semaphore = Semaphore(parallelism.coerceAtLeast(1))
                        val rows = coroutineScope {
                            selectedTags.map { tagName ->
                                async {
                                    semaphore.withPermit {
                                        fetchTagRow(client, repo, tagName)
                                    }
                                }
                            }.awaitAll()
                        }
                        CliTables.renderTagsTable(repo.toString(), rows, wide, tags.size)
                    }
                }
            }
        }
    }

    private suspend fun fetchTagRow(
        client: de.cmdjulian.kirc.coroutines.SuspendingRegistryClient,
        repo: RepositoryRef,
        tagName: String,
    ): TagRow = runCatching {
        val ref = repo.withTag(Tag(tagName))
        val topLevel = client.manifest(ref)
        val index = topLevel.parsed as? ImageIndex
        val resolved = client.images().resolve(ref)
        val manifest = resolved.manifest.parsed as ImageManifest
        val config = resolved.config.parsed
        val platforms = if (index != null) {
            index.manifests.mapNotNull { it.platform }.filter { it.os != "unknown" && it.architecture != "unknown" }
                .joinToString(", ") { "${it.os}/${it.architecture}" }
                .ifEmpty { "${config.os}/${config.architecture}" }
        } else {
            "${config.os}/${config.architecture}"
        }
        val sizeBytes = manifest.config.size + manifest.layers.sumOf { it.size }
        TagRow(
            tag = tagName,
            digest = topLevel.digest.toString(),
            platforms = platforms,
            sizeBytes = sizeBytes,
            layerCount = manifest.layers.size,
            created = config.created.orEmpty(),
            labels = config.config?.labels.orEmpty(),
            annotations = (index?.annotations.orEmpty()) + manifest.annotations,
            env = config.config?.env.orEmpty(),
        )
    }.getOrElse {
        TagRow(tagName, "(error)", "-", null, null, "", emptyMap(), emptyMap(), emptyList())
    }

    private companion object {
        const val DEFAULT_LS_LIMIT = 20
    }
}

private class LoginCommand : CoreSuspendingCliktCommand(name = "login") {
    private val tls by TlsOptions()
    private val username: String? by option("-u", "--username", help = "Username")
    private val password: String? by option("-p", "--password", help = "Password")
    private val passwordStdin: Boolean by option("--password-stdin", help = "Read password from stdin").flag()
    private val authfile: Path? by option("--authfile", help = "Path of the authentication file").path()
    private val getLogin: Boolean by option("--get-login", help = "Return the current login user for REGISTRY").flag()
    private val registryRaw: String by argument("REGISTRY", help = "Registry host, e.g. ghcr.io")

    override fun help(context: Context): String = "Login to a container registry."

    override suspend fun run() {
        val registry = Registry(registryRaw.removePrefix("docker://").trimEnd('/'))
        val targetFile = authfile ?: DockerConfig.configFile(System.getenv(), Path.of(System.getProperty("user.home")))
        val config = DockerConfig.load(targetFile)

        if (getLogin) {
            val helperName = config.credentialHelper(registry)
            val creds = if (helperName != null) {
                CredentialHelper.of(helperName).get(registry.value)
            } else {
                config.authEntry(registry)?.credentials() ?: Credentials.Anonymous
            }
            when (creds) {
                is Credentials.Basic -> println(creds.username)
                is Credentials.IdentityToken -> println(creds.username ?: "")
                else -> throw UsageError("not logged in to ${registry.value}")
            }
            return
        }

        val resolvedPassword = when {
            passwordStdin -> System.`in`.bufferedReader().readText().trimEnd('\r', '\n')
            password != null -> password!!
            else -> ""
        }
        val user = username ?: throw UsageError("missing --username")
        val creds = Credentials.basic(user, resolvedPassword)

        RegistryClient {
            credentials { provider { creds } }
            if (!tls.verifyTls) {
                transport(JdkHttpTransport.builder().insecureSkipTlsVerify(true).build())
            }
        }.suspending().use { client ->
            client.verifyCredentials(registry)
        }

        val helperName = config.credentialHelper(registry)
        if (helperName != null) {
            CredentialHelper.of(helperName).store(DockerConfig.registryKey(registry), creds)
        } else {
            config.toBuilder().auth(registry, creds).build().write(targetFile)
        }
        println("Login Succeeded!")
    }
}

private class LogoutCommand : CoreSuspendingCliktCommand(name = "logout") {
    private val authfile: Path? by option("--authfile", help = "Path of the authentication file").path()
    private val all: Boolean by option("-a", "--all", help = "Remove credentials for all registries").flag()
    private val registryRaw: String? by argument("REGISTRY", help = "Registry host").optional()

    override fun help(context: Context): String = "Logout of a container registry."

    override suspend fun run() {
        val targetFile = authfile ?: DockerConfig.configFile(System.getenv(), Path.of(System.getProperty("user.home")))
        val config = DockerConfig.load(targetFile)
        if (all) {
            val builder = config.toBuilder()
            for (key in config.auths.keys.toList()) {
                builder.removeAuth(key)
            }
            builder.build().write(targetFile)
            println("Removed login credentials for all registries")
            return
        }
        val raw = registryRaw ?: throw UsageError("specify REGISTRY or --all")
        val registry = Registry(raw.removePrefix("docker://").trimEnd('/'))
        val helperName = config.credentialHelper(registry)
        if (helperName != null) {
            CredentialHelper.of(helperName).erase(DockerConfig.registryKey(registry))
        }
        config.toBuilder().removeAuth(DockerConfig.registryKey(registry)).build().write(targetFile)
        println("Removing login credentials for ${registry.value}")
    }
}

private class SyncCommand : CoreSuspendingCliktCommand(name = "sync") {
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val srcTls by TlsOptions("src-")
    private val destTls by TlsOptions("dest-")
    private val platform by PlatformOptions()
    private val authfile: Path? by option("--authfile", help = "Path to Docker/containers auth file").path()
    private val srcTransport: String by option("--src", help = "Source transport (docker, oci)").choice("docker", "oci").default("docker")
    private val destTransport: String by option("--dest", help = "Destination transport (docker, oci)").choice("docker", "oci").default(
        "docker",
    )
    private val all: Boolean by option("-a", "--all", help = "Copy all architectures").flag()
    private val includeReferrers: Boolean by option(
        "--include-referrers",
        help = "Sync OCI 1.1 referrers (attestations, SBOMs, signatures)",
    ).flag()
    private val tagRegexRaw: String? by option("--tag-regex", help = "Only sync tags matching this regular expression")
    private val parallelism: Int by option(
        "-j",
        "--parallelism",
        help = "Maximum parallel blob transfers",
    ).int().default(DEFAULT_PARALLELISM)
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be copied without copying").flag()
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress progress output").flag()
    private val sourceRaw: String by argument("SOURCE", help = "Source repository or reference")
    private val destinationRaw: String by argument("DESTINATION", help = "Destination repository or directory")

    override fun help(context: Context): String =
        "Mirror all tags of a repository from SOURCE to DESTINATION (unlike 'copy', which transfers one image)."

    override fun helpEpilog(context: Context): String = """
        |**Transports** (selected via --src / --dest):
        |
        || Transport | Side | Target | Example |
        ||---|---|---|---|
        || docker | src, dest | Remote OCI/Docker repository | ghcr.io/org/alpine |
        || oci | dest | Local directory (one OCI layout per tag) | /tmp/alpine-mirror |
    """.trimMargin()

    override suspend fun run() {
        if (srcTransport != "docker") throw UsageError("sync currently supports --src docker")
        val filter = platform.toFilter(all)
        val renderer = ProgressRenderer(quiet)
        val srcRepo = parseRepo(sourceRaw.removePrefix("docker://"))

        createClient(srcAuth, srcTls.verifyTls, authfile).use { srcClient ->
            val tagPattern = tagRegexRaw?.let {
                try {
                    Regex(it)
                } catch (e: IllegalArgumentException) {
                    throw UsageError("invalid --tag-regex: ${e.message}")
                }
            }
            val allTags = srcClient.tags(srcRepo)
            val tags = if (tagPattern != null) allTags.filter { tagPattern.containsMatchIn(it) } else allTags
            if (dryRun) {
                for (tag in tags) {
                    println("DRY-RUN: would sync ${srcRepo.withTag(Tag(tag))} -> $destinationRaw:$tag")
                }
                return
            }
            when (destTransport) {
                "docker" -> {
                    val destRepo = parseRepo(destinationRaw.removePrefix("docker://"))
                    createClient(destAuth, destTls.verifyTls, authfile).use { destClient ->
                        for (tagName in tags) {
                            val t = Tag(tagName)
                            val result = srcClient.images().copy(
                                srcRepo.withTag(t),
                                destRepo.withTag(t),
                                platforms = filter,
                                parallelism = parallelism,
                                referrers = includeReferrers,
                                destinationClient = destClient,
                                progress = renderer::onEvent,
                            )
                            renderer.finish("synced $tagName", result)
                        }
                    }
                }

                "oci" -> {
                    val baseDir = Path.of(destinationRaw)
                    for (tagName in tags) {
                        val t = Tag(tagName)
                        val result = srcClient.images().pull(
                            srcRepo.withTag(t),
                            baseDir.resolve(tagName),
                            platforms = filter,
                            parallelism = parallelism,
                            progress = renderer::onEvent,
                        )
                        renderer.finish("synced $tagName", result)
                    }
                }

                else -> throw UsageError("unsupported --dest transport: $destTransport")
            }
        }
    }
}

private class VersionCommand : CoreSuspendingCliktCommand(name = "version") {
    private val outputFormat: String by option("--output-format", help = "Output format (text, json)").choice("text", "json").default(
        "text",
    )

    override fun help(context: Context): String = "Print the kirc CLI version."

    override suspend fun run() {
        if (outputFormat == "json") {
            println(CliJson.encodeToString(VersionOutput.serializer(), VersionOutput(KircVersion.VERSION, KircVersion.VERSION)))
        } else {
            println("kirc version ${KircVersion.VERSION}")
        }
    }
}
