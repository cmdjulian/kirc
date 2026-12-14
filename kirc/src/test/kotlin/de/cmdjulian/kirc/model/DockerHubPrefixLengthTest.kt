package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidReferenceException
import de.cmdjulian.kirc.image.ExportOption
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/**
 * V71: a single component repository of 248-255 characters is valid, but with Docker Hub's `library/` prefix it
 * exceeds 255 characters. That is an [InvalidReferenceException] like the parser reports it, not a raw
 * IllegalArgumentException from [Repository].
 */
class DockerHubPrefixLengthTest {
    private val name = "a".repeat(250)

    @Test
    fun `moving a long single component reference to Docker Hub is an InvalidReferenceException`() {
        val relative = RelativeReference.parse("$name:v1")

        shouldThrow<InvalidReferenceException> { relative.withRegistry(Registry.DOCKER_HUB) }
            .message shouldContain "must not be more than 255 characters"
        shouldThrow<InvalidReferenceException> { ImageReference.parse("ghcr.io/$name").withRegistry(Registry.DOCKER_HUB) }
        shouldThrow<InvalidReferenceException> { ExportOption.savedAs(relative) }
    }

    @Test
    fun `a long single component repository on Docker Hub is an InvalidReferenceException`() {
        shouldThrow<InvalidReferenceException> { RepositoryRef(Registry.DOCKER_HUB, Repository(name)) }
        shouldThrow<InvalidReferenceException> { ImageReference(Registry.DOCKER_HUB, Repository(name)) }
        shouldThrow<InvalidReferenceException> { ImageReference.parse(name) }
    }

    @Test
    fun `the longest single component repository that fits with the prefix still works`() {
        val fits = "a".repeat(255 - "library/".length)

        RelativeReference.parse(fits).withRegistry(Registry.DOCKER_HUB).repository.path shouldBe "library/$fits"
        RepositoryRef(Registry.DOCKER_HUB, Repository(fits)).repository.path shouldBe "library/$fits"
    }
}
