package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.cveJson
import de.cmdjulian.kirc.cli.service.DEFAULT_MCP_CAT_BYTES
import de.cmdjulian.kirc.cli.service.FsCatRequest
import de.cmdjulian.kirc.cli.service.FsFileOutput
import de.cmdjulian.kirc.cli.service.FsLsRequest
import de.cmdjulian.kirc.cli.service.FsSort
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.KircConfigStore
import de.cmdjulian.kirc.cli.service.MaterialRoles
import de.cmdjulian.kirc.cli.service.OperationProgress
import de.cmdjulian.kirc.cli.service.PackagesRequest
import de.cmdjulian.kirc.cli.service.ProvenanceRequest
import de.cmdjulian.kirc.cli.service.ProvenanceSummary
import de.cmdjulian.kirc.cli.service.SbomRequest
import de.cmdjulian.kirc.cli.service.SbomResult
import de.cmdjulian.kirc.cli.service.ScanRequest
import de.cmdjulian.kirc.cli.service.ScanResult
import de.cmdjulian.kirc.cli.service.ScanSources
import de.cmdjulian.kirc.cli.service.VerifyRequest
import de.cmdjulian.kirc.cli.service.imagePackages
import de.cmdjulian.kirc.cli.service.imageProvenance
import de.cmdjulian.kirc.cli.service.imageSbom
import de.cmdjulian.kirc.cli.service.line
import de.cmdjulian.kirc.cli.service.listImageFiles
import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.cli.service.readImageFile
import de.cmdjulian.kirc.cli.service.scanImage
import de.cmdjulian.kirc.cli.service.summaryLine
import de.cmdjulian.kirc.cli.service.toOutput
import de.cmdjulian.kirc.cli.service.verifyImageSignatures
import de.cmdjulian.kirc.cli.supplychain.nvd.NvdCache
import de.cmdjulian.kirc.cli.supplychain.osv.ScanReport
import de.cmdjulian.kirc.cli.supplychain.osv.ScanSource
import de.cmdjulian.kirc.cli.supplychain.osv.Severity
import de.cmdjulian.kirc.cli.supplychain.osv.SeverityCounts
import de.cmdjulian.kirc.cli.supplychain.sbom.OsRelease
import de.cmdjulian.kirc.cli.supplychain.sbom.compactLine
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Path
import java.security.MessageDigest

/** Default number of packages or paths `analyze_packages` and `analyze_files` return. */
private const val DEFAULT_ANALYZE_ENTRIES = 200

/** Default number of packages `sbom` returns. */
private const val DEFAULT_SBOM_PACKAGES = 200

/** Default number of vulnerabilities `scan` returns. */
private const val DEFAULT_SCAN_FINDINGS = 50

/** The `sort` values of analyze_files. */
private val FS_SORTS: Map<String, FsSort> = mapOf("name" to FsSort.NAME, "size" to FsSort.SIZE)

private const val IMAGE_DESCRIPTION = "Image: registry reference (alpine:3.21, ghcr.io/org/app:v1, repo@sha256:...), archive path, " +
    "oci:<dir>[:tag] or docker-daemon:<name>"
private const val PLATFORM_DESCRIPTION = "os/arch[/variant] of a multi-platform image (default: this machine's), e.g. linux/arm64"
private const val LAYER_DESCRIPTION = "Read one layer only: N counts from 1 (the base layer, as inspect lists them), -N from the " +
    "top (-1 is the top layer), or a layer digest prefix. Default: the final filesystem"

/**
 * The tools that interpret an image's content: its layers (`analyze_packages`, `analyze_files`, `analyze_file`), attached SBOM (`artifact_sbom`), known
 * vulnerabilities (`scan`), build provenance (`artifact_provenance`) and signatures (`verify`). All read-only. [osvUrl] gives the
 * OSV API to scan with (`scan.osvUrl`, default the public API), [nvdUrl] the NVD API (`scan.nvdUrl`), [nvdCacheDir] where
 * NVD answers are cached (`scan.nvdCacheDir`, default the user cache directory); tests replace them. `scan.nvdApiKey` raises NVD's rate limit.
 */
