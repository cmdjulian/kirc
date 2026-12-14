package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.transport.Headers
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * V61: a value no HTTP header can carry (a control character, a char above 0xFF) is rejected where it enters kirc,
 * not by the JDK request builder in the middle of a transfer with a raw IllegalArgumentException.
 */
@Timeout(60)
class InvalidHeaderValueTest {
    @Test
    fun `a copy of a manifest whose mediaType no header can carry fails with InvalidManifestException`() {
        val image = ImageBuilder.image(Platform("linux", "amd64"))
        val json = image.manifestBytes().decodeToString()
        val bytes =
            json.replace(
                "\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\"",
                "\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\\u0001\"",
            )
                .encodeToByteArray()
        (bytes.contentEquals(image.manifestBytes())) shouldBe false
        val root = image.root.copy(digest = Digest.of(bytes), size = bytes.size.toLong())
        val broken = TestImage(root, mapOf(root.digest to StoredManifest("application/json", bytes)), image.blobs)

        FakeRegistry().use { source ->
            FakeRegistry().use { destination ->
                source.put("src", broken, "v1")

                source.client(destination).use { client ->
                    shouldThrow<InvalidManifestException> {
                        client.images().copy(source.reference("src:v1"), destination.reference("dst:v1"))
                    }
                }
                destination.manifests("dst").keys.shouldBeEmpty()
            }
        }
    }

    @Test
    fun `a header value with a control character or a char above 0xFF is rejected when added`() {
        for (bad in listOf("a\u0001b", "a\u007fb", "kirc €")) {
            shouldThrow<IllegalArgumentException> { Headers.builder().add("X-Test", bad) }
        }
        Headers.builder().add("X-Test", "tab\tand space and obs-text é").build()["X-Test"] shouldBe "tab\tand space and obs-text é"
    }

    @Test
    fun `a user agent no header can carry is rejected when the client is built`() {
        shouldThrow<IllegalArgumentException> { RegistryClient.builder().userAgent("kirc €").build() }
    }
}
