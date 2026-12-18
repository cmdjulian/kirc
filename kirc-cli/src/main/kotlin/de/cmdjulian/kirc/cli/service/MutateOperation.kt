package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.MutateOutput
import de.cmdjulian.kirc.cli.checkingInterrupts
import de.cmdjulian.kirc.cli.classifyAttestation
import de.cmdjulian.kirc.cli.parseRef
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.client.BlobCache
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.image.ResolvedImage
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.security.DigestInputStream
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Mutates [image] and pushes the result to [tag] (default: [image] itself): sets [labels], [env] (`KEY=VALUE` each),
 * manifest [annotations], [entrypoint] and [cmd], appends the tar or tar.gz [appendLayers] and, with
 * [stripInlineCache], removes the BuildKit inline cache from the config; [removeLabels], [removeEnv] (names) and
 * [removeAnnotations] remove those. Other config fields stay as they are. On an image index, [stripAttestations]
 * ([STRIP_ALL], `sbom` or `provenance`) removes the BuildKit attestations of every platform and [removePlatforms] removes
 * platform images with their attestations.
 * [platform] selects the platform image of a multi-platform tag. Credentials as for [IndexCreateRequest]. The source
 * is read through [cache] (`null`: none) without adding to it, like a registry to registry copy.
 */
internal data class MutateRequest(
    val image: String,
    val tag: String? = null,
    val platform: String? = null,
    val labels: List<String> = emptyList(),
    val env: List<String> = emptyList(),
    val annotations: List<String> = emptyList(),
    val entrypoint: List<String>? = null,
    val cmd: List<String>? = null,
    val appendLayers: List<Path> = emptyList(),
    val stripInlineCache: Boolean = false,
    val removeLabels: List<String> = emptyList(),
    val removeEnv: List<String> = emptyList(),
    val removeAnnotations: List<String> = emptyList(),
    val stripAttestations: String? = null,
    val removePlatforms: List<String> = emptyList(),
    val auth: AuthSettings = AuthSettings(),
    val srcAuth: AuthSettings = AuthSettings(),
    val destAuth: AuthSettings = AuthSettings(),
    val insecure: Boolean = false,
    val dryRun: Boolean = false,
    val cache: BlobCache? = null,
)

/** The receipt of a mutation and the one-line summary the CLI prints without `--json`. */
internal data class MutateResult(val output: MutateOutput, val summary: String)

/** Mutates images; [layerPreparer] prepares an appended layer file, see [prepareAppendedLayer]; tests replace it. */
internal class MutateOperation(private val layerPreparer: (Path) -> AppendedLayer = ::prepareAppendedLayer) {
    /** Mutates the image of [request], reporting its steps to [progress]. */
    suspend fun mutate(request: MutateRequest, progress: OperationProgress = OperationProgress.None): MutateResult {
        val src = parseRef(request.image.removePrefix("docker://"))
        val dest = request.tag?.let { parseRef(it.removePrefix("docker://")) } ?: src
        val selected = request.platform?.let(::parsePlatform)
        val parsedLabels = parseKeyValues(request.labels)
        val parsedAnnotations = parseKeyValues(request.annotations)
        mergeEnv(emptyList(), request.env)
        validateRemovals(request, parsedLabels, parsedAnnotations)
        request.appendLayers.forEach { file ->
            // like the CLI's path checks: a pipe (`<(...)`) is fine, a directory is not
            StdioPolicy.checkReadable(file)
            if (!Files.exists(file) || Files.isDirectory(file)) throw InvalidRequestException("file not found or a directory: $file")
        }

        if (!request.changesImage() && !request.changesIndex()) {
            throw InvalidRequestException(
                "nothing to change: give a label, env var, annotation, entrypoint, cmd, layer or removal" +
                    (if (dest != src) "; to add a tag use kirc tag (MCP: tag), to copy use kirc copy" else ""),
            )
        }

        val registries = setOf(src.registry, dest.registry)
        val credentials = SourceDestinationAuth(request.auth, request.srcAuth, request.destAuth)
        val sourceCredentials = credentials.source(listOf(src.registry), dest.registry)
        return registryClient(sourceCredentials, request.insecure, registries, cache = request.cache?.readOnly()).use { srcClient ->
            if (request.dryRun) return@use dryRun(srcClient, src, dest, selected, progress)
            registryClient(credentials.destination(dest.registry), request.insecure, registries).use { client ->
                Mutation(request, srcClient, client, src, dest, progress).run(selected, parsedLabels, parsedAnnotations)
            }
        }
    }

