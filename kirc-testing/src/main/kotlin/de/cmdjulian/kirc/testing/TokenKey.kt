package de.cmdjulian.kirc.testing

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64

/**
 * The RSA key a token service signs registry tokens with and a self-signed X.509 certificate of it (the registry's
 * `rootcertbundle`), both PEM encoded. The certificate is a minimal DER structure written by hand, so neither
 * `openssl`/`keytool` nor a crypto library is needed.
 */
internal class TokenKey private constructor(val keyPair: KeyPair, val certificatePem: String, val privateKeyPem: String) {
    companion object {
        fun generate(commonName: String): TokenKey {
            val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val certificate = selfSigned(keyPair, commonName, Instant.now())
            return TokenKey(keyPair, pem("CERTIFICATE", certificate), pem("PRIVATE KEY", keyPair.private.encoded))
        }

        /** A version 1 X.509 certificate of [keyPair]'s public key, issued by and for [commonName], valid for a year. */
        internal fun selfSigned(keyPair: KeyPair, commonName: String, now: Instant): ByteArray {
            val sha256WithRsa =
                sequence(
                    oid(byteArrayOf(0x2a, 0x86.toByte(), 0x48, 0x86.toByte(), 0xf7.toByte(), 0x0d, 0x01, 0x01, 0x0b)),
                    byteArrayOf(0x05, 0x00),
                )
            val name = sequence(set(sequence(oid(byteArrayOf(0x55, 0x04, 0x03)), tlv(0x0c, commonName.encodeToByteArray()))))
            val validity = sequence(utcTime(now.minus(Duration.ofHours(1))), utcTime(now.plus(Duration.ofDays(365))))
            val serial = tlv(0x02, BigInteger.valueOf(now.toEpochMilli()).toByteArray())
            val tbs = sequence(serial, sha256WithRsa, name, validity, name, keyPair.public.encoded)
            val signature = Signature.getInstance("SHA256withRSA").run {
                initSign(keyPair.private)
                update(tbs)
                sign()
            }
            return sequence(tbs, sha256WithRsa, tlv(0x03, byteArrayOf(0) + signature))
        }

        private fun pem(type: String, der: ByteArray): String =
            "-----BEGIN $type-----\n" + Base64.getMimeEncoder(64, "\n".encodeToByteArray()).encodeToString(der) + "\n-----END $type-----\n"

        private fun utcTime(instant: Instant): ByteArray =
            tlv(0x17, DateTimeFormatter.ofPattern("yyMMddHHmmss'Z'").withZone(ZoneOffset.UTC).format(instant).encodeToByteArray())

        private fun oid(encoded: ByteArray) = tlv(0x06, encoded)

        private fun sequence(vararg parts: ByteArray) = tlv(0x30, parts.fold(ByteArray(0)) { all, part -> all + part })

        private fun set(vararg parts: ByteArray) = tlv(0x31, parts.fold(ByteArray(0)) { all, part -> all + part })

        /** A DER type-length-value with definite length. */
        private fun tlv(tag: Int, value: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            if (value.size < 0x80) {
                out.write(value.size)
            } else {
                val length = BigInteger.valueOf(value.size.toLong()).toByteArray().dropWhile { it == 0.toByte() }
                out.write(0x80 or length.size)
                length.forEach { out.write(it.toInt()) }
            }
            out.write(value)
            return out.toByteArray()
        }
    }
}
