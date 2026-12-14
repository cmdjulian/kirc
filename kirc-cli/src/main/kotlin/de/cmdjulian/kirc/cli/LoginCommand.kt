package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.default
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.UnauthorizedException
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.coroutines.suspending
import de.cmdjulian.kirc.docker.CredentialHelper
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.JdkHttpTransport
import java.nio.file.Path

/**
 * `kirc login`, behaving like `docker login`:
 *
 * - Without `--username` and `--password`, the stored credentials of the registry are tried first; if the registry
 *   accepts them the command succeeds without asking anything.
 * - Otherwise the user name is asked for (stored user name as default) unless given, and the password is taken from
 *   `--password`, from stdin when stdin is not a terminal (or with `--password-stdin`), or asked for without echo.
 * - Verified credentials are stored in the credential helper responsible for the registry, or in the auth file. A
 *   login into a credential helper removes the registry's entries from the auth file, so no old password stays there.
 *
 * @param credentialHelper creates the [CredentialHelper] of a helper name (replaceable in tests)
 * @param io terminal and stdin access (replaceable in tests)
 * @param verify checks credentials against the registry, throwing [UnauthorizedException] / [DeniedException] if
 *   they are rejected (replaceable in tests)
 */
internal class LoginCommand(
    private val credentialHelper: (String) -> CredentialHelper = CredentialHelper::of,
    private val io: LoginIo = LoginIo.Default,
    private val verify: suspend (Registry, Credentials, Boolean) -> Unit = ::verifyAgainstRegistry,
) : CoreSuspendingCliktCommand(name = "login") {
    private val tls by TlsOptions()
    private val username: String? by option("-u", "--username", help = "Username")
    private val password: String? by option("-p", "--password", help = "Password (insecure, prefer --password-stdin)")
    private val passwordStdin: Boolean by option(
        "--password-stdin",
        help = "Read the password from stdin (implied when stdin is not a terminal and no password is given)",
    ).flag()
    private val authfile: Path? by option("--authfile", help = "Path of the authentication file").path()
    private val getLogin: Boolean by option("--get-login", help = "Return the current login user for REGISTRY").flag()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress informational output").flag()
    private val registryRaw: String by argument("REGISTRY", help = "Registry host, e.g. ghcr.io (default: docker.io)")
        .default(Registry.DOCKER_HUB.value)

    override fun help(context: Context): String = "Login to a container registry."

    override suspend fun run() {
        val global = globalConfig()
        val isJson = json || global.json
        val effectiveQuiet = quiet || global.quiet || isJson
        val noInput = global.noInput

        val registry = registryArgument(registryRaw)
        val targetFile = authfile ?: DockerConfig.configFile(System.getenv(), Path.of(System.getProperty("user.home")))
        val config = DockerConfig.load(targetFile)
        val helperName = config.credentialHelper(registry)

        if (getLogin) {
            handleGetLogin(config, registry, helperName, isJson)
            return
        }

        if (password != null && passwordStdin) throw UsageError("--password and --password-stdin are mutually exclusive")
        if (passwordStdin && username == null) throw UsageError("must provide --username with --password-stdin")
        if (password != null && !effectiveQuiet) {
            io.err("WARNING! Using --password via the CLI is insecure. Use --password-stdin.")
        }

        val stored = storedCredentials(config, registry, helperName)
        if (hasNoExplicitCredentials() && tryStored(registry, stored, effectiveQuiet)) {
            reportStoredLogin(registry, stored, isJson, effectiveQuiet)
            return
        }

        val resolvedUsername = resolveUsername(stored, noInput)
        val creds = Credentials.basic(resolvedUsername, resolvePassword(noInput))
        verify(registry, creds, !tls.verifyTls)
        if (helperName != null) {
            credentialHelper(helperName).store(DockerConfig.registryKey(registry), creds)
            // Like Docker: a password stored in the file earlier must not stay there in plaintext.
            val cleared = config.toBuilder().removeAuth(DockerConfig.registryKey(registry)).build()
            if (cleared != config) cleared.write(targetFile)
        } else {
            config.toBuilder().auth(registry, creds).build().write(targetFile)
        }
        if (isJson) {
            io.out(
                CliJson.encodeToString(
                    LoginOutput.serializer(),
                    LoginOutput(registry = registry.value, username = resolvedUsername, authenticated = true, method = "credentials"),
                ),
            )
        } else if (!effectiveQuiet) {
            io.out("Login Succeeded")
        }
    }

    private fun storedCredentials(config: DockerConfig, registry: Registry, helperName: String?): Credentials = if (helperName != null) {
        credentialHelper(helperName).get(DockerConfig.registryKey(registry))
    } else {
        config.authEntry(registry)?.credentials() ?: Credentials.Anonymous
    }

    /** Whether the registry accepts the [stored] credentials; rejected ones fall back to asking, like Docker. */
    private fun hasNoExplicitCredentials(): Boolean = username == null && password == null && !passwordStdin

    private suspend fun tryStored(registry: Registry, stored: Credentials, effectiveQuiet: Boolean): Boolean {
        val user = when (stored) {
            is Credentials.Basic -> stored.username
            is Credentials.IdentityToken -> stored.username.orEmpty()
            else -> return false
        }
        if (!effectiveQuiet) {
            io.out("Authenticating with existing credentials..." + if (user.isNotEmpty()) " [Username: $user]" else "")
        }
        return try {
            verify(registry, stored, !tls.verifyTls)
            true
        } catch (e: UnauthorizedException) {
            if (!effectiveQuiet) io.err("Login did not succeed, error: ${e.message}")
            false
        } catch (e: DeniedException) {
            if (!effectiveQuiet) io.err("Login did not succeed, error: ${e.message}")
            false
        }
    }

    private fun resolveUsername(stored: Credentials, noInput: Boolean): String {
        username?.let { return it }
        if (noInput) {
            throw CliExecutionError("cannot prompt for username with --no-input (use --username)")
        }
        val default = (stored as? Credentials.Basic)?.username?.ifEmpty { null }
        val answer = io.prompt(if (default != null) "Username ($default): " else "Username: ")
            ?: throw CliExecutionError(
                "cannot perform an interactive login from a non-TTY device (use --username with --password-stdin)",
            )
        return answer.trim().ifEmpty { default } ?: throw CliExecutionError("username is required")
    }

    private fun resolvePassword(noInput: Boolean): String {
        val given = password
        val secret = when {
            given != null -> given

            passwordStdin || !io.stdinIsTerminal() -> io.readStdin().trimEnd('\r', '\n')

            noInput -> throw CliExecutionError("cannot prompt for password with --no-input (use --password-stdin or --password)")

            else -> io.promptPassword("Password: ")
                ?: throw CliExecutionError("cannot perform an interactive login from a non-TTY device (use --password-stdin)")
        }
        if (secret.isEmpty()) throw CliExecutionError("password is required")
        return secret
    }

    private fun handleGetLogin(config: DockerConfig, registry: Registry, helperName: String?, isJson: Boolean) {
        val user = when (val creds = storedCredentials(config, registry, helperName)) {
            is Credentials.Basic -> creds.username
            is Credentials.IdentityToken -> creds.username.orEmpty()
            else -> throw UsageError("not logged in to ${registry.value}")
        }
        if (isJson) {
            io.out(
                CliJson.encodeToString(
                    LoginOutput.serializer(),
                    LoginOutput(registry = registry.value, username = user, authenticated = true, method = "stored"),
                ),
            )
        } else {
            io.out(user)
        }
    }

    private fun reportStoredLogin(registry: Registry, stored: Credentials, isJson: Boolean, effectiveQuiet: Boolean) {
        val storedUser = when (stored) {
            is Credentials.Basic -> stored.username
            is Credentials.IdentityToken -> stored.username.orEmpty()
            else -> ""
        }
        if (isJson) {
            io.out(
                CliJson.encodeToString(
                    LoginOutput.serializer(),
                    LoginOutput(registry = registry.value, username = storedUser, authenticated = true, method = "stored"),
                ),
            )
        } else if (!effectiveQuiet) {
            io.out("Login Succeeded")
        }
    }
}