internal class SupplyChainTools(
    private val osvUrl: () -> String? = { KircConfigStore.load().scan?.osvUrl },
    private val nvdUrl: () -> String? = { KircConfigStore.load().scan?.nvdUrl },
    private val nvdCacheDir: () -> Path? = { KircConfigStore.load().scan?.nvdCacheDir?.let(Path::of) ?: NvdCache.defaultDir() },
) {
    /** The tools, in the order `tools/list` shows them. */
    fun tools(): List<KircTool> =
        listOf(analyzePackagesTool(), analyzeFilesTool(), analyzeFileTool(), sbomTool(), scanTool(), provenanceTool(), verifyTool())

    private fun analyzePackagesTool() = KircTool(
        Tool(
            name = "analyze_packages",
            title = "List the packages in an image's layers",
            description = """
                The packages actually installed in an image's layers, read without pulling or running it (OS packages
                apk/deb/rpm, Java, npm, Python, Go modules); an attached SBOM is never used (that is artifact_sbom).
                The input for 'is X installed' and 'which version of X': 'name' returns only the packages named like
                it (exact matches first). 'layer' detects only what one layer installed.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("image", IMAGE_DESCRIPTION, required = true)
                string("name", "Only the packages named like this, e.g. openssl or org.apache.logging.log4j:log4j-core")
                string("layer", LAYER_DESCRIPTION)
                integer("limit", "Return at most this many packages, 0 for all", minimum = 0, default = DEFAULT_ANALYZE_ENTRIES.toLong())
                string("platform", PLATFORM_DESCRIPTION)
                registryOptions()
            },
            annotations = readOnlyAnnotations("List the packages in an image's layers"),
        ),
        readOnly = true,
    ) { args, progress ->
        val request = PackagesRequest(
            image = args.requiredString("image"),
            platform = args.string("platform"),
            access = args.access(),
            packageName = args.string("name"),
            layer = args.layer(),
        )
        val limit = args.int("limit") ?: DEFAULT_ANALYZE_ENTRIES
        val result = imagePackages(request, progress)
        ToolOutcome(sbomSummary(result, "the layers"), sbomStructured(result, allIfZero(limit)))
    }

    private fun analyzeFilesTool() = KircTool(
        Tool(
            name = "analyze_files",
            title = "List the files in an image's layers",
            description = """
                The paths of an image's filesystem, read without pulling or running it. 'path' is a directory (default
                /), listed as a tree depth first, 'depth' levels deep (default 1, 0 for all), each directory's size the
                total below it; or a glob (* within a directory, ** any depth, ?; without / it matches file names
                anywhere, e.g. '*.jar'). One line per path: mode, uid:gid, size, path, symlink target. 'sort' size
                orders the largest first; 'layer' lists what one layer adds.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("image", IMAGE_DESCRIPTION, required = true)
                string("path", "Directory (default /) or glob, e.g. /etc or /etc/**/*.conf")
                integer("depth", "Directory levels to expand, 0 for all", minimum = 0, default = 1)
                enum("sort", "Order by name (default) or size, largest first", FS_SORTS.keys.toList())
                string("layer", LAYER_DESCRIPTION)
                integer(
                    "limit",
                    "A directory tree lists at most this many entries per directory (the rest counted in 'omitted'), a glob " +
                        "at most this many paths; 0 for all",
                    minimum = 0,
                    default = DEFAULT_ANALYZE_ENTRIES.toLong(),
                )
                string("platform", PLATFORM_DESCRIPTION)
                registryOptions()
            },
            annotations = readOnlyAnnotations("List the files in an image's layers"),
        ),
        readOnly = true,
    ) { args, progress -> listFilesOutcome(args, progress) }

    private fun analyzeFileTool() = KircTool(
        Tool(
            name = "analyze_file",
            title = "Read one file of an image",
            description = """
                The content of one file of an image, symlinks followed (text as text, at most maxBytes, default 64 KiB;
                a binary file only its size and sha256 unless maxBytes is given, then base64), read top-down so only the layers down to it are downloaded. E.g.
                /etc/passwd for the users (plus inspect's user field for the user the image runs as), /etc/os-release
                for the OS, /usr/lib/jvm/default-jvm/release for the Java version; 'layer' reads it as one layer wrote it.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("image", IMAGE_DESCRIPTION, required = true)
                string("path", "Absolute path of the file, e.g. /etc/os-release", required = true)
                string("layer", LAYER_DESCRIPTION)
                integer(
                    "maxBytes",
                    "Return at most this many bytes (default 64 KiB of text); a binary file's content only when given, as base64",
                    minimum = 0,
                )
                string("platform", PLATFORM_DESCRIPTION)
                registryOptions()
            },
            annotations = readOnlyAnnotations("Read one file of an image"),
        ),
        readOnly = true,
    ) { args, progress -> readFileOutcome(args, args.requiredString("path"), progress) }

    private suspend fun listFilesOutcome(args: McpArguments, progress: OperationProgress): ToolOutcome {
        val limit = args.int("limit") ?: DEFAULT_ANALYZE_ENTRIES
        val request = FsLsRequest(
            image = args.requiredString("image"),
            glob = args.string("path"),
            layer = args.layer(),
            limit = limit,
            platform = args.string("platform"),
            access = args.access(),
            sort = args.choice("sort", FS_SORTS) ?: FsSort.NAME,
            depth = args.int("depth") ?: 1,
        )
        val output = listImageFiles(request, progress)
        val (lines, cut) = capLines(output.entries.map { it.line() })
        val structured = buildJsonObject {
            put("image", output.image)
            put("platform", output.platform)
            put("glob", output.glob)
            output.resolvedGlob?.let { put("resolvedGlob", it) }
            output.layer?.let { put("layer", it) }
            output.directory?.let { put("directory", it) }
            put("count", lines.size)
            put("total", output.total)
            put("totalSize", output.totalSize)
            put("truncated", output.truncated || cut > 0)
            if (cut > 0) put("hint", "$cut more paths left out to keep the result small: narrow 'path', lower 'depth' or use a glob")
            putJsonArray("files") { lines.forEach { add(it) } }
            if (output.omitted.isNotEmpty()) {
                putJsonArray("omitted") {
                    output.omitted.forEach { add("${it.directory}: ${plural(it.count, "more entry", "more entries")}, ${it.size} bytes") }
                }
            }
        }
        val listed = if (lines.size < output.total) "${lines.size} of ${output.total}" else "${output.total}"
        val what =
            output.directory?.let { "$listed ${if (listed == "1") "path" else "paths"} below $it" }
                ?: "$listed ${if (listed == "1") "path matches" else "paths match"} ${output.glob}"
        val first = plural(limit, "entry", "entries")
        val more = when {
            cut > 0 -> ", $cut more left out (narrow path or depth)"
            output.omitted.size == 1 -> ", ${output.omitted.single().directory} lists only its first $first (see omitted)"
            output.omitted.isNotEmpty() -> ", ${output.omitted.size} directories list only their first $first (see omitted)"
            output.truncated -> ", more not shown (raise limit)"
            else -> ""
        }
        return ToolOutcome("$what in ${output.image} (${output.platform}), ${output.totalSize} bytes in all$more", structured)
    }

    private suspend fun readFileOutcome(args: McpArguments, path: String, progress: OperationProgress): ToolOutcome {
        val request = FsCatRequest(
            image = args.requiredString("image"),
            path = path,
            layer = args.layer(),
            maxBytes = args.int("maxBytes") ?: DEFAULT_MCP_CAT_BYTES,
            platform = args.string("platform"),
            access = args.access(),
        )
        val result = readImageFile(request, progress)
        val output = result.toOutput()
        val via = if (result.resolvedPath != result.path) " -> ${result.resolvedPath}" else ""
        // binary bytes are useless to a model unless it asked for them
        if (!result.isText && args.int("maxBytes") == null) {
            val structured = buildJsonObject {
                put("image", output.image)
                put("platform", output.platform)
                put("path", output.path)
                if (result.resolvedPath != result.path) put("resolvedPath", result.resolvedPath)
                put("layer", result.layer)
                put("size", output.size)
                put("encoding", "binary")
                // the digest of what was read: only the whole file's when it fit the default read
                if (!result.truncated) put("sha256", sha256Hex(result.bytes))
                put("hint", "binary content left out: pass maxBytes to get it as base64")
            }
            return ToolOutcome(
                "${result.path}$via: ${result.size} bytes (binary, content left out; pass maxBytes for base64), layer ${result.layer}",
                structured,
            )
        }
        val encoding = output.encoding
        val structured = encode(FsFileOutput.serializer(), output)
        val truncated = if (result.truncated) ", truncated to ${result.bytes.size}" else ""
        return ToolOutcome("${result.path}$via: ${result.size} bytes ($encoding$truncated), layer ${result.layer}", structured)
    }

    private fun sbomTool() = KircTool(
        Tool(
            name = "artifact_sbom",
            title = "Show the SBOM attached to an image",
            description = """
                The SBOM the image declares: attached as a BuildKit attestation, a verified cosign attestation or an OCI
                referrer (a cosign attestation whose signature does not verify only as the last resort, then with
                verification 'unverified' and a warning); the result names which. Fails with a hint when none is attached: the packages actually in
                the layers are analyze_packages'. Returns the counts per package type and the packages as 'type name
                version' lines, capped by limit; 'name' returns only the packages named like it (exact matches
                first). For known vulnerabilities use scan.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("image", IMAGE_DESCRIPTION, required = true)
                string("name", "Only the packages named like this, e.g. openssl or org.apache.logging.log4j:log4j-core")
                integer("limit", "Return at most this many packages, 0 for all", minimum = 0, default = DEFAULT_SBOM_PACKAGES.toLong())
                string("platform", PLATFORM_DESCRIPTION)
                registryOptions()
            },
            annotations = readOnlyAnnotations("Show the SBOM attached to an image"),
        ),
        readOnly = true,
    ) { args, progress ->
        val request = SbomRequest(
            image = args.requiredString("image"),
            platform = args.string("platform"),
            access = args.access(),
            packageName = args.string("name"),
        )
        val limit = allIfZero(args.int("limit") ?: DEFAULT_SBOM_PACKAGES)
        val result = imageSbom(request, progress)
        ToolOutcome(sbomSummary(result) + warningSuffix(result.source.warning), sbomStructured(result, limit))
    }

    private fun scanTool() = KircTool(
        Tool(
            name = "scan",
            title = "Scan an image for vulnerabilities",
            description = """
                The one call to answer 'does image X have known vulnerabilities' and 'is image X affected by CVE-Y':
                takes the image's SBOM (the attached one, else the packages detected from the layers, see analyze_packages) and checks every package
                against OSV (osv.dev); Java runtimes (JDK/JRE), which OSV does not track, against NVD by their CPE.
                Without 'cve': the vulnerabilities, most severe first (capped by limit), with severity, score, affected
                package, the fixed versions and the database each came from (source); filter with severity, fixable and
                package. With 'cve' (a CVE, GHSA or distribution id): whether the image is affected, by which package and
                version, and the fixed version. Needs network access to OSV and NVD.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("image", IMAGE_DESCRIPTION, required = true)
                string("cve", "Check only this vulnerability id, e.g. CVE-2024-6119")
                enum("severity", "Only vulnerabilities at least this severe", listOf("critical", "high", "medium", "low"))
                boolean("fixable", "Only vulnerabilities with a fixed version")
                string("package", "Only the packages with this name, e.g. openssl")
                boolean("generate", "Scan an SBOM generated from the layers even if one is attached")
                enum(
                    "source",
                    "The vulnerability databases: osv, nvd (packages with a CPE OSV does not cover, such as Java runtimes) or all",
                    ScanSources.entries.map { it.id },
                    default = ScanSources.ALL.id,
                )
                integer(
                    "limit",
                    "Return at most this many vulnerabilities, 0 for all",
                    minimum = 0,
                    default = DEFAULT_SCAN_FINDINGS.toLong(),
                )
                string("platform", PLATFORM_DESCRIPTION)
                registryOptions()
            },
            annotations = readOnlyAnnotations("Scan an image for vulnerabilities"),
        ),
        readOnly = true,
    ) { args, progress ->
        val request = ScanRequest(
            image = args.requiredString("image"),
            platform = args.string("platform"),
            access = args.access(),
            generate = args.boolean("generate"),
            cve = args.string("cve"),
            minSeverity = args.choice("severity", SEVERITIES) ?: Severity.UNKNOWN,
            fixableOnly = args.boolean("fixable"),
            packageName = args.string("package"),
            osvUrl = osvUrl(),
            sources = args.choice("source", ScanSources.entries.associateBy { it.id }) ?: ScanSources.ALL,
            nvdUrl = nvdUrl(),
            nvdApiKey = KircConfigStore.load().scan?.nvdApiKey,
            nvdCacheDir = nvdCacheDir(),
        )
        val limit = allIfZero(args.int("limit") ?: DEFAULT_SCAN_FINDINGS)
        when (val result = scanImage(request, progress)) {
            is ScanResult.Full -> ToolOutcome(
                result.report.summaryLine(result.image) + warningSuffix(result.report.source.warning),
                scanStructured(result, limit),
            )

            is ScanResult.Cve -> ToolOutcome(result.report.message, cveJson(result))
        }
    }

    private fun provenanceTool() = KircTool(
        Tool(
            name = "artifact_provenance",
            title = "Show how an image was built",
            description = """
                How an image was built, from its SLSA provenance (v0.2 and v1) in a BuildKit attestation, a verified
                cosign attestation or an OCI referrer; a cosign attestation whose signature does not verify only as
                the last resort, then with verification 'unverified' and a warning. Returns builder, build type, source repository, ref and commit, Dockerfile or
                workflow, frontend, build args, build times, reproducible flag, and the materials, each with its role:
                base-image (FROM of the final stage), build-stage (FROM of an earlier stage, build-time only), image
                (a FROM, stage unknown), frontend (# syntax=), build-tool (e.g. the SBOM generator), source (git) or
                file. For the base image and build stages it checks whether the tag still points to the digest the
                image was built from ('updated' means a rebuild would pick up a newer image; noCheckBase skips these
                lookups); frontend and build tools are not checked.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("image", IMAGE_DESCRIPTION, required = true)
                boolean("noCheckBase", "Do not look up the base images' tags")
                string("platform", PLATFORM_DESCRIPTION)
                registryOptions()
            },
            annotations = readOnlyAnnotations("Show how an image was built"),
        ),
        readOnly = true,
    ) { args, progress ->
        val request = ProvenanceRequest(
            image = args.requiredString("image"),
            platform = args.string("platform"),
            access = args.access(),
            checkBase = !args.boolean("noCheckBase"),
        )
        val summary = imageProvenance(request, progress)
        ToolOutcome(provenanceSummaryLine(summary) + warningSuffix(summary.warning), encode(ProvenanceSummary.serializer(), summary))
    }

    private fun verifyTool() = KircTool(
        Tool(
            name = "verify",
            title = "Verify an image's signatures",
            description = """
                The one call to answer 'is this image signed and verified?': finds the cosign signatures and
                attestations of a registry image (sha256-<hex>.sig/.att tags and Sigstore bundle referrers) and
                verifies them against Sigstore's public-good trusted root (Fulcio certificate, Rekor entry). status is
                unsigned, signed-unverified, verified (valid, signer not pinned: check the identity shown) or
                verified-identity (matches the given key, or identity and issuer). Pin a signer with key (a PEM file),
                or with certificateIdentity(Regexp) plus certificateOidcIssuer(Regexp). Registry images only.
            """.trimIndent().replace('\n', ' '),
            inputSchema = toolSchema {
                string("image", "Registry image reference, e.g. cgr.dev/chainguard/static:latest", required = true)
                string("key", "Path of a PEM public key (cosign.pub) the signatures must verify with")
                string("certificateIdentity", "Exact signer identity (certificate SAN) of a keyless signature")
                string("certificateIdentityRegexp", "Regular expression the signer identity must match")
                string("certificateOidcIssuer", "Exact OIDC issuer, e.g. https://token.actions.githubusercontent.com")
                string("certificateOidcIssuerRegexp", "Regular expression the OIDC issuer must match")
                string("trustedRoot", "Path of a Sigstore trusted_root.json (default: the embedded public-good root)")
                boolean("insecureIgnoreTlog", "Accept signatures without a Rekor transparency log entry")
                string("platform", "os/arch[/variant]: verify that platform's manifest (default: the digest the reference names)")
                registryOptions()
            },
            annotations = readOnlyAnnotations("Verify an image's signatures"),
        ),
        readOnly = true,
    ) { args, progress ->
        val request = VerifyRequest(
            image = args.requiredString("image"),
            platform = args.string("platform"),
            access = args.access(),
            keyFile = args.readablePath("key"),
            identity = args.string("certificateIdentity"),
            identityRegexp = args.string("certificateIdentityRegexp"),
            issuer = args.string("certificateOidcIssuer"),
            issuerRegexp = args.string("certificateOidcIssuerRegexp"),
            trustedRootFile = args.readablePath("trustedRoot"),
            ignoreTransparencyLog = args.boolean("insecureIgnoreTlog"),
        )
        val report = verifyImageSignatures(request, progress)
        ToolOutcome(report.summary, Json.parseToJsonElement(report.toJson()).jsonObject)
    }
}

