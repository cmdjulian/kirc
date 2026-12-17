package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.displayLocation
import de.cmdjulian.kirc.cli.service.ArtifactCacheOutput
import de.cmdjulian.kirc.cli.service.ArtifactCacheRequest
import de.cmdjulian.kirc.cli.service.ArtifactCatRequest
import de.cmdjulian.kirc.cli.service.ArtifactListOutput
import de.cmdjulian.kirc.cli.service.ArtifactListRequest
import de.cmdjulian.kirc.cli.service.ArtifactPushOutput
import de.cmdjulian.kirc.cli.service.ArtifactPushRequest
import de.cmdjulian.kirc.cli.service.ArtifactRmOutput
import de.cmdjulian.kirc.cli.service.ArtifactRmRequest
import de.cmdjulian.kirc.cli.service.ArtifactShowOutput
import de.cmdjulian.kirc.cli.service.ArtifactShowRequest
import de.cmdjulian.kirc.cli.service.DEFAULT_ARTIFACT_TYPE
import de.cmdjulian.kirc.cli.service.listArtifacts
import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.cli.service.pushArtifact
import de.cmdjulian.kirc.cli.service.readArtifactFile
import de.cmdjulian.kirc.cli.service.readCache
import de.cmdjulian.kirc.cli.service.removeArtifact
import de.cmdjulian.kirc.cli.service.showArtifact
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Base64

/** The bytes `artifact_cat` returns by default. */
private const val DEFAULT_ARTIFACT_CAT_BYTES = 64 * 1024

private const val REFERENCE_DESCRIPTION = "The artifact: a tag or repo@digest, e.g. a reference from artifact_list"

/**
 * The tools of the `artifact` group that work on any artifact: list what is attached, show one, read a file,
 * read a BuildKit cache (read-only), push one and remove one.
 */
internal fun artifactTools(): List<KircTool> =
    listOf(artifactListTool(), artifactShowTool(), artifactCatTool(), artifactCacheTool(), artifactPushTool(), artifactRmTool())

private fun artifactListTool() = KircTool(
    Tool(
        name = "artifact_list",
        title = "List what is attached to an image",
        description = """
            Everything attached to an image: BuildKit attestations (SBOM, provenance) of the index for the platform,
            OCI referrers and cosign .sig/.att tags of the platform manifest and the index (registry images), and a
            BuildKit inline cache in the config. One entry each with kind, type, where it lives, size and the reference
            to pass to artifact_show or artifact_cat. Reads manifests only.
        """.trimIndent().replace('\n', ' '),
        inputSchema = toolSchema {
            string("image", "Image: registry reference, archive path, oci:<dir> or docker-daemon:<name>", required = true)
            string("platform", "os/arch[/variant] of a multi-platform image (default: this machine's)")
            registryOptions()
        },
        annotations = readOnlyAnnotations("List what is attached to an image"),
    ),
    readOnly = true,
) { args, progress ->
    val output = listArtifacts(ArtifactListRequest(args.requiredString("image"), args.string("platform"), args.access()), progress)
    val kinds = output.entries.groupingBy { it.kind }.eachCount().entries.joinToString(", ") { (kind, count) -> "$count $kind" }
    ToolOutcome(
        "${output.image} (${output.platform}): ${if (output.entries.isEmpty()) "nothing attached" else kinds}",
        encode(ArtifactListOutput.serializer(), output),
    )
}

private fun artifactShowTool() = KircTool(
    Tool(
        name = "artifact_show",
        title = "Show an artifact",
        description = """
            What an OCI artifact is, without downloading its files: its kind (SBOM, provenance, signature, BuildKit
            cache, Helm chart, Docker Compose project, Docker model, WebAssembly module or a generic artifact), its
            files (title, media type, size), the fields of a small JSON config, annotations and subject. Images are
            refused (use inspect).
        """.trimIndent().replace('\n', ' '),
        inputSchema = toolSchema {
            string("reference", REFERENCE_DESCRIPTION, required = true)
            registryOptions()
        },
        annotations = readOnlyAnnotations("Show an artifact"),
    ),
    readOnly = true,
) { args, progress ->
    val output = showArtifact(ArtifactShowRequest(args.requiredString("reference"), args.access()), progress)
    val inside = output.archiveFiles.takeIf { it.isNotEmpty() }?.let { ", ${plural(it.size, "file")} inside (artifact_cat file: <path>)" }
    ToolOutcome(
        "${output.reference}: ${output.kindLabel}, ${plural(output.files.size, "file")}, ${output.size} bytes" + inside.orEmpty(),
        encode(ArtifactShowOutput.serializer(), output),
    )
}

