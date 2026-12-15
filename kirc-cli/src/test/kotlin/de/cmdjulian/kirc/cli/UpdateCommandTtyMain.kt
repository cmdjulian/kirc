package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * Runs `kirc update` with its default progress mode against a local fake GitHub API and replaces `kirc.jar` in the
 * directory given as the only argument. [UpdateCommandTtyTest] runs it in a pseudo terminal, so the default sees a real
 * TTY on stdin and stdout.
 */
internal object UpdateCommandTtyMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val target = Path.of(args.single()).resolve("kirc.jar")
        Files.writeString(target, "old")
        val payload = ByteArray(256 * 1024) { (it % 251).toByte() }
        val sha = MessageDigest.getInstance("SHA-256").digest(payload).toHexString()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val release = """
            {"tag_name":"v2.0.0","assets":[
              {"name":"kirc.jar","size":${payload.size},"browser_download_url":"$base/download/kirc.jar"},
              {"name":"kirc.jar.sha256","size":64,"browser_download_url":"$base/download/kirc.jar.sha256"}
            ]}
        """.trimIndent().encodeToByteArray()
        fun serve(path: String, body: ByteArray) = server.createContext(path) { exchange ->
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        serve("/repos/cmdjulian/kirc/releases/latest", release)
        serve("/download/kirc.jar", payload)
        serve("/download/kirc.jar.sha256", "$sha  kirc.jar\n".encodeToByteArray())
        server.start()
        try {
            runBlocking {
                UpdateCommand(
                    githubApiBase = base,
                    currentVersionProvider = { "1.7.0" },
                    targetResolver = { SelfUpdateTarget(isNative = false, assetName = "kirc.jar", targetPath = target) },
                ).parse(emptyList())
            }
        } finally {
            server.stop(0)
        }
    }
}
