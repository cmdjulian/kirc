package de.cmdjulian.kirc.benchmarks

import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.HexFormat
import java.util.SplittableRandom

/** Size of the application-side copy buffers; the transports keep their own internal chunking. */
const val BUFFER_SIZE = 64 * 1024

/** A layer blob of incompressible pseudo-random bytes, fully determined by [seed] and [size]. */
data class Layer(val seed: Long, val size: Long, val digest: String) {
    fun open(): InputStream = RandomDataStream(seed, size)

    override fun toString() = "$seed:$size:$digest"

    companion object {
        fun parse(value: String): Layer = value.split(':', limit = 3).let { (seed, size, digest) ->
            Layer(seed.toLong(), size.toLong(), digest)
        }

        /** Computes the digest by generating the data once; nothing is kept in memory. */
        fun create(seed: Long, size: Long): Layer {
            val sha = sha256()
            RandomDataStream(seed, size).use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    sha.update(buffer, 0, n)
                }
            }
            return Layer(seed, size, sha.digestString())
        }
    }
}

fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

fun MessageDigest.digestString(): String = "sha256:" + HexFormat.of().formatHex(digest())

fun MessageDigest.verify(expected: String) {
    val actual = digestString()
    check(actual == expected) { "digest mismatch: expected $expected, got $actual" }
}

/**
 * Generates [size] bytes on the fly in fixed blocks, so the content does not depend on how callers read it.
 * Only one [BUFFER_SIZE] block is ever held in memory.
 */
class RandomDataStream(seed: Long, private val size: Long) : InputStream() {
    private val random = SplittableRandom(seed)
    private val block = ByteBuffer.allocate(BUFFER_SIZE)
    private var position = 0L

    init {
        block.limit(0)
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (position >= size) return -1
        if (!block.hasRemaining()) refill()
        val n = minOf(len, block.remaining())
        block.get(b, off, n)
        position += n
        return n
    }

    private fun refill() {
        block.clear()
        while (block.hasRemaining()) block.putLong(random.nextLong())
        block.flip()
        block.limit(minOf(BUFFER_SIZE.toLong(), size - position).toInt())
    }

    override fun available(): Int = minOf(Int.MAX_VALUE.toLong(), size - position).toInt()
}

/** Updates [digest] with every byte read through it. */
class HashingInputStream(private val input: InputStream, private val digest: MessageDigest) : InputStream() {
    override fun read(): Int = input.read().also { if (it >= 0) digest.update(it.toByte()) }

    override fun read(b: ByteArray, off: Int, len: Int): Int =
        input.read(b, off, len).also { if (it > 0) digest.update(b, off, it) }

    override fun close() = input.close()
}
