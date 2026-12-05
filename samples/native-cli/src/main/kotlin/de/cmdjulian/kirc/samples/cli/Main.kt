package de.cmdjulian.kirc.samples.cli

import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.KircVersion
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.coroutines.SuspendingImageArchive
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.ResolvedImage
import de.cmdjulian.kirc.image.TransferResult
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * `kirc`, a small registry CLI built on kirc and kirc-coroutines, compiled to a native image. It shows the published
 * API and is the native smoke test of the build (`:samples:native-cli:nativeSmokeTest`). Credentials come from the
 * Docker config (`~/.docker/config.json`, `$DOCKER_CONFIG`, `DOCKER_AUTH_CONFIG`, credential helpers).
 */
fun main(args: Array<String>) {
    configureLogging()
    val code = try {
        run(args.toList())
    } catch (e: UsageException) {
        System.err.println("kirc: ${e.message}\nRun 'kirc --help' for usage.")
        2
    } catch (e: KircException) {
        System.err.println("kirc: ${e.message}")
        1
    } catch (e: IOException) {
        System.err.println("kirc: I/O error: ${e.message}")
        1
    } catch (e: IllegalArgumentException) {
        // values kirc rejects that the argument parsing did not check itself
        System.err.println("kirc: ${e.message}\nRun 'kirc --help' for usage.")
        2
    } catch (_: InterruptedException) {
        System.err.println("kirc: interrupted")
        130
    }
    exitProcess(code)
}

private const val USAGE = """
    |Usage: kirc <command> [options]
    |
    |Commands:
    |  resolve <reference> [--platform <p> | --all]   show digest, platform, config and layers
    |  pull <reference> <layout-dir> [--platform <p> | --all-platforms]
    |                                                  pull into an OCI image layout directory
    |  push <archive-or-layout> <reference> [--zstd]   push an image archive or OCI layout
    |  export <reference>... -o <file> [--format docker25|oci|legacy] [--compression none|gzip|zstd]
    |         [--platform <p> | --all-platforms]       export to an image archive (compression from the extension)
    |  import <archive> [<reference>] [--zstd]         push an archive under its saved name or <reference>
    |  copy <source> <destination> [--platform <p> | --all-platforms]
    |                                                  copy between repositories or registries
    |  tags <repository>                               list the tags of a repository, e.g. docker.io/library/alpine
    |  login <registry> <repository>                  check the Docker config credentials of a registry by
    |                                                  listing the tags of <repository> (the catalog is no
    |                                                  credential check: Docker Hub, GHCR, ECR deny it)
    |  version                                         print the kirc version
    |
    |Options:
    |  --platform <os/arch[/variant]>   a single platform (default: this machine's)
    |  --all-platforms                  all platforms of an index
    |  --zstd                           compress uncompressed archive layers with zstd instead of gzip
    |  -q, --quiet                      no progress output
    |  -h, --help                       this help
""".trimMargin()

private class UsageException(message: String) : Exception(message)

/** The parsed command line: positional arguments and options (`--name value` or flags). */
private class Arguments(arguments: List<String>) {
    val positional = ArrayList<String>()
    private val options = HashMap<String, String>()
    private val flags = HashSet<String>()

    init {
        val iterator = arguments.iterator()
        while (iterator.hasNext()) {
            when (val argument = iterator.next()) {
                "--platform", "--format", "--compression", "-o", "--output" -> {
                    if (!iterator.hasNext()) throw UsageException("$argument needs a value")
                    options[if (argument == "--output") "-o" else argument] = iterator.next()
                }

                "--all", "--all-platforms", "--zstd", "-q", "--quiet", "-h", "--help" -> flags += argument

                else -> if (argument.startsWith("-") &&
                    argument.length > 1
                ) {
                    throw UsageException("unknown option $argument")
                } else {
                    positional += argument
                }
            }
        }
    }

    fun option(name: String): String? = options[name]

    fun flag(vararg names: String): Boolean = names.any { it in flags }

    fun positional(index: Int, name: String): String = positional.getOrNull(index) ?: throw UsageException("missing $name")

    fun platforms(): PlatformFilter? = when {
        flag("--all-platforms", "--all") && option("--platform") != null -> throw UsageException(
            "--platform and --all-platforms exclude each other",
        )

        flag("--all-platforms", "--all") -> PlatformFilter.all()

        else -> option("--platform")?.let { PlatformFilter.single(platform(it)) }
    }

    fun expect(count: IntRange) {
        if (positional.size - 1 !in count) throw UsageException("wrong number of arguments for ${positional.first()}")
    }
}

