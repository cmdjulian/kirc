package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.coroutines.suspending
import de.cmdjulian.kirc.docker.CredentialHelper
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.transport.JdkHttpTransport
import java.nio.file.Path

internal class LoginCommand : CoreSuspendingCliktCommand(name = "login") {
    private val tls by TlsOptions()
    private val username: String? by option("-u", "--username", help = "Username")
    private val password: String? by option("-p", "--password", help = "Password")
    private val passwordStdin: Boolean by option("--password-stdin", help = "Read password from stdin").flag()
    private val authfile: Path? by option("--authfile", help = "Path of the authentication file").path()
    private val getLogin: Boolean by option("--get-login", help = "Return the current login user for REGISTRY").flag()
    private val registryRaw: String by argument("REGISTRY", help = "Registry host, e.g. ghcr.io")

    override fun help(context: Context): String = "Login to a container registry."

    override suspend fun run() {
        val registry = Registry(registryRaw.removePrefix("docker://").trimEnd('/'))
        val targetFile = authfile ?: DockerConfig.configFile(System.getenv(), Path.of(System.getProperty("user.home")))
        val config = DockerConfig.load(targetFile)

        if (getLogin) {
            val helperName = config.credentialHelper(registry)
            val creds = if (helperName != null) {
                CredentialHelper.of(helperName).get(registry.value)
            } else {
                config.authEntry(registry)?.credentials() ?: Credentials.Anonymous
            }
            when (creds) {
                is Credentials.Basic -> println(creds.username)
                is Credentials.IdentityToken -> println(creds.username ?: "")
                else -> throw UsageError("not logged in to ${registry.value}")
            }
            return
        }

        val resolvedPassword = when {
            passwordStdin -> System.`in`.bufferedReader().readText().trimEnd('\r', '\n')
            password != null -> password!!
            else -> ""
        }
        val user = username ?: throw UsageError("missing --username")
        val creds = Credentials.basic(user, resolvedPassword)

        RegistryClient {
            credentials { provider { creds } }
            if (!tls.verifyTls) {
                transport(JdkHttpTransport.builder().insecureSkipTlsVerify(true).build())
            }
        }.suspending().use { client ->
            client.verifyCredentials(registry)
        }

        val helperName = config.credentialHelper(registry)
        if (helperName != null) {
            CredentialHelper.of(helperName).store(DockerConfig.registryKey(registry), creds)
        } else {
            config.toBuilder().auth(registry, creds).build().write(targetFile)
        }
        println("Login Succeeded!")
    }
}
