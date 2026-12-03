package de.cmdjulian.kirc

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

@Serializable
data class TestDescriptor(
    val mediaType: String,
    val digest: String,
    val size: Long,
    val annotations: Map<String, String> = emptyMap(),
    @SerialName("artifactType") val type: String? = null,
)

/** Proves kotlinx.serialization works with explicitly referenced serializers (no reflection, so also in native). */
class SerializationTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `round trips with explicit serializer`() {
        val descriptor = TestDescriptor(
            mediaType = "application/vnd.oci.image.manifest.v1+json",
            digest = "sha256:" + "a".repeat(64),
            size = 1234,
            annotations = mapOf("org.opencontainers.image.ref.name" to "latest"),
            type = "application/vnd.example",
        )

        val encoded = json.encodeToString(TestDescriptor.serializer(), descriptor)
        val decoded = json.decodeFromString(TestDescriptor.serializer(), encoded)

        assertThat(decoded).isEqualTo(descriptor)
        assertThat(encoded).contains("\"artifactType\":\"application/vnd.example\"")
    }

    @Test
    fun `ignores unknown fields`() {
        val decoded = json.decodeFromString(
            TestDescriptor.serializer(),
            """{"mediaType":"m","digest":"d","size":1,"unknown":true}""",
        )

        assertThat(decoded).isEqualTo(TestDescriptor(mediaType = "m", digest = "d", size = 1))
    }
}
