package de.cmdjulian.kirc

import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ErrorCode
import de.cmdjulian.kirc.model.ErrorDetail
import de.cmdjulian.kirc.model.ErrorResponse
import de.cmdjulian.kirc.model.Platform
import io.kotest.inspectors.forAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.jupiter.api.Test
import java.io.IOException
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

        response.errors.map { it.code }.shouldContainExactly(
            ErrorCode.MANIFEST_UNKNOWN,
            ErrorCode.DENIED,
            ErrorCode("VENDOR_SPECIFIC"),
            ErrorCode.UNKNOWN,
        )
        response.errors[0].message shouldBe "manifest unknown"
        response.errors[0].detail shouldBe JsonObject(mapOf("Tag" to JsonPrimitive("nope")))
        response.errors[1].detail.shouldBeInstanceOf<JsonArray>()
        response.errors[2].message.shouldBeNull()
        ErrorResponse.parseOrNull(body.encodeToByteArray()) shouldBe response
    }

    @Test
    fun `non oci bodies are not error responses`() {
        ErrorResponse.parseOrNull("").shouldBeNull()
        ErrorResponse.parseOrNull("<html>502 Bad Gateway</html>").shouldBeNull()
        ErrorResponse.parseOrNull("""{"errors":[]}""").shouldBeNull()
        ErrorResponse.parseOrNull("""{"error":"quay style"}""").shouldBeNull()
        ErrorResponse.parseOrNull("""{"errors":"wrong"}""").shouldBeNull()
        ErrorResponse.parseOrNull("[1]").shouldBeNull()
    }

    @Test
    fun `error codes are open values`() {
        ErrorCode("TOOMANYREQUESTS") shouldBe ErrorCode.TOOMANYREQUESTS
        ErrorCode.BLOB_UNKNOWN.toString() shouldBe "BLOB_UNKNOWN"
        listOf(
            ErrorCode.BLOB_UPLOAD_INVALID, ErrorCode.BLOB_UPLOAD_UNKNOWN, ErrorCode.DIGEST_INVALID,
            ErrorCode.MANIFEST_BLOB_UNKNOWN, ErrorCode.MANIFEST_INVALID, ErrorCode.NAME_INVALID,
            ErrorCode.NAME_UNKNOWN, ErrorCode.SIZE_INVALID, ErrorCode.UNAUTHORIZED, ErrorCode.UNSUPPORTED,
            ErrorCode.UNAVAILABLE,
        ).map { it.value }.toSet() shouldHaveSize 11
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
            NetworkException("reset", IOException("reset")),
            RequestTimeoutException("idle"),
            DigestMismatchException(digest, null),
            CorruptArchiveException("truncated"),
            ArchiveException("multiple images"),
            PlatformNotFoundException(Platform.LINUX_ARM64, listOf(Platform.LINUX_AMD64)),
            InvalidReferenceException("UPPER", "repository name must be lowercase"),
            InvalidManifestException("broken"),
            CredentialsException("helper failed"),
        )

        val described = exceptions.map { describe(it) }

        described.shouldContainExactly(
            "404 [MANIFEST_UNKNOWN]", "401 []", "403 []", "429 []", "502 []",
            "network", "timeout", "digest", "corrupt-archive", "archive", "platform", "reference", "manifest", "credentials",
        )
        (exceptions[3] as RateLimitedException).retryAfter shouldBe Duration.ofSeconds(10)
        exceptions[7].message shouldBe "digest mismatch: expected $digest, got null"
        exceptions[10].message shouldBe "no manifest for platform linux/arm64, available: linux/amd64"
        exceptions[11].message shouldBe "invalid reference \"UPPER\": repository name must be lowercase"
        exceptions.forAll { it.shouldBeInstanceOf<RuntimeException>() }
    }

    // exhaustive when over the sealed hierarchy, no else branch
    private fun describe(e: KircException): String = when (e) {
        is RegistryException -> "${e.statusCode} ${e.errorCodes}"
        is NetworkException -> "network"
        is RequestTimeoutException -> "timeout"
        is DigestMismatchException -> "digest"
        is CorruptArchiveException -> "corrupt-archive"
        is ArchiveException -> "archive"
        is PlatformNotFoundException -> "platform"
        is InvalidReferenceException -> "reference"
        is InvalidManifestException -> "manifest"
        is CredentialsException -> "credentials"
    }
}
