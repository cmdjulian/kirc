package de.cmdjulian.kirc.cli.service

import java.nio.file.Path

/**
 * The kirc cache directory of the user, in the place the platform keeps caches:
 * - `$XDG_CACHE_HOME/kirc` on every platform when `XDG_CACHE_HOME` is set
 * - Windows: `%LOCALAPPDATA%\kirc\cache`, else `<home>\AppData\Local\kirc\cache`
 * - macOS: `~/Library/Caches/kirc`
 * - Linux and others: `~/.cache/kirc`
 *
 * The home is `$HOME` (`%USERPROFILE%` on Windows), else [userHome]; `null` when there is none.
 */
internal fun userCacheDir(
    env: Map<String, String> = System.getenv(),
    userHome: String? = System.getProperty("user.home"),
    osName: String = System.getProperty("os.name").orEmpty(),
): Path? {
    fun nonBlank(value: String?) = value?.takeIf { it.isNotBlank() }
    nonBlank(env["XDG_CACHE_HOME"])?.let { return Path.of(it, "kirc") }
    val windows = osName.startsWith("Windows", ignoreCase = true)
    if (windows) nonBlank(env["LOCALAPPDATA"])?.let { return Path.of(it, "kirc", "cache") }
    val home = nonBlank(env[if (windows) "USERPROFILE" else "HOME"]) ?: nonBlank(userHome) ?: return null
    return when {
        windows -> Path.of(home, "AppData", "Local", "kirc", "cache")
        osName.startsWith("Mac", ignoreCase = true) -> Path.of(home, "Library", "Caches", "kirc")
        else -> Path.of(home, ".cache", "kirc")
    }
}

/** The default location of the blob cache and the NVD cache, for help texts and docs. */
internal const val USER_CACHE_DIR_HELP: String =
    "\$XDG_CACHE_HOME/kirc, else ~/.cache/kirc (Linux), ~/Library/Caches/kirc (macOS), %LOCALAPPDATA%\\kirc\\cache (Windows)"