    /** A dry run: resolves the source like the real run (a missing image or platform fails the same way), pushes nothing. */
    private suspend fun dryRun(
        client: SuspendingRegistryClient,
        src: ImageReference,
        dest: ImageReference,
        selected: Platform?,
        progress: OperationProgress,
    ): MutateResult {
        progress.step("Resolving $src")
        val resolved = if (selected != null) client.images().resolve(src, selected) else client.images().resolveDefault(src)
        val output = MutateOutput(
            source = src.toString(),
            destination = dest.toString(),
            platform = resolved.platform.toString().takeIf { resolved.index != null },
            dryRun = true,
            sourceDigest = resolved.digest.toString(),
        )
        return MutateResult(output, "DRY-RUN: would mutate $src (${resolved.digest}) -> $dest")
    }

    private inner class Mutation(
        private val request: MutateRequest,
        private val srcClient: SuspendingRegistryClient,
        private val client: SuspendingRegistryClient,
        private val src: ImageReference,
        private val dest: ImageReference,
        private val progress: OperationProgress,
    ) {
        private var indexSummary: IndexEditSummary = IndexEditSummary()

        suspend fun run(selected: Platform?, parsedLabels: Map<String, String>, parsedAnnotations: Map<String, String>): MutateResult {
            if (request.changesIndexOnly()) return runOnIndex()
            progress.step("Resolving $src")
            val resolved = if (selected != null) srcClient.images().resolve(src, selected) else srcClient.images().resolveDefault(src)
            if (resolved.index == null && request.changesIndex()) throw indexRequired()
            copyToDestination(resolved.digest)

            resolved.index?.let { checkDirectEntry(it.parsed as ImageIndex, resolved.manifestDigest) }
            val oldConfig = resolved.config.parsed
            val oldContainer = oldConfig.config ?: ContainerConfig()

            val manifest = resolved.manifest.parsed as ImageManifest
            val diffIds = oldConfig.rootfs.diffIds.toMutableList()
            val layers = manifest.layers.toMutableList()

            for (layerPath in request.appendLayers) {
                progress.step("Appending the layer $layerPath")
                val prepared = prepareInterruptibly(layerPath)
                try {
                    diffIds += prepared.diffId
                    val pushedBlob = client.pushBlob(dest.repositoryRef, BlobSource.of(prepared.blob))
                    layers += Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, pushedBlob.digest, pushedBlob.size)
                } finally {
                    if (prepared.temporary) Files.deleteIfExists(prepared.blob)
                }
            }

            val removedEnv = request.removeEnv.toSet()
            val appendedHistory = request.appendLayers.map { HistoryEntry("kirc mutate --append ${it.fileName}", emptyLayer = false) }
            val edit = ConfigEdit(
                labels = (oldContainer.labels + parsedLabels - request.removeLabels.toSet())
                    .takeIf { parsedLabels.isNotEmpty() || request.removeLabels.isNotEmpty() },
                env = mergeEnv(oldContainer.env, request.env).filterNot { it.substringBefore('=') in removedEnv }
                    .takeIf { request.env.isNotEmpty() || removedEnv.isNotEmpty() },
                entrypoint = request.entrypoint,
                cmd = request.cmd,
                diffIds = diffIds.takeIf { request.appendLayers.isNotEmpty() },
                stripInlineCache = request.stripInlineCache,
                history = listOfNotNull(configHistory(request)) + appendedHistory,
            )
            val newConfig = edit.apply(resolved.config.text())
            val newAnnotations = manifest.annotations + parsedAnnotations - request.removeAnnotations.toSet()
            if (request.appendLayers.isEmpty() && newAnnotations == manifest.annotations && edit.changesNothing(resolved.config.text())) {
                return unchanged(resolved)
            }
            progress.step("Pushing the mutated image to $dest")
            val pushedConfig = client.pushBlob(dest.repositoryRef, BlobSource.of(newConfig))
            val newManifest = manifest.copy(
                config = manifest.config.copy(digest = pushedConfig.digest, size = pushedConfig.size),
                layers = layers,
                annotations = newAnnotations,
            )
            return pushMutatedManifest(resolved, newManifest)
        }

