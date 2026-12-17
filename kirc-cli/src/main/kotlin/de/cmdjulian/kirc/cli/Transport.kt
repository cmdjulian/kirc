package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.InvalidReferenceException
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.OperationFailedException
import de.cmdjulian.kirc.cli.service.StdioPolicy
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import java.io.BufferedInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/** Target location parsed from a transport string (`docker://`, `oci:`, `dir:`, `archive:`, `docker-archive:`, `oci-archive:`, `docker-daemon:`, or unprefixed path/registry reference). */
internal sealed interface ImageLocation {
    data class RegistryRefLoc(val reference: ImageReference) : ImageLocation

    /**
     * An OCI layout directory, `oci:path[:name]`. The name is a [tag] (`v1`) or a full [reference]
     * (`ghcr.io/org/app:v1`, [tag] is then its tag); a full name picks one of several images that share a tag.
     */
    data class OciDir(val path: Path, val tag: Tag?, val reference: ImageReference? = null) : ImageLocation {
        /** The name that selects the image of a source layout: the full [reference] if given, else the [tag]. */
        val selector: String? get() = reference?.toString() ?: tag?.value
    }

    data class DirLoc(val path: Path) : ImageLocation

    data class Archive(val path: Path, val tag: String?, val format: ArchiveFormat? = null) : ImageLocation

    data class DockerDaemonLoc(val reference: ImageReference) : ImageLocation
}

/** Repository location for `list-tags` / `sync`. */
internal sealed interface RepositoryLocation {
    data class RegistryRepo(val repository: RepositoryRef) : RepositoryLocation

    data class OciDirRepo(val path: Path) : RepositoryLocation
}

internal fun parseImageLocation(raw: String, isDestination: Boolean = false): ImageLocation =
    parseImageLocationUnchecked(raw, isDestination).also {
        if (isDestination) {
            rejectUnsupportedCompression(it)
            rejectDaemonDigest(it, raw)
        }
    }

/**
 * The daemon names a loaded image only by its tags (`RepoTags`), so a digest in a `docker-daemon:` destination would
 * load an untagged image that the given name cannot find; like skopeo, it is rejected.
 */
private fun rejectDaemonDigest(location: ImageLocation, raw: String) {
    if (location is ImageLocation.DockerDaemonLoc && location.reference.digest != null) {
        throw InvalidRequestException("a docker-daemon: destination must be name[:tag], not a digest: $raw")
    }
}

private fun parseImageLocationUnchecked(raw: String, isDestination: Boolean): ImageLocation = when {
    raw.startsWith("docker://") -> ImageLocation.RegistryRefLoc(parseRef(raw.removePrefix("docker://")))

    raw.startsWith("docker-daemon:") -> ImageLocation.DockerDaemonLoc(parseRef(raw.removePrefix("docker-daemon:")))

    raw.startsWith("oci:") -> {
        val (path, name) = splitPathAndTag(raw.removePrefix("oci:"))
        parseOciName(Path.of(path), name)
    }

    raw.startsWith("dir:") -> {
        val path = raw.removePrefix("dir:")
        if (path.isEmpty()) throw InvalidRequestException("missing path after dir:")
        ImageLocation.DirLoc(Path.of(path))
    }

    raw.startsWith("archive:") -> parseArchive(raw.removePrefix("archive:"), format = null)

    raw.startsWith("docker-archive:") -> parseArchive(raw.removePrefix("docker-archive:"), ArchiveFormat.DOCKER_25)

    raw.startsWith("oci-archive:") -> parseArchive(raw.removePrefix("oci-archive:"), ArchiveFormat.OCI)

    else -> detectUnprefixedLocation(raw, isDestination)
}

/**
 * `archive:`, or its skopeo spellings `docker-archive:` / `oci-archive:`, which also fix the [format] written to a
 * destination archive.
 */
private fun parseArchive(rest: String, format: ArchiveFormat?): ImageLocation.Archive {
    val (path, tag) = splitPathAndTag(rest)
    return ImageLocation.Archive(Path.of(path), tag, format)
}

private val TRANSPORT_TYPOS: Map<String, String> = mapOf(
    "archieve" to "archive",
    "archiv" to "archive",
    "docker-deamon" to "docker-daemon",
    "docker-daemond" to "docker-daemon",
    "dockr" to "docker",
)

