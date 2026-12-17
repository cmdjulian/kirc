package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.CatalogRow
import de.cmdjulian.kirc.cli.CopyOutput
import de.cmdjulian.kirc.cli.DEFAULT_PARALLELISM
import de.cmdjulian.kirc.cli.DeleteOutput
import de.cmdjulian.kirc.cli.DiveJsonOutput
import de.cmdjulian.kirc.cli.DiveLimits
import de.cmdjulian.kirc.cli.IndexCreateOutput
import de.cmdjulian.kirc.cli.MutateOutput
import de.cmdjulian.kirc.cli.ReferrersOutput
import de.cmdjulian.kirc.cli.SyncOutput
import de.cmdjulian.kirc.cli.TagOutput
import de.cmdjulian.kirc.cli.TagRow
import de.cmdjulian.kirc.cli.VersionOutput
import de.cmdjulian.kirc.cli.deleteSummary
import de.cmdjulian.kirc.cli.service.ArchiveFormatOption
import de.cmdjulian.kirc.cli.service.AuthSettings
import de.cmdjulian.kirc.cli.service.CompressionOption
import de.cmdjulian.kirc.cli.service.CopyOperation
import de.cmdjulian.kirc.cli.service.CopyRequest
import de.cmdjulian.kirc.cli.service.DEFAULT_DIGEST_CHECKS
import de.cmdjulian.kirc.cli.service.DEFAULT_LS_LIMIT
import de.cmdjulian.kirc.cli.service.DeleteRequest
import de.cmdjulian.kirc.cli.service.DiveRequest
import de.cmdjulian.kirc.cli.service.DiveThresholds
import de.cmdjulian.kirc.cli.service.IndexCreateRequest
import de.cmdjulian.kirc.cli.service.InspectMode
import de.cmdjulian.kirc.cli.service.InspectRequest
import de.cmdjulian.kirc.cli.service.InspectResult
import de.cmdjulian.kirc.cli.service.KircConfigStore
import de.cmdjulian.kirc.cli.service.LsRequest
import de.cmdjulian.kirc.cli.service.LsResult
import de.cmdjulian.kirc.cli.service.MutateOperation
import de.cmdjulian.kirc.cli.service.MutateRequest
import de.cmdjulian.kirc.cli.service.OperationProgress
import de.cmdjulian.kirc.cli.service.RegistryAccess
import de.cmdjulian.kirc.cli.service.SyncRequest
import de.cmdjulian.kirc.cli.service.SyncTransport
import de.cmdjulian.kirc.cli.service.TagRequest
import de.cmdjulian.kirc.cli.service.analyzeImage
import de.cmdjulian.kirc.cli.service.createIndex
import de.cmdjulian.kirc.cli.service.deleteImage
import de.cmdjulian.kirc.cli.service.diveFailures
import de.cmdjulian.kirc.cli.service.inspectImage
import de.cmdjulian.kirc.cli.service.listTarget
import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.cli.service.syncRepository
import de.cmdjulian.kirc.cli.service.tagImage
import de.cmdjulian.kirc.cli.service.versionInfo
import de.cmdjulian.kirc.cli.toJsonOutput
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Path
import java.util.Locale

/** What a tool call returns: a one-line [summary] for the model and the [structured] result (a JSON object). */
internal class ToolOutcome(val summary: String, val structured: JsonObject)

/** A tool of the server: its MCP definition, whether it only reads, and what it runs. */
internal class KircTool(val tool: Tool, val readOnly: Boolean, val run: suspend (McpArguments, OperationProgress) -> ToolOutcome)

/** The receipt of the `dive` tool: the analysis and, if thresholds were given, whether the image passes them. */
@Serializable
internal data class DiveToolOutput(
    val analysis: DiveJsonOutput,
    val passed: Boolean,
    val failures: List<String>,
    /** How many paths waste space; `analysis.wastedPaths` holds only the largest [MAX_MCP_WASTED_PATHS]. */
    val wastedPathCount: Int = 0,
)

/** How many wasted paths the dive tool returns. */
internal const val MAX_MCP_WASTED_PATHS = 20