        /**
         * The changes left the image as it was (a label set to the value it has, an env var removed that it lacks):
         * nothing is pushed for the image itself, so its digest stays; another destination gets the source manifest.
         */
        private suspend fun unchanged(resolved: ResolvedImage): MutateResult {
            val top = resolved.index ?: resolved.manifest
            val target = if (dest == src) src else pushTarget(dest, top.bytes())
            if (dest != src) {
                progress.step("Pointing $dest to the unchanged image")
                client.putManifest(target, top)
            }
            val output = MutateOutput(
                source = src.toString(),
                destination = target.toString(),
                digest = top.digest.toString(),
                sourceDigest = top.digest.toString(),
                unchanged = true,
            )
            return MutateResult(output, "${printable(target, top.digest)} (unchanged: the image already had these settings)")
        }

        private fun indexRequired() = InvalidRequestException(
            "--strip-attestations and --remove-platform change an image index; ${request.image} is a single-platform image",
        )

        private suspend fun copyToDestination(digest: Digest) {
            if (src.repositoryRef != dest.repositoryRef) {
                progress.transfer("Copying", finalizing = "writing manifest...")
                val result = srcClient.images().copy(
                    src.withDigest(digest),
                    dest.repositoryRef.withDigest(digest),
                    destinationClient = client,
                    progress = progress::onEvent,
                )
                progress.finish("copied", result)
            }
        }

        /** Only index changes: the platform images stay as they are, the index loses entries. */
        private suspend fun runOnIndex(): MutateResult {
            progress.step("Resolving $src")
            val root = srcClient.manifest(src)
            val index = root.parsed as? ImageIndex ?: throw indexRequired()
            copyToDestination(root.digest)
            val newIndex = editIndex(index)
            if (newIndex.manifests == index.manifests) return unchangedIndex(root)
            progress.step("Pushing the edited index to $dest")
            val bytes = newIndex.encode()
            val target = pushTarget(dest, bytes)
            val pushed = client.putManifest(target, bytes, newIndex.mediaType ?: root.mediaType)
            val output =
                indexSummary.into(MutateOutput(source = src.toString(), destination = target.toString(), digest = pushed.digest.toString()))
            return MutateResult(output, printable(target, pushed.digest) + indexSummary.text())
        }

        /** Nothing to strip or remove: the index stays as it is, another destination gets it unchanged. */
        private suspend fun unchangedIndex(root: ManifestResponse): MutateResult {
            val target = if (dest == src) src else pushTarget(dest, root.bytes())
            if (dest != src) client.putManifest(target, root)
            val output = indexSummary.into(
                MutateOutput(
                    src.toString(),
                    target.toString(),
                    root.digest.toString(),
                    sourceDigest = root.digest.toString(),
                    unchanged = true,
                ),
            )
            return MutateResult(output, "${printable(target, root.digest)} (unchanged: nothing to strip or remove)")
        }

        /** [index] without the removed platforms and the stripped attestations, see [MutateRequest]. */
        private suspend fun editIndex(index: ImageIndex): ImageIndex {
            var entries = index.manifests
            if (request.removePlatforms.isNotEmpty()) {
                val removals = request.removePlatforms.map(::parsePlatform)
                val removed = entries.filter { entry -> entry.platform?.let { p -> removals.any { it.matches(p) } } == true }
                removals.firstOrNull { removal -> removed.none { it.platform?.let(removal::matches) == true } }?.let {
                    throw OperationFailedException("${request.image} has no $it image to remove")
                }
                val removedDigests = removed.map { it.digest.toString() }.toSet()
                entries = entries.filterNot { it in removed || it.annotations[Annotations.DOCKER_REFERENCE_DIGEST] in removedDigests }
                if (entries.none { it.annotations[REFERENCE_TYPE_ANNOTATION] == null }) {
                    throw OperationFailedException(
                        "removing ${request.removePlatforms.joinToString()} would leave ${request.image} without an image",
                    )
                }
                indexSummary = indexSummary.copy(removedPlatforms = removed.mapNotNull { it.platform?.toString() })
            }
            request.stripAttestations?.let { type -> entries = stripAttestations(entries, type.takeUnless { it == STRIP_ALL }) }
            return index.copy(manifests = entries)
        }