/** The names of image archives; [CopyCommand] picks the compression of a destination by the same suffixes. */
private val ARCHIVE_EXTENSIONS =
    listOf(".tar", ".tar.gz", ".tgz", ".tar.zst", ".tar.zstd", ".tzst", ".tar.bz2", ".tbz2", ".tbz", ".tar.xz", ".txz")

private val BZIP2_EXTENSIONS = listOf(".bz2", ".tbz2", ".tbz")

private val XZ_EXTENSIONS = listOf(".xz", ".txz")

/**
 * kirc can only write uncompressed, gzip or zstd archives. A destination named like a bzip2 or xz archive would
 * otherwise be written as a plain tar under a misleading name, so it is rejected up front.
 */
private fun rejectUnsupportedCompression(location: ImageLocation) {
    val path = (location as? ImageLocation.Archive)?.path ?: return
    val lower = path.toString().lowercase()
    val compression = when {
        BZIP2_EXTENSIONS.any { lower.endsWith(it) } -> "bzip2"
        XZ_EXTENSIONS.any { lower.endsWith(it) } -> "xz"
        else -> return
    }
    throw InvalidRequestException("$compression is not supported for archive destination $path, use .tar, .tar.gz or .tar.zst")
}

/** The magic bytes of an xz stream. */
private val XZ_MAGIC = byteArrayOf(0xfd.toByte(), '7'.code.toByte(), 'z'.code.toByte(), 'X'.code.toByte(), 'Z'.code.toByte(), 0)

/** `BZh`, the block size `1`-`9`, and the magic of the first block (the BCD digits of pi). */
private val BZIP2_BLOCK_MAGIC = byteArrayOf(0x31, 0x41, 0x59, 0x26, 0x53, 0x59)

private const val ARCHIVE_MAGIC_SIZE = 10

private fun unsupportedCompression(head: ByteArray): String? = when {
    head.size >= XZ_MAGIC.size && head.copyOf(XZ_MAGIC.size).contentEquals(XZ_MAGIC) -> "xz"

    head.size >= ARCHIVE_MAGIC_SIZE && head[0] == 'B'.code.toByte() && head[1] == 'Z'.code.toByte() &&
        head[2] == 'h'.code.toByte() && head[3] in '1'.code.toByte()..'9'.code.toByte() &&
        head.copyOfRange(4, ARCHIVE_MAGIC_SIZE).contentEquals(BZIP2_BLOCK_MAGIC) -> "bzip2"

    else -> null
}

/**
 * Throws when [head], the first bytes of the archive [path], is the start of an xz or bzip2 stream: kirc reads only
 * uncompressed, gzip and zstd archives, and would otherwise report such an archive as a corrupt tar.
 */
internal fun rejectUnsupportedArchiveCompression(path: Path, head: ByteArray) {
    val compression = unsupportedCompression(head) ?: return
    throw OperationFailedException(
        "cannot read archive $path: $compression compressed archives are not supported, decompress it first " +
            "or recompress it with gzip or zstd",
    )
}

/** [path] after [rejectUnsupportedArchiveCompression] checked its first bytes. */
internal fun checkedArchiveFile(path: Path): Path {
    if (Files.isRegularFile(path)) {
        rejectUnsupportedArchiveCompression(path, Files.newInputStream(path).use { it.readNBytes(ARCHIVE_MAGIC_SIZE) })
    }
    return path
}

/** [input], the archive [path] read once, after [rejectUnsupportedArchiveCompression] checked its first bytes. */
internal fun checkedArchiveStream(path: Path, input: InputStream): InputStream {
    val buffered = BufferedInputStream(input)
    buffered.mark(ARCHIVE_MAGIC_SIZE)
    val head = buffered.readNBytes(ARCHIVE_MAGIC_SIZE)
    buffered.reset()
    rejectUnsupportedArchiveCompression(path, head)
    return buffered
}

/** Windows drive prefix such as `C:\` or `D:/`; never valid in an image reference because of the separator after the colon. */
private val WINDOWS_DRIVE_PREFIX = Regex("^[A-Za-z]:[\\\\/]")

private val RELATIVE_PATH_PREFIXES = listOf("./", "../", ".\\", "..\\")