private fun artifactCatTool() = KircTool(
    Tool(
        name = "artifact_cat",
        title = "Read a file of an artifact",
        description = """
            The content of one file of an artifact (text as text, at most maxBytes, default 64 KiB). 'file' is a
            layer's title, its position from 1 or a digest prefix (4+ hex digits), or a file inside a tar layer such as
            a Helm chart: its path (podinfo/values.yaml) or a unique end of it (values.yaml); it may be left out when
            the artifact has one layer. A tar layer asked for as a whole returns the list of its files instead of its
            bytes (raw=true for the bytes), a binary file only its size and digest unless maxBytes is given. E.g. the
            in-toto statement of an attestation or a chart's values.yaml.
        """.trimIndent().replace('\n', ' '),
        inputSchema = toolSchema {
            string("reference", REFERENCE_DESCRIPTION, required = true)
            string(
                "file",
                "Layer title, position from 1 or digest prefix, or a path inside a tar layer, e.g. values.yaml (default: the only layer)",
            )
            integer("maxBytes", "Return at most this many bytes; also returns binary content (base64)", minimum = 0)
            boolean("raw", "Return a tar layer's bytes (base64) instead of the list of its files")
            registryOptions()
        },
        annotations = readOnlyAnnotations("Read a file of an artifact"),
    ),
    readOnly = true,
) { args, progress ->
    val request = ArtifactCatRequest(args.requiredString("reference"), args.string("file"), args.access())
    val maxBytes = args.int("maxBytes")
    val content = readArtifactFile(request, maxBytes ?: DEFAULT_ARTIFACT_CAT_BYTES, progress, listArchive = !args.boolean("raw"))
    val name = content.entry ?: content.file.name
    val size = content.entrySize ?: content.file.size
    val entries = content.entries
    // binary bytes are useless to a model unless it asked for them
    val withContent = entries == null && (content.isText || maxBytes != null)
    val encoding = if (content.isText) "text" else "base64"
    val structured = buildJsonObject {
        put("reference", displayLocation(request.reference))
        put("file", name)
        content.entry?.let { put("layer", content.file.name) }
        put("mediaType", content.file.mediaType)
        put("digest", content.file.digest)
        put("size", size)
        if (entries != null) {
            put("count", entries.size)
            putJsonArray("files") { entries.take(MAX_MCP_ENTRIES).forEach { add(it) } }
            if (entries.size > MAX_MCP_ENTRIES) put("truncated", entries.size - MAX_MCP_ENTRIES)
            put(
                "hint",
                "a tar archive: pass one of its files as 'file' (e.g. ${entries.firstOrNull() ?: "values.yaml"}), or raw=true for its bytes",
            )
        } else if (withContent) {
            put("truncated", content.truncated)
            put("encoding", encoding)
            put("content", if (content.isText) content.bytes.decodeToString() else Base64.getEncoder().encodeToString(content.bytes))
        } else {
            put("encoding", "binary")
            put("hint", "binary content left out: pass maxBytes to get it as base64")
        }
    }
    val summary = when {
        entries != null -> "$name: tar archive of ${plural(entries.size, "file")}, ${content.file.size} bytes; pass one as 'file'"
        !withContent -> "$name: $size bytes (binary, content left out; pass maxBytes for base64)"
        else -> "$name: $size bytes ($encoding${if (content.truncated) ", truncated to ${content.bytes.size}" else ""})"
    }
    ToolOutcome(summary, structured)
}

/** The most files of a tar layer `artifact_cat` lists. */
private const val MAX_MCP_ENTRIES = 200

