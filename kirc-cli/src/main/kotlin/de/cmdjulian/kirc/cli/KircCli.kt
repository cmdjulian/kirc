package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.completion.SuspendingCompletionCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.validate
import de.cmdjulian.kirc.cli.service.CONFIG_ENV
import de.cmdjulian.kirc.cli.service.KircConfig
import de.cmdjulian.kirc.cli.service.KircConfigStore
import java.nio.file.Path

internal val DEFAULT_PARALLELISM: Int = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
internal val STDIN_STDOUT_PATH: Path = Path.of("-")

internal data class GlobalCliConfig(
    var quiet: Boolean = false,
    var noInput: Boolean = false,
    var json: Boolean = false,
    var configFile: Path? = null,
)

internal fun CoreSuspendingCliktCommand.globalConfig(): GlobalCliConfig = currentContext.findObject<GlobalCliConfig>() ?: GlobalCliConfig()

/** Loads the user's [KircConfig] from `KIRC_CONFIG` or the default path (never creating it); tests pin a file with [GlobalCliConfig.configFile]. */
internal fun CoreSuspendingCliktCommand.loadConfig(): KircConfig = usageErrors { KircConfigStore.load(globalConfig().configFile) }

/**
 * Registers `-q`/`--quiet` after a command, for the commands without their own: the same as the global `kirc -q <cmd>`,
 * it suppresses the progress view and the receipts (the parent's [KircCli.run] has set the [GlobalCliConfig] by the
 * time a subcommand's options are validated).
 */
internal fun CoreSuspendingCliktCommand.registerQuietOption() {
    registerOption(
        option("-q", "--quiet", help = "Suppress progress output and receipts")
            .flag()
            .validate { if (it) globalConfig().quiet = true },
    )
}

internal class KircCli(internal val globalConfig: GlobalCliConfig = GlobalCliConfig()) : CoreSuspendingCliktCommand(name = "kirc") {
    private val debug: Boolean by option("--debug", help = "Enable HTTP debug logging").flag()
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress progress output").flag()
    private val noInput: Boolean by option("--no-input", help = "Never prompt for interactive input").flag()
    private val json: Boolean by option("--json", help = "Output structured JSON (including errors)").flag()

    init {
        context {
            helpFormatter = { KircHelpFormatter(it) }
            // Clikt-core's default echoer prints everything to stdout; errors and warnings belong on stderr so they
            // never end up in a piped result such as the tar stream of `kirc copy img -`
            echoMessage = { _, message, trailingNewline, err ->
                val out = if (err) System.err else System.out
                if (trailingNewline) out.println(message) else out.print(message)
            }
        }
        // sorted by name, so `kirc --help` lists the commands alphabetically however they are added here
        val commands = listOf(
            CopyCommand(),
            DeleteCommand(),
            DiffCommand(),
            DiveCommand(),
            AnalyzeCommand(),
            ArtifactCommand(),
            InspectCommand(),
            LsCommand(),
            TagCommand(),
            MutateCommand(),
            IndexCommand(),
            LoginCommand(),
            LogoutCommand(),
            SyncCommand(),
            SkillCommand(),
            ScanCommand(),
            SystemCommand(),
            VerifyCommand(),
            UpdateCommand(),
            VersionCommand(),
            McpCommand(),
            SuspendingCompletionCommand(name = "completion"),
        )
        subcommands(commands.sortedBy { it.commandName })
    }

    override fun aliases(): Map<String, List<String>> = mapOf(
        "list-tags" to listOf("ls", "--json"),
        "explore" to listOf("dive"),
    )

    override fun help(context: Context): String = "OCI / Docker container image registry CLI powered by kirc."

    override fun helpEpilog(context: Context): String = "$KIRC_EXAMPLES\n\n$KIRC_ENV_EPILOG"

    override suspend fun run() {
        if (debug) {
            System.setProperty("org.slf4j.simpleLogger.log.de.cmdjulian.kirc.http", "debug")
        }
        globalConfig.quiet = quiet
        globalConfig.noInput = noInput
        globalConfig.json = json
        currentContext.findOrSetObject { globalConfig }
    }
}

/** The examples of `kirc --help`. */
internal val KIRC_EXAMPLES: String = """
    ```
    Examples:
      kirc inspect alpine:3.21                 manifest, config, layers
      kirc analyze packages alpine:3.21        packages in the layers
      kirc analyze files alpine:3.21 /etc      files in the layers
      kirc diff alpine:3.20 alpine:3.21        what changed
      kirc scan nginx:1.27                     known vulnerabilities
      kirc verify ghcr.io/org/app:1.0          who signed it
      kirc copy nginx:1.27 nginx.tar.gz        export to an archive
      kirc system config show                  show persistent defaults
    ```
""".trimIndent()

/** The environment variables documented in `kirc --help`. */
internal val KIRC_ENV_EPILOG: String = """
    ```
    Environment:
      $CONFIG_ENV   Override config.json with inline JSON ({...}) or a file path
    ```
""".trimIndent()