/**
 * Returns `true` when [raw] is syntactically a local filesystem path regardless of the host OS: a POSIX absolute
 * path, a Windows drive path (`C:\out`, `C:/out`), a relative `./` / `.\` / `../` / `..\` path, or anything the
 * current platform considers absolute (e.g. UNC paths on Windows).
 */
private fun looksLikeLocalPath(raw: String, candidate: Path?): Boolean = raw.startsWith("/") ||
    WINDOWS_DRIVE_PREFIX.containsMatchIn(raw) ||
    RELATIVE_PATH_PREFIXES.any { raw.startsWith(it) } ||
    candidate?.isAbsolute == true

/**
 * Resolves an unprefixed location. Only arguments with explicit path syntax ([looksLikeLocalPath], e.g. `./`, `../`,
 * `/`, `C:\`, or an archive extension such as `.tar`) are treated as local paths; every other value is a registry reference, even when a
 * same-named file or directory exists in the working directory (e.g. `node`, `app`, `busybox`).
 *
 * As a destination, an existing directory is only reused when it is empty or already holds an `oci-layout`, and
 * an existing regular file is only overwritten when it carries an archive extension; anything else is rejected
 * so user data is never clobbered by accident.
 */
private fun detectUnprefixedLocation(raw: String, isDestination: Boolean): ImageLocation {
    if (raw == "-") return ImageLocation.Archive(Path.of("-"), null)

    val colonIdx = raw.indexOf(':')
    if (colonIdx > 0) {
        val scheme = raw.substring(0, colonIdx)
        val suggestion = TRANSPORT_TYPOS[scheme]
        if (suggestion != null) {
            throw InvalidRequestException("unknown transport '$scheme:' (did you mean '$suggestion:'?)")
        }
    }

    val lower = raw.lowercase()
    // Ignore a Windows drive prefix so `C:\out\a.tar` is not mistaken for `host:port/...`.
    val withoutDrive = lower.replaceFirst(WINDOWS_DRIVE_PREFIX, "")
    val hasArchiveExt = ':' !in withoutDrive && ARCHIVE_EXTENSIONS.any { lower.endsWith(it) }
    val parsedPath = runCatching { Path.of(raw) }.getOrNull()
    val looksLikeDirPath = looksLikeLocalPath(raw, parsedPath)
    if (!hasArchiveExt && !looksLikeDirPath) {
        return ImageLocation.RegistryRefLoc(parseRef(raw))
    }

    val candidate = parsedPath ?: throw InvalidRequestException("invalid local path: $raw")

    if (Files.isRegularFile(candidate)) {
        if (!isDestination) return ImageLocation.Archive(candidate, null)
        if (hasArchiveExt) return ImageLocation.Archive(candidate, null)
        throw InvalidRequestException(
            "refusing to overwrite existing file $raw (use archive:$raw to replace it)",
        )
    }
    if (Files.isDirectory(candidate)) {
        if (Files.isRegularFile(candidate.resolve("oci-layout"))) {
            return ImageLocation.OciDir(candidate, null)
        }
        if (Files.isRegularFile(candidate.resolve("manifest.json"))) {
            return ImageLocation.DirLoc(candidate)
        }
        if (isDestination && isEmptyDirectory(candidate)) {
            return ImageLocation.OciDir(candidate, null)
        }
        if (isDestination) {
            throw InvalidRequestException(
                "refusing to write into existing directory $raw without an oci-layout (use oci:$raw or dir:$raw explicitly)",
            )
        }
        throw InvalidRequestException("$raw is neither an OCI layout nor a dir: image (use oci: or dir: explicitly)")
    }

    // a pipe or device, e.g. `kirc dive <(docker save alpine)` or `kirc copy img >(gzip > x.tar.gz)`: read or written
    // once, like `-`
    if (isOnePassPath(candidate)) return ImageLocation.Archive(candidate, null)

    if (isDestination) {
        return if (hasArchiveExt) {
            ImageLocation.Archive(candidate, null)
        } else {
            ImageLocation.OciDir(candidate, null)
        }
    }
    // a path that is not there is no usage error: the command line was fine, the file is missing (exit 1)
    throw OperationFailedException("local archive or path not found: $raw\nhint: use docker://$raw if you meant a registry reference")
}

/**
 * Whether writing to [path] writes to this process's stdout: `-`, or a path such as `/dev/stdout` or `/dev/fd/1` that is
 * the same file as stdout.
 */
