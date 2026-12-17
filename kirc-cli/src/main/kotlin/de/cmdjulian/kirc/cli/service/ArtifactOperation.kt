package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.classifyAttestation
import de.cmdjulian.kirc.cli.displayLocation
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.predicateName
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.cli.sanitizeForTerminal
import de.cmdjulian.kirc.cli.supplychain.imagefs.EntryKind
import de.cmdjulian.kirc.cli.supplychain.imagefs.LayerEntry
import de.cmdjulian.kirc.cli.supplychain.imagefs.LayerSource
import de.cmdjulian.kirc.cli.supplychain.imagefs.isText
import de.cmdjulian.kirc.cli.supplychain.imagefs.scanLayer
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Tag
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** The most config fields `artifact show` lists. */
private const val MAX_CONFIG_FIELDS = 40

/** Config values longer than this are shortened. */
private const val MAX_CONFIG_VALUE = 160

/** Configs larger than this are not summarized. */
private const val MAX_CONFIG_BYTES = 1 shl 20

/** How deep a config value is kept as JSON before the rest is one shortened string. */
private const val MAX_CONFIG_DEPTH = 6

private val artifactJson = Json { ignoreUnknownKeys = true }

/** Lists what is attached to [image] for [platform]. */
internal data class ArtifactListRequest(val image: String, val platform: String? = null, val access: RegistryAccess = RegistryAccess())

/**
 * One thing attached to an image: its [kind] (an [ArtifactKind] id), [type] (the predicate or artifact type, readable),
 * [origin] (`buildkit`, `referrer`, `cosign-tag` or `config`), the [reference] to pass to `artifact show`/`cat`
 * (registry images), the artifact manifest's [digest], the bytes of its content and the image digest it is about.
 */
@Serializable
internal data class ArtifactEntry(
    val kind: String,
    val type: String,
    val origin: String,
    val reference: String? = null,
    val digest: String? = null,
    val size: Long? = null,
    val subject: String? = null,
)

/** The result of `artifact list`: the image, its selected platform and manifest, what is attached, and lookup notes. */
@Serializable
internal data class ArtifactListOutput(
    val image: String,
    val platform: String,
    val digest: String,
    /** The repository of a registry image, what the entries' digests and tags belong to. */
    val repository: String? = null,
    val entries: List<ArtifactEntry>,
    val notes: List<String> = emptyList(),
)

/** Shows the artifact [reference] names (a tag or `repo@digest`, also from `artifact list`). */
internal data class ArtifactShowRequest(val reference: String, val access: RegistryAccess = RegistryAccess())

/** A file of an artifact: a layer with its title (if the artifact names one), media type, digest and size. */
@Serializable
internal data class ArtifactFile(
    val title: String? = null,
    val mediaType: String,
    val digest: String,
    val size: Long,
    /** The in-toto predicate type of an attestation layer. */
    val predicateType: String? = null,
) {
    /** How the file is named on the command line: its title, an attestation's kind (`sbom`), else the short digest. */
    val name: String
        get() = title
            ?: predicateType?.let { classifyAttestation(it, mediaType, null) }
            ?: digest.substringAfter(':').take(SHORT_DIGEST)
}

/** The result of `artifact show`: the manifest summarized, without reading a layer. */
@Serializable
internal data class ArtifactShowOutput(
    val reference: String,
    val digest: String,
    val mediaType: String,
    val kind: String,
    val kindLabel: String,
    val artifactType: String? = null,
    val configMediaType: String,
    val size: Long,
    val files: List<ArtifactFile>,
    /** The config's fields, flattened (`a.b`), for small JSON configs; arrays stay JSON arrays. */
    val config: Map<String, JsonElement> = emptyMap(),
    val annotations: Map<String, String> = emptyMap(),
    val subject: String? = null,
    /** The files inside a small tar layer (a Helm chart's `.tgz`), what `artifact cat` can read by path. */
    val archiveFiles: List<String> = emptyList(),
)

