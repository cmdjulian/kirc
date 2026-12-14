package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Registry
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * `--insecure`, `--src-insecure` and `--dest-insecure` let the CLI talk plain HTTP to the registry they address, not
 * only to loopback registries (which the library treats as insecure anyway). The fake registries listen on a
 * non-loopback address of this machine.
 */
class InsecureFlagTest {
    private val address: InetAddress? = NetworkInterface.networkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses().toList() }
        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress }

    private fun nonLoopbackRegistry(): MiniRegistry {
        assumeTrue(address != null, "no non-loopback IPv4 address on this machine")
        return MiniRegistry(address!!)
    }

    @Test
    fun `tag --insecure reaches a plain-HTTP registry on a non-loopback address`(): Unit = runBlocking {
        nonLoopbackRegistry().use { registry ->
            val manifest = registry.image(Platform("linux", "amd64"))
            registry.putManifest("app", "v1", MediaTypes.OCI_MANIFEST, registry.manifest("app", manifest.digest.toString())!!.second)

            TagCommand().parse(listOf("--insecure", "${registry.authority}/app:v1", "v2"))

            registry.manifest("app", "v2").shouldNotBeNull().second shouldBe registry.manifest("app", "v1")!!.second
        }
    }

    @Test
    fun `copy --src-insecure --dest-insecure reach plain-HTTP registries on a non-loopback address`(): Unit = runBlocking {
        nonLoopbackRegistry().use { source ->
            nonLoopbackRegistry().use { destination ->
                val manifest = source.image(Platform("linux", "amd64"))
                val bytes = source.manifest("app", manifest.digest.toString())!!.second
                source.putManifest("app", "v1", MediaTypes.OCI_MANIFEST, bytes)

                CopyCommand().parse(
                    listOf(
                        "--quiet",
                        "--src-insecure",
                        "--dest-insecure",
                        "docker://${source.authority}/app:v1",
                        "docker://${destination.authority}/app:v1",
                    ),
                )

                destination.manifest("app", "v1").shouldNotBeNull().second shouldBe bytes
            }
        }
    }

    @Test
    fun `login --insecure verifies against a plain-HTTP registry on a non-loopback address`(): Unit = runBlocking {
        nonLoopbackRegistry().use { registry ->
            verifyAgainstRegistry(Registry(registry.authority), Credentials.anonymous(), insecure = true)
        }
    }
}
