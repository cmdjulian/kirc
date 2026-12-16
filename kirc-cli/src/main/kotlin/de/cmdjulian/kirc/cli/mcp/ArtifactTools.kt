package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.service.ArtifactCatRequest
import de.cmdjulian.kirc.cli.service.ArtifactListOutput
import de.cmdjulian.kirc.cli.service.ArtifactListRequest
import de.cmdjulian.kirc.cli.service.ArtifactShowOutput
import de.cmdjulian.kirc.cli.service.ArtifactShowRequest
import de.cmdjulian.kirc.cli.service.listArtifacts
import de.cmdjulian.kirc.cli.service.readArtifactFile
import de.cmdjulian.kirc.cli.service.showArtifact
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

/** The bytes `artifact_cat` returns by default. */
private const val DEFAULT_ARTIFACT_CAT_BYTES = 64 * 1024

private const val REFERENCE_DESCRIPTION = "The artifact: a tag or repo@digest, e.g. a reference from artifact_list"

/** The read-only tools of the `artifact` group that read any artifact: list what is attached, show one, read a file. */
internal fun artifactTools(): List<KircTool> = listOf(artifactListTool(), artifactShowTool(), artifactCatTool())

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
) { args, _ ->
    val output = listArtifacts(ArtifactListRequest(args.requiredString("image"), args.string("platform"), args.access()))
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
) { args, _ ->
    val output = showArtifact(ArtifactShowRequest(args.requiredString("reference"), args.access()))
    ToolOutcome(
        "${output.reference}: ${output.kindLabel}, ${output.files.size} files, ${output.size} bytes",
        encode(ArtifactShowOutput.serializer(), output),
    )
}

private fun artifactCatTool() = KircTool(
    Tool(
        name = "artifact_cat",
        title = "Read a file of an artifact",
        description = """
            The content of one file of an artifact (text as text, binary as base64, at most maxBytes, default 64 KiB).
            'file' is its title, a digest prefix or its position from 1; it may be left out when the artifact has one
            file. E.g. the in-toto statement of an attestation or a chart's values.
        """.trimIndent().replace('\n', ' '),
        inputSchema = toolSchema {
            string("reference", REFERENCE_DESCRIPTION, required = true)
            string("file", "The file: title, digest prefix or position from 1 (default: the only file)")
            integer("maxBytes", "Return at most this many bytes", minimum = 0, default = DEFAULT_ARTIFACT_CAT_BYTES.toLong())
            registryOptions()
        },
        annotations = readOnlyAnnotations("Read a file of an artifact"),
    ),
    readOnly = true,
) { args, _ ->
    val request = ArtifactCatRequest(args.requiredString("reference"), args.string("file"), args.access())
    val content = readArtifactFile(request, args.int("maxBytes") ?: DEFAULT_ARTIFACT_CAT_BYTES)
    val encoding = if (content.isText) "text" else "base64"
    val structured = buildJsonObject {
        put("reference", request.reference)
        put("file", content.file.name)
        put("mediaType", content.file.mediaType)
        put("digest", content.file.digest)
        put("size", content.file.size)
        put("truncated", content.truncated)
        put("encoding", encoding)
        put("content", if (content.isText) content.bytes.decodeToString() else Base64.getEncoder().encodeToString(content.bytes))
    }
    val truncated = if (content.truncated) ", truncated to ${content.bytes.size}" else ""
    ToolOutcome("${content.file.name}: ${content.file.size} bytes ($encoding$truncated)", structured)
}
