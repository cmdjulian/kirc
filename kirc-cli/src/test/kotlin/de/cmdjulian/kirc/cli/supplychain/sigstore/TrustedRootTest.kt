package de.cmdjulian.kirc.cli.supplychain.sigstore

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import java.time.Instant

class TrustedRootTest {
    @Test
    fun `the embedded trusted root is the recorded TUF target`() {
        val bytes = TrustedRoot::class.java.getResourceAsStream(TrustedRoot.EMBEDDED_RESOURCE)!!.readAllBytes()

        sha256(bytes).toHexString() shouldBe TrustedRoot.EMBEDDED_SHA256
    }

    @Test
    fun `the embedded trusted root has the public-good logs and authorities`() {
        val root = TrustedRoot.embedded()

        root.transparencyLogs shouldHaveSize 2
        root.certificateAuthorities shouldHaveSize 2
        root.timestampAuthorities shouldHaveSize 1
        val rekor =
            root.transparencyLog("c0d23d6ad406973f9559f3ba2d1ca01f84147d8ffc5b8445c224f98b9591801d".hexToByteArray()).shouldNotBeNull()
        rekor.baseUrl shouldBe "https://rekor.sigstore.dev"
        sha256(rekor.key.encoded).toHexString() shouldBe "c0d23d6ad406973f9559f3ba2d1ca01f84147d8ffc5b8445c224f98b9591801d"
        root.transparencyLogs[1].key.algorithm shouldBe "EdDSA"
        root.transparencyLog(ByteArray(32)).shouldBeNull()
        val (old, current) = root.certificateAuthorities
        old.validFor.end shouldBe Instant.parse("2022-12-31T23:59:59.999Z")
        current.validFor.end.shouldBeNull()
        current.chain shouldHaveSize 2
        current.root.subjectX500Principal shouldBe current.root.issuerX500Principal
        (Instant.parse("2023-06-01T00:00:00Z") in old.validFor) shouldBe false
        (Instant.parse("2023-06-01T00:00:00Z") in current.validFor) shouldBe true
        (Instant.parse("2020-06-01T00:00:00Z") in current.validFor) shouldBe false
    }

    @Test
    fun `parse rejects what is not a trusted root and skips unreadable entries`() {
        shouldThrow<IllegalArgumentException> { TrustedRoot.parse("nope") }.message!! shouldStartWith "invalid trusted root"
        shouldThrow<IllegalArgumentException> { TrustedRoot.parse("""{"mediaType":"application/json"}""") }.message shouldBe
            "not a Sigstore trusted root (mediaType application/json)"
        shouldThrow<IllegalArgumentException> { TrustedRoot.parse("{}") }.message shouldBe "the trusted root has no usable entries"
        shouldThrow<IllegalArgumentException> {
            TrustedRoot.parse("""{"certificateAuthorities":[{"certChain":{"certificates":[{"rawBytes":"AAAA"}]}}]}""")
        }.message shouldBe "the trusted root has no usable entries"
        shouldThrow<IllegalArgumentException> {
            TrustedRoot.parse("""{"tlogs":[{"publicKey":{"rawBytes":"AAAA"},"logId":{"keyId":"AAAA"}}]}""")
        }.message shouldBe "the trusted root has no usable entries"
    }

    @Test
    fun `a bad validity time is rejected`() {
        val log = SyntheticSigstore.Log(SyntheticSigstore.ecKey())

        shouldThrow<IllegalArgumentException> { log.trustedRoot(start = "yesterday") }.message shouldBe
            "invalid time 'yesterday' in the trusted root"
    }
}