private fun artifactCacheTool() = KircTool(
    Tool(
        name = "artifact_cache",
        title = "Show a BuildKit cache",
        description = """
            A BuildKit cache: a registry cache (--cache-to type=registry, e.g. app:buildcache) or the inline cache in
            an image's config (--cache-to type=inline). Returns its records (build steps), layers with size and
            creation time, the total size and, inline, the bytes it adds to the config; mutate with stripInlineCache
            removes an inline cache. Reads the cache config only.
        """.trimIndent().replace('\n', ' '),
        inputSchema = toolSchema {
            string("reference", "A registry cache reference, or an image (registry, archive, oci:<dir>, docker-daemon:)", required = true)
            string("platform", "os/arch[/variant] of a multi-platform image (default: this machine's)")
            registryOptions()
        },
        annotations = readOnlyAnnotations("Show a BuildKit cache"),
    ),
    readOnly = true,
) { args, progress ->
    val output = readCache(ArtifactCacheRequest(args.requiredString("reference"), args.string("platform"), args.access()), progress)
    ToolOutcome(
        "${output.reference}: BuildKit ${output.kind} cache, ${plural(output.records, "record")}, ${plural(output.layers.size, "layer")}, ${output.size} bytes",
        encode(ArtifactCacheOutput.serializer(), output),
    )
}

private fun artifactPushTool() = KircTool(
    Tool(
        name = "artifact_push",
        title = "Push an artifact",
        description = """
            Pushes local files as one OCI artifact (each file a layer titled with its name; 'PATH:MEDIA_TYPE' sets its
            media type, default application/octet-stream) to 'reference' (repository:tag). With 'subject' (an image in
            the same repository) the artifact refers to that image and shows up in artifact_list; then 'reference' may
            be the bare repository (pushed by digest). Registries without the referrers API get the sha256-<digest>
            tag updated. Returns the artifact digest.
        """.trimIndent().replace('\n', ' '),
        inputSchema = toolSchema {
            string("reference", "Destination: repository:tag, or the bare repository with subject", required = true)
            strings("files", "Local files, PATH or PATH:MEDIA_TYPE each (at least one)")
            string("artifactType", "Artifact type (default with an empty config: $DEFAULT_ARTIFACT_TYPE)")
            string("config", "Local JSON config file, PATH or PATH:MEDIA_TYPE (default: the empty config)")
            string("subject", "Image the artifact refers to (tag or digest, same repository)")
            string("platform", "Platform manifest of a multi-platform subject to refer to (default: the subject as is)")
            strings("annotations", "Manifest annotations, KEY=VALUE each")
            boolean("dryRun", "Only validate the request")
            registryOptions()
        },
        annotations = writeAnnotations("Push an artifact", idempotent = true),
    ),
    readOnly = false,
) { args, progress ->
    val request = ArtifactPushRequest(
        reference = args.requiredString("reference"),
        files = args.strings("files"),
        artifactType = args.string("artifactType"),
        config = args.string("config"),
        subject = args.string("subject"),
        platform = args.string("platform"),
        annotations = args.strings("annotations"),
        access = args.access(),
        dryRun = args.boolean("dryRun"),
    )
    val output = pushArtifact(request, progress)
    val summary = if (output.dryRun) {
        "would push ${plural(output.files.size, "file")} to ${output.reference}"
    } else {
        "pushed ${output.reference}@${output.digest}" + output.subject?.let { " -> $it" }.orEmpty()
    }
    ToolOutcome(summary, encode(ArtifactPushOutput.serializer(), output))
}

private fun artifactRmTool() = KircTool(
    Tool(
        name = "artifact_rm",
        title = "Remove an artifact",
        description = """
            Deletes an artifact manifest (an SBOM, signature, chart, ...; a reference from artifact_list) and removes it
            from its subject's sha256-<digest> referrers tag. Images are refused (use delete), and BuildKit attestations
            too: they are part of the image index, removing one changes the image digest. Cannot be undone.
        """.trimIndent().replace('\n', ' '),
        inputSchema = toolSchema {
            string("reference", REFERENCE_DESCRIPTION, required = true)
            boolean("dryRun", "Only validate the request")
            registryOptions()
        },
        annotations = writeAnnotations("Remove an artifact", idempotent = true),
    ),
    readOnly = false,
) { args, progress ->
    val output = removeArtifact(ArtifactRmRequest(args.requiredString("reference"), args.access(), args.boolean("dryRun")))
    val summary = if (output.dryRun) "would delete ${output.kind} ${output.digest}" else "deleted ${output.kind} ${output.digest}"
    ToolOutcome(summary, encode(ArtifactRmOutput.serializer(), output))
}
