package de.cmdjulian.kirc.transport

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.nio.channels.UnresolvedAddressException

class NetworkFailureMessageTest {
    private val uri = URI("https://registry.invalid:443/v2/")

    @Test
    fun `an unresolvable host is named instead of a bare ConnectException`() {
        val e = ConnectException().apply { initCause(UnresolvedAddressException()) }
        describeNetworkFailure(uri, e) shouldBe "unknown host registry.invalid"
    }

    @Test
    fun `a refused connection names the endpoint and the reason from the causes`() {
        val e = ConnectException().apply { initCause(ConnectException("Connection refused")) }
        describeNetworkFailure(uri, e) shouldBe "cannot connect to registry.invalid:443: Connection refused"
    }

    @Test
    fun `other failures keep their message or fall back to the exception type`() {
        describeNetworkFailure(uri, IOException("connection reset")) shouldBe "connection reset"
        describeNetworkFailure(URI("http://host/v2/"), ConnectException()) shouldBe "cannot connect to host"
        describeNetworkFailure(uri, IOException()) shouldBe "IOException"
    }
}
