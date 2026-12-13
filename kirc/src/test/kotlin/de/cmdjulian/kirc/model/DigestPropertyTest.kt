package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.pick
import de.cmdjulian.kirc.propertyConfig
import de.cmdjulian.kirc.propertyTest
import de.cmdjulian.kirc.stringOf
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.codepoints
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.filter
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/** Property-based tests of [Digest] parsing and computing. */
class DigestPropertyTest {
    @Test
    fun `valid digests parse back from their string`(): Unit = propertyTest {
        checkAll(propertyConfig(), validDigests) { [algorithm, hex] ->
            val digest = Digest.parse("$algorithm:$hex")

            digest shouldBe Digest(algorithm, hex)
            digest.toString() shouldBe "$algorithm:$hex"
            Digest.parse(digest.toString()) shouldBe digest
            Digest.parseOrNull(digest.toString()) shouldBe digest
        }
    }

    @Test
    fun `hex of the wrong length is rejected`(): Unit = propertyTest {
        val wrongLength = arbitrary { random ->
            val algorithm = random.pick(Digest.Algorithm.entries)
            Encoded(algorithm, stringOf(HEX, 1..200).bind())
        }.filter { (val algorithm, val hex) -> hex.length != algorithm.hexLength }
        checkAll(propertyConfig(), wrongLength) { [algorithm, hex] ->
            shouldThrow<IllegalArgumentException> { Digest.parse("$algorithm:$hex") }.message shouldBe
                "invalid digest: \"$algorithm:$hex\" must have ${algorithm.hexLength} lowercase hex characters"
        }
    }

    @Test
    fun `uppercase hex is rejected`(): Unit = propertyTest {
        val uppercase = arbitrary { random ->
            val algorithm = random.pick(Digest.Algorithm.entries)
            Encoded(algorithm, stringOf("0123456789ABCDEFabcdef", algorithm.hexLength..algorithm.hexLength).bind())
        }.filter { [_, hex] -> hex.any { it in 'A'..'F' } }
        checkAll(propertyConfig(), uppercase) { [algorithm, hex] ->
            shouldThrow<IllegalArgumentException> { Digest.parse("$algorithm:$hex") }.message shouldBe
                "invalid digest: \"$algorithm:$hex\" must have ${algorithm.hexLength} lowercase hex characters"
        }
    }

    @Test
    fun `unknown algorithms are rejected`(): Unit = propertyTest {
        val algorithms = Arb.choice(
            arbitrary { random -> random.pick(listOf("md5", "sha1", "sha224", "blake3", "sha256+b64u", "sha-256")) },
            stringOf("abcdefghijklmnopqrstuvwxyz0123456789", 1..10),
        ).filter { Digest.Algorithm.of(it) == null }
        checkAll(propertyConfig(), algorithms, stringOf(HEX, 64..64)) { algorithm, hex ->
            shouldThrow<IllegalArgumentException> { Digest.parse("$algorithm:$hex") }.message shouldBe
                "unsupported digest algorithm: \"$algorithm:$hex\""
        }
    }

    @Test
    fun `arbitrary strings parse or throw IllegalArgumentException`(): Unit = propertyTest {
        val inputs =
            Arb.choice(Arb.string(0..80), Arb.string(0..40, Arb.codepoints()), stringOf("sha256:0123456789abcdefABCDEF+._-", 0..140))
        checkAll(propertyConfig(), inputs) { input ->
            val result = runCatching { Digest.parse(input) }
            result.exceptionOrNull()?.shouldBeInstanceOf<IllegalArgumentException>()
            Digest.parseOrNull(input) shouldBe result.getOrNull()
        }
    }

    @Test
    fun `digest of bytes equals the digest of a stream of them, read in any chunks`(): Unit = propertyTest {
        val contents = Arb.byteArray(Arb.int(0..200_000), Arb.byte())
        checkAll(propertyConfig(iterations = 50), contents, Arb.element(Digest.Algorithm.entries), Arb.int(1..100_000)) {
                bytes,
                algorithm,
                chunk,
            ->
            val digest = Digest.of(bytes, algorithm)

            Digest.compute(ByteArrayInputStream(bytes), algorithm) shouldBe digest
            Digest.compute(ChunkedInputStream(bytes, chunk), algorithm) shouldBe digest
            digest.hex shouldBe algorithm.newMessageDigest().digest(bytes).joinToString("") { "%02x".format(it) }
        }
    }

    /** An algorithm and an encoded hash, not necessarily valid. */
    data class Encoded(val algorithm: Digest.Algorithm, val hex: String)

    /** Returns at most [chunk] bytes per read, like a network stream. */
    private class ChunkedInputStream(bytes: ByteArray, private val chunk: Int) : InputStream() {
        private val input = ByteArrayInputStream(bytes)

        override fun read(): Int = input.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int = input.read(b, off, minOf(len, chunk))
    }

    private companion object {
        const val HEX = "0123456789abcdef"

        val validDigests: Arb<Encoded> = arbitrary { random ->
            val algorithm = random.pick(Digest.Algorithm.entries)
            Encoded(algorithm, stringOf(HEX, algorithm.hexLength..algorithm.hexLength).bind())
        }
    }
}
