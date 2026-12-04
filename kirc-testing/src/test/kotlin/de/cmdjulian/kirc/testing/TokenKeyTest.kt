package de.cmdjulian.kirc.testing

import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.Date
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class TokenKeyTest {
    @Test
    fun `certificate is a valid self-signed X_509 certificate of the key`() {
        val key = TokenKey.generate("kirc-testing")
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(key.certificatePem.byteInputStream()) as X509Certificate

        certificate.verify(key.keyPair.public)
        certificate.checkValidity(Date())
        assertThat(certificate.publicKey).isEqualTo(key.keyPair.public)
        assertThat(certificate.subjectX500Principal.name).isEqualTo("CN=kirc-testing")
        assertThat(certificate.issuerX500Principal).isEqualTo(certificate.subjectX500Principal)
        assertThat(certificate.sigAlgName).isEqualTo("SHA256withRSA")
        assertThat(key.privateKeyPem).startsWith("-----BEGIN PRIVATE KEY-----\n").endsWith("-----END PRIVATE KEY-----\n")
    }
}