private val SEVERITIES: Map<String, Severity> =
    listOf(Severity.CRITICAL, Severity.HIGH, Severity.MEDIUM, Severity.LOW).associateBy { it.label }

/** The `layer` argument: a layer number (as a JSON number or string) or a digest prefix. */
private fun McpArguments.layer(): String? = try {
    string("layer")
} catch (_: InvalidRequestException) {
    int("layer")?.toString()
}

private fun OsRelease.label(): String = prettyName ?: listOfNotNull(id, versionId).joinToString(" ")

/** The one-line summary of [result]; [origin] says where the packages came from (default: the source's kind). */
private fun sbomSummary(result: SbomResult, origin: String = result.source.kind): String {
    val document = result.document
    val os = document.os?.let { "; os ${it.label()}" }.orEmpty()
    val search = result.search ?: return "${plural(document.packages.size, "package")} in ${result.image} (${result.platform}) from " +
        "$origin$os"
    val matches = search.exact + search.partial
    if (matches.isEmpty()) {
        return "no package named like '${search.query}' among ${plural(document.packages.size, "package")} of ${result.image}$os"
    }
    val shown = matches.take(SUMMARY_MATCHES).joinToString { "${it.name} ${it.version ?: "?"} (${it.type})" }
    return "'${search.query}': ${search.exact.size} exact and ${plural(search.partial.size, "partial match", "partial matches")}: $shown" +
        (if (matches.size > SUMMARY_MATCHES) ", ..." else "") + os
}