internal fun writesToStdout(path: Path): Boolean = path == STDIN_STDOUT_PATH ||
    runCatching { Files.exists(path) && Files.isSameFile(path, DEV_STDOUT) }.getOrDefault(false)

private val DEV_STDOUT: Path = Path.of("/dev/stdout")

private fun isEmptyDirectory(dir: Path): Boolean = Files.list(dir).use { !it.findAny().isPresent }

internal fun parseRepositoryLocation(raw: String): RepositoryLocation = when {
    raw.startsWith("docker://") -> RepositoryLocation.RegistryRepo(parseRepo(raw.removePrefix("docker://")))
    raw.startsWith("oci:") -> RepositoryLocation.OciDirRepo(Path.of(raw.removePrefix("oci:")))
    else -> RepositoryLocation.RegistryRepo(parseRepo(raw))
}

internal fun parseRef(value: String): ImageReference =
    ImageReference.parseOrNull(value) ?: throw InvalidRequestException("invalid image reference: $value")

@Suppress("SwallowedException")
internal fun parseRepo(value: String): RepositoryRef = try {
    RepositoryRef.parse(value)
} catch (e: InvalidReferenceException) {
    throw InvalidRequestException("invalid repository reference: $value (${e.message})")
}

/**
 * The `oci:` location [path] named [name]: a tag (`v1`), or else a full reference with a tag (`ghcr.io/org/app:v1`),
 * the name kirc records in `io.containerd.image.name`.
 */
@Suppress("SwallowedException")
private fun parseOciName(path: Path, name: String?): ImageLocation.OciDir {
    if (name == null) return ImageLocation.OciDir(path, null)
    val tagError = try {
        return ImageLocation.OciDir(path, Tag(name))
    } catch (e: IllegalArgumentException) {
        e.message
    }
    val reference = ImageReference.parseOrNull(name)?.takeIf { it.tag != null && it.digest == null }
        ?: throw InvalidRequestException(
            "invalid tag $name: $tagError (or name the image by a full reference with a tag, e.g. ghcr.io/org/app:v1)",
        )
    return ImageLocation.OciDir(path, reference.tag, reference)
}

private fun splitPathAndTag(rest: String): Pair<String, String?> {
    if (rest.isEmpty()) throw InvalidRequestException("missing path after transport prefix")
    // the colon of a Windows drive (`C:\out`) belongs to the path, the tag separator comes after it
    val pathStart = if (WINDOWS_DRIVE_PREFIX.containsMatchIn(rest)) 2 else 0
    val colon = rest.indexOf(':', pathStart)
    return if (colon == -1) {
        rest to null
    } else {
        val path = rest.substring(0, colon)
        val tag = rest.substring(colon + 1).ifEmpty { null }
        if (path.isEmpty()) throw InvalidRequestException("missing path before ':' in $rest")
        path to tag
    }
}

/**
 * Whether [path] can be read only once, from start to end: `-` (stdin), or an existing pipe or device such as the
 * `/dev/fd/63` of a process substitution `<(docker save alpine)`. Such archives are spooled by the stream overloads.
 */
internal fun isOnePassPath(path: Path): Boolean = path == STDIN_STDOUT_PATH ||
    (Files.exists(path) && !Files.isRegularFile(path) && !Files.isDirectory(path))

/**
 * Opens the archive [path] with [fromFile], or with [fromStream] when it can be read only once ([isOnePassPath]). The
 * stream overloads read their input to the end before returning, so a pipe opened here is closed afterwards (stdin is
 * left open). Stdin and pipes are read through [readingInterruptibly], so interrupting the thread (a cancelled command)
 * ends even a read that waits for a stalled producer, and the command deletes its spool file at once.
 */
internal inline fun <T> openArchive(path: Path, fromStream: (InputStream) -> T, fromFile: (Path) -> T): T {
    StdioPolicy.checkReadable(path)
    return when {
        path == STDIN_STDOUT_PATH -> readingInterruptibly(System.`in`, closeSource = false).use {
            fromStream(checkedArchiveStream(path, it))
        }

        isOnePassPath(path) -> readingInterruptibly(Files.newInputStream(path), closeSource = true).use {
            fromStream(checkedArchiveStream(path, it))
        }

        else -> fromFile(checkedArchiveFile(path))
    }
}
