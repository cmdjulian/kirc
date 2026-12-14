package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.docker.DockerConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.Manifest
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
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
}