/**
 * kirc logs through SLF4J (`de.cmdjulian.kirc.http` at DEBUG, `de.cmdjulian.kirc.docker` at WARN); the CLI uses
 * slf4j-simple, which writes to stderr. Warnings only (`WARN de.cmdjulian.kirc.docker - …`), unless the system
 * property `org.slf4j.simpleLogger.defaultLogLevel` says otherwise (`JAVA_OPTS` of the JVM build).
 */
private fun configureLogging() {
    mapOf(
        "org.slf4j.simpleLogger.defaultLogLevel" to "warn",
        "org.slf4j.simpleLogger.showThreadName" to "false",
    ).forEach { [key, value] -> if (System.getProperty(key) == null) System.setProperty(key, value) }
}

private fun platform(value: String): Platform = Platform.parseOrNull(value) ?: throw UsageException("invalid platform $value")

private fun reference(value: String): ImageReference =
    ImageReference.parseOrNull(value) ?: throw UsageException("invalid image reference $value")

private fun run(argumentList: List<String>): Int {
    val arguments = Arguments(argumentList)
    if (arguments.flag("-h", "--help") || arguments.positional.isEmpty() || arguments.positional.first() == "help") {
        println(USAGE)
        return 0
    }
    val command = arguments.positional.first()
    if (command == "version") {
        println("kirc ${KircVersion.VERSION}")
        return 0
    }
    val progress: Progress = if (arguments.flag("-q", "--quiet")) null else { event -> printProgress(event) }
    return SuspendingRegistryClient { credentials { dockerConfig() } }.use { client ->
        runBlocking {
            when (command) {
                "resolve" -> resolve(client, arguments)
                "pull" -> pull(client, arguments, progress)
                "push" -> push(client, arguments, progress)
                "import" -> import(client, arguments, progress)
                "export" -> export(client, arguments, progress)
                "copy" -> copy(client, arguments, progress)
                "tags" -> tags(client, arguments)
                "login" -> login(client, arguments)
                else -> throw UsageException("unknown command $command")
            }
        }
    }
}

private suspend fun resolve(client: SuspendingRegistryClient, arguments: Arguments): Int {
    arguments.expect(1..1)
    val reference = reference(arguments.positional(1, "reference"))
    val platform = arguments.option("--platform")
    val images = when {
        arguments.platforms() == PlatformFilter.all() -> client.images().resolveAll(reference)
        platform != null -> listOf(client.images().resolve(reference, platform(platform)))
        else -> listOf(client.images().resolve(reference))
    }
    println("reference: $reference")
    images.forEachIndexed { i, image ->
        if (i > 0) println()
        print(image)
    }
    return 0
}

private fun print(image: ResolvedImage) {
    val manifest = image.imageManifest
    println("digest:    ${image.digest}")
    image.indexDigest?.let { println("index:     $it") }
    println("manifest:  ${image.manifestDigest} (${image.manifest.mediaType})")
    println("platform:  ${image.platform.format()}")
    println("config:    ${image.config.digest}")
    println("layers:    ${manifest.layers.size} (${manifest.layers.sumOf { it.size }} bytes)")
}

/** The progress output: `null` for none (`--quiet`). */
private typealias Progress = (suspend (ProgressEvent) -> Unit)?

private suspend fun pull(client: SuspendingRegistryClient, arguments: Arguments, progress: Progress): Int {
    arguments.expect(2..2)
    val reference = reference(arguments.positional(1, "reference"))
    val target = Path.of(arguments.positional(2, "layout directory"))
    report("pulled", client.images().pull(reference, target, platforms = arguments.platforms(), progress = progress))
    return 0
}

private fun layerCompression(arguments: Arguments): Compression = if (arguments.flag("--zstd")) Compression.ZSTD else Compression.GZIP

private suspend fun push(client: SuspendingRegistryClient, arguments: Arguments, progress: Progress): Int {
    arguments.expect(2..2)
    val source = existing(arguments.positional(1, "archive or layout"))
    val reference = reference(arguments.positional(2, "reference"))
    report("pushed", client.images().push(reference, source, layerCompression = layerCompression(arguments), progress = progress))
    return 0
}

private suspend fun import(client: SuspendingRegistryClient, arguments: Arguments, progress: Progress): Int {
    arguments.expect(1..2)
    val path = existing(arguments.positional(1, "archive"))
    SuspendingImageArchive.open(path).use { archive ->
        System.err.println(
            "archive: ${archive.format}, ${archive.compression}, images ${archive.repoTags().ifEmpty { listOf("(unnamed)") }}",
        )
        // verifies the layers against the config's diff ids before anything is pushed
        archive.verify()
    }
    val compression = layerCompression(arguments)
    val result = arguments.positional.getOrNull(2)
        ?.let { client.images().push(reference(it), path, layerCompression = compression, progress = progress) }
        ?: client.images().push(path, layerCompression = compression, progress = progress)
    report("imported", result)
    return 0
}

