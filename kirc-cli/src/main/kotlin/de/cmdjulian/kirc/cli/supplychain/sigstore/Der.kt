package de.cmdjulian.kirc.cli.supplychain.sigstore

import java.math.BigInteger
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * One DER element of [bytes]: its identifier octet [tag], its header from [headerStart] and its content from [start] to
 * [end]. Just enough of a DER reader for RFC 3161 timestamps (CMS SignedData), subject public key infos and certificate
 * extensions: single-octet tags and definite lengths only.
 */
internal class Der private constructor(
    private val bytes: ByteArray,
    val tag: Int,
    private val headerStart: Int,
    private val start: Int,
    val end: Int,
) {
    /** The content octets. */
    val content: ByteArray get() = bytes.copyOfRange(start, end)

    /** The whole element: identifier, length and content octets. */
    val encoded: ByteArray get() = bytes.copyOfRange(headerStart, end)

    /** The elements of a constructed element's content. */
    fun children(): List<Der> {
        require(tag and CONSTRUCTED != 0) { "DER element 0x${tag.toString(16)} is not constructed" }
        val children = mutableListOf<Der>()
        var offset = start
        while (offset < end) {
            val child = read(bytes, offset, end)
            children += child
            offset = child.end
        }
        return children
    }

    /** The content of an OBJECT IDENTIFIER in dotted form. */
    fun oid(): String {
        require(tag == OID) { "expected an OBJECT IDENTIFIER, found tag 0x${tag.toString(16)}" }
        require(end > start) { "empty OBJECT IDENTIFIER" }
        val arcs = mutableListOf<BigInteger>()
        var value = BigInteger.ZERO
        for (i in start until end) {
            val octet = bytes[i].toInt() and 0xFF
            value = value.shiftLeft(7).or(BigInteger.valueOf((octet and 0x7F).toLong()))
            if (octet and 0x80 == 0) {
                arcs += value
                value = BigInteger.ZERO
            }
        }
        val first = arcs.first()
        val head = when {
            first < BigInteger.valueOf(40) -> listOf(BigInteger.ZERO, first)
            first < BigInteger.valueOf(80) -> listOf(BigInteger.ONE, first - BigInteger.valueOf(40))
            else -> listOf(BigInteger.TWO, first - BigInteger.valueOf(80))
        }
        return (head + arcs.drop(1)).joinToString(".")
    }

    /** The value of an INTEGER. */
    fun integer(): BigInteger {
        require(tag == INTEGER) { "expected an INTEGER, found tag 0x${tag.toString(16)}" }
        return BigInteger(content)
    }

    /** The instant of a GeneralizedTime (`YYYYMMDDHHMMSS[.fff]Z`). */
    fun generalizedTime(): Instant {
        require(tag == GENERALIZED_TIME) { "expected a GeneralizedTime, found tag 0x${tag.toString(16)}" }
        val text = content.decodeToString()
        require(text.endsWith("Z") && text.length >= 15) { "unsupported GeneralizedTime '$text'" }
        val seconds = LocalDateTime.parse(text.substring(0, 14), GENERALIZED).toInstant(ZoneOffset.UTC)
        val fraction = text.substring(14, text.length - 1)
        if (fraction.isEmpty()) return seconds
        require(fraction.length > 1 && fraction[0] == '.' && fraction.drop(1).all(Char::isDigit)) { "unsupported GeneralizedTime '$text'" }
        val nanos = fraction.drop(1).padEnd(9, '0').take(9).toLong()
        return seconds.plusNanos(nanos)
    }

    /** The text of a string element (UTF8String, PrintableString, IA5String and the like) or of raw octets. */
    fun text(): String = content.decodeToString()

    companion object {
        const val INTEGER: Int = 0x02
        const val OCTET_STRING: Int = 0x04
        const val OID: Int = 0x06
        const val UTF8_STRING: Int = 0x0C
        const val SEQUENCE: Int = 0x30
        const val SET: Int = 0x31
        const val GENERALIZED_TIME: Int = 0x18

        /** `[0]` constructed, context-specific. */
        const val CONTEXT_0: Int = 0xA0

        /** `[1]` constructed, context-specific. */
        const val CONTEXT_1: Int = 0xA1

        private const val CONSTRUCTED = 0x20
        private const val HIGH_TAG = 0x1F
        private const val MAX_LENGTH_OCTETS = 4
        private val GENERALIZED: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")

        /** Parses [bytes] as exactly one DER element. */
        fun parse(bytes: ByteArray): Der {
            val element = read(bytes, 0, bytes.size)
            require(element.end == bytes.size) { "trailing data after the DER element" }
            return element
        }

        private fun read(bytes: ByteArray, offset: Int, limit: Int): Der {
            require(offset + 2 <= limit) { "truncated DER element" }
            val tag = bytes[offset].toInt() and 0xFF
            require(tag and HIGH_TAG != HIGH_TAG) { "multi-octet DER tags are not supported" }
            val first = bytes[offset + 1].toInt() and 0xFF
            var position = offset + 2
            val length: Int = if (first < 0x80) {
                first
            } else {
                val count = first and 0x7F
                require(count in 1..MAX_LENGTH_OCTETS) { "unsupported DER length encoding" }
                require(position + count <= limit) { "truncated DER length" }
                var value = 0L
                repeat(count) { value = (value shl 8) or (bytes[position++].toLong() and 0xFF) }
                require(value <= Int.MAX_VALUE) { "DER element too long" }
                value.toInt()
            }
            require(length >= 0 && position.toLong() + length <= limit) { "truncated DER content" }
            return Der(bytes, tag, offset, position, position + length)
        }
    }
}