        /** [entries] without their BuildKit attestations, or only without the attestation layers of [type]. */
        private suspend fun stripAttestations(entries: List<Descriptor>, type: String?): List<Descriptor> {
            var stripped = 0
            val kept = entries.mapNotNull { entry ->
                if (entry.annotations[REFERENCE_TYPE_ANNOTATION] != ATTESTATION_MANIFEST) return@mapNotNull entry
                if (type == null) {
                    stripped++
                    return@mapNotNull null
                }
                val manifest =
                    client.manifest(dest.repositoryRef.withDigest(entry.digest)).parsed as? ImageManifest ?: return@mapNotNull entry
                val layers =
                    manifest.layers.filterNot { classifyAttestation(it.annotations[PREDICATE_TYPE_ANNOTATION], it.mediaType, null) == type }
                when {
                    layers.size == manifest.layers.size -> entry

                    layers.isEmpty() -> null.also { stripped++ }

                    else -> {
                        val bytes = manifest.copy(layers = layers).encode()
                        val mediaType = manifest.mediaType ?: MediaTypes.OCI_MANIFEST
                        val pushed = client.putManifest(dest.repositoryRef.withDigest(Digest.of(bytes)), bytes, mediaType)
                        stripped++
                        entry.copy(digest = pushed.digest, size = pushed.size)
                    }
                }
            }
            indexSummary = indexSummary.copy(strippedAttestations = stripped)
            return kept
        }

        private suspend fun pushMutatedManifest(resolved: ResolvedImage, newManifest: ImageManifest): MutateResult {
            val mediaType = newManifest.mediaType ?: MediaTypes.OCI_MANIFEST
            val manifestBytes = newManifest.encode()
            val index = resolved.index
            if (index == null) {
                val target = pushTarget(dest, manifestBytes)
                val pushed = client.putManifest(target, manifestBytes, mediaType)
                val output = MutateOutput(source = src.toString(), destination = target.toString(), digest = pushed.digest.toString())
                return MutateResult(output, printable(target, pushed.digest))
            }
            // A multi-platform tag: push the mutated platform image by digest and point dest to a new index in which
            // only that platform's entry is replaced, so the other platforms stay reachable.
            val pushedManifest = client.putManifest(dest.repositoryRef.withDigest(Digest.of(manifestBytes)), manifestBytes, mediaType)
            val newIndex = editIndex(
                replacePlatformEntry(
                    index.parsed as ImageIndex,
                    resolved.manifestDigest,
                    Descriptor(mediaType, pushedManifest.digest, pushedManifest.size),
                ),
            )
            val indexMediaType = newIndex.mediaType ?: index.mediaType
            val indexBytes = newIndex.encode()
            val target = pushTarget(dest, indexBytes)
            val pushed = client.putManifest(target, indexBytes, indexMediaType)
            val output = MutateOutput(
                source = src.toString(),
                destination = target.toString(),
                digest = pushed.digest.toString(),
                platform = resolved.platform.toString(),
                platformDigest = pushedManifest.digest.toString(),
            )
            return MutateResult(
                indexSummary.into(output),
                "${printable(target, pushed.digest)} (${resolved.platform} -> ${pushedManifest.digest})" + indexSummary.text(),
            )
        }
    }

    /**
     * Prepares [layerPath] off the operation's thread, so a cancel (Ctrl+C, SIGTERM, an MCP cancellation) interrupts the
     * gzip and deletes its temp file. A temp file that a cancel discards after the gzip finished (the result is dropped
     * when the operation is cancelled before it resumes) is deleted too.
     */
    private suspend fun prepareInterruptibly(layerPath: Path): AppendedLayer {
        val prepared = AtomicReference<AppendedLayer>()
        try {
            return runInterruptibly { layerPreparer(layerPath).also(prepared::set) }
        } catch (e: Throwable) {
            prepared.get()?.takeIf { it.temporary }?.let { Files.deleteIfExists(it.blob) }
            throw e
        }
    }
}

