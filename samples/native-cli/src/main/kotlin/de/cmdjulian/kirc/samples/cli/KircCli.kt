package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.completion.CompletionCommand
import com.github.ajalt.clikt.core.CliktCommand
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
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path

private const val DEFAULT_PARALLELISM = 5

internal class KircCli : CliktCommand(name = "kirc") {
    private val debug: Boolean by option("--debug", help = "Enable HTTP debug logging").flag()

    init {
        context {
            helpFormatter = { MordantMarkdownHelpFormatter(it, showDefaultValues = true) }
        }
        subcommands(
            CopyCommand(),
            DeleteCommand(),
            InspectCommand(),
            ListTagsCommand(),
            LoginCommand(),
            LogoutCommand(),
            SyncCommand(),
            VersionCommand(),
            CompletionCommand(),
        )
    }

    override fun help(context: Context): String = "OCI / Docker container image registry CLI powered by kirc."

    override fun run() {
        if (debug) {
            System.setProperty("org.slf4j.simpleLogger.log.de.cmdjulian.kirc.http", "debug")
        }
    }
}

private class CopyCommand : CliktCommand(name = "copy") {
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
        || oci-archive: | OCI archive (.tar, .tar.gz, .tar.zst) | oci-archive:alpine.tar.zst |
        || docker-archive: | Docker archive (.tar, .tar.gz, .tar.zst) | docker-archive:alpine.tar.gz |
        || docker-daemon: | Local Docker daemon via socket | docker-daemon:alpine:3.21 |
    """.trimMargin()

    override fun run() = runBlocking {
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
                    SuspendingImageArchive.open(archivePath).use { archive ->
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
                    Files.newInputStream(archivePath).use { input ->
                        daemon.load(input)
                    }
                }
                echo("Loaded $archivePath into Docker daemon")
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
                    val result = SuspendingImageOperations.export(
                        source,
                        ref,
                        dest.path,
                        format = ArchiveFormat.OCI,
                        compression = resolveCompression(dest.path),
                        platforms = filter,
                        progress = renderer::onEvent,
                    )
                    renderer.finish("exported", result)
                }

                is ImageLocation.DockerArchive -> {
                    val archiveFormat = when (format) {
                        "oci" -> ArchiveFormat.OCI
                        "v2s1" -> ArchiveFormat.LEGACY
                        else -> ArchiveFormat.DOCKER_25
                    }
                    val result = SuspendingImageOperations.export(
                        source,
                        ref,
                        dest.path,
                        format = archiveFormat,
                        compression = resolveCompression(dest.path),
                        platforms = filter,
                        progress = renderer::onEvent,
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
                SuspendingImageArchive.open(path).use { archive ->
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

    private suspend fun exportArchive(
        reference: ImageReference,
        target: Path,
        archiveFormat: ArchiveFormat,
        filter: PlatformFilter?,
        compression: Compression?,
        renderer: ProgressRenderer,
    ) {
        createClient(srcAuth, srcTls.verifyTls, authfile).use { client ->
            val result = client.images().export(
                reference,
                target,
                format = archiveFormat,
                compression = compression,
                platforms = filter,
                progress = renderer::onEvent,
            )
            renderer.finish("exported", result)
        }
    }

    private fun resolveCompression(target: Path? = null): Compression? = when (destCompressFormat) {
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

private class DeleteCommand : CliktCommand(name = "delete") {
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

    override fun run() = runBlocking {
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

private class InspectCommand : CliktCommand(name = "inspect") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions()
    private val raw: Boolean by option("--raw", help = "Output raw manifest JSON").flag()
    private val configOnly: Boolean by option("--config", help = "Output raw image configuration JSON").flag()
    private val noTags: Boolean by option("-n", "--no-tags", help = "Do not list repository tags").flag()
    private val targetRaw: String by argument("IMAGE", help = "Image to inspect")

    override fun help(context: Context): String = "Inspect low-level information about an image."

    override fun helpEpilog(context: Context): String = """
        |**Transports:**
        |
        || Prefix | Target | Example |
        ||---|---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || oci-archive: | OCI archive (.tar, .tar.gz, .tar.zst) | oci-archive:alpine.tar.zst |
        || docker-archive: | Docker archive (.tar, .tar.gz, .tar.zst) | docker-archive:alpine.tar.gz |
    """.trimMargin()

    override fun run() = runBlocking {
        if (raw && configOnly) throw UsageError("--raw and --config exclude each other")
        val selected = platform.selectedPlatform()
        when (val target = parseImageLocation(targetRaw)) {
            is ImageLocation.RegistryRefLoc -> createClient(auth, tls.verifyTls).use { client ->
                val resolved = if (selected != null) {
                    client.images().resolve(target.reference, selected)
                } else {
                    client.images().resolve(target.reference)
                }
                if (raw) {
                    println(resolved.manifest.text())
                    return@runBlocking
                }
                if (configOnly) {
                    println(resolved.config.text())
                    return@runBlocking
                }
                val tags = if (noTags) {
                    emptyList()
                } else {
                    runCatching { client.tags(target.reference.repositoryRef) }.getOrDefault(
                        emptyList(),
                    )
                }
                val output = buildInspectOutput(
                    name = target.reference.repositoryRef.toString(),
                    digest = resolved.digest,
                    manifest = resolved.manifest.parsed as ImageManifest,
                    config = resolved.config.parsed,
                    repoTags = tags,
                )
                println(CliJson.encodeToString(InspectOutput.serializer(), output))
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
                SuspendingImageArchive.open(path).use { archive ->
                    val image = if (tag != null) archive.image(tag) else archive.image()
                    val meta = if (selected != null) {
                        archive.metadata(image, selected)
                    } else {
                        archive.metadata(image)
                    }
                    when {
                        raw -> println(meta.manifest.text())

                        configOnly -> println(meta.config.text())

                        else -> {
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
                    }
                }
            }

            else -> throw UsageError("inspect currently supports registry, oci-archive:, and docker-archive: targets")
        }
    }
}

private class ListTagsCommand : CliktCommand(name = "list-tags") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val repositoryRaw: String by argument("REPOSITORY", help = "Repository to list tags for")

    override fun help(context: Context): String = "List tags in the transport/repository specified by REPOSITORY."

    override fun run() = runBlocking {
        when (val repo = parseRepositoryLocation(repositoryRaw)) {
            is RepositoryLocation.RegistryRepo -> createClient(auth, tls.verifyTls).use { client ->
                val tags = client.tags(repo.repository)
                val output = ListTagsOutput(repo.repository.toString(), tags)
                println(CliJson.encodeToString(ListTagsOutput.serializer(), output))
            }

            is RepositoryLocation.OciDirRepo -> throw UsageError("list-tags requires a registry repository")
        }
    }
}

private class LoginCommand : CliktCommand(name = "login") {
    private val tls by TlsOptions()
    private val username: String? by option("-u", "--username", help = "Username")
    private val password: String? by option("-p", "--password", help = "Password")
    private val passwordStdin: Boolean by option("--password-stdin", help = "Read password from stdin").flag()
    private val authfile: Path? by option("--authfile", help = "Path of the authentication file").path()
    private val getLogin: Boolean by option("--get-login", help = "Return the current login user for REGISTRY").flag()
    private val registryRaw: String by argument("REGISTRY", help = "Registry host, e.g. ghcr.io")

    override fun help(context: Context): String = "Login to a container registry."

    override fun run() = runBlocking {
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
            return@runBlocking
        }

        val resolvedPassword = when {
            passwordStdin -> System.`in`.bufferedReader().readText().trimEnd('\r', '\n')
            password != null -> password!!
            else -> ""
        }
        val user = username ?: throw UsageError("missing --username")
        val creds = Credentials.basic(user, resolvedPassword)

        val builder = RegistryClient.builder().credentials { creds }
        if (!tls.verifyTls) {
            builder.transport(de.cmdjulian.kirc.transport.JdkHttpTransport.builder().insecureSkipTlsVerify(true).build())
        }
        builder.build().suspending().use { client ->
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

private class LogoutCommand : CliktCommand(name = "logout") {
    private val authfile: Path? by option("--authfile", help = "Path of the authentication file").path()
    private val all: Boolean by option("-a", "--all", help = "Remove credentials for all registries").flag()
    private val registryRaw: String? by argument("REGISTRY", help = "Registry host").optional()

    override fun help(context: Context): String = "Logout of a container registry."

    override fun run() {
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

private class SyncCommand : CliktCommand(name = "sync") {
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

    override fun run() = runBlocking {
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
                return@runBlocking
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

private class VersionCommand : CliktCommand(name = "version") {
    private val outputFormat: String by option("--output-format", help = "Output format (text, json)").choice("text", "json").default(
        "text",
    )

    override fun help(context: Context): String = "Print the kirc CLI version."

    override fun run() {
        if (outputFormat == "json") {
            println(CliJson.encodeToString(VersionOutput.serializer(), VersionOutput(KircVersion.VERSION, KircVersion.VERSION)))
        } else {
            println("kirc version ${KircVersion.VERSION}")
        }
    }
}
