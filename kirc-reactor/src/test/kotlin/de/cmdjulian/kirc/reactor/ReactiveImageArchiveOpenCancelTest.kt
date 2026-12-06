package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.TestImage
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import reactor.core.publisher.Flux
import java.nio.file.Path

/**
 * An archive handed to a subscriber that cancels upstream on receiving it (`next()`, `take(1)`, `blockFirst()`) is
 * owned by that subscriber and must stay usable: its scheduler must not be closed by the CANCEL that follows the value.
 */
@Timeout(60)
class ReactiveImageArchiveOpenCancelTest {
    private val registry = FakeRegistry()
    private val client: ReactiveRegistryClient = registry.client { }.reactive()
    private val amd64 = Platform("linux", "amd64")

    @AfterEach
    fun close() {
        client.close()
        registry.close()
    }

    private fun export(dir: Path): Pair<Path, TestImage> {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val file = dir.resolve("app.tar")
        client.images().export(registry.reference("app:v1"), file).block()
        return file to image
    }

    @Test
    fun `an archive received via blockFirst is usable`(@TempDir dir: Path) {
        val (file, image) = export(dir)
        ReactiveImageArchive.open(file).flux().blockFirst()!!.use { archive ->
            withClue("metadata of a just-opened archive") { archive.metadata().block()!!.manifest.digest shouldBe image.digest }
        }
    }

    @Test
    fun `an archive received via next() is usable`(@TempDir dir: Path) {
        val (file, image) = export(dir)
        Flux.from(ReactiveImageArchive.open(file)).next().block()!!.use { archive ->
            withClue("metadata of a just-opened archive") { archive.metadata().block()!!.manifest.digest shouldBe image.digest }
        }
    }
}
