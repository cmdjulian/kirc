package de.cmdjulian.kirc.testing

import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.nio.file.Path
import kotlin.io.path.readText

/** [RegistryImages] are the images of kirc's integration registries (`integration/compose.yaml`). */
class RegistryImagesTest {
    private val compose = Path.of("..", "integration", "compose.yaml").readText()
    private val source = Path.of("src", "main", "kotlin", "de", "cmdjulian", "kirc", "testing", "RegistryImages.kt").readText()

    /** The `name:tag@sha256:…` references of the compose file, by image name. */
    private val composeImages: Map<String, List<String>> = Regex("""image:\s*(\S+):[^@\s]+@sha256:[0-9a-f]{64}""")
        .findAll(compose).map { it.value.substringAfter("image:").trim() }.distinct().toList()
        .groupBy { it.substringBefore(':') }

    @Test
    fun `the images are the digests of the integration registries`() {
        val registries = composeImages.getValue("registry").map { it.substringAfter('@') }
        registries.shouldContainAll(RegistryImages.DISTRIBUTION.versionPart, RegistryImages.DISTRIBUTION_2.versionPart)
        composeImages.getValue("cesanta/docker_auth").map { it.substringAfter('@') } shouldContain
            RegistryImages.DOCKER_AUTH.versionPart
        RegistryImages.DISTRIBUTION.unversionedPart shouldBe "registry"
        RegistryImages.DISTRIBUTION_2.unversionedPart shouldBe "registry"
        RegistryImages.DOCKER_AUTH.unversionedPart shouldBe "cesanta/docker_auth"
    }

    @Test
    fun `the images are written with tag and digest, as Renovate tracks them`() {
        (composeImages.getValue("registry") + composeImages.getValue("cesanta/docker_auth")).forEach { reference ->
            source shouldContain "\"$reference\""
        }
    }
}
