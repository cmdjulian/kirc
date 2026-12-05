package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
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
    private val insecure: Boolean by option(
        "--${prefix}insecure",
        help = "Allow HTTP or skip TLS certificate verification",
    ).flag()

    val verifyTls: Boolean get() = !insecure
}

internal class PlatformOptions : OptionGroup(name = "Platform") {
    val platforms: List<String> by option(
        "--platform",
        help = "Target platform (os/arch[/variant]); repeat to select multiple (default: all)",
    ).multiple()

    fun toFilter(all: Boolean = false): PlatformFilter {
        if (all) {
            if (platforms.isNotEmpty()) throw UsageError("--all and --platform exclude each other")
            return PlatformFilter.all()
        }
        val parsed = platforms.map(::parsePlatform)
        return when (parsed.size) {
            0 -> PlatformFilter.all()
            1 -> PlatformFilter.single(parsed.single())
            else -> PlatformFilter.matching(parsed)
        }
    }

    fun selectedPlatform(): Platform? {
        if (platforms.size > 1) throw UsageError("inspect accepts at most one --platform")
        return platforms.singleOrNull()?.let(::parsePlatform)
    }

    private fun parsePlatform(value: String): Platform = Platform.parseOrNull(value) ?: throw UsageError("invalid platform: $value")
}

internal fun createClient(auth: AuthOptions, tlsVerify: Boolean, fallbackAuthfile: Path? = null): SuspendingRegistryClient {
    val builder = RegistryClient.builder()
        .credentials(auth.resolveProvider(fallbackAuthfile))
    if (!tlsVerify) {
        builder.transport(JdkHttpTransport.builder().insecureSkipTlsVerify(true).build())
    }
    return builder.build().suspending()
}