/**
 * Reads the file [file] (title, digest prefix, 1-based position, or a path inside a tar layer; default the only one) of
 * artifact [reference].
 */
internal data class ArtifactCatRequest(val reference: String, val file: String? = null, val access: RegistryAccess = RegistryAccess())

/** A file of an artifact read into memory: at most the requested bytes ([truncated] when there were more). */
internal class ArtifactFileContent(
    val file: ArtifactFile,
    val bytes: ByteArray,
    val truncated: Boolean,
    /** The path of the file read inside the tar layer [file], `null` when the layer itself was read. */
    val entry: String? = null,
    /** The size of [entry]. */
    val entrySize: Long? = null,
    /** The files inside the tar layer [file] when it was listed instead of read. */
    val entries: List<String>? = null,
) {
    /** Whether the bytes are UTF-8 text without NUL bytes. */
    val isText: Boolean get() = isText(bytes, truncated)
}

private const val SHORT_DIGEST = 12

/** An artifact manifest opened for reading its config and files. */
internal class OpenedArtifact(
    val name: String,
    val descriptor: Descriptor,
    val manifest: ImageManifest,
    private val content: ImageContent,
) : AutoCloseable {
    /** The layers as files. */
    val files: List<ArtifactFile> = manifest.layers.map { it.toFile() }

    /** A stream of blob [descriptor]. */
    fun openBlob(descriptor: Descriptor): InputStream = content.openBlob(descriptor)

    override fun close() = content.close()
}

/**
 * Opens the artifact [reference]. An image (or image index) is refused with a hint to `kirc inspect`; an index of
 * artifacts names its entries.
 */
internal suspend fun openArtifact(reference: String, access: RegistryAccess): OpenedArtifact {
    val content = openContent(reference, access)
    try {
        return runInterruptibly {
            val root = content.source.root()
            val bytes = content.source.manifest(root)
            if (MediaTypes.isIndex(root.mediaType)) {
                val entries = ImageIndex.parse(bytes).manifests
                if (entries.any { it.mediaType == BUILDKIT_CACHE_CONFIG }) {
                    throw OperationFailedException("$reference is a BuildKit cache index\nhint: kirc artifact cache $reference")
                }
                if (entries.any { it.annotations[REFERENCE_TYPE_ANNOTATION] == null && it.platform?.os != "unknown" }) {
                    throw OperationFailedException("$reference is an image, not an artifact\nhint: kirc inspect $reference")
                }
                throw OperationFailedException(
                    "$reference is an index, not an artifact" +
                        "\nhint: kirc inspect $reference shows an image; an artifact is one of its entries: " +
                        entries.joinToString(", ") { it.digest.toString().take(SHORT_DIGEST + "sha256:".length) },
                )
            }
            val manifest = ImageManifest.parse(bytes)
            if (nonImageError(manifest, reference) == null) {
                throw OperationFailedException("$reference is an image, not an artifact\nhint: kirc inspect $reference")
            }
            OpenedArtifact(displayLocation(reference), root, manifest, content)
        }
    } catch (e: Throwable) {
        content.close()
        throw e
    }
}

/** Summarizes the artifact of [request]: kind, files, config fields and annotations; reads the config only. */
internal suspend fun showArtifact(request: ArtifactShowRequest, progress: OperationProgress = OperationProgress.None): ArtifactShowOutput {
    progress.step("Resolving ${request.reference}")
    return openArtifact(request.reference, request.access).use { artifact -> runInterruptibly { showOf(artifact, progress) } }
}

