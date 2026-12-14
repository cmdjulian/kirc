package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.CredentialsException
import de.cmdjulian.kirc.docker.CredentialHelper
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.model.Registry
import java.nio.file.Path

/**
 * `kirc logout`: removes the credentials of one registry, or of all registries with `--all`, from the auth file and
 * from the credential helpers (`credsStore` / `credHelpers`) that hold them.
 *
 * With `--all`, every registry key in `auths` and `credHelpers` is erased from its helper, and every server URL the
 * `credsStore` helper [lists][CredentialHelper.list] is erased from it, like `podman logout --all`. Credentials that
 * could not be erased are reported and the command fails instead of claiming success.
 *
 * @param credentialHelper creates the [CredentialHelper] of a helper name (replaceable in tests)
 */
internal class LogoutCommand(private val credentialHelper: (String) -> CredentialHelper = CredentialHelper::of) :
    CoreSuspendingCliktCommand(name = "logout") {
    private val authfile: Path? by option("--authfile", help = "Path of the authentication file").path()
    private val all: Boolean by option("-a", "--all", help = "Remove credentials for all registries").flag()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress informational output").flag()
    private val registryRaw: String? by argument("REGISTRY", help = "Registry host").optional()

    override fun help(context: Context): String = "Logout of a container registry."

    override suspend fun run() {
        val global = globalConfig()
        val isJson = json || global.json
        val effectiveQuiet = quiet || global.quiet || isJson

        val targetFile = authfile ?: DockerConfig.configFile(System.getenv(), Path.of(System.getProperty("user.home")))
        val config = DockerConfig.load(targetFile)
        if (all) {
            logoutAll(config, targetFile, isJson, effectiveQuiet)
            return
        }
        val raw = registryRaw ?: throw UsageError("specify REGISTRY or --all")
        val registry = Registry(raw.removePrefix("docker://").trimEnd('/'))
        val helperName = config.credentialHelper(registry)
        if (helperName != null) {
            credentialHelper(helperName).erase(DockerConfig.registryKey(registry))
        }
        config.toBuilder().removeAuth(DockerConfig.registryKey(registry)).build().write(targetFile)
        if (isJson) {
            println(CliJson.encodeToString(LogoutOutput.serializer(), LogoutOutput(registry = registry.value, all = false)))
        } else if (!effectiveQuiet) {
            println("Removing login credentials for ${registry.value}")
        }
    }

    private fun logoutAll(config: DockerConfig, targetFile: Path, isJson: Boolean, effectiveQuiet: Boolean) {
        val failures = mutableListOf<String>()
        val credsStore = config.credsStore?.ifEmpty { null }
        // Helper name -> server URLs to erase from it.
        val toErase = LinkedHashMap<String, MutableSet<String>>()
        // Keys without a host name never match a registry, so no helper holds credentials under them.
        for (key in (config.auths.keys + config.credHelpers.keys).filter(::hasHost)) {
            val helper = if (key in config.credHelpers) config.credHelpers.getValue(key).ifEmpty { null } else credsStore
            if (helper != null) toErase.getOrPut(helper) { linkedSetOf() } += key
        }
        if (credsStore != null) {
            try {
                toErase.getOrPut(credsStore) { linkedSetOf() } += credentialHelper(credsStore).list().keys
            } catch (e: CredentialsException) {
                failures += "could not list the credentials of credsStore '$credsStore': ${e.message}"
            }
        }
        for ((helperName, serverUrls) in toErase) {
            val helper = credentialHelper(helperName)
            for (serverUrl in serverUrls) {
                try {
                    helper.erase(serverUrl)
                } catch (e: CredentialsException) {
                    failures += "$serverUrl: ${e.message}"
                }
            }
        }

        val builder = config.toBuilder()
        config.auths.keys.forEach(builder::removeAuth)
        builder.build().write(targetFile)

        if (failures.isNotEmpty()) {
            throw CliExecutionError(
                "removed the credentials in $targetFile, but these credentials could not be removed:\n" +
                    failures.joinToString("\n") { "  $it" },
            )
        }
        if (isJson) {
            println(CliJson.encodeToString(LogoutOutput.serializer(), LogoutOutput(registry = null, all = true)))
        } else if (!effectiveQuiet) {
            println("Removed login credentials for all registries")
        }
    }

    private fun hasHost(key: String): Boolean = try {
        DockerConfig.normalizeKey(key)
        true
    } catch (_: IllegalArgumentException) {
        false
    }
}
