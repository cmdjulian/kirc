package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.model.ImageReference
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

/**
 * V15: a plain `tcp://` docker host whose name does not resolve is a [NetworkException] ("the daemon cannot be
 * reached"), not the raw `UnresolvedAddressException` (an IllegalArgumentException) of `SocketChannel.connect`.
 */
@Timeout(60)
class DockerDaemonUnresolvedHostTest {
    @Test
    fun `a tcp docker host that does not resolve fails with NetworkException`() {
        // .invalid never resolves (RFC 2606)
        DockerDaemon.connect("tcp://nonexistent.invalid:2375").use { daemon ->
            val error = shouldThrow<NetworkException> { daemon.exists(ImageReference.parse("alpine:3.21")) }
            error.message shouldContain "tcp://nonexistent.invalid:2375"
        }
    }
}
