package de.cmdjulian.kirc.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

/**
 * A content digest such as `sha256:6c3c624b58dbbcd3c0dd82b4c53f04194d1247c6eebdaab7c610cf7d66709b3b`.
 *
 * The algorithms registered by `github.com/opencontainers/go-digest` are supported (`sha256`, `sha384`, `sha512`), the
 * encoded part must be lowercase hex of the algorithm's length.
 *
 * @property algorithm the hash algorithm
 * @property hex the lowercase hex encoded hash
 */
@Serializable(with = DigestSerializer::class)
public class Digest(public val algorithm: Algorithm, public val hex: String) {
    init {
        require(hex.length == algorithm.hexLength && hex.all { it in '0'..'9' || it in 'a'..'f' }) {
            "invalid digest: \"$algorithm:$hex\" must have ${algorithm.hexLength} lowercase hex characters"
        }
    }

    /** A hash algorithm usable in a [Digest]. */
    public enum class Algorithm(
        /** The name used in the digest string, e.g. `sha256`. */
        public val value: String,
        /** The name of the JDK `MessageDigest` algorithm. */
        public val jdkName: String,
        /** The number of hex characters of an encoded hash. */
        public val hexLength: Int,
    ) {
        /** SHA-256, the default algorithm. */
        SHA256("sha256", "SHA-256", 64),

        /** SHA-384. */
        SHA384("sha384", "SHA-384", 96),

        /** SHA-512. */
        SHA512("sha512", "SHA-512", 128),
        ;

        /** Creates a new `MessageDigest` for this algorithm. */
        public fun newMessageDigest(): MessageDigest = MessageDigest.getInstance(jdkName)

        override fun toString(): String = value

        public companion object {
            /** Returns the algorithm named [value] (e.g. `sha256`), or `null` if it is not supported. */
            @JvmStatic
            public fun of(value: String): Algorithm? = entries.firstOrNull { it.value == value }
        }
    }

    override fun equals(other: Any?): Boolean = other is Digest && other.algorithm == algorithm && other.hex == hex

    override fun hashCode(): Int = 31 * algorithm.hashCode() + hex.hashCode()

    /** The digest in its canonical form `algorithm:hex`. */
    override fun toString(): String = "${algorithm.value}:$hex"

    public companion object {
        private val ALGORITHM_COMPONENT = Regex("[a-z0-9]+(?:[.+_-][a-z0-9]+)*")

        /**
         * Parses a digest of the form `algorithm:hex`.
         *
         * @throws IllegalArgumentException if [value] is malformed or uses an unsupported algorithm
         */
        @JvmStatic
        public fun parse(value: String): Digest {
            val separator = value.indexOf(':')
            require(separator > 0 && separator < value.length - 1) { "invalid digest format: \"$value\"" }
            val algorithmName = value.substring(0, separator)
            require(ALGORITHM_COMPONENT.matches(algorithmName)) { "invalid digest format: \"$value\"" }
            val algorithm = requireNotNull(Algorithm.of(algorithmName)) {
                "unsupported digest algorithm: \"$value\""
            }
            return Digest(algorithm, value.substring(separator + 1))
        }

        /** Parses a digest like [parse], or returns `null` if [value] is not a valid digest. */
        @JvmStatic
        public fun parseOrNull(value: String): Digest? = try {
            parse(value)
        } catch (_: IllegalArgumentException) {
            null
        }

        /** Computes the digest of [bytes] with [algorithm]. */
        @JvmStatic
        @JvmOverloads
        public fun of(bytes: ByteArray, algorithm: Algorithm = Algorithm.SHA256): Digest =
            of(algorithm, algorithm.newMessageDigest().digest(bytes))

        /** Computes the digest of all remaining bytes of [input] with [algorithm]. [input] is not closed. */
        @JvmStatic
        @JvmOverloads
        @Throws(IOException::class)
        public fun compute(input: InputStream, algorithm: Algorithm = Algorithm.SHA256): Digest {
            val messageDigest = algorithm.newMessageDigest()
            val buffer = ByteArray(BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                messageDigest.update(buffer, 0, read)
            }
            return of(algorithm, messageDigest.digest())
        }

        internal fun of(algorithm: Algorithm, hash: ByteArray): Digest = Digest(algorithm, hash.toHexString())

        internal const val BUFFER_SIZE: Int = 64 * 1024
    }
}

internal object DigestSerializer : KSerializer<Digest> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("de.cmdjulian.kirc.model.Digest", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: Digest): Unit = encoder.encodeString(value.toString())

    override fun deserialize(decoder: Decoder): Digest {
        val value = decoder.decodeString()
        return try {
            Digest.parse(value)
        } catch (e: IllegalArgumentException) {
            throw SerializationException(e.message, e)
        }
    }
}
