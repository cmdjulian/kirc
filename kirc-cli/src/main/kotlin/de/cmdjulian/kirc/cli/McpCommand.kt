package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.cli.mcp.KircTools
import de.cmdjulian.kirc.cli.mcp.kircMcpServer
import de.cmdjulian.kirc.cli.mcp.serveMcp
import de.cmdjulian.kirc.cli.service.StdioPolicy
import java.io.InputStream

/**
 * `kirc mcp`: serves kirc's operations as MCP tools over stdio. [tools] and [input] are replaced in tests.
 *
 * stdout is the protocol channel, so the command takes it over: the transport writes to the stdout it found, and
 * `System.out` points to stderr while the server runs, so nothing else (a stray `println`, a library, Clikt) can write
 * a line that is not JSON-RPC. Reading an archive from stdin or writing one to stdout is refused ([StdioPolicy]).
 */
internal class McpCommand(private val tools: () -> KircTools = { KircTools() }, private val input: () -> InputStream = { System.`in` }) :
    CoreSuspendingCliktCommand(name = "mcp") {
    private val readOnly: Boolean by option(
        "--read-only",
        help = "Expose only the tools that never change anything (version, inspect, list, dive)",
    ).flag()

    override fun help(context: Context): String = "Serve kirc as an MCP server over stdio, for AI agents without a shell."

    override fun helpEpilog(context: Context): String = """
        |**Setup:**
        |
        |- Claude Code: `claude mcp add kirc -- kirc mcp`
        |- Claude Desktop, Cursor and others: `{ "mcpServers": { "kirc": { "command": "kirc", "args": ["mcp"] } } }`
        |
        |Credentials come from the Docker config and credential helpers, as for the other commands. Logs go to stderr.
    """.trimMargin()

    override suspend fun run() {
        val protocolOut = System.out
        val server = kircMcpServer(readOnly, tools())
        StdioPolicy.reservedFor = "MCP"
        System.setOut(System.err)
        try {
            serveMcp(server, input(), protocolOut)
        } finally {
            System.setOut(protocolOut)
            StdioPolicy.reservedFor = null
        }
    }
}
