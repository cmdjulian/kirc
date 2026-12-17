package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.cli.service.CONFIG_ENV
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.KircConfigKeys
import de.cmdjulian.kirc.cli.service.KircConfigStore
import de.cmdjulian.kirc.cli.service.USER_CONFIG_DIR_HELP
import de.cmdjulian.kirc.cli.service.defaultConfigFile
import kotlinx.serialization.Serializable
import java.nio.file.Files
import java.nio.file.Path

/** `kirc system config`: inspect and update persistent user configuration (`config.json`). */
internal class ConfigCommand : CoreSuspendingCliktCommand(name = "config") {
    init {
        registerQuietOption()
        subcommands(
            ConfigShowCommand(),
            ConfigGetCommand(),
            ConfigSetCommand(),
            ConfigUnsetCommand(),
            ConfigInitCommand(),
        )
    }

    override fun help(context: Context): String = "Show or update persistent kirc configuration."

    override fun helpEpilog(context: Context): String = """
        |Configuration is stored as JSON in $USER_CONFIG_DIR_HELP.
        |The file is created only when you run `kirc system config set` or `kirc system config init`; without it,
        |kirc uses built-in defaults. CLI flags override configured values.
    """.trimMargin()

    override suspend fun run() = Unit
}

/** One entry in `kirc system config show --json`. */
@Serializable
internal data class ConfigEntryOutput(
    val key: String,
    val value: String,
    val source: String,
    val defaultValue: String,
    val description: String,
)

/** The result of `kirc system config show --json`. */
@Serializable
internal data class ConfigShowOutput(val path: String, val exists: Boolean, val entries: List<ConfigEntryOutput>)

/** The result of `kirc system config get --json`. */
@Serializable
internal data class ConfigGetOutput(val key: String, val value: String, val source: String)

/** The result of `kirc system config set` / `unset` / `init --json`. */
@Serializable
internal data class ConfigWriteOutput(val path: String, val action: String, val key: String? = null, val value: String? = null)

private fun CoreSuspendingCliktCommand.requireConfigPath(explicit: Path?): Path {
    explicit?.let { return it }
    globalConfig().configFile?.let { return it }
    val envOverride = System.getenv(CONFIG_ENV)?.takeIf { it.isNotBlank() }?.trim()
    if (envOverride != null) {
        if (envOverride.startsWith("{")) {
            throw InvalidRequestException("cannot modify inline $CONFIG_ENV configuration; pass --config-file or unset $CONFIG_ENV")
        }
        return Path.of(envOverride)
    }
    return defaultConfigFile()
        ?: throw CliExecutionError("no configuration directory: neither XDG_CONFIG_HOME nor HOME is set")
}

private fun CoreSuspendingCliktCommand.configSourceLabel(explicit: Path?): Pair<String, Boolean> {
    explicit?.let { return it.toString() to Files.exists(it) }
    globalConfig().configFile?.let { return it.toString() to Files.exists(it) }
    val envOverride = System.getenv(CONFIG_ENV)?.takeIf { it.isNotBlank() }?.trim()
    if (envOverride != null) {
        if (envOverride.startsWith("{")) return CONFIG_ENV to true
        val envPath = Path.of(envOverride)
        return envPath.toString() to Files.exists(envPath)
    }
    val path = defaultConfigFile()
        ?: throw CliExecutionError("no configuration directory: neither XDG_CONFIG_HOME nor HOME is set")
    return path.toString() to Files.exists(path)
}

private fun maskSecret(value: String): String = if (value.length <= 4) "****" else "****" + value.takeLast(4)

private class ConfigShowCommand : CoreSuspendingCliktCommand(name = "show") {
    init {
        registerQuietOption()
    }

    private val configFile: Path? by option("--config-file", hidden = true, help = "Path to config.json").path()
    private val jsonOutput: Boolean by option("--json", help = "Output the configuration as JSON").flag()

    override fun help(context: Context): String = "Show all configuration keys, effective values and their source."

    override suspend fun run() {
        val explicit = configFile ?: globalConfig().configFile
        val (path, exists) = configSourceLabel(configFile)
        val config = usageErrors { KircConfigStore.load(explicit) }
        val entries = KircConfigKeys.all.map { spec ->
            val configured = spec.configuredValue(config)
            val raw = spec.effectiveValue(config)
            val shown = if (spec.secret && configured != null) maskSecret(raw) else raw
            ConfigEntryOutput(
                key = spec.name,
                value = shown,
                source = if (configured != null) "config" else "default",
                defaultValue = spec.defaultText,
                description = spec.description,
            )
        }
        val output = ConfigShowOutput(path, exists, entries)
        if (jsonOutput || globalConfig().json) {
            println(CliJson.encodeToString(ConfigShowOutput.serializer(), output))
            return
        }
        print(renderConfigShow(output))
    }
}

