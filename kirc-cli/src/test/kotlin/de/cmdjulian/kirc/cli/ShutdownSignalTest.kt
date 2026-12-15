package de.cmdjulian.kirc.cli

import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.condition.DisabledInNativeImage
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Runs the CLI's `main` in its own JVM and stops it with a real signal, as `docker stop`, `timeout` or Ctrl+C do. */
@EnabledOnOs(OS.LINUX, OS.MAC)
@DisabledInNativeImage // starts a JVM with the test classpath
class ShutdownSignalTest {
    @ParameterizedTest(name = "SIG{0} exits {1} with an interrupted JSON error")
    @CsvSource("INT, 130", "TERM, 143")
    fun `a signal during a --json command exits 128 + signal and reports an interrupted error`(
        signal: String,
        expectedStatus: Int,
        @TempDir dir: Path,
    ) {
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val acceptor = Thread.ofVirtual().start {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                Thread.ofVirtual().start { socket.use { serve(it, requested, release) } }
            }
        }
        val stderr = dir.resolve("stderr.txt")
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(
            java,
            "-cp",
            System.getProperty("java.class.path"),
            "de.cmdjulian.kirc.cli.MainKt",
            "--json",
            "copy",
            "127.0.0.1:${server.localPort}/app:latest",
            "oci:${dir.resolve("out")}",
        ).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(stderr.toFile()).start()
        try {
            withClue({ "the CLI never asked for the manifest: ${Files.readString(stderr)}" }) {
                requested.await(1, TimeUnit.MINUTES).shouldBeTrue()
            }
            ProcessBuilder("kill", "-s", signal, process.pid().toString()).inheritIO().start().waitFor() shouldBe 0
            process.waitFor(1, TimeUnit.MINUTES).shouldBeTrue()

            process.exitValue() shouldBe expectedStatus
            val error = CliJson.decodeFromString(CliErrorOutput.serializer(), Files.readString(stderr))
            error.error shouldBe "interrupted"
            error.exitCode shouldBe 130
        } finally {
            process.destroyForcibly()
            release.countDown()
            server.close()
            acceptor.join()
        }
    }

    /**
     * A minimal plain HTTP registry: closes TLS attempts so kirc falls back to `http` for the loopback registry at once,
     * answers the `/v2/` ping and hangs every other request until [release].
     */
    private fun serve(socket: Socket, requested: CountDownLatch, release: CountDownLatch) {
        val input = socket.getInputStream().buffered()
        input.mark(1)
        if (input.read() == TLS_HANDSHAKE) return
        input.reset()
        val reader = input.bufferedReader(Charsets.ISO_8859_1)
        while (true) {
            val requestLine = reader.readLine() ?: return
            do {
                val header = reader.readLine()
            } while (!header.isNullOrEmpty())
            if (requestLine.split(' ').getOrNull(1)?.trimEnd('/') == "/v2") {
                socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".encodeToByteArray())
                socket.getOutputStream().flush()
            } else {
                requested.countDown()
                release.await(1, TimeUnit.MINUTES)
                return
            }
        }
    }

    private companion object {
        const val TLS_HANDSHAKE = 0x16
    }
}
