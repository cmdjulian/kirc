package de.cmdjulian.kirc.cli.service

import java.nio.file.Path

/**
 * The kirc configuration directory of the user, in the place the platform keeps application configuration:
 * - `$XDG_CONFIG_HOME/kirc` on every platform when `XDG_CONFIG_HOME` is set
 * - Windows: `%APPDATA%\kirc`, else `<home>\AppData\Roaming\kirc`
 * - macOS: `~/Library/Application Support/kirc`
 * - Linux and others: `~/.config/kirc`
 *
 * The home is `$HOME` (`%USERPROFILE%` on Windows), else [userHome]; `null` when there is none.
 */
internal fun userConfigDir(
    env: Map<String, String> = System.getenv(),
    userHome: String? = System.getProperty("user.home"),
    osName: String = System.getProperty("os.name").orEmpty(),
): Path? {
    fun nonBlank(value: String?) = value?.takeIf { it.isNotBlank() }
    nonBlank(env["XDG_CONFIG_HOME"])?.let { return Path.of(it, "kirc") }
    val windows = osName.startsWith("Windows", ignoreCase = true)
    if (windows) nonBlank(env["APPDATA"])?.let { return Path.of(it, "kirc") }
    val home = nonBlank(env[if (windows) "USERPROFILE" else "HOME"]) ?: nonBlank(userHome) ?: return null
    return when {
        windows -> Path.of(home, "AppData", "Roaming", "kirc")
        osName.startsWith("Mac", ignoreCase = true) -> Path.of(home, "Library", "Application Support", "kirc")
        else -> Path.of(home, ".config", "kirc")
    }
}

/** The default location of `config.json`, `null` when there is no home directory. */
internal fun defaultConfigFile(
    env: Map<String, String> = System.getenv(),
    userHome: String? = System.getProperty("user.home"),
    osName: String = System.getProperty("os.name").orEmpty(),
): Path? = userConfigDir(env, userHome, osName)?.resolve("config.json")

/** The default location of the configuration file, for help texts and docs. */
internal const val USER_CONFIG_DIR_HELP: String =
    "\$XDG_CONFIG_HOME/kirc/config.json, else ~/.config/kirc/config.json (Linux), " +
        "~/Library/Application Support/kirc/config.json (macOS), %APPDATA%\\kirc\\config.json (Windows)"
