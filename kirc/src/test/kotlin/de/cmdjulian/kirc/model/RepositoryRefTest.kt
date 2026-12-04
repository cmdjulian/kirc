package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidReferenceException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class RepositoryRefTest {
    @Test
    fun `parses and normalizes like references`() {
        assertThat(RepositoryRef.parse("ubuntu").toString()).isEqualTo("docker.io/library/ubuntu")
        assertThat(RepositoryRef.parse("localhost:5000/a/b")).isEqualTo(RepositoryRef("localhost:5000", "a/b"))
        assertThat(RepositoryRef("docker.io", "alpine").repository.path).isEqualTo("library/alpine")
        assertThat(RepositoryRef.parse("ghcr.io/a/b").registry).isEqualTo(Registry("ghcr.io"))
    }

    @Test
    fun `rejects tags and digests`() {
        assertThatThrownBy { RepositoryRef.parse("ubuntu:22.04") }.isInstanceOf(InvalidReferenceException::class.java)
        assertThatThrownBy { RepositoryRef.parse("ubuntu:latest") }.isInstanceOf(InvalidReferenceException::class.java)
        assertThatThrownBy { RepositoryRef.parse("ubuntu@${Digest.of(byteArrayOf())}") }.isInstanceOf(InvalidReferenceException::class.java)
    }

    @Test
    fun `references into the repository`() {
        val repository = RepositoryRef.parse("ghcr.io/a/b")
        val digest = Digest.of(byteArrayOf(1))

        assertThat(repository.withTag("v1").toString()).isEqualTo("ghcr.io/a/b:v1")
        assertThat(repository.withDigest(digest).toString()).isEqualTo("ghcr.io/a/b@$digest")
        assertThat(ImageReference.parse("ghcr.io/a/b:v1@$digest").repositoryRef).isEqualTo(repository)
    }
}
