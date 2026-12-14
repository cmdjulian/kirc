package de.cmdjulian.kirc.benchmarks

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Variant A: the planned blocking core. JDK HttpClient (HTTP/1.1) whose executor runs on virtual threads,
 * every blob transferred on its own virtual thread.
 *
 * Every HttpClient performs all socket I/O on a single selector platform thread. With [clients] > 1 (variant D)
 * blob transfers are spread round-robin over several clients, and so over several selector threads.
 */
class JdkTransport(private val registry: URI, clients: Int = 1) : AutoCloseable {
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val clients = List(clients) {
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .executor(executor)
            .build()
    }
    private val next = AtomicInteger()

    private fun nextClient(): HttpClient = clients[Math.floorMod(next.getAndIncrement(), clients.size)]

    /** Blocking pull of all [layers], one virtual thread per layer. */
    fun pullAll(repository: String, layers: List<Layer>) = parallel(layers) { pull(repository, it) }

    /** Blocking push of all [layers], one virtual thread per layer. */
    fun pushAll(repository: String, layers: List<Layer>) = parallel(layers) { push(repository, it) }

    fun pull(repository: String, layer: Layer) {
        val request = HttpRequest.newBuilder(registry.resolve("/v2/$repository/blobs/${layer.digest}")).GET().build()
        val response = nextClient().send(request, BodyHandlers.ofInputStream())
        response.body().use { body ->
            response.expect(200)
            val sha = sha256()
            val buffer = ByteArray(BUFFER_SIZE)
            var total = 0L
            while (true) {
                val n = body.read(buffer)
                if (n < 0) break
                sha.update(buffer, 0, n)
                total += n
            }
            check(total == layer.size) { "expected ${layer.size} bytes, got $total" }
            sha.verify(layer.digest)
        }
    }

    fun push(repository: String, layer: Layer) {
        val client = nextClient()
        val start = client.send(post(registry.resolve("/v2/$repository/blobs/uploads/")), 202)
        val sha = sha256()
        val body = BodyPublishers.fromPublisher(
            BodyPublishers.ofInputStream { HashingInputStream(layer.open(), sha) },
            layer.size,
        )
        val patch = HttpRequest.newBuilder(start.location())
            .header("Content-Type", "application/octet-stream")
            .method("PATCH", body)
            .build()
        val uploaded = client.send(patch, 202)
        sha.verify(layer.digest)
        val put = HttpRequest.newBuilder(uploaded.location().withQuery("digest=${layer.digest}"))
            .PUT(BodyPublishers.noBody())
            .build()
        client.send(put, 201)
    }

    /** Uploads a small blob or manifest in one request; used to set up the test image. */
    fun putSmall(uri: URI, contentType: String, bytes: ByteArray, viaUpload: Boolean, digest: String) {
        if (!viaUpload) {
            val put = HttpRequest.newBuilder(uri).header("Content-Type", contentType)
                .PUT(BodyPublishers.ofByteArray(bytes)).build()
            send(put, 201)
            return
        }
        val start = send(post(uri), 202)
        val put = HttpRequest.newBuilder(start.location().withQuery("digest=$digest"))
            .header("Content-Type", "application/octet-stream")
            .PUT(BodyPublishers.ofByteArray(bytes)).build()
        send(put, 201)
    }

    private fun post(uri: URI) = HttpRequest.newBuilder(uri).POST(BodyPublishers.noBody()).build()

    private fun send(request: HttpRequest, status: Int) = nextClient().send(request, status)

    private fun HttpClient.send(request: HttpRequest, status: Int): HttpResponse<String> =
        send(request, BodyHandlers.ofString()).also { it.expect(status) }

    private fun HttpResponse<*>.expect(status: Int) =
        check(statusCode() == status) { "${request().method()} ${request().uri()}: ${statusCode()} ${body()}" }

    private fun HttpResponse<*>.location(): URI = request().uri().resolve(headers().firstValue("Location").orElseThrow())

    private fun parallel(layers: List<Layer>, action: (Layer) -> Unit) {
        // Each layer on its own virtual thread; close() waits for all of them.
        val futures = Executors.newVirtualThreadPerTaskExecutor().use { threads ->
            layers.map { layer -> threads.submit { action(layer) } }
        }
        futures.forEach { it.get() }
    }

    override fun close() {
        clients.forEach(HttpClient::close)
        executor.close()
    }
}

/**
 * Variant B: the planned coroutine facade over variant A. Each blocking call runs on a virtual-thread dispatcher
 * and stays cancellable through [runInterruptible].
 */
class CoroutineFacade(registry: URI) : AutoCloseable {
    private val blocking = JdkTransport(registry)
    private val virtualThreads = Executors.newVirtualThreadPerTaskExecutor().asCoroutineDispatcher()

    suspend fun pullAll(repository: String, layers: List<Layer>) = parallel(layers) { blocking.pull(repository, it) }

    suspend fun pushAll(repository: String, layers: List<Layer>) = parallel(layers) { blocking.push(repository, it) }

    private suspend fun parallel(layers: List<Layer>, action: (Layer) -> Unit) = coroutineScope {
        layers.map { layer ->
            async { withContext(virtualThreads) { runInterruptible { action(layer) } } }
        }.awaitAll()
        Unit
    }

    /** Blocking entry points used by the benchmark harness, called from a platform thread. */
    @Suppress("InjectDispatcher") // blocking entry point of the harness: there is no caller to inject a dispatcher
    fun pullAllBlocking(repository: String, layers: List<Layer>) = runBlocking(Dispatchers.Default) { pullAll(repository, layers) }

    @Suppress("InjectDispatcher") // blocking entry point of the harness: there is no caller to inject a dispatcher
    fun pushAllBlocking(repository: String, layers: List<Layer>) = runBlocking(Dispatchers.Default) { pushAll(repository, layers) }

    override fun close() {
        virtualThreads.close()
        blocking.close()
    }
}

fun URI.withQuery(query: String): URI = URI(toString() + (if (rawQuery == null) "?" else "&") + query)
