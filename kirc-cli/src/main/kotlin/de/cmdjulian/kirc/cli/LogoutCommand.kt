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
import java.nio.file.Path

/**
 * `kirc logout`: removes the credentials of one registry, or of all registries with `--all`, from the auth file and
 * from the credential helpers (`credsStore` / `credHelpers`) that hold them.
 *
 * With `--all`, every registry key in `auths` and `credHelpers` is erased from its helper, and every server URL the
 * `credsStore` helper [lists][CredentialHelper.list] is erased from it, like `podman logout --all`. Credentials that
 * could not be erased are reported and the command fails instead of claiming success; the entries of the auth file are
 * removed anyway, also for a single registry.
 *
 * A registry without credentials in the auth file and without a credential helper is reported as not logged in
 * (`loggedOut: false`), and the auth file is not written.
 *
 * @param out prints a line of output (replaceable in tests)
 * @param credentialHelper creates the [CredentialHelper] of a helper name (replaceable in tests)
 */
internal class LogoutCommand(
    private val out: (String) -> Unit = ::println,
    private val credentialHelper: (String) -> CredentialHelper = CredentialHelper::of,
) : CoreSuspendingCliktCommand(name = "logout") {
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
        val registry = registryArgument(raw)
        val key = DockerConfig.registryKey(registry)
        val helperName = config.credentialHelper(registry)
        // The file entry is removed even if the helper fails, so no plaintext password stays behind.
        val helperFailure = if (helperName == null) {
            null
        } else {
            try {
                credentialHelper(helperName).erase(key)
                null
            } catch (e: CredentialsException) {
                e
            }
        }
        val updated = config.toBuilder().removeAuth(key).build()
        val removedFromFile = updated != config
        if (removedFromFile) updated.write(targetFile)
        if (helperFailure != null) {
            val removed = if (removedFromFile) "removed the credentials of ${registry.value} in $targetFile, but " else ""
            throw CliExecutionError("${removed}these credentials could not be removed:\n  $key: ${helperFailure.message}")
        }
        // A helper cannot tell whether it held credentials (erase ignores missing ones), so an erase counts.
        val loggedOut = removedFromFile || helperName != null
        if (isJson) {
            out(
                CliJson.encodeToString(
                    LogoutOutput.serializer(),
                    LogoutOutput(registry = registry.value, all = false, loggedOut = loggedOut),
                ),
            )
        } else if (!effectiveQuiet) {
            out(if (loggedOut) "Removing login credentials for ${registry.value}" else "Not logged in to ${registry.value}")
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
            out(CliJson.encodeToString(LogoutOutput.serializer(), LogoutOutput(registry = null, all = true)))
        } else if (!effectiveQuiet) {
            out("Removed login credentials for all registries")
        }
    }

    private fun hasHost(key: String): Boolean = try {
        DockerConfig.normalizeKey(key)
        true
    } catch (_: IllegalArgumentException) {
        false
    }
}
