package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.InvalidReferenceException
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag
import java.nio.file.Files
import java.nio.file.Path

/** Target location parsed from a Skopeo-style transport string (`docker://`, `oci:`, `oci-archive:`, `docker-archive:`, `docker-daemon:`, or unprefixed registry reference). */
internal sealed interface ImageLocation {
    data class RegistryRefLoc(val reference: ImageReference) : ImageLocation

    data class OciDir(val path: Path, val tag: Tag?) : ImageLocation

    data class DirLoc(val path: Path) : ImageLocation

    data class OciArchive(val path: Path, val tag: String?) : ImageLocation

    data class DockerArchive(val path: Path, val tag: String?) : ImageLocation

    data class DockerDaemonLoc(val reference: ImageReference) : ImageLocation
}

/** Repository location for `list-tags` / `sync`. */
internal sealed interface RepositoryLocation {
    data class RegistryRepo(val repository: RepositoryRef) : RepositoryLocation

    data class OciDirRepo(val path: Path) : RepositoryLocation
}

internal fun parseImageLocation(raw: String, isDestination: Boolean = false): ImageLocation = when {
    raw.startsWith("docker://") -> ImageLocation.RegistryRefLoc(parseRef(raw.removePrefix("docker://")))

    raw.startsWith("docker-daemon:") -> ImageLocation.DockerDaemonLoc(parseRef(raw.removePrefix("docker-daemon:")))

    raw.startsWith("oci:") -> {
        val (path, tag) = splitPathAndTag(raw.removePrefix("oci:"))
        ImageLocation.OciDir(Path.of(path), tag?.let { parseTag(it) })
    }

    raw.startsWith("dir:") -> {
        val path = raw.removePrefix("dir:")
        if (path.isEmpty()) throw UsageError("missing path after dir:")
        ImageLocation.DirLoc(Path.of(path))
    }

    raw.startsWith("oci-archive:") -> {
        val (path, tag) = splitPathAndTag(raw.removePrefix("oci-archive:"))
        ImageLocation.OciArchive(Path.of(path), tag)
    }

    raw.startsWith("docker-archive:") -> {
        val (path, tag) = splitPathAndTag(raw.removePrefix("docker-archive:"))
        ImageLocation.DockerArchive(Path.of(path), tag)
    }

    else -> detectUnprefixedLocation(raw, isDestination)
}

private val TRANSPORT_TYPOS: Map<String, String> = mapOf(
    "docker-archieve" to "docker-archive",
    "docker-archiv" to "docker-archive",
    "oci-archieve" to "oci-archive",
    "oci-archiv" to "oci-archive",
    "docker-deamon" to "docker-daemon",
    "docker-daemond" to "docker-daemon",
    "dockr" to "docker",
)

private val ARCHIVE_EXTENSIONS = listOf(".tar", ".tar.gz", ".tgz", ".tar.zst", ".tar.bz2")

private fun detectUnprefixedLocation(raw: String, isDestination: Boolean): ImageLocation {
    val colonIdx = raw.indexOf(':')
    if (colonIdx > 0) {
        val scheme = raw.substring(0, colonIdx)
        val suggestion = TRANSPORT_TYPOS[scheme]
        if (suggestion != null) {
            throw UsageError("unknown transport '$scheme:' (did you mean '$suggestion:'?)")
        }
    }

    val candidate = runCatching { Path.of(raw) }.getOrNull()
    val lower = raw.lowercase()
    val hasArchiveExt = colonIdx == -1 && ARCHIVE_EXTENSIONS.any { lower.endsWith(it) }

    if (candidate != null) {
        if (Files.isRegularFile(candidate)) {
            return if (isDestination) {
                ImageLocation.DockerArchive(candidate, null)
            } else {
                ImageLocation.OciArchive(candidate, null)
            }
        }
        if (Files.isDirectory(candidate)) {
            if (Files.isRegularFile(candidate.resolve("oci-layout"))) {
                return ImageLocation.OciDir(candidate, null)
            }
            if (Files.isRegularFile(candidate.resolve("manifest.json"))) {
                return ImageLocation.DirLoc(candidate)
            }
            if (isDestination) {
                return ImageLocation.OciDir(candidate, null)
            }
        }
    }

    val looksLikeDirPath = colonIdx == -1 && (raw.startsWith("./") || raw.startsWith("../") || raw.startsWith("/"))
    if (isDestination) {
        if (hasArchiveExt) {
            return ImageLocation.DockerArchive(Path.of(raw), null)
        }
        if (looksLikeDirPath) {
            return ImageLocation.OciDir(Path.of(raw), null)
        }
    } else if (hasArchiveExt || looksLikeDirPath) {
        throw UsageError("local archive or path not found: $raw (use docker:// if you meant a registry reference)")
    }

    return ImageLocation.RegistryRefLoc(parseRef(raw))
}

internal fun parseRepositoryLocation(raw: String): RepositoryLocation = when {
    raw.startsWith("docker://") -> RepositoryLocation.RegistryRepo(parseRepo(raw.removePrefix("docker://")))
    raw.startsWith("oci:") -> RepositoryLocation.OciDirRepo(Path.of(raw.removePrefix("oci:")))
    else -> RepositoryLocation.RegistryRepo(parseRepo(raw))
}

internal fun parseRef(value: String): ImageReference =
    ImageReference.parseOrNull(value) ?: throw UsageError("invalid image reference: $value")

internal fun parseRepo(value: String): RepositoryRef = try {
    RepositoryRef.parse(value)
} catch (e: InvalidReferenceException) {
    throw UsageError("invalid repository reference: $value (${e.message})")
}

private fun parseTag(value: String): Tag = try {
    Tag(value)
} catch (e: IllegalArgumentException) {
    throw UsageError("invalid tag $value: ${e.message}")
}

private fun splitPathAndTag(rest: String): Pair<String, String?> {
    if (rest.isEmpty()) throw UsageError("missing path after transport prefix")
    val colon = rest.indexOf(':')
    return if (colon == -1) {
        rest to null
    } else {
        val path = rest.substring(0, colon)
        val tag = rest.substring(colon + 1).ifEmpty { null }
        if (path.isEmpty()) throw UsageError("missing path before ':' in $rest")
        path to tag
    }
}