/** The raw JSON a tool returns as it is (a manifest, a config), parsed when it is valid JSON. */
@Serializable
internal data class RawJsonOutput(val digest: String? = null, val json: JsonElement)

/**
 * The tools of `kirc mcp`, one per operation, as thin adapters over the service layer. [connectDaemon], [copy] and
 * [mutate] are replaced in tests.
 */
internal class KircTools(
    private val connectDaemon: () -> SuspendingDockerDaemon = { SuspendingDockerDaemon.connect() },
    private val copy: CopyOperation = CopyOperation(connectDaemon),
    private val mutate: MutateOperation = MutateOperation(),
    supplyChain: SupplyChainTools = SupplyChainTools(),
) {
    /** All tools; with [readOnly] only those that never change a registry, a daemon or a local file. */
    fun tools(readOnly: Boolean): List<KircTool> = all.filter { !readOnly || it.readOnly }

    private val all: List<KircTool> = listOf(
        versionTool(),
        inspectTool(),
        listTool(),
        diveTool(),
        diffTool(),
        copyTool(),
        syncTool(),
        tagTool(),
        deleteTool(),
        mutateTool(),
        indexCreateTool(),
    ) + supplyChain.tools() + artifactTools()

    private fun versionTool() = KircTool(
        Tool(
            name = "version",
            title = "kirc version",
            description = "Returns the version of the kirc CLI serving these tools and of the kirc library it is built on.",
            inputSchema = toolSchema { },
            annotations = ToolAnnotations(title = "kirc version", readOnlyHint = true, idempotentHint = true, openWorldHint = false),
        ),
        readOnly = true,
    ) { _, _ ->
        val output = versionInfo()
        ToolOutcome("kirc ${output.version} (library ${output.kircVersion})", encode(VersionOutput.serializer(), output))
    }

    private fun inspectTool() = KircTool(
        Tool(
            name = "inspect",
            title = "Inspect an image",
            description = """
                Metadata of a container image from its manifest and config only, no layer download. Image: registry
                reference (alpine:3.21, ghcr.io/org/app:v1, repo@sha256:...), archive path (.tar, .tar.gz, .tar.zst),
                oci:<dir>[:tag] or docker-daemon:<name>. Mode 'summary' (default): platform and available platforms,
                compressed size per layer and in total, user (root if unset), entrypoint, cmd, ports, env, labels,
                base image, attestation kinds; history=true adds the build steps, tags=true the newest tags,
                uncompressedSize=true the estimated unpacked sizes (exact sizes need dive, which downloads everything). 'digest':
                the digest only. 'raw': manifest JSON. 'config': config JSON. 'referrers': OCI 1.1 referrers. Images
                only: the digest of an attestation, signature or other artifact fails with a hint to the artifact_* tools
                or verify.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("image", "Image reference, archive path, oci:<dir> or docker-daemon:<name>", required = true)
                enum("mode", "What to return", INSPECT_MODES.keys.toList(), "summary")
                string("platform", "os/arch[/variant] of a multi-platform image (default: this machine's), e.g. linux/arm64")
                boolean("history", "summary: include the build steps (Dockerfile commands)")
                boolean("tags", "summary: include up to 30 of the repository's newest tags")
                boolean("uncompressedSize", "summary: estimate the unpacked size of each layer from a few bytes of it (no layer download)")
                registryOptions()
            },
            annotations = readOnlyAnnotations("Inspect an image"),
        ),
        readOnly = true,
    ) { args, progress ->
        val mode = args.choice("mode", INSPECT_MODES) ?: InspectMode.VIEW
        val withTags = args.boolean("tags")
        val request = InspectRequest(
            image = args.requiredString("image"),
            mode = mode,
            platform = args.string("platform"),
            noTags = !withTags,
            access = args.access(),
            uncompressedSize = args.boolean("uncompressedSize"),
        )
        when (val result = inspectImage(request, progress)) {
            is InspectResult.View -> {
                val summary = imageSummary(result.data, args.boolean("history"), withTags)
                ToolOutcome(
                    "${summary.reference}@${summary.digest} (${summary.platform}, ${plural(summary.layers.size, "layer")}, " +
                        "${summary.compressedSizeBytes} bytes compressed" +
                        summary.uncompressedSizeBytes?.let { ", ~$it bytes uncompressed" }.orEmpty() + ", user ${summary.user})",
                    summary.toJson(),
                )
            }

            is InspectResult.DigestOnly -> ToolOutcome(result.digest, buildJsonObject { put("digest", result.digest) })

            is InspectResult.RawManifest -> rawOutcome("manifest", result.json)

            is InspectResult.RawConfig -> rawOutcome("config", result.json)

            is InspectResult.Referrers -> ToolOutcome(
                "${plural(result.output.referrers.size, "referrer")} of ${result.output.subject}",
                encode(ReferrersOutput.serializer(), result.output),
            )

            is InspectResult.Summary -> error("the Skopeo summary is not offered")
        }
    }

    private fun listTool() = KircTool(
        Tool(
            name = "list",
            title = "List repositories or tags",
            description = """
                Lists the tags of a repository (e.g. nginx, ghcr.io/org/app), newest first, filtered by tagRegex or
                by the digest they point to, or the repositories of a registry (target without a path, e.g. ghcr.io; needs the registry's
                catalog API). The sha256-<digest>[.sig|.att|.sbom] tags cosign and the referrers fallback attach are
                left out and counted (hiddenTags) unless attachedTags. 'digest' costs one request per tag: only the
                newest maxChecks tags are checked (narrow with tagRegex first), and a registry rate limit ends the
                call with rate_limited. With 'details' the digest, platforms, size, layer count and creation time of
                the first 'limit' entries are fetched too (one request per entry).
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("target", "Repository (tags) or registry host (repositories)", required = true)
                string("tagRegex", "Only tags matching this regular expression")
                string("digest", "Only tags pointing to this manifest digest, e.g. to find which version 'latest' is")
                integer(
                    "maxChecks",
                    "With digest: how many of the newest tags are checked (one request each), 0 for all",
                    minimum = 0,
                    default = DEFAULT_DIGEST_CHECKS.toLong(),
                )
                boolean("attachedTags", "Also list the sha256-<digest>[.sig|.att|.sbom] signature, attestation and referrer tags")
                integer(
                    "maxResults",
                    "Names returned at most (the total is always reported), 0 for all",
                    minimum = 0,
                    default = DEFAULT_LIST_RESULTS.toLong(),
                )
                boolean("details", "Fetch metadata (digest, platforms, size, created) for the first 'limit' entries")
                boolean("wide", "With details: also fetch labels, annotations and env vars")
                integer("limit", "With details: how many entries get metadata, 0 for all", minimum = 0, default = DEFAULT_LS_LIMIT.toLong())
                integer("parallelism", "Concurrent requests (details, digest)", minimum = 1, default = DEFAULT_PARALLELISM.toLong())
                registryOptions()
            },
            annotations = readOnlyAnnotations("List repositories or tags"),
        ),
        readOnly = true,
    ) { args, progress ->
        val limit = args.int("limit") ?: DEFAULT_LS_LIMIT
        val request = LsRequest(
            target = args.requiredString("target"),
            access = args.access(),
            details = args.boolean("details"),
            wide = args.boolean("wide"),
            limit = limit,
            all = limit == 0,
            parallelism = args.int("parallelism") ?: DEFAULT_PARALLELISM,
            tagRegex = args.string("tagRegex"),
            digest = args.string("digest"),
            digestChecks = args.int("maxChecks") ?: DEFAULT_DIGEST_CHECKS,
            attachedTags = args.boolean("attachedTags"),
        )
        val maxResults = allIfZero(args.int("maxResults") ?: DEFAULT_LIST_RESULTS)
        when (val result = listTarget(request, progress)) {
            is LsResult.Catalog -> ToolOutcome(
                "${plural(result.output.repositories.size, "repository", "repositories")} in ${result.output.registry}",
                buildJsonObject {
                    put("registry", result.output.registry)
                    putCapped("repositories", result.output.repositories, maxResults)
                    result.rows?.let { put("details", McpOutputJson.encodeToJsonElement(ListSerializer(CatalogRow.serializer()), it)) }
                },
            )

            is LsResult.Tags -> {
                val search = result.digestSearch
                val hidden = if (result.hiddenTags > 0) " (${plural(result.hiddenTags, "attached sha256-* tag")} not listed)" else ""
                val what = if (search != null) "pointing to ${request.digest} in" else "in"
                ToolOutcome(
                    "${plural(result.output.tags.size, "tag")} $what ${result.output.repository}$hidden" +
                        search?.note()?.let { "; $it (tagRegex, maxChecks 0)" }.orEmpty(),
                    buildJsonObject {
                        put("repository", result.output.repository)
                        putCapped("tags", result.output.tags, maxResults)
                        if (result.hiddenTags > 0) put("hiddenTags", result.hiddenTags)
                        search?.let {
                            put("checkedTags", it.checked)
                            put("candidateTags", it.candidates)
                            put("complete", it.complete)
                        }
                        result.rows?.let { put("details", McpOutputJson.encodeToJsonElement(ListSerializer(TagRow.serializer()), it)) }
                    },
                )
            }
        }
    }

    private fun diveTool() = KircTool(
        Tool(
            name = "dive",
            title = "Analyze image layers",
            description = """
                Analyzes an image's layers like dive: per layer its uncompressed size, the build command and how many
                files it adds, modifies and removes, plus the image efficiency and the paths that waste the most space.
                Downloads ALL layers of one platform, so use it only for wasted space and efficiency: sizes come
                cheaper from inspect, files and packages from analyze, changes between images from diff. Thresholds give a
                pass/fail verdict like 'kirc dive --ci'.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("image", "Image to analyze", required = true)
                string("platform", "Platform os/arch[/variant] to analyze (default: current, else the first of the index)")
                number("lowestEfficiency", "Fail if the efficiency (%) is below this")
                integer("highestWastedBytes", "Fail if more bytes than this are wasted", minimum = 0)
                number("highestUserWastedPercent", "Fail if the wasted share (%) is above this")
                integer("parallelism", "Concurrent layer downloads and analyses", minimum = 1, default = DEFAULT_PARALLELISM.toLong())
                integer(
                    "maxEntries",
                    "Abort if the layers hold more entries than this in total",
                    minimum = 1,
                    default = DiveLimits.DEFAULT_MAX_ENTRIES,
                )
                registryOptions()
            },
            annotations = readOnlyAnnotations("Analyze image layers"),
        ),
        readOnly = true,
    ) { args, progress ->
        val request = DiveRequest(
            image = args.requiredString("image"),
            platform = args.string("platform"),
            parallelism = args.int("parallelism") ?: DEFAULT_PARALLELISM,
            maxEntries = args.long("maxEntries") ?: DiveLimits.DEFAULT_MAX_ENTRIES,
            access = args.access(),
        )
        val thresholds =
            DiveThresholds(args.double("lowestEfficiency"), args.long("highestWastedBytes"), args.double("highestUserWastedPercent"))
        val analysis = analyzeImage(request, progress)
        val failures = diveFailures(analysis, thresholds)
        val full = analysis.toJsonOutput()
        // compact for the model: shortened build commands and digests, only the paths that waste the most space
        val compact = full.copy(
            layers = full.layers.map { it.copy(digest = it.digest.take(SHORT_DIGEST_LENGTH), command = shortenCommand(it.command)) },
            wastedPaths = full.wastedPaths.sortedByDescending { it.wastedBytes }.take(MAX_MCP_WASTED_PATHS),
        )
        val output = DiveToolOutput(compact, failures.isEmpty(), failures, full.wastedPaths.size)
        val verdict = if (failures.isEmpty()) "" else ", FAIL: ${failures.joinToString("; ")}"
        ToolOutcome(
            "${analysis.imageName}: efficiency ${"%.1f".format(Locale.ROOT, analysis.efficiencyPercent)}%, " +
                "${analysis.wastedBytes} bytes wasted$verdict",
            encode(DiveToolOutput.serializer(), output),
        )
    }

    private fun copyTool() = KircTool(
        Tool(
            name = "copy",
            title = "Copy an image",
            description = """
                Copies one image (a tag or digest) from source to destination, like skopeo copy, and returns how many
                manifests and blobs were transferred. Locations: a registry reference (alpine:3.21, ghcr.io/org/app:v1),
                oci:path[:tag] (OCI layout directory), dir:path, an archive path (.tar, .tar.gz/.tgz, .tar.zst;
                docker-archive:/oci-archive: fix the format), docker-daemon:name[:tag]. Overwrites the destination tag
                or file. stdin/stdout ('-') are not available over MCP. dryRun reports what would be moved without moving it.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("source", "Source image location", required = true)
                string("destination", "Destination image location", required = true)
                strings("platforms", "Platforms os/arch[/variant] to copy from a multi-platform image (default: current platform)")
                boolean("all", "Copy all platforms of a multi-platform image (excludes 'platforms')")
                boolean("includeReferrers", "Also copy OCI 1.1 referrers (signatures, SBOMs); registry to registry only")
                enum("format", "Archive destination format", ArchiveFormatOption.entries.map { it.id }, "docker")
                enum("compression", "Archive destination compression (default: by file name)", CompressionOption.entries.map { it.id })
                boolean("verifyDiffIds", "Check a source archive's layers against the diff ids of its config before pushing")
                integer("parallelism", "Parallel blob transfers", minimum = 1, default = DEFAULT_PARALLELISM.toLong())
                boolean("dryRun", "Copy nothing: validate and report the manifests, blobs and bytes the copy would move (no blob download)")
                transferOptions()
            },
            annotations = writeAnnotations("Copy an image", idempotent = true),
        ),
        readOnly = false,
    ) { args, progress ->
        val config = KircConfigStore.load()
        val request = CopyRequest(
            source = args.requiredString("source"),
            destination = args.requiredString("destination"),
            srcAccess = RegistryAccess(
                insecure = args.boolean("srcInsecure"),
                insecureRegistries = config.insecureRegistries.orEmpty().toSet(),
            ),
            destAccess = RegistryAccess(
                insecure = args.boolean("destInsecure"),
                insecureRegistries = config.insecureRegistries.orEmpty().toSet(),
            ),
            authfile = args.readablePath("authfile") ?: config.authfile?.let(Path::of),
            platforms = args.strings("platforms"),
            all = args.boolean("all"),
            includeReferrers = args.boolean("includeReferrers"),
            format = args.choice("format", ArchiveFormatOption.entries.associateBy { it.id }),
            destCompressFormat = args.choice("compression", CompressionOption.entries.associateBy { it.id }),
            verifyDiffIds = args.boolean("verifyDiffIds"),
            parallelism = args.int("parallelism") ?: config.effectiveParallelism(),
            dryRun = args.boolean("dryRun"),
            cache = config.blobCache(),
        )
        val receipt = if (request.dryRun) copy.plan(copy.prepare(request)) else copy.copy(request, progress)
        ToolOutcome(
            "${receipt.action} ${receipt.source} -> ${receipt.destination}: ${plural(receipt.manifests, "manifest")}, ${plural(
                receipt.blobs,
                "blob",
            )}, " +
                "${receipt.transferredBytes} bytes",
            encode(CopyOutput.serializer(), receipt),
        )
    }

    private fun syncTool() = KircTool(
        Tool(
            name = "sync",
            title = "Mirror a repository",
            description = """
                Mirrors all tags of a source repository (optionally only those matching tagRegex) to a destination
                repository, or to a local directory with one OCI layout per tag (destination oci:path, or
                transport 'oci'). Overwrites existing destination tags. Use dryRun to list what would be synced first.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("source", "Source repository without tag, e.g. ghcr.io/org/app", required = true)
                string("destination", "Destination repository or oci:directory", required = true)
                enum(
                    "transport",
                    "Destination kind (default: oci for an oci: destination, docker otherwise)",
                    SyncTransport.entries.map { it.id },
                )
                string("tagRegex", "Only sync tags matching this regular expression")
                strings("platforms", "Platforms os/arch[/variant] to copy (default: current platform)")
                boolean("all", "Copy all platforms (excludes 'platforms')")
                boolean("includeReferrers", "Also copy OCI 1.1 referrers; docker transport only")
                integer("parallelism", "Parallel blob transfers", minimum = 1, default = DEFAULT_PARALLELISM.toLong())
                boolean("dryRun", "Only list the tags and where they would go")
                transferOptions()
            },
            annotations = writeAnnotations("Mirror a repository", idempotent = true),
        ),
        readOnly = false,
    ) { args, progress ->
        val config = KircConfigStore.load()
        val request = SyncRequest(
            source = args.requiredString("source"),
            destination = args.requiredString("destination"),
            transport = args.choice("transport", SyncTransport.entries.associateBy { it.id }),
            tagRegex = args.string("tagRegex"),
            platforms = args.strings("platforms"),
            all = args.boolean("all"),
            includeReferrers = args.boolean("includeReferrers"),
            parallelism = args.int("parallelism") ?: config.effectiveParallelism(),
            srcAccess = RegistryAccess(
                insecure = args.boolean("srcInsecure"),
                insecureRegistries = config.insecureRegistries.orEmpty().toSet(),
            ),
            destAccess = RegistryAccess(
                insecure = args.boolean("destInsecure"),
                insecureRegistries = config.insecureRegistries.orEmpty().toSet(),
            ),
            authfile = args.readablePath("authfile") ?: config.authfile?.let(Path::of),
            dryRun = args.boolean("dryRun"),
            cache = config.blobCache(),
        )
        val receipt = syncRepository(request, progress)
        val verb = if (receipt.dryRun) "would sync" else "synced"
        ToolOutcome(
            "$verb ${plural(receipt.tags.size, "tag")} ${receipt.source} -> ${receipt.destination}",
            encode(SyncOutput.serializer(), receipt),
        )
    }

    private fun tagTool() = KircTool(
        Tool(
            name = "tag",
            title = "Tag an image",
            description = """
                Adds a tag to an existing registry image in the same repository without re-uploading blobs (moves the
                tag if it already exists) and returns the pushed digest.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("image", "Existing image reference, e.g. ghcr.io/org/app:1.2.3", required = true)
                string("newTag", "The tag to add, e.g. latest", required = true)
                boolean("dryRun", "Resolve the image and report the digest the tag would get, without tagging")
                registryOptions()
            },
            annotations = writeAnnotations("Tag an image", idempotent = true),
        ),
        readOnly = false,
    ) { args, _ ->
        val receipt =
            tagImage(TagRequest(args.requiredString("image"), args.requiredString("newTag"), args.access(), args.boolean("dryRun")))
        val summary =
            if (receipt.dryRun) {
                "would tag ${receipt.source} (${receipt.digest}) as ${receipt.destination}"
            } else {
                "${receipt.destination}@${receipt.digest}"
            }
        ToolOutcome(summary, encode(TagOutput.serializer(), receipt))
    }

    private fun deleteTool() = KircTool(
        Tool(
            name = "delete",
            title = "Delete an image",
            description = """
                Deletes an image: a registry tag or manifest, or a docker-daemon:name image. Cannot be undone. A tag
                is deleted as a tag (other tags of the same digest stay); a registry that deletes manifests by digest
                only would take every tag of that digest along, so then the delete is refused while other tags point
                to it, unless allTags. By digest it removes the manifest and every tag pointing to it. dryRun
                resolves the target and lists the other tags of its digest.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("target", "Registry reference or docker-daemon:name[:tag]", required = true)
                boolean("allTags", "When the registry deletes by digest only: also delete the other tags pointing to the same manifest")
                boolean("dryRun", "Resolve the target and report what would be deleted, including the other tags of its digest")
                registryOptions()
            },
            annotations = writeAnnotations("Delete an image", idempotent = true),
        ),
        readOnly = false,
    ) { args, progress ->
        val request = DeleteRequest(args.requiredString("target"), args.access(), args.boolean("dryRun"), args.boolean("allTags"))
        val receipt = deleteImage(request, connectDaemon, progress)
        ToolOutcome(deleteSummary(receipt), encode(DeleteOutput.serializer(), receipt))
    }

    private fun mutateTool() = KircTool(
        Tool(
            name = "mutate",
            title = "Mutate an image",
            description = """
                Changes an image in a registry and pushes the result to 'tag' (default: overwrites the image's own
                tag): sets labels, env vars (KEY=VALUE each), manifest annotations, entrypoint and cmd, and appends
                local tar/tar.gz files as layers; removes labels, env vars, annotations and the BuildKit inline cache.
                Other config fields stay as they are. For a multi-platform tag only the selected platform is replaced;
                stripAttestations and removePlatforms remove index entries (BuildKit attestations, platform images).
                Returns the new digest. To attach a file to an image use artifact_push with 'subject'.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("image", "Image reference to mutate", required = true)
                string("tag", "Destination reference (default: the image itself)")
                string("platform", "Platform of a multi-platform image to mutate (default: current platform)")
                strings("labels", "Labels to set, KEY=VALUE each")
                strings("env", "Environment variables to set, KEY=VALUE each")
                strings("annotations", "Manifest annotations to set, KEY=VALUE each")
                strings("entrypoint", "New entrypoint, one array element per argument")
                strings("cmd", "New cmd, one array element per argument")
                strings("appendLayers", "Local tar or tar.gz files to append as layers")
                boolean("stripInlineCache", "Remove the BuildKit inline cache from the config (see artifact_cache)")
                strings("removeLabels", "Label keys to remove")
                strings("removeEnv", "Environment variable names to remove")
                strings("removeAnnotations", "Manifest annotation keys to remove")
                string("stripAttestations", "Remove the BuildKit attestations of an index: all, sbom or provenance")
                strings("removePlatforms", "os/arch[/variant] images to remove from an index, with their attestations")
                boolean("dryRun", "Only validate the request")
                registryOptions()
            },
            annotations = writeAnnotations("Mutate an image", idempotent = false),
        ),
        readOnly = false,
    ) { args, _ ->
        val request = MutateRequest(
            image = args.requiredString("image"),
            tag = args.string("tag"),
            platform = args.string("platform"),
            labels = args.strings("labels"),
            env = args.strings("env"),
            annotations = args.strings("annotations"),
            entrypoint = args.strings("entrypoint").takeIf { it.isNotEmpty() },
            cmd = args.strings("cmd").takeIf { it.isNotEmpty() },
            appendLayers = args.strings("appendLayers").map(Path::of),
            stripInlineCache = args.boolean("stripInlineCache"),
            removeLabels = args.strings("removeLabels"),
            removeEnv = args.strings("removeEnv"),
            removeAnnotations = args.strings("removeAnnotations"),
            stripAttestations = args.string("stripAttestations"),
            removePlatforms = args.strings("removePlatforms"),
            auth = args.auth(),
            insecure = args.boolean("insecure"),
            dryRun = args.boolean("dryRun"),
            cache = KircConfigStore.load().blobCache(),
        )
        val result = mutate.mutate(request)
        ToolOutcome(result.summary, encode(MutateOutput.serializer(), result.output))
    }

    private fun indexCreateTool() = KircTool(
        Tool(
            name = "index_create",
            title = "Create a multi-platform index",
            description = """
                Merges the platform manifests of several source images into one OCI image index pushed to the
                destination reference (overwrites it). Multi-platform sources contribute all their platforms, or only
                'platforms'; a platform may come from one source only. Manifests of other repositories are copied first.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("destination", "Destination index reference, e.g. ghcr.io/org/app:1.0", required = true)
                strings("sources", "Source image references (at least one)")
                strings("platforms", "Platforms os/arch[/variant] to take from multi-platform sources (default: all)")
                boolean("dryRun", "Only validate the request")
                registryOptions()
            },
            annotations = writeAnnotations("Create a multi-platform index", idempotent = true),
        ),
        readOnly = false,
    ) { args, progress ->
        val request = IndexCreateRequest(
            destination = args.requiredString("destination"),
            sources = args.strings("sources"),
            platforms = args.strings("platforms"),
            auth = args.auth(),
            insecure = args.boolean("insecure"),
            dryRun = args.boolean("dryRun"),
            cache = KircConfigStore.load().blobCache(),
        )
        val receipt = createIndex(request, progress)
        val summary = if (receipt.dryRun) {
            "would create index ${receipt.destination} from ${receipt.sources.joinToString()}"
        } else {
            "${receipt.destination}@${receipt.digest} (${plural(receipt.manifestsCount, "entry", "entries")})"
        }
        ToolOutcome(summary, encode(IndexCreateOutput.serializer(), receipt))
    }
}

private val RawJson = Json { isLenient = false }

private fun rawOutcome(what: String, text: String): ToolOutcome {
    val parsed = runCatching { RawJson.parseToJsonElement(text) }.getOrElse { JsonPrimitive(text) }
    return ToolOutcome("$what JSON (${text.length} bytes)", encode(RawJsonOutput.serializer(), RawJsonOutput(json = parsed)))
}

/** The first [max] of [names] under [key], with `total` and, when cut, `truncated` (how many were left out). */
private fun JsonObjectBuilder.putCapped(key: String, names: List<String>, max: Int) {
    put(key, McpOutputJson.encodeToJsonElement(ListSerializer(String.serializer()), names.take(max)))
    put("total", names.size)
    if (names.size > max) put("truncated", names.size - max)
}

/** [value], or no limit for 0: every tool reads a `limit` of 0 as "all". */
internal fun allIfZero(value: Int): Int = if (value == 0) Int.MAX_VALUE else value

/** How many tag or repository names the list tool returns by default. */
private const val DEFAULT_LIST_RESULTS = 100

internal fun <T> encode(serializer: KSerializer<T>, value: T): JsonObject =
    McpOutputJson.encodeToJsonElement(serializer, value) as JsonObject

/** The inspect modes the tool offers; 'summary' is the compact view, not the Skopeo-compatible one of `kirc inspect --json`. */
private val INSPECT_MODES: Map<String, InspectMode> = linkedMapOf(
    "summary" to InspectMode.VIEW,
    "digest" to InspectMode.DIGEST,
    "raw" to InspectMode.RAW,
    "config" to InspectMode.CONFIG,
    "referrers" to InspectMode.REFERRERS,
)

/** The registry options of a tool that talks to one registry: `insecure` and `authfile`. */
internal fun SchemaBuilder.registryOptions() {
    boolean("insecure", "Allow plain HTTP and skip TLS verification for the registry")
    string("authfile", "Docker config file with credentials (default: the Docker config and its credential helpers)")
}

/** The options of a tool that reads from one side and writes to the other. */
private fun SchemaBuilder.transferOptions() {
    boolean("srcInsecure", "Allow plain HTTP and skip TLS verification for the source registry")
    boolean("destInsecure", "Allow plain HTTP and skip TLS verification for the destination registry")
    string("authfile", "Docker config file with credentials (default: the Docker config and its credential helpers)")
}

internal fun McpArguments.auth(): AuthSettings = AuthSettings(authfile = readablePath("authfile"))

/** The registry access of a tool: its credentials and `insecure`, blobs read and added through the blob cache. */
internal fun McpArguments.access(): RegistryAccess {
    val config = KircConfigStore.load()
    val authSettings = AuthSettings(authfile = readablePath("authfile") ?: config.authfile?.let(Path::of))
    return RegistryAccess(
        auth = authSettings,
        insecure = boolean("insecure"),
        cache = config.blobCache(),
        insecureRegistries = config.insecureRegistries.orEmpty().toSet(),
    )
}

internal fun readOnlyAnnotations(title: String) = ToolAnnotations(title = title, readOnlyHint = true, openWorldHint = true)

internal fun writeAnnotations(title: String, idempotent: Boolean) =
    ToolAnnotations(title = title, readOnlyHint = false, destructiveHint = true, idempotentHint = idempotent, openWorldHint = true)
