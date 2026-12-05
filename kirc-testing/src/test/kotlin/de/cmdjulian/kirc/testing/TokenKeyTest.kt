package de.cmdjulian.kirc.testing

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date

class TokenKeyTest {
    @Test
    fun `certificate is a valid self-signed X_509 certificate of the key`() {
        val key = TokenKey.generate("kirc-testing")
        val certificate =
            CertificateFactory.getInstance("X.509").generateCertificate(key.certificatePem.byteInputStream()) as X509Certificate

        certificate.verify(key.keyPair.public)
        certificate.checkValidity(Date())
        certificate.publicKey shouldBe key.keyPair.public
        certificate.subjectX500Principal.name shouldBe "CN=kirc-testing"
        certificate.issuerX500Principal shouldBe certificate.subjectX500Principal
        certificate.sigAlgName shouldBe "SHA256withRSA"
        key.privateKeyPem.shouldStartWith("-----BEGIN PRIVATE KEY-----\n") shouldEndWith "-----END PRIVATE KEY-----\n"
    }
}
