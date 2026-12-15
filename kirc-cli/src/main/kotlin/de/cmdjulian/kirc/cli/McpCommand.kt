package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotification
import io.modelcontextprotocol.kotlin.sdk.types.ProgressNotificationParams
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered

internal class McpCommand : CoreSuspendingCliktCommand(name = "mcp") {
    override fun help(context: Context): String = "Start an MCP server over stdio."

    override suspend fun run() {
        val server = Server(
            Implementation(name = "kirc", version = CliVersion.VERSION),
            ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
        )
        server.addTool(
            name = "version",
            description = "Return the kirc version.",
            inputSchema = ToolSchema(),
            toolAnnotations = ToolAnnotations(readOnlyHint = true),
        ) { request ->
            request.params.meta?.progressToken?.let { token ->
                notification(ProgressNotification(ProgressNotificationParams(token, 1.0, 1.0, "done")))
            }
            CallToolResult(content = listOf(TextContent(CliVersion.VERSION)))
        }
        val transport = StdioServerTransport(System.`in`.asSource().buffered(), System.out.asSink().buffered())
        val done = CompletableDeferred<Unit>()
        val session = server.createSession(transport)
        session.onClose { done.complete(Unit) }
        done.await()
    }
}