private fun showOf(it: OpenedArtifact, progress: OperationProgress): ArtifactShowOutput {
    val manifest = it.manifest
    val layerKinds =
        it.files.mapNotNull { file ->
            file.predicateType?.let { type -> ArtifactKind.ofAttestation(classifyAttestation(type, null, null)) }
        }
            .distinct()
    val kind = if (layerKinds.size > 1) ArtifactKind.ATTESTATION else artifactKind(manifest)
    progress.step("Reading the config")
    return ArtifactShowOutput(
        reference = it.name,
        digest = it.descriptor.digest.toString(),
        mediaType = it.descriptor.mediaType,
        kind = kind.id,
        kindLabel = if (layerKinds.size > 1) "attestations: ${layerKinds.joinToString(", ") { k -> k.label }}" else kind.label,
        artifactType = manifest.artifactType,
        configMediaType = manifest.config.mediaType,
        size = manifest.layers.sumOf { layer -> layer.size },
        files = it.files,
        config = configFields(it, manifest.config),
        annotations = manifest.annotations,
        subject = manifest.subject?.digest?.toString(),
        archiveFiles = smallArchiveFiles(it, progress),
    )
}

/** The tar layers `artifact show` lists the files of: small ones, a Helm chart rather than an ORAS directory dump. */
private const val MAX_LISTED_ARCHIVE_BYTES = 4L shl 20

/** The files of the first small tar layer of [artifact], empty without one or when it cannot be read. */
private fun smallArchiveFiles(artifact: OpenedArtifact, progress: OperationProgress): List<String> {
    val index = artifact.files.indexOfFirst { it.isArchive && it.size <= MAX_LISTED_ARCHIVE_BYTES }
    if (index < 0) return emptyList()
    progress.step("Listing the files of ${artifact.files[index].name}")
    return try {
        archiveFiles(artifact, index).map(LayerEntry::path)
    } catch (_: IOException) {
        emptyList()
    } catch (_: KircException) {
        emptyList()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }
}

/**
 * Streams the file of [request] to [out]: a layer, or a file inside a tar layer (a Helm chart's `values.yaml`); returns
 * which layer it was and the path inside it.
 */
internal suspend fun catArtifact(
    request: ArtifactCatRequest,
    out: OutputStream,
    progress: OperationProgress = OperationProgress.None,
): ArtifactFile {
    progress.step("Resolving ${request.reference}")
    return openArtifact(request.reference, request.access).use { artifact ->
        val selection = runInterruptibly { selectFile(artifact, request.file) }
        val layer = artifact.manifest.layers[selection.index]
        progress.transfer("Reading")
        runInterruptibly {
            reportingRead(artifact.openBlob(layer), layer, progress, 1).use { raw ->
                if (selection.entry ==
                    null
                ) {
                    raw.transferTo(out)
                } else {
                    readEntry(raw, selection.entry) { _, content -> content.transferTo(out) }
                }
            }
        }
        out.flush()
        artifact.files[selection.index]
    }
}

/**
 * Reads the file of [request], at most [maxBytes] bytes: a layer, or a file inside a tar layer. With [listArchive] a
 * whole tar layer (a chart's `.tgz` asked for without a file) is not read as bytes: [ArtifactFileContent.entries] lists
 * its files instead.
 */
internal suspend fun readArtifactFile(
    request: ArtifactCatRequest,
    maxBytes: Int,
    progress: OperationProgress = OperationProgress.None,
    listArchive: Boolean = false,
): ArtifactFileContent {
    if (maxBytes !in 0..MAX_READ_BYTES) throw InvalidRequestException("maxBytes must be between 0 and $MAX_READ_BYTES")
    progress.step("Resolving ${request.reference}")
    return openArtifact(request.reference, request.access).use { artifact ->
        runInterruptibly {
            val selection = selectFile(artifact, request.file)
            val file = artifact.files[selection.index]
            val layer = artifact.manifest.layers[selection.index]
            progress.step("Reading ${file.name}")
            when {
                selection.entry != null -> artifact.openBlob(layer).use { raw ->
                    val (size, bytes) = readEntry(raw, selection.entry) { entry, content -> entry.size to content.readNBytes(maxBytes + 1) }
                    ArtifactFileContent(file, bytes.copyOf(minOf(bytes.size, maxBytes)), bytes.size > maxBytes, selection.entry, size)
                }

                else -> {
                    // a layer that only claims to be a tar (no files in it) comes as its bytes
                    val entries = if (listArchive && file.isArchive) archiveEntriesOrNull(artifact, selection.index) else null
                    if (entries != null) {
                        ArtifactFileContent(file, ByteArray(0), truncated = false, entries = entries)
                    } else {
                        val bytes = artifact.openBlob(layer).use { it.readNBytes(maxBytes + 1) }
                        ArtifactFileContent(file, bytes.copyOf(minOf(bytes.size, maxBytes)), bytes.size > maxBytes)
                    }
                }
            }
        }
    }
}

