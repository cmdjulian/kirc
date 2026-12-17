package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.cli.mcp.KircTool
import de.cmdjulian.kirc.cli.mcp.KircTools
import de.cmdjulian.kirc.cli.mcp.kircMcpServer
import de.cmdjulian.kirc.cli.mcp.serveMcp
import java.io.InputStream

/**
 * `kirc mcp`: serves kirc's operations as MCP tools over stdio. [tools] and [input] are replaced in tests.
 *
 * stdout is the protocol channel, so the command takes it over: the transport writes to the stdout it found, and
 * `System.out` points to stderr while the server runs, so nothing else (a stray `println`, a library, Clikt) can write
 * a line that is not JSON-RPC. Reading an archive from stdin or writing one to stdout is refused (see [serveMcp]).
 */
internal class McpCommand(private val tools: () -> KircTools = { KircTools() }, private val input: () -> InputStream = { System.`in` }) :
    CoreSuspendingCliktCommand(name = "mcp") {
    private val quiet: Boolean by quietOption()
    private val readOnly: Boolean by option(
        "--read-only",
        help = "Expose only the read-only tools (listed below): no copy, sync, tag, delete, mutate or push",
    ).flag()

    override fun help(context: Context): String = "Serve kirc to AI agents as an MCP server over stdio."

    override fun helpEpilog(context: Context): String = toolsEpilog(tools().tools(readOnly = false)) + "\n" + """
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
        System.setOut(System.err)
        try {
            serveMcp(server, input(), protocolOut)
        } finally {
            System.setOut(protocolOut)
        }
    }
}

/** The tools of [tools] in the help, read-only ones first: the list `--read-only` keeps, then the ones it leaves out. */
internal fun toolsEpilog(tools: List<KircTool>): String {
    val (reads, writes) = tools.partition { it.readOnly }
    return "**Tools:** ${reads.size} read-only: ${reads.joinToString { "`${it.tool.name}`" }}.\n\n" +
        "${writes.size} that write (left out by `--read-only`, each with dryRun): ${writes.joinToString { "`${it.tool.name}`" }}.\n"
}