/** Terminal and stdin access of [LoginCommand]. */
internal interface LoginIo {
    /** Whether stdin is a terminal; if not, a needed password is read from stdin. */
    fun stdinIsTerminal(): Boolean

    fun readStdin(): String

    /** Asks for a line on the terminal, `null` if there is no terminal. */
    fun prompt(text: String): String?

    /** Asks for a secret on the terminal without echo, `null` if there is no terminal. */
    fun promptPassword(text: String): String?

    fun out(line: String) = println(line)

    fun err(line: String) = System.err.println(line)

    object Default : LoginIo {
        override fun stdinIsTerminal(): Boolean = runCatching {
            ProcessBuilder("sh", "-c", "[ -t 0 ]")
                .redirectInput(ProcessBuilder.Redirect.INHERIT)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
                .waitFor() == 0
        }.getOrElse { System.console() != null }

        override fun readStdin(): String = System.`in`.bufferedReader().readText()

        override fun prompt(text: String): String? = terminal()?.readLine("%s", text)

        override fun promptPassword(text: String): String? = terminal()?.readPassword("%s", text)?.let(::String)

        private fun terminal() = System.console()?.takeIf { it.isTerminal }
    }
}

/**
 * The registry of a `login` / `logout` argument, accepting what `docker login` accepts: a registry name, `docker://`
 * references, and URLs like `https://ghcr.io` or `https://index.docker.io/v1/` (scheme and path stripped like Docker's
 * `ConvertToHostname`). Every Docker Hub host name (`docker.io`, `index.docker.io`, `registry-1.docker.io`, any case)
 * is [Registry.DOCKER_HUB], so login, logout and the lookups all use the Docker Hub key.
 *
 * @throws IllegalArgumentException if the argument names no valid registry
 */
internal fun registryArgument(raw: String): Registry {
    val key = DockerConfig.normalizeKey(raw.removePrefix("docker://"))
    return if (key == DockerConfig.DOCKER_HUB_KEY) Registry.DOCKER_HUB else Registry(key)
}

private suspend fun verifyAgainstRegistry(registry: Registry, creds: Credentials, insecure: Boolean) {
    RegistryClient {
        credentials { provider { creds } }
        if (insecure) {
            transport(JdkHttpTransport.builder().insecureSkipTlsVerify(true).build())
        }
    }.suspending().use { client ->
        client.verifyCredentials(registry)
    }
}