/** The most bytes [readArtifactFile] reads into memory. */
internal const val MAX_READ_BYTES = 16 shl 20

/** The most entries of a tar layer an error message or a listing names. */
private const val MAX_LISTED_ENTRIES = 200

/** A file of an artifact: the layer at [index], or the file at path [entry] inside that tar layer. */
private class FileSelection(val index: Int, val entry: String? = null)

/** Whether this layer is a tar archive kirc can look into: Helm chart content, an ORAS directory, a `.tar`/`.tgz` file. */
internal val ArtifactFile.isArchive: Boolean
    get() = mediaType.contains("tar", ignoreCase = true) ||
        title?.lowercase()?.let { it.endsWith(".tgz") || it.endsWith(".tar") || it.endsWith(".tar.gz") || it.endsWith(".tar.zst") } == true

/** The fewest hex digits a digest prefix needs: a shorter value would match by accident (a position, a short name). */
private const val MIN_DIGEST_PREFIX = 4

private val HEX = Regex("[0-9a-f]+")

/**
 * The file [wanted] names in [artifact]: a layer by title, name, 1-based position (digits only, never a digest prefix)
 * or digest prefix of at least [MIN_DIGEST_PREFIX] hex digits; else a file inside a tar layer by its path
 * (`podinfo/values.yaml`) or, when unambiguous, its path's end (`values.yaml`). Fails with the files to choose from.
 */
private fun selectFile(artifact: OpenedArtifact, wanted: String?): FileSelection {
    val files = artifact.files
    val listing = files.withIndex().joinToString("\n") { (i, file) ->
        sanitizeForTerminal("  ${i + 1}: ${file.name}  ${file.mediaType}  ${file.size} B")
    }
    if (files.isEmpty()) throw OperationFailedException("${artifact.name} has no files")
    if (wanted == null) {
        if (files.size == 1) return FileSelection(0)
        throw OperationFailedException("${artifact.name} has ${files.size} files:\n$listing\nhint: name one by title or position")
    }
    val value = wanted.trim()
    files.indexOfFirst { it.title == value }.takeIf { it >= 0 }?.let { return FileSelection(it) }
    files.indices.singleOrNull { files[it].name == value }?.let { return FileSelection(it) }
    if (value.isNotEmpty() && value.all(Char::isDigit)) {
        val number = value.toIntOrNull()
        if (number != null && number in 1..files.size) return FileSelection(number - 1)
        throw OperationFailedException(
            "${artifact.name} has no file at position $value, only ${files.size}:\n$listing\nhint: positions count from 1",
        )
    }
    val prefix = value.removePrefix("sha256:").lowercase()
    if (prefix.length >= MIN_DIGEST_PREFIX && HEX.matches(prefix)) {
        files.indices.singleOrNull { files[it].digest.substringAfter(':').startsWith(prefix) }?.let { return FileSelection(it) }
    }
    return selectArchiveEntry(artifact, value, listing)
}