private suspend fun export(client: SuspendingRegistryClient, arguments: Arguments, progress: Progress): Int {
    val output = Path.of(arguments.option("-o") ?: throw UsageException("export needs -o <file>"))
    val references = arguments.positional.drop(1).map(::reference).ifEmpty { throw UsageException("missing reference") }
    val name = output.fileName.toString()
    val compression = when (val value = arguments.option("--compression")) {
        null -> when {
            name.endsWith(".gz") || name.endsWith(".tgz") -> Compression.GZIP
            name.endsWith(".zst") || name.endsWith(".zstd") -> Compression.ZSTD
            else -> Compression.NONE
        }

        else -> Compression.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }
            ?: throw UsageException("unknown compression $value")
    }
    val format = when (val value = arguments.option("--format")?.lowercase()) {
        null, "docker25", "docker" -> ArchiveFormat.DOCKER_25
        "oci" -> ArchiveFormat.OCI
        "legacy" -> ArchiveFormat.LEGACY
        else -> throw UsageException("unknown format $value")
    }
    client.images().export(
        references,
        output,
        format = format,
        compression = compression,
        platforms = arguments.platforms(),
        progress = progress,
    )
        .forEach { report("exported", it) }
    val size = withContext(Dispatchers.IO) { Files.size(output) }
    System.err.println("wrote $output ($format, $compression, $size bytes)")
    return 0
}

private suspend fun copy(client: SuspendingRegistryClient, arguments: Arguments, progress: Progress): Int {
    arguments.expect(2..2)
    val source = reference(arguments.positional(1, "source"))
    val destination = reference(arguments.positional(2, "destination"))
    report("copied", client.images().copy(source, destination, platforms = arguments.platforms(), progress = progress))
    return 0
}

private suspend fun tags(client: SuspendingRegistryClient, arguments: Arguments): Int {
    arguments.expect(1..1)
    // a repository is a reference without tag: parse one and drop the default tag
    val repository = reference(arguments.positional(1, "repository")).repositoryRef
    client.tags(repository).forEach(::println)
    return 0
}

/**
 * Like `docker login` with stored credentials: the registry must accept them for a repository scoped request (listing
 * the tags of the repository). The catalog would be no check: many registries deny it even for valid credentials.
 */
private suspend fun login(client: SuspendingRegistryClient, arguments: Arguments): Int {
    arguments.expect(2..2)
    val registry = runCatching { Registry(arguments.positional(1, "registry")) }
        .getOrElse { throw UsageException("invalid registry ${arguments.positional[1]}") }
    val repository = runCatching { RepositoryRef(registry, Repository(arguments.positional(2, "repository"))) }
        .getOrElse { throw UsageException("invalid repository ${arguments.positional[2]}") }
    val ping = client.ping(registry)
    if (!ping.requiresAuthentication) {
        println("${registry.value} does not require authentication")
        return 0
    }
    try {
        client.tags(repository)
    } catch (_: NotFoundException) {
        // authenticated, the repository does not exist (yet)
    } catch (e: UnauthorizedException) {
        System.err.println("kirc: login to ${registry.value} failed: ${e.message}")
        return 1
    } catch (e: DeniedException) {
        System.err.println("kirc: login to ${registry.value} failed, access to $repository denied: ${e.message}")
        return 1
    }
    println("Login Succeeded (${ping.authSchemes.joinToString()} at ${ping.endpoint})")
    return 0
}

private fun existing(path: String): Path = Path.of(path).also { if (!Files.exists(it)) throw UsageException("$path does not exist") }

private fun report(action: String, result: TransferResult) {
    println("$action ${result.reference}@${result.digest}")
    System.err.println("  ${result.manifests.size} manifests, ${result.blobs.size} blobs, ${result.transferredBytes} bytes transferred")
}

/**
 * Prints one line per finished blob to stderr (stdout carries the results). Called in the command's coroutine, one
 * event at a time.
 */
private fun printProgress(event: ProgressEvent) {
    val digest = event.descriptor.digest.hex.take(12)
    when (event.kind) {
        ProgressEvent.Kind.COMPLETED -> System.err.println("  $digest: done (${event.bytes} bytes)")
        ProgressEvent.Kind.EXISTED -> System.err.println("  $digest: exists")
        ProgressEvent.Kind.MOUNTED -> System.err.println("  $digest: mounted")
        else -> Unit
    }
}
