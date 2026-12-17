package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.CliVersion
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.OperationFailure
import de.cmdjulian.kirc.cli.service.OperationProgress
import de.cmdjulian.kirc.cli.service.StdioPolicy
import de.cmdjulian.kirc.cli.service.describeFailure
import io.modelcontextprotocol.kotlin.sdk.server.ClientConnection
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream

/** What the server tells the client about its tools when a session starts. */
internal const val MCP_INSTRUCTIONS: String =
    "kirc works with OCI/Docker images and registries without a Docker daemon. Images are registry references " +
        "(nginx:1.27, ghcr.io/org/app@sha256:...; no host means Docker Hub), oci:<dir>[:tag], archive paths or " +
        "docker-daemon:<name>; platform defaults to this machine's. Credentials come from the user's Docker config " +
        "and credential helpers; tools never take passwords. Use the kirc tools for every image question, never " +
        "shell workarounds like 'crane export | tar' or pulling the image, and prefer the cheapest tool:\n" +
        "- metadata, user, entrypoint, env, labels, platforms, sizes: inspect (no layer download; uncompressedSize " +
        "estimates unpacked sizes)\n" +
        "- what is in the layers: installed packages, 'is X installed', 'which version of X': analyze_packages " +
        "(name filter). A file's content (/etc/os-release, a JDK release file): analyze_file; find files: " +
        "analyze_files (directory tree or glob, sort size). Which users exist: analyze_file /etc/passwd (and " +
        "/etc/group) + inspect (user)\n" +
        "- what is attached to an image (attestations, signatures, referrers, caches): artifact_list; any artifact " +
        "(Helm chart, Docker model, Compose project, ORAS files): artifact_show, a file of it: artifact_cat\n" +
        "- the SBOM the image declares (attached): artifact_sbom; known vulnerabilities or one CVE: scan\n" +
        "- how and from what it was built, base image and whether it is current: artifact_provenance\n" +
        "- is it signed and verified (cosign, keyless): verify\n" +
        "- what changed between two images: diff (default size, metadata, history, layers: manifests and configs " +
        "only; add packages for package changes and files, or one file's unified diff, only when needed: they read " +
        "the layers)\n" +
        "- tags, which version a tag is: list (tagRegex, digest)\n" +
        "- dive downloads every layer: only for wasted space and efficiency.\n" +
        "A limit of 0 means all."

/**
 * The server instructions: [MCP_INSTRUCTIONS], then the write tools among [tools] that accept dryRun, named from the
 * tools served, so a `--read-only` server mentions none.
 */
internal fun mcpInstructions(tools: List<KircTool>): String {
    val writes = tools.filterNot { it.readOnly }.map { it.tool.name }
    if (writes.isEmpty()) return "$MCP_INSTRUCTIONS\nThis server is read-only: it changes no registry, daemon or file."
    return "$MCP_INSTRUCTIONS\nWrite tools (${writes.joinToString()}) accept dryRun to check a request first."
}

/** The MCP server of `kirc mcp`: [tools] (only the read-only ones with [readOnly]) on a server named after the CLI. */
internal fun kircMcpServer(readOnly: Boolean, tools: KircTools = KircTools(), log: PrintStream = System.err): Server {
    val server = Server(
        Implementation(name = "kirc", version = CliVersion.VERSION, title = "kirc"),
        ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
        mcpInstructions(tools.tools(readOnly)),
    )
    for (tool in tools.tools(readOnly)) {
        server.addTool(tool.tool) { request -> callTool(tool, request, this, log) }
    }
    return server
}

/**
 * Runs [tool] for [request], its result cut to [MAX_MCP_RESULT_BYTES] by [capResult]. Progress goes to [connection] as notifications if the client sent a progress token. A
 * failure becomes an `isError` result with the structured error of the CLI's `--json` mode (`error`, `message`,
 * `hint`, `exitCode`), so the model sees what went wrong; a cancellation (`notifications/cancelled`) propagates and
 * the SDK sends no result.
 */
internal suspend fun callTool(tool: KircTool, request: CallToolRequest, connection: ClientConnection, log: PrintStream): CallToolResult {
    val raw = request.arguments ?: JsonObject(emptyMap())
    val args = McpArguments(raw)
    val token = request.params.meta?.progressToken
    return try {
        checkKnownArguments(tool, raw)
        val outcome = capResult(
            if (token != null) {
                val progress = McpProgress(token)
                progress.sending({ connection.notification(it) }) { tool.run(args, progress) }
            } else {
                tool.run(args, OperationProgress.None)
            },
        )
        val text = outcome.summary + "\n" + McpOutputJson.encodeToString(JsonObject.serializer(), outcome.structured)
        CallToolResult(content = listOf(TextContent(text)), structuredContent = outcome.structured)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val failure = describeFailure(e) ?: run {
            // a bug: keep the stack trace on stderr for the user, give the model the message
            log.println(e.stackTraceToString())
            OperationFailure("internal_error", e.message ?: e.toString(), null, 1)
        }
        errorResult(failure)
    }
}