private const val SUMMARY_MATCHES = 5

private fun sbomStructured(result: SbomResult, limit: Int): JsonObject {
    val document = result.document
    return buildJsonObject {
        put("image", result.image)
        put("platform", result.platform)
        put("source", sourceJson(result.source))
        document.os?.let { put("os", it.label()) }
        put("packageCount", document.packages.size)
        putJsonObject("byType") {
            document.packages.groupingBy { it.type }.eachCount().toSortedMap().forEach { (type, count) -> put(type, count) }
        }
        val search = result.search
        if (search != null) {
            put("query", search.query)
            put("matchCount", search.exact.size + search.partial.size)
            val (exact, exactCut) = capLines(search.exact.take(limit).map { it.compactLine() })
            val partialRoom = (limit - search.exact.size).coerceAtLeast(0)
            val (partial, partialCut) = capLines(
                search.partial.take(partialRoom).map { it.compactLine() },
                MAX_MCP_LINE_CHARS - exact.sumOf { it.length + 1 },
            )
            putJsonArray("exact") { exact.forEach { add(it) } }
            putJsonArray("partial") { partial.forEach { add(it) } }
            put("truncated", search.exact.size + search.partial.size > limit || exactCut + partialCut > 0)
        } else {
            val sorted = document.packages.sortedWith(compareBy({ it.type }, { it.namespace.orEmpty() }, { it.name }))
            val (lines, cut) = capLines(sorted.take(limit).map { it.compactLine() })
            putJsonArray("packages") { lines.forEach { add(it) } }
            put("truncated", sorted.size > limit || cut > 0)
            if (cut > 0) put("hint", "$cut more packages left out to keep the result small: filter with 'name'")
        }
        if (document.notes.isNotEmpty()) putJsonArray("notes") { document.notes.forEach { add(it) } }
    }
}

