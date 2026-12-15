package de.cmdjulian.kirc.cli.skill

import java.nio.file.Files
import java.nio.file.Path

/**
 * The machine `kirc skill` looks at: the home directory, the working directory (the start of the project lookup), the
 * environment variables and the operating system. Tests pass a temp directory as home, their own `PATH` and variables.
 *
 * @property home the user's home directory (`~`, `%USERPROFILE%` on Windows)
 * @property workingDir the directory the project scope starts from
 * @property env the environment variables (`PATH`, `CLAUDE_CONFIG_DIR`, ...)
 * @property windows whether `PATH` uses `;` and executables carry a `PATHEXT` extension
 */
internal class SkillEnvironment(val home: Path, val workingDir: Path, val env: Map<String, String>, val windows: Boolean = false) {
    /** The directory of the variable [name], or `null` if it is unset or blank; a relative value is taken from [workingDir]. */
    fun dirOf(name: String): Path? = env[name]?.trim()?.takeIf { it.isNotEmpty() }?.let { workingDir.resolve(it).normalize() }

    /** The first executable [binary] on `PATH`, or `null` if there is none. */
    fun onPath(binary: String): Path? {
        val path = env["PATH"] ?: env["Path"] ?: return null
        val extensions = if (windows) {
            listOf("") + (env["PATHEXT"] ?: ".EXE;.CMD;.BAT").split(';').filter { it.isNotBlank() }
        } else {
            listOf(
                "",
            )
        }
        return path.split(if (windows) ';' else ':').asSequence()
            .filter { it.isNotBlank() }
            .flatMap { dir -> extensions.asSequence().map { ext -> runCatching { Path.of(dir.trim(), binary + ext) }.getOrNull() } }
            .filterNotNull()
            .firstOrNull { Files.isRegularFile(it) && (windows || Files.isExecutable(it)) }
    }

    /** The root of the project: the nearest directory from [workingDir] upwards with a `.git`, otherwise [workingDir]. */
    fun projectRoot(): Path {
        val start = workingDir.toAbsolutePath().normalize()
        return generateSequence(start) { it.parent }.firstOrNull { Files.exists(it.resolve(".git")) } ?: start
    }

    companion object {
        /** The environment of this process. */
        fun system(): SkillEnvironment {
            val env = System.getenv()
            val windows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
            return SkillEnvironment(homeDir(env, windows, System.getProperty("user.home")), Path.of("").toAbsolutePath(), env, windows)
        }

        /**
         * The home directory the agents use: `$HOME` (`%USERPROFILE%` on Windows) like Node's `os.homedir()`, otherwise
         * [userHome]. Java's `user.home` comes from the user database and ignores `$HOME`.
         */
        fun homeDir(env: Map<String, String>, windows: Boolean, userHome: String): Path {
            val fromEnv = env[if (windows) "USERPROFILE" else "HOME"]?.takeIf { it.isNotBlank() }
            return Path.of(fromEnv ?: userHome)
        }
    }
}