/**
 * Refuses arguments [tool] does not take: a misspelled `tagregex` or an argument of another tool would otherwise be
 * ignored, and the call answer a question the model did not ask.
 */
private fun checkKnownArguments(tool: KircTool, arguments: JsonObject) {
    val known = tool.tool.inputSchema.properties?.keys.orEmpty()
    val unknown = arguments.keys.filter { it !in known }
    if (unknown.isNotEmpty()) {
        throw InvalidRequestException(
            "unknown ${if (unknown.size == 1) "argument" else "arguments"} ${unknown.joinToString { "'$it'" }} for ${tool.tool.name}; " +
                if (known.isEmpty()) "it takes none" else "it takes ${known.joinToString()}",
        )
    }
}

/** The tool result of [raw], its message and hint phrased for the model ([mcpPhrasing]). */
internal fun errorResult(raw: OperationFailure): CallToolResult {
    val failure = raw.copy(message = mcpPhrasing(raw.message), hint = raw.hint?.let(::mcpPhrasing))
    val structured = buildJsonObject {
        put("error", failure.error)
        put("message", failure.message)
        failure.hint?.let { put("hint", it) }
        put("exitCode", failure.exitCode)
    }
    val text = buildString {
        append("${failure.error}: ${failure.message}")
        failure.hint?.let { append("\nhint: $it") }
    }
    return CallToolResult(content = listOf(TextContent(text)), isError = true, structuredContent = structured)
}

/** The CLI commands that have a tool, longest first so `kirc analyze files` is not read as `kirc analyze file`. */
private val COMMAND_TOOLS: List<Pair<String, String>> = listOf(
    "kirc artifact provenance" to "artifact_provenance",
    "kirc artifact cache" to "artifact_cache",
    "kirc artifact show" to "artifact_show",
    "kirc artifact sbom" to "artifact_sbom",
    "kirc artifact list" to "artifact_list",
    "kirc artifact push" to "artifact_push",
    "kirc artifact cat" to "artifact_cat",
    "kirc artifact rm" to "artifact_rm",
    "kirc analyze packages" to "analyze_packages",
    "kirc analyze files" to "analyze_files",
    "kirc analyze file" to "analyze_file",
    "kirc index create" to "index_create",
    "kirc inspect" to "inspect",
    "kirc verify" to "verify",
    "kirc delete" to "delete",
    "kirc mutate" to "mutate",
    "kirc scan" to "scan",
    "kirc diff" to "diff",
    "kirc dive" to "dive",
    "kirc copy" to "copy",
    "kirc sync" to "sync",
    "kirc tag" to "tag",
    "kirc ls" to "list",
).sortedByDescending { it.first.length }

/** `--cli-option (MCP: argument)`: a CLI hint that already names its MCP spelling. */
private val WITH_MCP_SPELLING = Regex("""(?:'[^']*'|\S+) \(MCP: ([^)]+)\)""")

/** A CLI option such as `--tag-regex`, which a tool takes as `tagRegex`. */
private val CLI_OPTION = Regex("""(?<![\w-])--([a-z][a-z0-9]*(?:-[a-z0-9]+)*)""")

/**
 * [text] (an error message or hint of the service layer, written for the CLI) phrased for a model calling the tools:
 * `kirc artifact show X` becomes `artifact_show X`, `--tag-regex` becomes `tagRegex`, a `--x (MCP: y)` pair just `y`.
 * Commands without a tool (`kirc login`) stay: the user runs them.
 */
internal fun mcpPhrasing(text: String): String {
    var result = WITH_MCP_SPELLING.replace(text) { it.groupValues[1] }
    for ((command, tool) in COMMAND_TOOLS) {
        result = Regex(Regex.escape(command) + """\b""").replace(result, tool)
    }
    return CLI_OPTION.replace(result) { match ->
        match.groupValues[1].split('-').mapIndexed { i, part -> if (i == 0) part else part.replaceFirstChar(Char::uppercaseChar) }
            .joinToString("")
    }
}

/**
 * Serves [server] over JSON-RPC lines read from [input] and written to [output] until [input] ends (the client closed
 * it) or the caller is cancelled. Meanwhile no tool may read an archive from stdin or write one to stdout
 * ([StdioPolicy]): they carry the protocol.
 */
internal suspend fun serveMcp(server: Server, input: InputStream, output: OutputStream) {
    val transport = StdioServerTransport(input.asSource().buffered(), output.asSink().buffered())
    val closed = CompletableDeferred<Unit>()
    StdioPolicy.reserve("MCP")
    try {
        val session = server.createSession(transport)
        session.onClose { closed.complete(Unit) }
        // the input may have ended before the callback was registered
        if (session.transport == null) closed.complete(Unit)
        closed.await()
    } finally {
        StdioPolicy.release()
        withContext(NonCancellable) { server.close() }
    }
}