private fun sourceJson(source: ScanSource): JsonObject = buildJsonObject {
    put("kind", source.kind)
    put("description", source.description)
    source.verification?.let { put("verification", it) }
    source.warning?.let { put("warning", it) }
}

private fun scanStructured(result: ScanResult.Full, limit: Int): JsonObject {
    val report: ScanReport = result.report
    return buildJsonObject {
        put("image", result.image)
        put("platform", result.platform)
        put("source", sourceJson(report.source))
        report.os?.let { put("os", it.label()) }
        put("counts", encode(SeverityCounts.serializer(), report.counts))
        if (report.hiddenUnknown > 0) put("hiddenUnknown", report.hiddenUnknown)
        put("scannedPackages", report.scannedPackages)
        if (report.sources.isNotEmpty()) putJsonArray("sources") { report.sources.forEach { add(it) } }
        if (report.unscannedPackages > 0) {
            putJsonArray("unscanned") { report.unscanned.forEach { add("${plural(it.count, "package")}: ${it.reason}") } }
        }
        putJsonArray("findings") {
            for (finding in report.findings.take(limit)) {
                addJsonObject {
                    put("id", finding.id)
                    put("severity", finding.severity.label)
                    put("source", finding.source)
                    finding.score?.let { put("score", it) }
                    finding.severityFrom?.let { put("severityFrom", it) }
                    finding.aliases.firstOrNull { it.startsWith("CVE-") && it != finding.id }?.let { put("cve", it) }
                    finding.summary?.let { put("summary", it) }
                    putJsonArray("packages") {
                        for (pkg in finding.packages) {
                            val fixed = if (pkg.fixedVersions.isEmpty()) " (no fix)" else " -> ${pkg.fixedVersions.joinToString(" / ")}"
                            add("${pkg.name} ${pkg.version}$fixed")
                        }
                    }
                }
            }
        }
        put("truncated", report.findings.size > limit)
        if (report.notes.isNotEmpty()) putJsonArray("notes") { report.notes.forEach { add(it) } }
    }
}

