package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.Manifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class IndexCommandTest {
    @Test
    fun `index create from another registry sends --creds only to the destination registry`(@TempDir dir: Path): Unit = runBlocking {
        MiniRegistry(basicAuth = "reader:READ").use { source ->
            MiniRegistry(basicAuth = "me:SECRET").use { destination ->
                source.tagImage("app", "amd64", Platform("linux", "amd64"))
                source.tagImage("app", "arm64", Platform("linux", "arm64"))
                val authfile = dir.resolve("config.json")
                DockerConfig.of(source.authority, Credentials.basic("reader", "READ")).write(authfile)

                val result = runCatching {
                    IndexCommand().parse(
                        listOf(
                            "create",
                            "--creds",
                            "me:SECRET",
                            "--authfile",
                            authfile.toString(),
                            "${destination.authority}/app:multi",
                            "${source.authority}/app:amd64",
                            "${source.authority}/app:arm64",
                        ),
                    )
                }

                source.authorizations shouldNotContain MiniRegistry.basic("me:SECRET")
                result.getOrThrow()
                val (mediaType, bytes) = destination.manifest("app", "multi").shouldNotBeNull()
                Manifest.parse(bytes, mediaType).shouldBeInstanceOf<ImageIndex>().manifests shouldHaveSize 2
            }
        }
    }

    @Test
    fun `index create authenticates to the source registry with --src-creds`(@TempDir dir: Path): Unit = runBlocking {
        MiniRegistry(basicAuth = "reader:READ").use { source ->
            MiniRegistry(basicAuth = "me:SECRET").use { destination ->
                source.tagImage("app", "amd64", Platform("linux", "amd64"))
                val authfile = dir.resolve("config.json").also { Files.writeString(it, "{}") }

                IndexCommand().parse(
                    listOf(
                        "create", "--src-username", "reader", "--src-password", "READ", "--dest-creds", "me:SECRET",
                        "--authfile", authfile.toString(), "${destination.authority}/app:multi", "${source.authority}/app:amd64",
                    ),
                )

                source.authorizations shouldNotContain MiniRegistry.basic("me:SECRET")
                destination.authorizations shouldNotContain MiniRegistry.basic("reader:READ")
                destination.manifest("app", "multi").shouldNotBeNull()
            }
        }
    }

    @Test
    fun `index create flattens a multi-platform source into its platform manifests`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val riscv = registry.image(Platform("linux", "riscv64"))
            registry.putManifest("app", "riscv", riscv.mediaType, registry.manifest("app", riscv.digest.toString())!!.second)
            val amd64 = registry.image(Platform("linux", "amd64"), repository = "base")
            val arm64 = registry.image(Platform("linux", "arm64"), repository = "base")
            val base = ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64)).encode()
            registry.putManifest("base", "latest", MediaTypes.OCI_INDEX, base)

            IndexCommand().parse(
                listOf("create", "${registry.authority}/app:multi", "${registry.authority}/app:riscv", "${registry.authority}/base:latest"),
            )

            val index = createdIndex(registry)
            index.manifests shouldBe listOf(riscv, amd64, arm64)
            // the platform manifests of the other repository are copied by digest
            registry.manifest("app", amd64.digest.toString()).shouldNotBeNull().second.size.toLong() shouldBe amd64.size
            registry.manifest("app", arm64.digest.toString()).shouldNotBeNull().second.size.toLong() shouldBe arm64.size
        }
    }

    @Test
    fun `index create --platform keeps only the selected platforms`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val amd64 = registry.image(Platform("linux", "amd64"))
            val arm64 = registry.image(Platform("linux", "arm64"))
            val base = ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64)).encode()
            registry.putManifest("app", "latest", MediaTypes.OCI_INDEX, base)

            IndexCommand().parse(
                listOf("create", "--platform", "linux/arm64", "${registry.authority}/app:multi", "${registry.authority}/app:latest"),
            )

            createdIndex(registry).manifests shouldBe listOf(arm64)
        }
    }

    @Test
    fun `index create rejects two different manifests of the same platform`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val amd64 = registry.image(Platform("linux", "amd64"))
            val arm64 = registry.image(Platform("linux", "arm64"))
            registry.putManifest("app", "latest", MediaTypes.OCI_INDEX, ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64)).encode())
            val other = registry.image(Platform("linux", "amd64"), content = "-other")
            registry.putManifest("app", "amd64", other.mediaType, registry.manifest("app", other.digest.toString())!!.second)

            val error = shouldThrow<UsageError> {
                IndexCommand().parse(
                    listOf(
                        "create",
                        "${registry.authority}/app:multi",
                        "${registry.authority}/app:latest",
                        "${registry.authority}/app:amd64",
                    ),
                )
            }

            error.message.shouldNotBeNull() shouldContain "linux/amd64"
            registry.manifest("app", "multi") shouldBe null
        }
    }

    @Test
    fun `index create keeps a manifest that two sources share once`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val amd64 = registry.image(Platform("linux", "amd64"))
            val arm64 = registry.image(Platform("linux", "arm64"))
            registry.putManifest("app", "latest", MediaTypes.OCI_INDEX, ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64)).encode())
            registry.putManifest("app", "amd64", amd64.mediaType, registry.manifest("app", amd64.digest.toString())!!.second)
            registry.putManifest("app", "also-amd64", amd64.mediaType, registry.manifest("app", amd64.digest.toString())!!.second)

            IndexCommand().parse(
                listOf(
                    "create",
                    "${registry.authority}/app:multi",
                    "${registry.authority}/app:latest",
                    "${registry.authority}/app:amd64",
                    "${registry.authority}/app:also-amd64",
                ),
            )

            createdIndex(registry).manifests shouldBe listOf(amd64, arm64)
        }
    }

    @Test
    fun `index create keeps the attestations of a manifest that two sources share once`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val amd64 = registry.image(Platform("linux", "amd64"))
            val arm64 = registry.image(Platform("linux", "arm64"))
            val attestationBytes = ImageManifest(
                MediaTypes.OCI_MANIFEST,
                Descriptor(MediaTypes.OCI_EMPTY, Digest.of("{}".encodeToByteArray()), 2),
                emptyList(),
            ).encode()
            val attestation = Descriptor(
                MediaTypes.OCI_MANIFEST,
                Digest.of(attestationBytes),
                attestationBytes.size.toLong(),
                annotations = mapOf(
                    Annotations.DOCKER_REFERENCE_TYPE to Annotations.ATTESTATION_MANIFEST,
                    Annotations.DOCKER_REFERENCE_DIGEST to amd64.digest.toString(),
                ),
                platform = Platform("unknown", "unknown"),
            )
            registry.putManifest("app", attestation.digest.toString(), MediaTypes.OCI_MANIFEST, attestationBytes)
            val index = ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64, attestation)).encode()
            // two tags of one BuildKit image
            registry.putManifest("app", "1.0", MediaTypes.OCI_INDEX, index)
            registry.putManifest("app", "latest", MediaTypes.OCI_INDEX, index)

            IndexCommand().parse(
                listOf("create", "${registry.authority}/app:multi", "${registry.authority}/app:1.0", "${registry.authority}/app:latest"),
            )

            createdIndex(registry).manifests shouldBe listOf(amd64, arm64, attestation)
        }
    }

    @Test
    fun `index create --platform help names all platforms as the default`(): Unit = runBlocking {
        val help = shouldThrow<PrintHelpMessage> { IndexCommand().parse(listOf("create", "--help")) }
            .context.shouldNotBeNull().command.getFormattedHelp().orEmpty().replace(Regex("\\s+"), " ")

        help shouldContain "(default: all platforms)"
        help shouldNotContain "current platform"
    }

    private fun createdIndex(registry: MiniRegistry): ImageIndex {
        val (mediaType, bytes) = registry.manifest("app", "multi").shouldNotBeNull()
        mediaType shouldBe MediaTypes.OCI_INDEX
        return Manifest.parse(bytes, mediaType).shouldBeInstanceOf<ImageIndex>()
    }
}
