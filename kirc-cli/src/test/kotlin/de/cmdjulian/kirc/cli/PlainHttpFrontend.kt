package de.cmdjulian.kirc.cli

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * A loopback front for a plain-HTTP test server on [upstreamPort]: kirc tries `https://` first for a loopback registry,
 * and a plain server would wait for the request line of the TLS ClientHello until a timeout. The front closes a TLS
 * connection at once (first byte 0x16), so kirc falls back to `http://` right away, and forwards everything else.
 */
internal class PlainHttpFrontend(private val upstreamPort: Int) : AutoCloseable {
    private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

    /** The port to send requests to. */
    val port: Int get() = socket.localPort

    init {
        Thread.startVirtualThread {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                Thread.startVirtualThread { forward(client) }
            }
        }
    }

    private fun forward(client: Socket) {
        client.use { c ->
            val cin = c.getInputStream()
            val first = cin.read()
            if (first < 0 || first == TLS_HANDSHAKE) return
            Socket(InetAddress.getLoopbackAddress(), upstreamPort).use { upstream ->
                val uout = upstream.getOutputStream()
                uout.write(first)
                uout.flush()
                val requests = Thread.startVirtualThread {
                    val _ = runCatching { cin.transferTo(uout) }
                    val _ = runCatching { upstream.shutdownOutput() }
                }
                val _ = runCatching { upstream.getInputStream().transferTo(c.getOutputStream()) }
                val _ = runCatching { c.shutdownOutput() }
                requests.join(1000)
            }
        }
    }

    override fun close() = socket.close()

    private companion object {
        const val TLS_HANDSHAKE = 0x16
    }
}