/** A `history` entry `mutate` adds to the config: [createdBy] names the change, [emptyLayer] is false for an appended layer. */
internal class HistoryEntry(val createdBy: String, val emptyLayer: Boolean)

/** The history entry of the config changes of [request] (labels, env, entrypoint, cmd, inline cache), `null` without any. */
private fun configHistory(request: MutateRequest): HistoryEntry? {
    val changes = buildList {
        request.labels.forEach { add("--label ${it.substringBefore('=')}") }
        request.removeLabels.forEach { add("--remove-label $it") }
        request.env.forEach { add("--env ${it.substringBefore('=')}") }
        request.removeEnv.forEach { add("--remove-env $it") }
        request.entrypoint?.let { add("--entrypoint") }
        request.cmd?.let { add("--cmd") }
        if (request.stripInlineCache) add("--strip-inline-cache")
    }
    return if (changes.isEmpty()) null else HistoryEntry("kirc mutate ${changes.joinToString(" ")}", emptyLayer = true)
}

/** What `--strip-attestations` takes: every attestation. */
internal const val STRIP_ALL = "all"

/** The values of `--strip-attestations`. */
internal val STRIP_TYPES = listOf(STRIP_ALL, "sbom", "provenance")

private const val ATTESTATION_MANIFEST = "attestation-manifest"

/** Whether [request] changes the platform image (its config, layers or annotations). */
private fun MutateRequest.changesImage(): Boolean =
    labels.isNotEmpty() || env.isNotEmpty() || annotations.isNotEmpty() || entrypoint != null || cmd != null ||
        appendLayers.isNotEmpty() || stripInlineCache || removeLabels.isNotEmpty() || removeEnv.isNotEmpty() ||
        removeAnnotations.isNotEmpty()

/** Whether [request] changes the image index (its entries). */
private fun MutateRequest.changesIndex(): Boolean = stripAttestations != null || removePlatforms.isNotEmpty()

private fun MutateRequest.changesIndexOnly(): Boolean = changesIndex() && !changesImage()

private fun validateRemovals(request: MutateRequest, labels: Map<String, String>, annotations: Map<String, String>) {
    request.stripAttestations?.let {
        if (it !in STRIP_TYPES) throw InvalidRequestException("--strip-attestations takes ${STRIP_TYPES.joinToString("|")}, got $it")
    }
    request.removePlatforms.forEach(::parsePlatform)
    val env = request.env.map { it.substringBefore('=') }.toSet()
    listOf(
        "label" to (labels.keys intersect request.removeLabels.toSet()),
        "env" to (env intersect request.removeEnv.toSet()),
        "annotation" to (annotations.keys intersect request.removeAnnotations.toSet()),
    ).firstOrNull { (_, both) -> both.isNotEmpty() }?.let { (what, both) ->
        throw InvalidRequestException("--$what and --remove-$what both name ${both.joinToString()}")
    }
}

/** Whether [platform] is this one, both normalized: `linux/arm` is `arm/v7`, `arm64/v8` is `arm64`. */
private fun Platform.matches(platform: Platform): Boolean {
    val wanted = normalize()
    val entry = platform.normalize()
    return wanted.os == entry.os && wanted.architecture == entry.architecture && wanted.variant == entry.variant
}

/** What the index changes of a mutation removed, for the receipt and the summary. */
private data class IndexEditSummary(val strippedAttestations: Int? = null, val removedPlatforms: List<String> = emptyList()) {
    fun into(output: MutateOutput) = output.copy(strippedAttestations = strippedAttestations, removedPlatforms = removedPlatforms)

    fun text(): String = buildList {
        strippedAttestations?.let { add("$it attestation ${if (it == 1) "manifest" else "manifests"} stripped") }
        if (removedPlatforms.isNotEmpty()) add("removed ${removedPlatforms.joinToString()}")
    }.joinToString("; ").let { if (it.isEmpty()) "" else " ($it)" }
}

/**
 * Where the mutated manifest [bytes] go for [dest]: a digest names the image before the mutation, so a digest
 * destination is pushed to its tag if it has one, otherwise by the digest of the new manifest.
 */
