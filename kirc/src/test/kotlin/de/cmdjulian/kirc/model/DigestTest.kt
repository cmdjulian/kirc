package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.DigestMismatchException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldHaveLength
import io.kotest.matchers.types.shouldHaveSameHashCodeAs
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class DigestTest {
    private val content = "hello world".encodeToByteArray()
    private val sha256 = "sha256:b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9"

    @Test
    fun `parse and format`() {
        val digest = Digest.parse(sha256)

        digest.algorithm shouldBe Digest.Algorithm.SHA256
        digest.hex shouldBe sha256.substringAfter(':')
        digest.toString() shouldBe sha256
        digest shouldBe Digest(Digest.Algorithm.SHA256, digest.hex)
        digest shouldHaveSameHashCodeAs Digest.parse(sha256)
    }

    @Test
    fun `computes sha256 and sha512`() {
        Digest.of(content).toString() shouldBe sha256
        Digest.compute(ByteArrayInputStream(content)).toString() shouldBe sha256
        Digest.of(content, Digest.Algorithm.SHA512).toString() shouldBe
            "sha512:309ecc489c12d6eb4cc40f50c902f2b4d0ed77ee511a7c7a9bcd3ca86d4cd86f" +
            "989dd35bc5ff499670da34255b45b0cfd830e81f605dcf7dc5542e93ae9cd76f"
        Digest.of(ByteArray(0)).hex shouldBe "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "",
            "sha256",
            "sha256:",
            ":abc",
            "sha256:B94D27B9934D3E08A52E52D7DA7DABFAC484EFE37A5380EE9088F7ACE2EFCDE9",
            "sha256:b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde",
            "sha256:b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9a",
            "sha256:g94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9",
            "md5:5eb63bbbe01eeed093cb22bb8f5acdc3",
            "SHA256:b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9",
            "sha512:b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9",
        ],
    )
    fun `rejects invalid digests`(value: String) {
        shouldThrow<IllegalArgumentException> { Digest.parse(value) }
        Digest.parseOrNull(value).shouldBeNull()
    }

    @Test
    fun `algorithm lookup`() {
        Digest.Algorithm.of("sha512") shouldBe Digest.Algorithm.SHA512
        Digest.Algorithm.of("sha384") shouldBe Digest.Algorithm.SHA384
        Digest.Algorithm.of("md5").shouldBeNull()
        Digest.of(content, Digest.Algorithm.SHA384).hex shouldHaveLength 96
        Digest.parse("sha384:" + "a".repeat(96)).algorithm shouldBe Digest.Algorithm.SHA384
        Digest.Algorithm.SHA256.toString() shouldBe "sha256"
    }

    @Test
    fun `digesting input stream verifies at end of stream`() {
        DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256)).use {
            it.readAllBytes() shouldBe content
            it.isComplete.shouldBeTrue()
            it.digest().toString() shouldBe sha256
            it.bytesRead shouldBe content.size.toLong()
        }

        val wrong = Digest.of("other".encodeToByteArray())
        val input = DigestingInputStream(ByteArrayInputStream(content), wrong)
        shouldThrow<DigestMismatchException> { input.readAllBytes() } should {
            it.expected shouldBe wrong
            it.actual.toString() shouldBe sha256
        }
        // the failure is sticky, a caller that ignores it cannot read a clean end of stream
        shouldThrow<DigestMismatchException> { input.read() }
    }

    @Test
    fun `digesting input stream with size verifies as soon as the size is read`() {
        val input = DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256), content.size.toLong())
        val buffer = ByteArray(content.size)
        var read = 0
        while (read < buffer.size) read += input.read(buffer, read, buffer.size - read)

        input.isComplete.shouldBeTrue()
        input.read() shouldBe -1
        input.digest().toString() shouldBe sha256
    }

    @Test
    fun `digesting input stream rejects too long and too short content`() {
        val tooLong = DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256), 5)
        shouldThrow<DigestMismatchException> { tooLong.readAllBytes() }.message shouldContain "size mismatch"

        val longer = content + "!".encodeToByteArray()
        val trailing = DigestingInputStream(ByteArrayInputStream(longer), Digest.parse(sha256), content.size.toLong())
        shouldThrow<DigestMismatchException> { trailing.readAllBytes() }

        val tooShort = DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256), 100)
        shouldThrow<DigestMismatchException> { tooShort.readAllBytes() }.actual.toString() shouldBe sha256
    }

    @Test
    fun `digesting input stream without expectation`() {
        val input = DigestingInputStream(ByteArrayInputStream(content), Digest.Algorithm.SHA512)

        shouldThrow<IllegalStateException> { input.digest() }
        input.skip(3) shouldBe 3
        input.read() shouldBe 'l'.code
        input.transferTo(ByteArrayOutputStream())
        input.read() shouldBe -1
        input.digest() shouldBe Digest.of(content, Digest.Algorithm.SHA512)
        input.markSupported().shouldBeFalse()
    }

    @Test
    fun `closing early reads the rest and verifies`() {
        val good = DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256), content.size.toLong())
        good.read(ByteArray(3))
        good.currentDigest() shouldBe Digest.of(content.copyOf(3))

        good.close()

        good.isComplete.shouldBeTrue()
        good.digest().toString() shouldBe sha256

        val bad = DigestingInputStream(ByteArrayInputStream(content), Digest.of("other".encodeToByteArray()))
        bad.read(ByteArray(3))
        shouldThrow<DigestMismatchException> { bad.close() }
        bad.close() // closing again is a no-op
    }

    @Test
    fun `abort closes without verifying`() {
        var closed = false
        val source = object : ByteArrayInputStream(content) {
            override fun close() {
                closed = true
            }
        }
        val input = DigestingInputStream(source, Digest.of("other".encodeToByteArray()))
        input.read(ByteArray(3))

        input.abort()
        input.close()

        closed.shouldBeTrue()
        input.isComplete.shouldBeFalse()
    }

    @Test
    fun `negative expected size is rejected`() {
        shouldThrow<IllegalArgumentException> {
            DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256), -1)
        }
    }

    @Test
    fun `tar reader that stops before the record padding is verified on close`() {
        val tar = ByteArrayOutputStream().also { out ->
            TarArchiveOutputStream(out).use { archive ->
                val data = "hello layer".encodeToByteArray()
                archive.putArchiveEntry(TarArchiveEntry("file.txt").apply { size = data.size.toLong() })
                archive.write(data)
                archive.closeArchiveEntry()
            }
        }.toByteArray()

        fun readEntries(input: DigestingInputStream): List<String> = TarArchiveInputStream(input).use { archive ->
            generateSequence { archive.nextEntry }.map { it.name }.toList()
        }

        val verified = DigestingInputStream(ByteArrayInputStream(tar), Digest.of(tar), tar.size.toLong())
        readEntries(verified).shouldContainExactly("file.txt")
        verified.isComplete.shouldBeTrue()
        verified.bytesRead shouldBe tar.size.toLong()

        val tampered = DigestingInputStream(ByteArrayInputStream(tar), Digest.of(content))
        shouldThrow<DigestMismatchException> { readEntries(tampered) }
    }

    @Test
    fun `digesting output stream verifies on close`() {
        val target = ByteArrayOutputStream()
        val output = DigestingOutputStream(target, Digest.parse(sha256))
        output.write(content, 0, 5)
        output.write(content[5].toInt())
        output.write(content, 6, content.size - 6)

        output.currentDigest().toString() shouldBe sha256
        output.isComplete.shouldBeFalse()
        output.close()
        output.isComplete.shouldBeTrue()
        output.close()

        target.toByteArray() shouldBe content
        output.digest().toString() shouldBe sha256
        output.bytesWritten shouldBe content.size.toLong()

        val mismatch = DigestingOutputStream(ByteArrayOutputStream(), Digest.parse(sha256))
        mismatch.write(1)
        shouldThrow<DigestMismatchException> { mismatch.close() }

        val plain = DigestingOutputStream(ByteArrayOutputStream())
        shouldThrow<IllegalStateException> { plain.digest() }
        plain.close()
        plain.digest() shouldBe Digest.of(ByteArray(0))
    }
}
