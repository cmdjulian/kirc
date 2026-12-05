package de.cmdjulian.kirc.testing

import java.math.BigInteger
import java.security.SecureRandom

/**
 * bcrypt (`$2y$`), the only password hash the registries' htpasswd files and `docker_auth` accept. Small on purpose:
 * the Blowfish tables are the hexadecimal digits of pi, computed once instead of written out.
 */
internal object Bcrypt {
    private const val ROUNDS = 16
    private const val ALPHABET = "./ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    /** "OrpheanBeholderScryDoubt", the text bcrypt encrypts. */
    private val MAGIC = "OrpheanBeholderScryDoubt".encodeToByteArray()

    /** The initial P-array (18 words) and S-boxes (4 × 256 words) of Blowfish: the fraction of pi, in that order. */
    internal val PI_WORDS: IntArray by lazy { piWords(18 + 4 * 256) }

    private val random = SecureRandom()

    /** Hashes [password] with a random salt and `2^cost` rounds, e.g. `$2y$05$…`. */
    fun hash(password: String, cost: Int = 5): String = hash(password, cost, ByteArray(16).also(random::nextBytes))

    fun hash(password: String, cost: Int, salt: ByteArray): String {
        require(cost in 4..31) { "cost must be between 4 and 31: $cost" }
        require(salt.size == 16) { "salt must have 16 bytes" }
        val raw = crypt((password + "\u0000").encodeToByteArray(), salt, cost)
        val rounds = cost.toString().padStart(2, '0')
        return $$"$2y$$$rounds$$${encode(salt, 16)}$${encode(raw, 23)}"
    }

    /** Whether [password] matches [hash] (`$2a$`, `$2b$` or `$2y$`). */
    fun verify(password: String, hash: String): Boolean {
        val match = Regex("""^\$2[aby]\$(\d\d)\$([./A-Za-z0-9]{22})([./A-Za-z0-9]{31})$""").matchEntire(hash) ?: return false
        val [cost, salt] = match.destructured
        return hash(password, cost.toInt(), decode(salt, 16)).substring(3) == hash.substring(3)
    }

    private fun crypt(key: ByteArray, salt: ByteArray, cost: Int): ByteArray {
        val p = PI_WORDS.copyOfRange(0, 18)
        val s = PI_WORDS.copyOfRange(18, PI_WORDS.size)
        expand(p, s, key, salt)
        repeat(1 shl cost) {
            expand(p, s, key, null)
            expand(p, s, salt, null)
        }
        val text = IntArray(6) { word(MAGIC, it * 4) }
        repeat(64) {
            for (i in 0 until 6 step 2) encipher(p, s, text, i)
        }
        return ByteArray(24) { (text[it / 4] ushr (24 - 8 * (it % 4))).toByte() }
    }

    /** Blowfish's key schedule; with [salt] the "expensive" variant of bcrypt, which mixes the salt into the blocks. */
    private fun expand(p: IntArray, s: IntArray, key: ByteArray, salt: ByteArray?) {
        var keyOffset = 0
        for (i in p.indices) {
            p[i] = p[i] xor cyclicWord(key, keyOffset)
            keyOffset = (keyOffset + 4) % key.size
        }
        val block = IntArray(2)
        var saltOffset = 0
        fun next(target: IntArray, index: Int) {
            if (salt != null) {
                block[0] = block[0] xor cyclicWord(salt, saltOffset)
                block[1] = block[1] xor cyclicWord(salt, saltOffset + 4)
                saltOffset = (saltOffset + 8) % salt.size
            }
            encipher(p, s, block, 0)
            target[index] = block[0]
            target[index + 1] = block[1]
        }
        for (i in p.indices step 2) next(p, i)
        for (i in s.indices step 2) next(s, i)
    }

    private fun encipher(p: IntArray, s: IntArray, block: IntArray, offset: Int) {
        var l = block[offset] xor p[0]
        var r = block[offset + 1]
        var i = 0
        while (i <= ROUNDS - 2) {
            r = r xor f(s, l) xor p[++i]
            l = l xor f(s, r) xor p[++i]
        }
        block[offset] = r xor p[ROUNDS + 1]
        block[offset + 1] = l
    }

    private fun f(s: IntArray, x: Int): Int =
        ((s[x ushr 24] + s[0x100 or ((x ushr 16) and 0xff)]) xor s[0x200 or ((x ushr 8) and 0xff)]) + s[0x300 or (x and 0xff)]

    private fun word(bytes: ByteArray, offset: Int): Int =
        (0 until 4).fold(0) { word, i -> (word shl 8) or (bytes[offset + i].toInt() and 0xff) }

    private fun cyclicWord(bytes: ByteArray, offset: Int): Int =
        (0 until 4).fold(0) { word, i -> (word shl 8) or (bytes[(offset + i) % bytes.size].toInt() and 0xff) }

    /** bcrypt's base64 (own alphabet, no padding) of the first [length] bytes. */
    private fun encode(bytes: ByteArray, length: Int): String = buildString {
        var i = 0
        while (i < length) {
            val b1 = bytes[i++].toInt() and 0xff
            append(ALPHABET[b1 ushr 2])
            if (i >= length) {
                append(ALPHABET[(b1 and 0x03) shl 4])
                break
            }
            val b2 = bytes[i++].toInt() and 0xff
            append(ALPHABET[((b1 and 0x03) shl 4) or (b2 ushr 4)])
            if (i >= length) {
                append(ALPHABET[(b2 and 0x0f) shl 2])
                break
            }
            val b3 = bytes[i++].toInt() and 0xff
            append(ALPHABET[((b2 and 0x0f) shl 2) or (b3 ushr 6)])
            append(ALPHABET[b3 and 0x3f])
        }
    }

    private fun decode(text: String, length: Int): ByteArray {
        val bits = text.fold(BigInteger.ZERO) { acc, c -> acc.shiftLeft(6).or(BigInteger.valueOf(ALPHABET.indexOf(c).toLong())) }
        val total = text.length * 6
        return ByteArray(length) { bits.shiftRight(total - 8 * (it + 1)).toInt().toByte() }
    }

    /** The first [count] 32-bit words of the fraction of pi (Machin's formula in fixed point). */
    private fun piWords(count: Int): IntArray {
        val bits = count * 32 + 64
        val one = BigInteger.ONE.shiftLeft(bits)
        fun arctanInverse(x: Long): BigInteger {
            val xSquared = BigInteger.valueOf(x * x)
            var term = one.divide(BigInteger.valueOf(x))
            var sum = term
            var k = 1L
            while (term.signum() != 0) {
                term = term.divide(xSquared)
                val part = term.divide(BigInteger.valueOf(2 * k + 1))
                sum = if (k % 2 == 1L) sum.subtract(part) else sum.add(part)
                k++
            }
            return sum
        }
        val pi = arctanInverse(5).shiftLeft(4).subtract(arctanInverse(239).shiftLeft(2))
        val fraction = pi.subtract(one.multiply(BigInteger.valueOf(3)))
        return IntArray(count) { fraction.shiftRight(bits - 32 * (it + 1)).toInt() }
    }
}
