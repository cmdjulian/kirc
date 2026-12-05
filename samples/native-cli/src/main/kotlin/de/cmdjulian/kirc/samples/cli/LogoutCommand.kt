package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.docker.CredentialHelper
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.model.Registry
import java.nio.file.Path

internal class LogoutCommand : CoreSuspendingCliktCommand(name = "logout") {
    private val authfile: Path? by option("--authfile", help = "Path of the authentication file").path()
    private val all: Boolean by option("-a", "--all", help = "Remove credentials for all registries").flag()
    private val registryRaw: String? by argument("REGISTRY", help = "Registry host").optional()

    override fun help(context: Context): String = "Logout of a container registry."

    override suspend fun run() {
        val targetFile = authfile ?: DockerConfig.configFile(System.getenv(), Path.of(System.getProperty("user.home")))
        val config = DockerConfig.load(targetFile)
        if (all) {
            val builder = config.toBuilder()
            for (key in config.auths.keys.toList()) {
                builder.removeAuth(key)
            }
            builder.build().write(targetFile)
            println("Removed login credentials for all registries")
            return
        }
        val raw = registryRaw ?: throw UsageError("specify REGISTRY or --all")
        val registry = Registry(raw.removePrefix("docker://").trimEnd('/'))
        val helperName = config.credentialHelper(registry)
        if (helperName != null) {
            CredentialHelper.of(helperName).erase(DockerConfig.registryKey(registry))
        }
        config.toBuilder().removeAuth(DockerConfig.registryKey(registry)).build().write(targetFile)
        println("Removing login credentials for ${registry.value}")
    }
}