private fun pushTarget(dest: ImageReference, bytes: ByteArray): ImageReference = when {
    dest.digest == null -> dest
    dest.tag != null -> ImageReference(dest.registry, dest.repository, dest.tag)
    else -> dest.repositoryRef.withDigest(Digest.of(bytes))
}

/** [target] with the pushed [digest] appended once. */
private fun printable(target: ImageReference, digest: Digest): String = if (target.digest != null) target.toString() else "$target@$digest"

/**
 * [index] with its entry for [old] pointing to [replacement] instead (platform and annotations kept). BuildKit
 * attestation manifests of [old] are dropped, they describe the image before the mutation. Fails if [old] is not a
 * direct entry of [index] (a nested index).
 */
private fun replacePlatformEntry(index: ImageIndex, old: Digest, replacement: Descriptor): ImageIndex {
    checkDirectEntry(index, old)
    val entries = index.manifests
        .filterNot { it.annotations[Annotations.DOCKER_REFERENCE_DIGEST] == old.toString() }
        .map {
            if (it.digest == old) it.copy(mediaType = replacement.mediaType, digest = replacement.digest, size = replacement.size) else it
        }
    return index.copy(manifests = entries)
}

private fun checkDirectEntry(index: ImageIndex, manifest: Digest) {
    if (index.manifests.none { it.digest == manifest }) {
        throw OperationFailedException(
            "cannot mutate $manifest: it is not a direct entry of the image index (nested indexes are not supported)",
        )
    }
}

/**
 * The changes `mutate` makes to an image config: each non-null field replaces its value, [stripInlineCache] removes
 * the BuildKit inline cache. [apply] edits the config JSON in place, so fields the model does not know (BuildKit's
 * build info, vendor extensions) and the key order are kept.
 */
@Suppress("LongParameterList") // one optional field per config change mutate can make
internal class ConfigEdit(
    private val labels: Map<String, String>? = null,
    private val env: List<String>? = null,
    private val entrypoint: List<String>? = null,
    private val cmd: List<String>? = null,
    private val diffIds: List<Digest>? = null,
    private val stripInlineCache: Boolean = false,
    private val history: List<HistoryEntry> = emptyList(),
) {
    /** Whether applying this to [config] leaves it as it was, ignoring the history entries this adds. */
    fun changesNothing(config: String): Boolean = Json.parseToJsonElement(config) ==
        Json.parseToJsonElement(ConfigEdit(labels, env, entrypoint, cmd, diffIds, stripInlineCache).apply(config).decodeToString())

    /** [config] (the JSON of an image config) with the changes applied, as bytes. */
    fun apply(config: String): ByteArray {
        val root = (Json.parseToJsonElement(config) as? JsonObject)?.toMutableMap()
            ?: throw OperationFailedException("the image config is not a JSON object")
        val containerKey = root.keyIgnoringCase("config")
        val container = (root[containerKey] as? JsonObject)?.toMutableMap() ?: LinkedHashMap()
        // removing what is not there adds no empty field
        labels?.takeIf { it.isNotEmpty() || container.keyIgnoringCase("Labels") in container }?.let {
            container[container.keyIgnoringCase("Labels")] = JsonObject(it.mapValues { (_, v) -> JsonPrimitive(v) })
        }
        env?.takeIf { it.isNotEmpty() || container.keyIgnoringCase("Env") in container }?.let {
            container[container.keyIgnoringCase("Env")] = strings(it)
        }
        entrypoint?.let { container[container.keyIgnoringCase("Entrypoint")] = strings(it) }
        cmd?.let { container[container.keyIgnoringCase("Cmd")] = strings(it) }
        if (listOf(labels, env, entrypoint, cmd).any { it != null }) root[containerKey] = JsonObject(container)
        diffIds?.let { ids ->
            val rootfsKey = root.keyIgnoringCase("rootfs")
            val rootfs: MutableMap<String, JsonElement> =
                (root[rootfsKey] as? JsonObject)?.toMutableMap() ?: mutableMapOf("type" to JsonPrimitive("layers"))
            rootfs[rootfs.keyIgnoringCase("diff_ids")] = strings(ids.map { it.toString() })
            root[rootfsKey] = JsonObject(rootfs)
        }
        if (stripInlineCache) root.remove(INLINE_CACHE_KEY)
        appendHistory(root)
        return JsonObject(root).toString().encodeToByteArray()
    }

    /**
     * Adds the [history] entries to the config [root] when its history is aligned with its layers (one entry without
     * `empty_layer` per layer): an image without history keeps none, so `inspect` and `dive` still pair steps and layers.
     */
    private fun appendHistory(root: MutableMap<String, JsonElement>) {
        if (history.isEmpty()) return
        val key = root.keyIgnoringCase("history")
        val existing = root[key] as? JsonArray ?: return
        val layerSteps =
            existing.count { (it as? JsonObject)?.get("empty_layer")?.let { e -> (e as? JsonPrimitive)?.content == "true" } != true }
        val oldLayers = (diffIds?.size ?: 0) - history.count { !it.emptyLayer }
        if (diffIds != null && layerSteps != oldLayers) return
        val added = history.map { entry ->
            JsonObject(
                buildMap {
                    put("created_by", JsonPrimitive(entry.createdBy))
                    put("comment", JsonPrimitive("kirc mutate"))
                    if (entry.emptyLayer) put("empty_layer", JsonPrimitive(true))
                },
            )
        }
        root[key] = JsonArray(existing + added)
    }

    private fun strings(values: List<String>) = JsonArray(values.map(::JsonPrimitive))

    /** The key of this object equal to [name], ignoring case (as Go's `encoding/json` reads it), else [name]. */
    private fun Map<String, JsonElement>.keyIgnoringCase(name: String): String =
        if (name in this) name else keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: name
}