private fun provenanceSummaryLine(summary: ProvenanceSummary): String = buildString {
    append(summary.image).append(" (").append(summary.platform).append(")")
    summary.builderId?.let { append(": built by ").append(it) }
    summary.sourceRepository?.let { repository ->
        append(" from ").append(repository)
        summary.sourceCommit?.let { append("@").append(it.take(COMMIT_PREFIX)) }
    }
    summary.entryPoint?.let { append(" (").append(it).append(")") }
    fun images(role: String) = summary.materials.filter { it.role == role && it.image != null }
        .joinToString { it.image + (it.baseImage?.let { check -> " ${check.status}" }.orEmpty()) }
    for ((role, label) in listOf(
        MaterialRoles.BASE_IMAGE to "base image",
        MaterialRoles.BUILD_STAGE to "build stages",
        MaterialRoles.IMAGE to "images",
    )) {
        val shown = images(role)
        if (shown.isNotEmpty()) append("; ").append(label).append(": ").append(shown)
    }
}

private const val COMMIT_PREFIX = 12

/** `; WARNING: ...` for the text of a tool result read from an attestation whose signature does not verify. */
private fun warningSuffix(warning: String?): String = warning?.let { "; WARNING: $it" }.orEmpty()

/**
 * The most characters of path or package lines a tool returns, whatever its limit: a result must fit a model's context.
 * Below [MAX_MCP_RESULT_BYTES], so the lines with their JSON quoting and the other fields still fit the result cap.
 */
internal const val MAX_MCP_LINE_CHARS = 48 * 1024

/** The first of [lines] that fit [maxChars] characters, and how many were left out. */
internal fun capLines(lines: List<String>, maxChars: Int = MAX_MCP_LINE_CHARS): Pair<List<String>, Int> {
    var used = 0
    val kept = lines.takeWhile { line ->
        used += line.length + 1
        used <= maxChars
    }
    return kept to lines.size - kept.size
}

private fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
