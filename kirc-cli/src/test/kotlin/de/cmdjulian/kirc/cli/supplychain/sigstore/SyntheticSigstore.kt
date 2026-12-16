package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.model.Digest
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.RSAPrivateKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/** Keys, signatures and a transparency log made up in the test, for the paths the real fixtures do not take. */
internal object SyntheticSigstore {
    fun ecKey(curve: String = "secp256r1"): KeyPair =
        KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec(curve)) }.generateKeyPair()

    fun rsaKey(): KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    fun ed25519Key(): KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()

    /** A signature of [key] over [data] as a cosign signer makes it. */
    fun sign(key: PrivateKey, data: ByteArray): ByteArray {
        val algorithm = when (key) {
            is ECPrivateKey -> if (key.params.curve.field.fieldSize > 256) "SHA384withECDSA" else "SHA256withECDSA"
            is RSAPrivateKey -> "SHA256withRSA"
            else -> "Ed25519"
        }
        return Signature.getInstance(algorithm).run {
            initSign(key)
            update(data)
            sign()
        }
    }

    /** The PEM of [key]. */
    fun pem(key: PublicKey): String =
        "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder().encodeToString(key.encoded) + "\n-----END PUBLIC KEY-----\n"

    /** cosign's simple signing payload for [digest]. */
    fun simpleSigning(digest: Digest): ByteArray =
        """{"critical":{"identity":{"docker-reference":"example.com/app"},"image":{"docker-manifest-digest":"$digest"},"type":"cosign container image signature"},"optional":null}"""
            .encodeToByteArray()

    /** An in-toto statement about [digest]. */
    fun statement(digest: Digest, predicateType: String = "https://slsa.dev/provenance/v1"): ByteArray =
        """{"_type":"https://in-toto.io/Statement/v1","subject":[{"name":"example.com/app","digest":{"sha256":"${digest.hex}"}}],"predicateType":"$predicateType","predicate":{"builder":{"id":"test"}}}"""
            .encodeToByteArray()

    fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    /** A transparency log with [key]: its trusted root and the entries it makes. */
    class Log(val key: KeyPair, val origin: String = "test.log - 1") {
        val logId: ByteArray = sha256(key.public.encoded)

        /** A trusted root with only this log (and the embedded CAs and TSA). */
        fun trustedRoot(start: String = "2020-01-01T00:00:00Z", end: String? = null): TrustedRoot {
            val endField = end?.let { ""","end":"$it"""" }.orEmpty()
            val window = """{"start":"$start"$endField}"""
            val embedded = String(TrustedRoot::class.java.getResourceAsStream(TrustedRoot.EMBEDDED_RESOURCE)!!.readAllBytes())
            val tlogs =
                """"tlogs":[{"baseUrl":"https://test.log","hashAlgorithm":"SHA2_256",""" +
                    """"publicKey":{"rawBytes":"${base64(key.public.encoded)}",""" +
                    """"keyDetails":"TEST","validFor":$window},"logId":{"keyId":"${base64(logId)}"}}],"""
            return TrustedRoot.parse(embedded.replaceFirst("\"tlogs\": [", "$tlogs\"unusedTlogs\": ["))
        }

        /** An entry for [body] with a SET over [integratedTime] at [logIndex]. */
        fun promise(body: String, logIndex: Long = 42, integratedTime: Long = 1_800_000_000): TlogEntry {
            val unsigned = TlogEntry(logIndex, logId, integratedTime, base64(body.encodeToByteArray()), null, null)
            return TlogEntry(logIndex, logId, integratedTime, unsigned.body, sign(key.private, signedEntryTimestampPayload(unsigned)), null)
        }

        /** An entry for [body] at [index] of a tree of [others] + 1 leaves, with an inclusion proof and signed checkpoint. */
        fun included(body: String, index: Int = 2, others: Int = 4, checkpointSigner: PrivateKey = key.private): TlogEntry {
            val bytes = body.encodeToByteArray()
            val leaves =
                (0 until others).map { hashLeaf("leaf $it".encodeToByteArray()) }.toMutableList().apply { add(index, hashLeaf(bytes)) }
            val root = treeHash(leaves)
            val note = "$origin\n${leaves.size}\n${base64(root)}\n"
            val signature = byteArrayOf(1, 2, 3, 4) + sign(checkpointSigner, note.encodeToByteArray())
            val checkpoint = "$note\n— test.log ${base64(signature)}\n"
            val proof = InclusionProof(index.toLong(), leaves.size.toLong(), root, path(index, leaves), checkpoint)
            return TlogEntry(1000L + index, logId, null, base64(bytes), null, proof)
        }
    }

    /** The RFC 6962 Merkle tree hash of [leaves]. */
    fun treeHash(leaves: List<ByteArray>): ByteArray {
        if (leaves.size == 1) return leaves.single()
        val split = Integer.highestOneBit(leaves.size - 1)
        return sha256(byteArrayOf(1) + treeHash(leaves.subList(0, split)) + treeHash(leaves.subList(split, leaves.size)))
    }

    /** The RFC 6962 audit path of leaf [index]. */
    fun path(index: Int, leaves: List<ByteArray>): List<ByteArray> {
        if (leaves.size == 1) return emptyList()
        val split = Integer.highestOneBit(leaves.size - 1)
        return if (index < split) {
            path(index, leaves.subList(0, split)) + listOf(treeHash(leaves.subList(split, leaves.size)))
        } else {
            path(index - split, leaves.subList(split, leaves.size)) + listOf(treeHash(leaves.subList(0, split)))
        }
    }
}