/** The file [value] names inside one of the tar layers of [artifact]; fails with the layers and archive files to choose from. */
private fun selectArchiveEntry(artifact: OpenedArtifact, value: String, listing: String): FileSelection {
    val path = value.trim('/')
    val archives = artifact.files.indices.filter { artifact.files[it].isArchive }
    val contents = archives.associateWith { archiveEntriesOrNull(artifact, it).orEmpty() }
    val exact = contents.flatMap { (index, paths) -> paths.filter { it == path }.map { index to it } }
    val matches = exact.ifEmpty { contents.flatMap { (index, paths) -> paths.filter { it.endsWith("/$path") }.map { index to it } } }
    matches.singleOrNull()?.let { (index, entry) -> return FileSelection(index, entry) }
    val inside = contents.values.flatten()
    val candidates = if (matches.size > 1) matches.map { it.second } else inside
    val shown = candidates.take(MAX_LISTED_ENTRIES).joinToString("\n") { sanitizeForTerminal("  $it") } +
        (if (candidates.size > MAX_LISTED_ENTRIES) "\n  ... ${candidates.size - MAX_LISTED_ENTRIES} more" else "")
    val message = when {
        matches.size > 1 -> "'$value' matches ${matches.size} files inside ${artifact.name}:\n$shown\nhint: name one by its full path"

        inside.isNotEmpty() ->
            "no file of ${artifact.name} is named '$value'; its layers:\n$listing\nfiles inside its archive:\n$shown" +
                "\nhint: name a layer, or a file inside the archive by its path"

        else -> "no file of ${artifact.name} is named '$value'; its files:\n$listing\nhint: name one by title, position or digest prefix"
    }
    throw OperationFailedException(sanitizeForTerminal(message, keepNewlines = true))
}

/** The paths of the regular files of the tar layer at [index] of [artifact]; `null` when it is no readable tar or has none. */
private fun archiveEntriesOrNull(artifact: OpenedArtifact, index: Int): List<String>? = try {
    archiveFiles(artifact, index).map(LayerEntry::path).ifEmpty { null }
} catch (_: IOException) {
    null
}

/** The regular files of the tar layer at [index] of [artifact], in archive order. */
private fun archiveFiles(artifact: OpenedArtifact, index: Int): List<LayerEntry> {
    val layer = artifact.manifest.layers[index]
    val entries = ArrayList<LayerEntry>()
    scanLayer(LayerSource(layer.digest.toString()) { Compression.decompress(artifact.openBlob(layer)) }) { entry, _ ->
        if (entry.kind == EntryKind.FILE) entries += entry
        true
    }
    return entries
}

/** Runs [read] on the content of the file [path] inside the tar stream [raw] (compressed or not). */
private fun <T> readEntry(raw: InputStream, path: String, read: (LayerEntry, InputStream) -> T): T {
    var result: Result<T>? = null
    scanLayer(LayerSource(path) { Compression.decompress(raw) }) { entry, content ->
        if (entry.kind == EntryKind.FILE && entry.path == path) {
            result = Result.success(read(entry, content))
            false
        } else {
            true
        }
    }
    return result?.getOrThrow() ?: throw OperationFailedException("the archive has no file '$path'")
}

/** What a Helm chart name or version may be in a file name: no path separators, no `..`, nothing a shell trips over. */
private val HELM_NAME_PART = Regex("[A-Za-z0-9][A-Za-z0-9._+-]{0,127}")

/**
 * `<name>-<version>` of the Helm chart [artifact] (its config media type is [HELM_CONFIG_MEDIA_TYPE]), as `helm package`
 * names the `.tgz`; `null` for another artifact, or when the config is unreadable or names a part that is no safe file
 * name (a path separator, `..`, a control character).
 */
