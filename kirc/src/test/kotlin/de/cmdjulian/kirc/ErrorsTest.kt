package de.cmdjulian.kirc

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ErrorCode
import de.cmdjulian.kirc.model.ErrorDetail
import de.cmdjulian.kirc.model.ErrorResponse
import de.cmdjulian.kirc.model.Platform
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration

class ErrorsTest {
    @Test
    fun `parses oci error responses`() {
        val body = """
            {"errors":[
              {"code":"MANIFEST_UNKNOWN","message":"manifest unknown","detail":{"Tag":"nope"}},
              {"code":"DENIED","message":"requested access to the resource is denied",
               "detail":[{"Type":"repository","Name":"x","Action":"push"}]},
              {"code":"VENDOR_SPECIFIC"},
              {"message":"no code"}
            ]}
        """.trimIndent()

        val response = ErrorResponse.parseOrNull(body)!!

        assertThat(response.errors.map { it.code }).containsExactly(
            ErrorCode.MANIFEST_UNKNOWN,
            ErrorCode.DENIED,
            ErrorCode("VENDOR_SPECIFIC"),
            ErrorCode.UNKNOWN,
        )
        assertThat(response.errors[0].message).isEqualTo("manifest unknown")
        assertThat(response.errors[0].detail).isEqualTo(JsonObject(mapOf("Tag" to JsonPrimitive("nope"))))
        assertThat(response.errors[1].detail).isInstanceOf(JsonArray::class.java)
        assertThat(response.errors[2].message).isNull()
        assertThat(ErrorResponse.parseOrNull(body.encodeToByteArray())).isEqualTo(response)
    }

    @Test
    fun `non oci bodies are not error responses`() {
        assertThat(ErrorResponse.parseOrNull("")).isNull()
        assertThat(ErrorResponse.parseOrNull("<html>502 Bad Gateway</html>")).isNull()
        assertThat(ErrorResponse.parseOrNull("""{"errors":[]}""")).isNull()
        assertThat(ErrorResponse.parseOrNull("""{"error":"quay style"}""")).isNull()
        assertThat(ErrorResponse.parseOrNull("""{"errors":"wrong"}""")).isNull()
        assertThat(ErrorResponse.parseOrNull("[1]")).isNull()
    }

    @Test
    fun `error codes are open values`() {
        assertThat(ErrorCode("TOOMANYREQUESTS")).isEqualTo(ErrorCode.TOOMANYREQUESTS)
        assertThat(ErrorCode.BLOB_UNKNOWN.toString()).isEqualTo("BLOB_UNKNOWN")
        assertThat(
            listOf(
                ErrorCode.BLOB_UPLOAD_INVALID, ErrorCode.BLOB_UPLOAD_UNKNOWN, ErrorCode.DIGEST_INVALID,
                ErrorCode.MANIFEST_BLOB_UNKNOWN, ErrorCode.MANIFEST_INVALID, ErrorCode.NAME_INVALID,
                ErrorCode.NAME_UNKNOWN, ErrorCode.SIZE_INVALID, ErrorCode.UNAUTHORIZED, ErrorCode.UNSUPPORTED,
                ErrorCode.UNAVAILABLE,
            ).map { it.value }.toSet(),
        ).hasSize(11)
    }

    @Test
    fun `exception hierarchy`() {
        val errors = listOf(ErrorDetail(ErrorCode.MANIFEST_UNKNOWN, "manifest unknown"))
        val digest = Digest.of(ByteArray(0))
        val exceptions: List<KircException> = listOf(
            NotFoundException("not found", errors = errors),
            UnauthorizedException("unauthorized"),
            DeniedException("denied"),
            RateLimitedException("slow down", retryAfter = Duration.ofSeconds(10)),
            UnexpectedStatusException("bad gateway", 502),
            NetworkException("reset", java.io.IOException("reset")),
            RequestTimeoutException("idle"),
            DigestMismatchException(digest, null),
            CorruptArchiveException("truncated"),
            PlatformNotFoundException(Platform.LINUX_ARM64, listOf(Platform.LINUX_AMD64)),
            InvalidReferenceException("UPPER", "repository name must be lowercase"),
            InvalidManifestException("broken"),
            CredentialsException("helper failed"),
        )

        val described = exceptions.map { describe(it) }

        assertThat(described).containsExactly(
            "404 [MANIFEST_UNKNOWN]", "401 []", "403 []", "429 []", "502 []",
            "network", "timeout", "digest", "archive", "platform", "reference", "manifest", "credentials",
        )
        assertThat((exceptions[3] as RateLimitedException).retryAfter).isEqualTo(Duration.ofSeconds(10))
        assertThat(exceptions[7].message).isEqualTo("digest mismatch: expected $digest, got null")
        assertThat(exceptions[9].message).isEqualTo("no manifest for platform linux/arm64, available: linux/amd64")
        assertThat(exceptions[10].message).isEqualTo("invalid reference \"UPPER\": repository name must be lowercase")
        assertThat(exceptions).allSatisfy { assertThat(it).isInstanceOf(RuntimeException::class.java) }
    }

    // exhaustive when over the sealed hierarchy, no else branch
    private fun describe(e: KircException): String = when (e) {
        is RegistryException -> "${e.statusCode} ${e.errorCodes}"
        is NetworkException -> "network"
        is RequestTimeoutException -> "timeout"
        is DigestMismatchException -> "digest"
        is CorruptArchiveException -> "archive"
        is PlatformNotFoundException -> "platform"
        is InvalidReferenceException -> "reference"
        is InvalidManifestException -> "manifest"
        is CredentialsException -> "credentials"
    }
}