private class ConfigGetCommand : CoreSuspendingCliktCommand(name = "get") {
    init {
        registerQuietOption()
    }

    private val configFile: Path? by option("--config-file", hidden = true, help = "Path to config.json").path()
    private val jsonOutput: Boolean by option("--json", help = "Output the value as JSON").flag()
    private val key: String by argument("KEY", help = "Configuration key to read")

    override fun help(context: Context): String = "Print the effective value of one configuration key."

    override suspend fun run() {
        val spec = usageErrors { KircConfigKeys.require(key) }
        val explicit = configFile ?: globalConfig().configFile
        val _ = configSourceLabel(configFile)
        val config = usageErrors { KircConfigStore.load(explicit) }
        val configured = spec.configuredValue(config)
        val value = spec.effectiveValue(config)
        val source = if (configured != null) "config" else "default"
        if (jsonOutput || globalConfig().json) {
            println(CliJson.encodeToString(ConfigGetOutput.serializer(), ConfigGetOutput(spec.name, value, source)))
            return
        }
        println(value)
    }
}

private class ConfigSetCommand : CoreSuspendingCliktCommand(name = "set") {
    init {
        registerQuietOption()
    }

    private val configFile: Path? by option("--config-file", hidden = true, help = "Path to config.json").path()
    private val jsonOutput: Boolean by option("--json", help = "Output a JSON receipt").flag()
    private val key: String by argument("KEY", help = "Configuration key to set")
    private val value: String by argument("VALUE", help = "Value to store")

    override fun help(context: Context): String = "Set a configuration key in config.json (creates the file if needed)."

    override suspend fun run() {
        val spec = usageErrors { KircConfigKeys.require(key) }
        val path = requireConfigPath(configFile)
        val updated = usageErrors {
            val current = KircConfigStore.loadForEdit(path)
            val next = spec.set(current, value)
            KircConfigStore.save(next, path)
            next
        }
        val stored = spec.configuredValue(updated) ?: spec.effectiveValue(updated)
        val shown = if (spec.secret) maskSecret(stored) else stored
        val output = ConfigWriteOutput(path.toString(), "set", spec.name, shown)
        if (jsonOutput || globalConfig().json) {
            println(CliJson.encodeToString(ConfigWriteOutput.serializer(), output))
            return
        }
        if (!globalConfig().quiet) print(renderConfigWrite(output))
    }
}

private class ConfigUnsetCommand : CoreSuspendingCliktCommand(name = "unset") {
    init {
        registerQuietOption()
    }

    private val configFile: Path? by option("--config-file", hidden = true, help = "Path to config.json").path()
    private val jsonOutput: Boolean by option("--json", help = "Output a JSON receipt").flag()
    private val key: String by argument("KEY", help = "Configuration key to remove")

    override fun help(context: Context): String = "Remove a configuration key from config.json."

    override suspend fun run() {
        val spec = usageErrors { KircConfigKeys.require(key) }
        val path = requireConfigPath(configFile)
        if (Files.exists(path)) {
            usageErrors {
                val current = KircConfigStore.loadForEdit(path)
                KircConfigStore.save(spec.unset(current), path)
            }
        }
        val output = ConfigWriteOutput(path.toString(), "unset", spec.name)
        if (jsonOutput || globalConfig().json) {
            println(CliJson.encodeToString(ConfigWriteOutput.serializer(), output))
            return
        }
        if (!globalConfig().quiet) print(renderConfigWrite(output))
    }
}

private class ConfigInitCommand : CoreSuspendingCliktCommand(name = "init") {
    init {
        registerQuietOption()
    }

    private val configFile: Path? by option("--config-file", hidden = true, help = "Path to config.json").path()
    private val force: Boolean by option("--force", help = "Overwrite an existing config.json").flag()
    private val jsonOutput: Boolean by option("--json", help = "Output a JSON receipt").flag()

    override fun help(context: Context): String = "Create an empty config.json at the default configuration path."

    override suspend fun run() {
        val path = requireConfigPath(configFile)
        usageErrors { KircConfigStore.init(path, force) }
        val output = ConfigWriteOutput(path.toString(), "init")
        if (jsonOutput || globalConfig().json) {
            println(CliJson.encodeToString(ConfigWriteOutput.serializer(), output))
            return
        }
        if (!globalConfig().quiet) print(renderConfigWrite(output))
    }
}