internal fun helmChartBaseName(artifact: OpenedArtifact): String? {
    val config = artifact.manifest.config
    if (config.mediaType != HELM_CONFIG_MEDIA_TYPE || config.size > MAX_CONFIG_BYTES) return null
    val fields = try {
        artifact.openBlob(config).use { artifactJson.parseToJsonElement(it.readNBytes(MAX_CONFIG_BYTES).decodeToString()) } as? JsonObject
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: KircException) {
        // a config the registry cannot serve: named by digest, the pull reports the layers
        null
    } ?: return null
    val name = (fields["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val version = (fields["version"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    return if (isSafeHelmPart(name) && isSafeHelmPart(version)) "$name-$version" else null
}

private fun isSafeHelmPart(part: String?): Boolean = part != null && HELM_NAME_PART.matches(part) && ".." !in part

/** The fields of a small JSON config, flattened to `a.b` keys; empty for other configs. */
private fun configFields(artifact: OpenedArtifact, config: Descriptor): Map<String, JsonElement> {
    if (config.size > MAX_CONFIG_BYTES || "json" !in config.mediaType || config.mediaType == MediaTypes.OCI_EMPTY) return emptyMap()
    val element = try {
        artifact.openBlob(config).use { artifactJson.parseToJsonElement(it.readNBytes(MAX_CONFIG_BYTES).decodeToString()) }
    } catch (_: IOException) {
        return emptyMap()
    } catch (_: IllegalArgumentException) {
        return emptyMap()
    }
    val fields = LinkedHashMap<String, JsonElement>()
    flatten("", element, fields, depth = 0)
    return fields
}

private fun flatten(prefix: String, element: JsonElement, into: MutableMap<String, JsonElement>, depth: Int) {
    if (into.size >= MAX_CONFIG_FIELDS) return
    when (element) {
        is JsonObject -> if (depth >= 2 && prefix.isNotEmpty()) {
            into[prefix] = shortened(element, depth)
        } else {
            for ((key, value) in element) flatten(if (prefix.isEmpty()) key else "$prefix.$key", value, into, depth + 1)
        }

        is JsonArray -> if (prefix.isNotEmpty() && element.isNotEmpty()) into[prefix] = shortened(element, depth)

        is JsonNull -> Unit

        is JsonPrimitive -> if (prefix.isNotEmpty()) into[prefix] = shortened(element, depth)
    }
}

/** [element] with long strings shortened and at most [MAX_CONFIG_FIELDS] entries per array or object, kept as JSON. */
private fun shortened(element: JsonElement, depth: Int): JsonElement = when {
    depth > MAX_CONFIG_DEPTH -> JsonPrimitive(shorten(element.toString()))
    element is JsonArray -> JsonArray(element.take(MAX_CONFIG_FIELDS).map { shortened(it, depth + 1) })
    element is JsonObject -> JsonObject(element.entries.take(MAX_CONFIG_FIELDS).associate { (k, v) -> k to shortened(v, depth + 1) })
    element is JsonPrimitive && element.isString -> JsonPrimitive(shorten(element.content))
    else -> element
}

/**
 * A config value as one line of text: strings as they are, arrays of strings joined, named objects (a chart's
 * maintainers or dependencies) as `name (other values)` joined by `; `, other JSON as JSON.
 */
internal fun configText(value: JsonElement): String = when {
    value is JsonPrimitive -> value.content
    value is JsonArray && value.all { it is JsonPrimitive } -> value.joinToString(", ") { (it as JsonPrimitive).content }
    value is JsonArray && value.all(::isNamed) -> value.joinToString("; ") { namedText(it as JsonObject) }
    else -> value.toString()
}

private fun isNamed(element: JsonElement): Boolean = element is JsonObject && (element["name"] as? JsonPrimitive)?.isString == true

/** `name (a, b)`: the object's name, then its other values (arrays joined, nested objects left out). */
private fun namedText(obj: JsonObject): String {
    val others = obj.filterKeys { it != "name" }.values.mapNotNull { value ->
        when (value) {
            is JsonPrimitive -> value.content
            is JsonArray -> value.filterIsInstance<JsonPrimitive>().joinToString(", ") { it.content }.ifEmpty { null }
            else -> null
        }
    }
    val name = (obj.getValue("name") as JsonPrimitive).content
    return if (others.isEmpty()) name else "$name (${others.joinToString(", ")})"
}

private fun shorten(text: String): String = if (text.length <= MAX_CONFIG_VALUE) text else text.take(MAX_CONFIG_VALUE - 1) + "…"

private fun Descriptor.toFile(): ArtifactFile =
    ArtifactFile(annotations[TITLE_ANNOTATION], mediaType, digest.toString(), size, annotations[PREDICATE_TYPE_ANNOTATION])

/**
 * Everything attached to the image of [request]: the BuildKit attestations of the index for the selected platform,
 * the OCI referrers and cosign `.sig`/`.att` tags of the platform manifest and the index (registry images), and a
 * BuildKit inline cache in the config. Lookups that fail are skipped with a note.
 */
internal suspend fun listArtifacts(request: ArtifactListRequest, progress: OperationProgress = OperationProgress.None): ArtifactListOutput {
    progress.step("Resolving ${request.image}")
    attachedToArtifact(request, progress)?.let { return it }
    return openImage(request.image, request.platform, request.access).use { image ->
        progress.step("Looking for artifacts")
        val notes = ArrayList<String>()
        val entries = runInterruptibly {
            val registry = image.registry
            val subjects = listOf(image.manifestDescriptor.digest, image.root.digest).distinct()
            buildKitEntries(image, notes) + registry?.let { registryEntries(it, subjects, notes) }.orEmpty() +
                listOfNotNull(inlineCacheEntry(image))
        }
        ArtifactListOutput(
            image = image.name,
            platform = image.platform,
            digest = image.manifestDescriptor.digest.toString(),
            repository = image.registry?.reference?.repositoryRef?.toString(),
            entries = entries,
            notes = notes,
        )
    }
}

private fun buildKitEntries(image: OpenedImage, notes: MutableList<String>): List<ArtifactEntry> {
    val selected = image.manifestDescriptor.digest.toString()
    val attestations = image.index?.manifests.orEmpty().filter {
        it.annotations[REFERENCE_TYPE_ANNOTATION] == "attestation-manifest" && it.annotations[REFERENCE_DIGEST_ANNOTATION] == selected
    }
    return attestations.flatMap { entry ->
        val manifest = noting(notes, "BuildKit attestation manifest ${entry.digest}") { ImageManifest.parse(image.manifestBytes(entry)) }
            ?: return@flatMap emptyList()
        manifest.layers.map { layer ->
            val predicateType = layer.annotations[PREDICATE_TYPE_ANNOTATION]
            ArtifactEntry(
                kind = ArtifactKind.ofAttestation(classifyAttestation(predicateType, layer.mediaType, null)).id,
                type = predicateType?.let(::predicateName) ?: layer.mediaType,
                origin = "buildkit",
                reference = image.registry?.let { "${it.reference.repositoryRef}@${entry.digest}" },
                digest = entry.digest.toString(),
                size = layer.size,
                subject = selected,
            )
        }
    }
}

/**
 * What is attached to the registry artifact (no image: a Helm chart, an ORAS artifact) of [request]: the referrers and
 * cosign tags of its manifest; `null` for an image, or a target that is not in a registry.
 */
private suspend fun attachedToArtifact(request: ArtifactListRequest, progress: OperationProgress): ArtifactListOutput? {
    val location = parseImageLocation(request.image) as? ImageLocation.RegistryRefLoc ?: return null
    val reference = location.reference
    return createClient(request.access, listOf(reference.registry)).use { client ->
        val root = client.manifest(reference)
        val manifest = root.parsed as? ImageManifest ?: return@use null
        if (nonImageError(manifest, reference.repositoryRef.toString()) == null) return@use null
        progress.step("Looking for artifacts")
        val notes = ArrayList<String>()
        val entries = runInterruptibly { registryEntries(RegistryImage(client.blocking, reference), listOf(root.digest), notes) }
        ArtifactListOutput(
            image = displayLocation(request.image),
            platform = artifactKind(manifest).label,
            digest = root.digest.toString(),
            repository = reference.repositoryRef.toString(),
            entries = entries,
            notes = notes,
        )
    }
}

private fun registryEntries(registry: RegistryImage, subjects: List<Digest>, notes: MutableList<String>): List<ArtifactEntry> {
    val repository = registry.reference.repositoryRef
    val seen = HashSet<Digest>()
    val entries = ArrayList<ArtifactEntry>()
    for (subject in subjects) {
        val referrers = noting(notes, "the referrers of $subject") { registry.client.referrers(repository, subject) }.orEmpty()
        for (referrer in referrers) {
            if (!seen.add(referrer.digest)) continue
            val manifest = noting(notes, "referrer ${referrer.digest}") {
                registry.client.manifest(repository.withDigest(referrer.digest)).parsed as? ImageManifest
            }
            entries += attachedEntry(manifest, referrer, "referrer", "$repository@${referrer.digest}", subject)
        }
        for (suffix in listOf(".sig", ".att")) {
            val tag = Tag("${subject.algorithm.value}-${subject.hex}$suffix")
            val found = noting(notes, "the cosign tag $tag") { registry.client.headManifest(repository.withTag(tag)) } ?: continue
            if (!seen.add(found.digest)) continue
            val manifest =
                noting(notes, "the cosign tag $tag") { registry.client.manifest(repository.withTag(tag)).parsed as? ImageManifest }
            entries += attachedEntry(manifest, found, "cosign-tag", "$repository:${tag.value}", subject).let { entry ->
                if (suffix ==
                    ".sig"
                ) {
                    entry.copy(kind = ArtifactKind.SIGNATURE.id, type = "cosign signature")
                } else {
                    cosignAttestation(entry, manifest)
                }
            }
        }
    }
    return entries
}

private fun attachedEntry(
    manifest: ImageManifest?,
    descriptor: Descriptor,
    origin: String,
    reference: String,
    subject: Digest,
): ArtifactEntry {
    val kind = manifest?.let(::artifactKind) ?: ArtifactKind.ARTIFACT
    val predicateType = descriptor.annotations[PREDICATE_TYPE_ANNOTATION]
        ?: descriptor.annotations[BUNDLE_PREDICATE_TYPE_ANNOTATION]
        ?: manifest?.layers?.firstNotNullOfOrNull { it.annotations[PREDICATE_TYPE_ANNOTATION] }
    return ArtifactEntry(
        kind = kind.id,
        type = predicateType?.let(::predicateName) ?: descriptor.artifactType ?: manifest?.artifactType ?: kind.label,
        origin = origin,
        reference = reference,
        digest = descriptor.digest.toString(),
        size = manifest?.layers?.sumOf { it.size },
        subject = subject.toString(),
    )
}

/**
 * A cosign `.att` tag holds DSSE envelopes whose layers name their predicate under `predicateType`: the entry gets the
 * kind and type of that predicate (an SBOM, a provenance or another attestation).
 */
private fun cosignAttestation(entry: ArtifactEntry, manifest: ImageManifest?): ArtifactEntry {
    val predicate = manifest?.layers?.firstNotNullOfOrNull { it.annotations[COSIGN_PREDICATE_ANNOTATION] }
    val kind = ArtifactKind.ofAttestation(classifyAttestation(predicate, null, null))
    return entry.copy(kind = kind.id, type = predicate?.let(::predicateName) ?: "cosign attestation")
}

private const val COSIGN_PREDICATE_ANNOTATION = "predicateType"

/** The BuildKit inline cache stored in the image config, null without one. */
private fun inlineCacheEntry(image: OpenedImage): ArtifactEntry? {
    val config = runCatching { artifactJson.parseToJsonElement(image.configBytes.decodeToString()) as? JsonObject }.getOrNull()
    val cache = (config?.get(INLINE_CACHE_KEY) as? JsonPrimitive)?.content ?: return null
    return ArtifactEntry(
        kind = ArtifactKind.CACHE.id,
        type = "BuildKit inline cache",
        origin = "config",
        size = cache.length * 3L / 4,
        subject = image.manifestDescriptor.digest.toString(),
    )
}

/** Runs [read]; an expected failure becomes a line of [notes] naming [what], and null. */
private inline fun <T> noting(notes: MutableList<String>, what: String, read: () -> T): T? = try {
    read()
} catch (e: IOException) {
    notes += "could not read $what: ${e.message}"
    null
} catch (e: KircException) {
    notes += "could not read $what: ${e.message}"
    null
} catch (e: IllegalArgumentException) {
    notes += "could not read $what: ${e.message}"
    null
}
