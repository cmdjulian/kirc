package de.cmdjulian.kirc.benchmarks

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.prepareGet
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.content.OutgoingContent
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.net.URI
import java.security.MessageDigest

/** Variant C: a coroutine-native client on Ktor CIO, streaming through channels. */
class KtorTransport(private val registry: URI) : AutoCloseable {
    private val client = HttpClient(CIO) {
        expectSuccess = false
        engine {
            requestTimeout = 0 // the 15 s default would abort large blob transfers
        }
    }

    suspend fun pullAll(repository: String, layers: List<Layer>) = parallel(layers) { pull(repository, it) }

    suspend fun pushAll(repository: String, layers: List<Layer>) = parallel(layers) { push(repository, it) }

    suspend fun pull(repository: String, layer: Layer) {
        client.prepareGet(registry.resolve("/v2/$repository/blobs/${layer.digest}").toString()).execute { response ->
            response.expect(200)
            val channel = response.bodyAsChannel()
            val sha = sha256()
            val buffer = ByteArray(BUFFER_SIZE)
            var total = 0L
            while (true) {
                val n = channel.readAvailable(buffer, 0, buffer.size)
                if (n < 0) break
                sha.update(buffer, 0, n)
                total += n
            }
            check(total == layer.size) { "expected ${layer.size} bytes, got $total" }
            sha.verify(layer.digest)
        }
    }

    suspend fun push(repository: String, layer: Layer) {
        val start = client.request(registry.resolve("/v2/$repository/blobs/uploads/").toString()) {
            method = HttpMethod.Post
        }.expect(202)
        val sha = sha256()
        val uploaded = client.request(start.location().toString()) {
            method = HttpMethod.Patch
            setBody(LayerContent(layer, sha))
        }.expect(202)
        sha.verify(layer.digest)
        client.request(uploaded.location().withQuery("digest=${layer.digest}").toString()) {
            method = HttpMethod.Put
        }.expect(201)
    }

    /** Streams generated layer bytes with a known length, hashing them on the way out. */
    private class LayerContent(private val layer: Layer, private val sha: MessageDigest) : OutgoingContent.WriteChannelContent() {
        override val contentLength = layer.size
        override val contentType = ContentType.Application.OctetStream

        override suspend fun writeTo(channel: ByteWriteChannel) {
            layer.open().use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                while (true) {
                    // RandomDataStream generates the bytes in memory and never blocks: switching to Dispatchers.IO would only
                    // add a dispatch to every chunk of the measurement
                    @Suppress("BlockingMethodInNonBlockingContext")
                    val n = input.read(buffer)
                    if (n < 0) break
                    sha.update(buffer, 0, n)
                    channel.writeFully(buffer, 0, n)
                }
            }
        }
    }

    private suspend fun HttpResponse.expect(status: Int): HttpResponse = also {
        check(it.status.value == status) { "${it.call.request.method.value} ${it.call.request.url}: ${it.status} ${it.bodyAsText()}" }
    }

    private fun HttpResponse.location(): URI =
        URI(call.request.url.toString()).resolve(checkNotNull(headers[HttpHeaders.Location]) { "no Location header" })

    private suspend fun parallel(layers: List<Layer>, action: suspend (Layer) -> Unit) = coroutineScope {
        layers.map { layer -> async { action(layer) } }.awaitAll()
        Unit
    }

    /** Blocking entry points used by the benchmark harness, called from a platform thread. */
    @Suppress("InjectDispatcher") // blocking entry point of the harness: there is no caller to inject a dispatcher
    fun pullAllBlocking(repository: String, layers: List<Layer>) = runBlocking(Dispatchers.Default) { pullAll(repository, layers) }

    @Suppress("InjectDispatcher") // blocking entry point of the harness: there is no caller to inject a dispatcher
    fun pushAllBlocking(repository: String, layers: List<Layer>) = runBlocking(Dispatchers.Default) { pushAll(repository, layers) }

    override fun close() = client.close()
}
