package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidReferenceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class RepositoryRefTest {
    @Test
    fun `parses and normalizes like references`() {
        RepositoryRef.parse("ubuntu").toString() shouldBe "docker.io/library/ubuntu"
        RepositoryRef.parse("localhost:5000/a/b") shouldBe RepositoryRef(Registry("localhost:5000"), Repository("a/b"))
        RepositoryRef(Registry("docker.io"), Repository("alpine")).repository.path shouldBe "library/alpine"
        RepositoryRef.parse("ghcr.io/a/b").registry shouldBe Registry("ghcr.io")
    }

    @Test
    fun `rejects tags and digests`() {
        shouldThrow<InvalidReferenceException> { RepositoryRef.parse("ubuntu:22.04") }
        shouldThrow<InvalidReferenceException> { RepositoryRef.parse("ubuntu:latest") }
        shouldThrow<InvalidReferenceException> { RepositoryRef.parse("ubuntu@${Digest.of(byteArrayOf())}") }
    }

    @Test
    fun `references into the repository`() {
        val repository = RepositoryRef.parse("ghcr.io/a/b")
        val digest = Digest.of(byteArrayOf(1))

        repository.withTag(Tag("v1")).toString() shouldBe "ghcr.io/a/b:v1"
        repository.withDigest(digest).toString() shouldBe "ghcr.io/a/b@$digest"
        ImageReference.parse("ghcr.io/a/b:v1@$digest").repositoryRef shouldBe repository
    }
}
