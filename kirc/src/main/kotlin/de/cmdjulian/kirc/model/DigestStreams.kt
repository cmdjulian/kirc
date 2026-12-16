package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.DigestMismatchException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/**
 * An [InputStream] that hashes everything read through it and, when an expected digest is given, verifies it.
 *
 * Verification happens as soon as the end of the stream is reached, or as soon as `expectedSize` bytes have been read
 * when a size is given: a mismatch throws [DigestMismatchException] from that `read` call. More bytes than
 * `expectedSize` also throw.
 *
 * With an expected digest, [close] reads the rest of the content (up to `expectedSize` when given) and verifies it,
 * because readers such as tar or gzip decoders often stop before the end of their input. Use [abort] instead to
 * deliberately cancel without verification. `skip` reads (and hashes) the skipped bytes, `mark`/`reset` are not
 * supported.
 */
public class DigestingInputStream private constructor(
    input: InputStream,
    private val expected: Digest?,
    private val expectedSize: Long,
    algorithm: Digest.Algorithm,
) : FilterInputStream(input) {
    private val messageDigest: MessageDigest = algorithm.newMessageDigest()
    private val algorithm = algorithm
    private var result: Digest? = null
    private var failure: DigestMismatchException? = null
    private var closed = false

    /** The number of bytes read so far. */
    public var bytesRead: Long = 0
        private set

    /** Whether the content is read from a [de.cmdjulian.kirc.client.BlobCache] instead of a registry. */
    internal var fromCache: Boolean = false

    /** Called once with the outcome of the verification: `true` when it matched, `false` on a mismatch. */
    private var verified: ((Boolean) -> Unit)? = null

    /** Calls [listener] once, when the content was verified (`true`) or failed verification (`false`). */
    internal fun onVerification(listener: (Boolean) -> Unit) {
        val previous = verified
        verified = if (previous == null) listener else { ok -> previous(ok).also { listener(ok) } }
    }

    private fun verdict(ok: Boolean) {
        val listener = verified ?: return
        verified = null
        listener(ok)
    }

    /** Hashes [input] with [algorithm] without verifying it; [digest] is available once the end was read. */
    @JvmOverloads
    public constructor(input: InputStream, algorithm: Digest.Algorithm = Digest.Algorithm.SHA256) :
        this(input, null, -1, algorithm)

    /** Hashes [input] and verifies it against [expected] at the end of the stream or on [close]. */
    public constructor(input: InputStream, expected: Digest) : this(input, expected, -1, expected.algorithm)

    /**
     * Hashes [input] and verifies it against [expected] and [expectedSize] as soon as [expectedSize] bytes were read,
     * or on [close].
     *
     * @throws IllegalArgumentException if [expectedSize] is negative
     */
    public constructor(input: InputStream, expected: Digest, expectedSize: Long) :
        this(input, expected, expectedSize.also { require(it >= 0) { "expectedSize must not be negative: $it" } }, expected.algorithm)

    /** Whether the end of the content was reached and the digest is final. */
    public val isComplete: Boolean get() = result != null

    /** The digest of the bytes read so far, or the final digest once [isComplete]. */
    public fun currentDigest(): Digest = result ?: Digest.of(algorithm, (messageDigest.clone() as MessageDigest).digest())

    /**
     * The digest of the content.
     *
     * @throws IllegalStateException if the content was not read completely yet
     */
    public fun digest(): Digest = checkNotNull(result) { "the stream was not read to the end" }

    override fun read(): Int {
        failure?.let { throw it }
        if (result != null && expectedSize >= 0) return endOrOverflow()
        val b = super.read()
        if (b < 0) {
            complete()
        } else {
            messageDigest.update(b.toByte())
            advance(1)
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        failure?.let { throw it }
        if (result != null && expectedSize >= 0) return endOrOverflow()
        val read = super.read(b, off, len)
        if (read < 0) {
            complete()
        } else {
            messageDigest.update(b, off, read)
            advance(read)
        }
        return read
    }

    override fun skip(n: Long): Long {
        if (n <= 0) return 0
        val buffer = ByteArray(minOf(n, Digest.BUFFER_SIZE.toLong()).toInt())
        var skipped = 0L
        while (skipped < n) {
            val read = read(buffer, 0, minOf(buffer.size.toLong(), n - skipped).toInt())
            if (read < 0) break
            skipped += read
        }
        return skipped
    }

    /**
     * Closes the underlying stream. With an expected digest, the rest of the content is read and verified first, so
     * content is never accepted unverified; a stream that already failed verification is just closed.
     *
     * @throws DigestMismatchException if the content does not match the expected digest or size
     */
    override fun close() {
        if (closed) return
        try {
            if (expected != null && result == null && failure == null) {
                val buffer = ByteArray(Digest.BUFFER_SIZE)
                while (read(buffer, 0, buffer.size) >= 0) {
                    // drain, read() verifies at the end
                }
            }
        } finally {
            closed = true
            super.close()
        }
    }

    /** Closes the underlying stream without reading the rest or verifying it, e.g. when a transfer is cancelled. */
    public fun abort() {
        closed = true
        super.close()
    }

    override fun markSupported(): Boolean = false

    override fun mark(readlimit: Int) {
        // not supported
    }

    override fun reset(): Unit = throw IOException("mark/reset not supported")

    private fun advance(count: Int) {
        bytesRead += count
        if (expectedSize >= 0) {
            if (bytesRead > expectedSize) fail(sizeMismatch())
            if (bytesRead == expectedSize) complete()
        }
    }

    // After the expected size was read, the underlying stream must end.
    private fun endOrOverflow(): Int {
        if (super.read() >= 0) fail(sizeMismatch())
        return -1
    }

    private fun complete() {
        if (result != null) return
        val actual = Digest.of(algorithm, messageDigest.digest())
        result = actual
        if (expectedSize >= 0 && bytesRead != expectedSize) fail(sizeMismatch(actual))
        if (expected != null && expected != actual) fail(DigestMismatchException(expected, actual))
        if (expected != null) verdict(true)
    }

    // A failed verification is sticky: every further read throws it again.
    private fun fail(exception: DigestMismatchException): Nothing {
        failure = exception
        verdict(false)
        throw exception
    }

    private fun sizeMismatch(actual: Digest? = null): DigestMismatchException = DigestMismatchException(
        expected!!,
        actual,
        "size mismatch for $expected: expected $expectedSize bytes, got ${if (actual == null) "more" else bytesRead}",
    )
}

/**
 * An [OutputStream] that hashes everything written through it and, when an expected digest is given, verifies it on
 * [close]. The digest is available via [digest] after [close] ([isComplete]), or at any time via [currentDigest].
 */
public class DigestingOutputStream private constructor(output: OutputStream, private val expected: Digest?, algorithm: Digest.Algorithm) :
    FilterOutputStream(output) {
    private val messageDigest: MessageDigest = algorithm.newMessageDigest()
    private val algorithm = algorithm
    private var result: Digest? = null

    /** The number of bytes written so far. */
    public var bytesWritten: Long = 0
        private set

    /** Hashes everything written to [output] with [algorithm] without verifying it. */
    @JvmOverloads
    public constructor(output: OutputStream, algorithm: Digest.Algorithm = Digest.Algorithm.SHA256) :
        this(output, null, algorithm)

    /** Hashes everything written to [output] and verifies it against [expected] on [close]. */
    public constructor(output: OutputStream, expected: Digest) : this(output, expected, expected.algorithm)

    override fun write(b: Int) {
        out.write(b)
        messageDigest.update(b.toByte())
        bytesWritten++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        out.write(b, off, len)
        messageDigest.update(b, off, len)
        bytesWritten += len
    }

    /** Whether the stream was closed and the digest is final. */
    public val isComplete: Boolean get() = result != null

    /** The digest of the bytes written so far, without finishing the stream. */
    public fun currentDigest(): Digest = result ?: Digest.of(algorithm, (messageDigest.clone() as MessageDigest).digest())

    /**
     * The digest of all written bytes.
     *
     * @throws IllegalStateException if the stream was not closed yet
     */
    public fun digest(): Digest = checkNotNull(result) { "the stream was not closed yet" }

    /**
     * Closes the underlying stream and verifies the digest.
     *
     * @throws DigestMismatchException if an expected digest was given and does not match
     */
    override fun close() {
        if (result != null) return
        super.close()
        val actual = Digest.of(algorithm, messageDigest.digest())
        result = actual
        if (expected != null && expected != actual) throw DigestMismatchException(expected, actual)
    }
}