private fun parseKeyValues(items: List<String>): Map<String, String> = items.associate { item ->
    val eq = item.indexOf('=')
    if (eq <= 0) throw InvalidRequestException("expected KEY=VALUE, got: $item")
    item.substring(0, eq) to item.substring(eq + 1)
}

private fun mergeEnv(existing: List<String>, updates: List<String>): List<String> {
    val map = LinkedHashMap<String, String>()
    for (entry in existing + updates) {
        val eq = entry.indexOf('=')
        if (eq <= 0) throw InvalidRequestException("expected VAR=VALUE, got: $entry")
        map[entry.substring(0, eq)] = entry.substring(eq + 1)
    }
    return map.entries.map { (k, v) -> "$k=$v" }
}

/**
 * A layer file ready to append: [diffId] is the digest of the uncompressed tar, [blob] the gzip file to push.
 * When [temporary] is true, [blob] is a temp file the caller deletes after the push.
 */
internal class AppendedLayer(val diffId: Digest, val blob: Path, val temporary: Boolean)

/**
 * Prepares [layerPath] (a tar or tar.gz) for appending, streaming it so memory use stays bounded whatever the layer
 * size: a gzip file is decompressed only to compute its diffID and is pushed as is; a plain tar is gzipped to a temp
 * file while its diffID is computed.
 *
 * It stops at the next read once the thread is interrupted (a cancelled command, see [runInterruptibly]) and deletes
 * the temp file: `Files.newInputStream` itself is uninterruptible.
 */
internal fun prepareAppendedLayer(layerPath: Path): AppendedLayer {
    val magic = Files.newInputStream(layerPath).use { it.readNBytes(2) }
    val isGzip = magic.size == 2 && magic[0] == 0x1F.toByte() && magic[1] == 0x8B.toByte()
    if (isGzip) {
        val diffId = GZIPInputStream(Files.newInputStream(layerPath).checkingInterrupts(), STREAM_BUFFER).use { Digest.compute(it) }
        return AppendedLayer(diffId, layerPath, temporary = false)
    }
    val tmp = Files.createTempFile("kirc-layer-", ".tar.gz")
    try {
        val sha = Digest.Algorithm.SHA256.newMessageDigest()
        DigestInputStream(Files.newInputStream(layerPath).checkingInterrupts(), sha).use { input ->
            GZIPOutputStream(Files.newOutputStream(tmp), STREAM_BUFFER).use { output -> input.transferTo(output) }
        }
        return AppendedLayer(Digest.parse("sha256:" + sha.digest().toHexString()), tmp, temporary = true)
    } catch (e: Throwable) {
        Files.deleteIfExists(tmp)
        throw e
    }
}

private const val STREAM_BUFFER = 64 * 1024
