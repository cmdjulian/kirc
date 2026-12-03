package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.DigestMismatchException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class DigestTest {
    private val content = "hello world".encodeToByteArray()
    private val sha256 = "sha256:b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9"

    @Test
    fun `parse and format`() {
        val digest = Digest.parse(sha256)

        assertThat(digest.algorithm).isEqualTo(Digest.Algorithm.SHA256)
        assertThat(digest.hex).isEqualTo(sha256.substringAfter(':'))
        assertThat(digest.toString()).isEqualTo(sha256)
        assertThat(digest).isEqualTo(Digest(Digest.Algorithm.SHA256, digest.hex)).hasSameHashCodeAs(Digest.parse(sha256))
    }

    @Test
    fun `computes sha256 and sha512`() {
        assertThat(Digest.of(content).toString()).isEqualTo(sha256)
        assertThat(Digest.compute(ByteArrayInputStream(content)).toString()).isEqualTo(sha256)
        assertThat(Digest.of(content, Digest.Algorithm.SHA512).toString()).isEqualTo(
            "sha512:309ecc489c12d6eb4cc40f50c902f2b4d0ed77ee511a7c7a9bcd3ca86d4cd86f" +
                "989dd35bc5ff499670da34255b45b0cfd830e81f605dcf7dc5542e93ae9cd76f",
        )
        assertThat(Digest.of(ByteArray(0)).hex).isEqualTo("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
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
        assertThatThrownBy { Digest.parse(value) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(Digest.parseOrNull(value)).isNull()
    }

    @Test
    fun `algorithm lookup`() {
        assertThat(Digest.Algorithm.of("sha512")).isEqualTo(Digest.Algorithm.SHA512)
        assertThat(Digest.Algorithm.of("sha384")).isEqualTo(Digest.Algorithm.SHA384)
        assertThat(Digest.Algorithm.of("md5")).isNull()
        assertThat(Digest.of(content, Digest.Algorithm.SHA384).hex).hasSize(96)
        assertThat(Digest.parse("sha384:" + "a".repeat(96)).algorithm).isEqualTo(Digest.Algorithm.SHA384)
        assertThat(Digest.Algorithm.SHA256.toString()).isEqualTo("sha256")
    }

    @Test
    fun `digesting input stream verifies at end of stream`() {
        DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256)).use {
            assertThat(it.readAllBytes()).isEqualTo(content)
            assertThat(it.isComplete).isTrue()
            assertThat(it.digest().toString()).isEqualTo(sha256)
            assertThat(it.bytesRead).isEqualTo(content.size.toLong())
        }

        val wrong = Digest.of("other".encodeToByteArray())
        val input = DigestingInputStream(ByteArrayInputStream(content), wrong)
        assertThatThrownBy { input.readAllBytes() }
            .isInstanceOfSatisfying(DigestMismatchException::class.java) {
                assertThat(it.expected).isEqualTo(wrong)
                assertThat(it.actual.toString()).isEqualTo(sha256)
            }
        // the failure is sticky, a caller that ignores it cannot read a clean end of stream
        assertThatThrownBy { input.read() }.isInstanceOf(DigestMismatchException::class.java)
    }

    @Test
    fun `digesting input stream with size verifies as soon as the size is read`() {
        val input = DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256), content.size.toLong())
        val buffer = ByteArray(content.size)
        var read = 0
        while (read < buffer.size) read += input.read(buffer, read, buffer.size - read)

        assertThat(input.isComplete).isTrue()
        assertThat(input.read()).isEqualTo(-1)
        assertThat(input.digest().toString()).isEqualTo(sha256)
    }

    @Test
    fun `digesting input stream rejects too long and too short content`() {
        val tooLong = DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256), 5)
        assertThatThrownBy { tooLong.readAllBytes() }
            .isInstanceOf(DigestMismatchException::class.java)
            .hasMessageContaining("size mismatch")

        val longer = content + "!".encodeToByteArray()
        val trailing = DigestingInputStream(ByteArrayInputStream(longer), Digest.parse(sha256), content.size.toLong())
        assertThatThrownBy { trailing.readAllBytes() }.isInstanceOf(DigestMismatchException::class.java)

        val tooShort = DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256), 100)
        assertThatThrownBy { tooShort.readAllBytes() }
            .isInstanceOfSatisfying(DigestMismatchException::class.java) { assertThat(it.actual.toString()).isEqualTo(sha256) }
    }

    @Test
    fun `digesting input stream without expectation`() {
        val input = DigestingInputStream(ByteArrayInputStream(content), Digest.Algorithm.SHA512)

        assertThatThrownBy { input.digest() }.isInstanceOf(IllegalStateException::class.java)
        assertThat(input.skip(3)).isEqualTo(3)
        assertThat(input.read()).isEqualTo('l'.code)
        input.transferTo(ByteArrayOutputStream())
        assertThat(input.read()).isEqualTo(-1)
        assertThat(input.digest()).isEqualTo(Digest.of(content, Digest.Algorithm.SHA512))
        assertThat(input.markSupported()).isFalse()
    }

    @Test
    fun `closing early reads the rest and verifies`() {
        val good = DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256), content.size.toLong())
        good.read(ByteArray(3))
        assertThat(good.currentDigest()).isEqualTo(Digest.of(content.copyOf(3)))

        good.close()

        assertThat(good.isComplete).isTrue()
        assertThat(good.digest().toString()).isEqualTo(sha256)

        val bad = DigestingInputStream(ByteArrayInputStream(content), Digest.of("other".encodeToByteArray()))
        bad.read(ByteArray(3))
        assertThatThrownBy { bad.close() }.isInstanceOf(DigestMismatchException::class.java)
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

        assertThat(closed).isTrue()
        assertThat(input.isComplete).isFalse()
    }

    @Test
    fun `negative expected size is rejected`() {
        assertThatThrownBy { DigestingInputStream(ByteArrayInputStream(content), Digest.parse(sha256), -1) }
            .isInstanceOf(IllegalArgumentException::class.java)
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
        assertThat(readEntries(verified)).containsExactly("file.txt")
        assertThat(verified.isComplete).isTrue()
        assertThat(verified.bytesRead).isEqualTo(tar.size.toLong())

        val tampered = DigestingInputStream(ByteArrayInputStream(tar), Digest.of(content))
        assertThatThrownBy { readEntries(tampered) }.isInstanceOf(DigestMismatchException::class.java)
    }

    @Test
    fun `digesting output stream verifies on close`() {
        val target = ByteArrayOutputStream()
        val output = DigestingOutputStream(target, Digest.parse(sha256))
        output.write(content, 0, 5)
        output.write(content[5].toInt())
        output.write(content, 6, content.size - 6)

        assertThat(output.currentDigest().toString()).isEqualTo(sha256)
        assertThat(output.isComplete).isFalse()
        output.close()
        assertThat(output.isComplete).isTrue()
        output.close()

        assertThat(target.toByteArray()).isEqualTo(content)
        assertThat(output.digest().toString()).isEqualTo(sha256)
        assertThat(output.bytesWritten).isEqualTo(content.size.toLong())

        val mismatch = DigestingOutputStream(ByteArrayOutputStream(), Digest.parse(sha256))
        mismatch.write(1)
        assertThatThrownBy { mismatch.close() }.isInstanceOf(DigestMismatchException::class.java)

        val plain = DigestingOutputStream(ByteArrayOutputStream())
        assertThatThrownBy { plain.digest() }.isInstanceOf(IllegalStateException::class.java)
        plain.close()
        assertThat(plain.digest()).isEqualTo(Digest.of(ByteArray(0)))
    }
}
