package de.cmdjulian.kirc.transport

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A minimal HTTP proxy that only tunnels `CONNECT` requests, for testing `https` targets behind a proxy. With
 * [requiredAuthorization] it answers 407 to tunnels without that `Proxy-Authorization`.
 */
class ConnectProxy(private val requiredAuthorization: String? = null) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

    /** The request head (request line and headers) of every request. */
    val requests: MutableList<List<String>> = CopyOnWriteArrayList()

    val port: Int get() = server.localPort

    init {
        Thread.ofVirtual().start {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                Thread.ofVirtual().start { handle(socket) }
            }
        }
    }

    private fun handle(client: Socket) = client.use {
        try {
            val head = readHead(client.getInputStream())
            requests += head
            val [method, target] = head.first().split(' ')
            val authorization = head.drop(1).firstOrNull { line -> line.startsWith("Proxy-Authorization:", ignoreCase = true) }
                ?.substringAfter(':')?.trim()
            val out = client.getOutputStream()
            when {
                method != "CONNECT" -> out.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n".encodeToByteArray())

                requiredAuthorization != null && authorization != requiredAuthorization -> out.write(PROXY_AUTH_REQUIRED)

                else -> Socket(target.substringBeforeLast(':'), target.substringAfterLast(':').toInt()).use { upstream ->
                    out.write("HTTP/1.1 200 Connection Established\r\n\r\n".encodeToByteArray())
                    out.flush()
                    val back = Thread.ofVirtual().start { pipe(upstream.getInputStream(), out) }
                    pipe(client.getInputStream(), upstream.getOutputStream())
                    back.join()
                }
            }
            out.flush()
        } catch (_: IOException) {
            // either side went away
        }
    }

    private fun pipe(from: InputStream, to: OutputStream) {
        try {
            from.transferTo(to)
        } catch (_: IOException) {
        }
        try {
            to.close()
        } catch (_: IOException) {
        }
    }

    private fun readHead(input: InputStream): List<String> {
        val bytes = ByteArrayOutputStream()
        var last4 = 0
        while (last4 != 0x0d0a0d0a) {
            val b = input.read()
            if (b < 0) throw IOException("eof in request head")
            bytes.write(b)
            last4 = (last4 shl 8) or b
        }
        return bytes.toString(Charsets.ISO_8859_1).split("\r\n").filter { it.isNotEmpty() }
    }

    override fun close() {
        server.close()
    }
}

private val PROXY_AUTH_REQUIRED =
    "HTTP/1.1 407 Proxy Authentication Required\r\nProxy-Authenticate: Basic realm=\"proxy\"\r\nContent-Length: 0\r\n\r\n"
        .encodeToByteArray()
