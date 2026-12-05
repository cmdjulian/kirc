package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.boolean
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.coroutines.suspending
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.docker.DockerConfigCredentialProvider
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.transport.JdkHttpTransport
import java.nio.file.Path

internal class AuthOptions(prefix: String = "") :
    OptionGroup(
        name = if (prefix.isEmpty()) "Authentication" else "${prefix.removeSuffix("-").replaceFirstChar(Char::uppercase)} authentication",
    ) {
    val creds: String? by option("--${prefix}creds", help = "Credentials (USERNAME[:PASSWORD])")
    val username: String? by option("--${prefix}username", help = "Username for registry authentication")
    val password: String? by option("--${prefix}password", help = "Password for registry authentication")
    val noCreds: Boolean by option("--${prefix}no-creds", help = "Do not use credentials").flag()
    val authfile: Path? by option("--${prefix}authfile", help = "Path to Docker/containers auth file").path()

    fun resolveProvider(fallbackAuthfile: Path? = null): CredentialProvider {
        if (noCreds) return CredentialProvider.anonymous()
        val explicit = parseExplicitCredentials()
        if (explicit != null) return CredentialProvider { explicit }
        val file = authfile ?: fallbackAuthfile
        return if (file != null) {
            CredentialProvider.fromDockerConfig(file)
        } else {
            CredentialProvider.dockerConfig()
        }
    }

    private fun parseExplicitCredentials(): Credentials? {
        creds?.let { raw ->
            val colon = raw.indexOf(':')
            return if (colon == -1) {
                Credentials.basic(raw, "")
            } else {
                Credentials.basic(raw.substring(0, colon), raw.substring(colon + 1))
            }
        }
        if (username != null || password != null) {
            return Credentials.basic(username.orEmpty(), password.orEmpty())
        }
        return null
    }
}

internal class TlsOptions(prefix: String = "") :
    OptionGroup(
        name = if (prefix.isEmpty()) "TLS" else "${prefix.removeSuffix("-").replaceFirstChar(Char::uppercase)} TLS",
    ) {
    val tlsVerify: Boolean by option(
        "--${prefix}tls-verify",
        help = "Require HTTPS and verify certificates",
    ).boolean().default(true)
}

internal class PlatformOverrideOptions : OptionGroup(name = "Platform") {
    val overrideOs: String? by option("--override-os", help = "Prefer OS instead of the running OS")
    val overrideArch: String? by option("--override-arch", help = "Prefer architecture instead of the running architecture")
    val overrideVariant: String? by option("--override-variant", help = "Prefer variant instead of the running variant")

    fun toFilter(all: Boolean = false): PlatformFilter? {
        if (all) {
            if (overrideOs != null || overrideArch != null || overrideVariant != null) {
                throw UsageError("--all cannot be combined with --override-os/--override-arch/--override-variant")
            }
            return PlatformFilter.all()
        }
        if (overrideOs == null && overrideArch == null && overrideVariant == null) return null
        val host = Platform.current()
        return PlatformFilter.single(
            Platform(
                os = overrideOs ?: host.os,
                architecture = overrideArch ?: host.architecture,
                variant = overrideVariant ?: host.variant,
            ),
        )
    }
}

internal fun createClient(auth: AuthOptions, tlsVerify: Boolean, fallbackAuthfile: Path? = null): SuspendingRegistryClient {
    val builder = RegistryClient.builder()
        .credentials(auth.resolveProvider(fallbackAuthfile))
    if (!tlsVerify) {
        builder.transport(JdkHttpTransport.builder().insecureSkipTlsVerify(true).build())
    }
    return builder.build().suspending()
}
