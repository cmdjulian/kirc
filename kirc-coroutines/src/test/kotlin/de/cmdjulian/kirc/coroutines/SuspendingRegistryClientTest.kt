package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.InvalidReferenceException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.RecordingTransport
import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.dribble
import de.cmdjulian.kirc.spoolFiles
import de.cmdjulian.kirc.waitUntil
import de.cmdjulian.kirc.archive.Compression
import de.cmdjulian.kirc.client.BlobReader
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ExportOptions
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.image.PullOptions
import de.cmdjulian.kirc.image.TestLayer
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** The coroutine facade against a mock registry: results, threads, cancellation and closing. */
@Timeout(60)
class SuspendingRegistryClientTest {
    private val baseline = TestThreads.platformThreads()
    private val registry = FakeRegistry()
    private val transport = RecordingTransport()
    private val client: SuspendingRegistryClient = registry.client { transport(transport) }.suspending()
    private val images = client.images()
    private val amd64 = Platform("linux", "amd64")

    @AfterEach
    fun close() {
        client.close()
        transport.close()
        registry.close()
        TestThreads.awaitEnded(baseline)
    }

    /** The core ran on virtual threads only: the facade's, or the transfer threads the core started from them. */
    private fun assertCoreRanOnVirtualThreads() {
        assertThat(transport.threads).isNotEmpty()
        assertThat(transport.threads).allSatisfy { thread ->
            assertThat(thread.isVirtual).describedAs("$thread is virtual").isTrue()
            assertThat(thread.name).matches("kirc-coroutines-\\d+|kirc-transfer-\\d+")
        }
    }

    @Test
    fun `calls return what the blocking client returns`(@TempDir dir: Path) = runBlocking {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()

        assertThat(client.manifest(reference).digest).isEqualTo(image.digest)
        assertThat(client.headManifest(reference)!!.digest).isEqualTo(image.digest)
        assertThat(client.headManifest(registry.reference("app:missing"))).isNull()
        assertThat(client.tags(registry.repository("app"))).containsExactly("v1")
        assertThat(client.blob(registry.repository("app"), layer.digest, dir.resolve("layer"))).isEqualTo(layer.size)
        assertThat(Files.readAllBytes(dir.resolve("layer"))).isEqualTo(image.blobs.getValue(layer.digest))
        val output = ByteArrayOutputStream()
        client.blob(registry.repository("app"), layer.digest, output)
        assertThat(output.toByteArray()).isEqualTo(image.blobs.getValue(layer.digest))
        val readerThread = AtomicReference<Thread>()
        val read = client.blob(registry.repository("app"), layer.digest, BlobReader { input ->
            readerThread.set(Thread.currentThread())
            input.readAllBytes()
        })
        assertThat(read).isEqualTo(image.blobs.getValue(layer.digest))
        assertThat(readerThread.get().isVirtual).describedAs("the reader runs on a virtual thread").isTrue()

        assertThat(images.resolve(reference).digest).isEqualTo(image.digest)
        assertThat(images.exists("${registry.registry}/app:v1")).isTrue()
        assertThat(images.manifestDigest(reference)).isEqualTo(image.digest)
        val pulled = images.pull(reference, dir.resolve("layout"))
        assertThat(pulled.digest).isEqualTo(image.digest)
        val pushed = images.push(registry.reference("copy:v1"), ImageSource.ociLayout(dir.resolve("layout")))
        assertThat(pushed.digest).isEqualTo(image.digest)
        assertThat(images.copy(reference, registry.reference("copied:v1")).digest).isEqualTo(image.digest)
        val archive = ByteArrayOutputStream()
        assertThat(images.export(reference, archive).digest).isEqualTo(image.digest)
        assertThat(archive.size()).isGreaterThan(0)
        assertCoreRanOnVirtualThreads()
    }

    @Test
    fun `exceptions are thrown unchanged`() = runBlocking {
        assertThatThrownBy { runBlocking { client.manifest(registry.reference("missing:v1")) } }.isExactlyInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { runBlocking { images.resolve("not a reference") } }.isExactlyInstanceOf(InvalidReferenceException::class.java)
        Unit
    }

    @Test
    fun `the core never runs on a dispatcher thread, whichever dispatcher calls`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..3).map { ImageBuilder.layer("l$it") })
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        val listenerThreads = CopyOnWriteArrayList<Thread>()
        val options = PullOptions.builder().progress(ProgressListener { listenerThreads += Thread.currentThread() }).build()
        runBlocking(Dispatchers.Default) {
            images.resolve(reference)
            withContext(Dispatchers.IO) { images.pull(reference, dir.resolve("io"), options) }
            images.pull(reference, dir.resolve("default"), options)
        }
        runBlocking { images.export(reference, dir.resolve("image.tar")) }

        assertCoreRanOnVirtualThreads()
        assertThat(transport.threads).noneMatch(::isDispatcherThread)
        assertThat(listenerThreads).isNotEmpty().allMatch { it.isVirtual }
    }

    @Test
    fun `100 concurrent resolves`() = runBlocking {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image, "v1")

        val resolved = (1..100).map { async(Dispatchers.Default) { images.resolve(registry.reference("app:v1"), amd64) } }.awaitAll()

        assertThat(resolved.map { it.platform }.toSet()).containsExactly(amd64)
        assertCoreRanOnVirtualThreads()
    }

    @Test
    fun `cancelling a call aborts its HTTP exchange`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image)
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()
        val aborted = CountDownLatch(1)
        registry.blobGet = { _, digest, exchange ->
            if (digest == layer.digest) dribble(exchange, 1L shl 30, aborted)
            digest == layer.digest
        }
        val failure = AtomicReference<Throwable>()
        runBlocking {
            val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try {
                    client.blob(registry.repository("app"), layer.digest, OutputStream.nullOutputStream())
                } catch (e: Throwable) {
                    failure.set(e)
                    throw e
                }
            }
            waitUntil { registry.blobGetsInFlight.get() == 1 }

            withTimeout(10_000) { job.cancelAndJoinQuietly() }
        }
        assertThat(failure.get()).isInstanceOf(CancellationException::class.java)
        assertThat(aborted.await(10, TimeUnit.SECONDS)).describedAs("the registry saw the connection closed").isTrue()
    }

    @Test
    fun `cancelling a pull aborts all transfers, withTimeout too`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..4).map { ImageBuilder.layer("l$it") })
        registry.put("app", image)
        val layers = ImageManifest.parse(image.manifestBytes()).layers.map { it.digest }
        val aborted = CountDownLatch(layers.size)
        registry.blobGet = { _, digest, exchange ->
            if (digest in layers) dribble(exchange, 1L shl 30, aborted)
            digest in layers
        }
        val started = CopyOnWriteArrayList<Digest>()
        val options = PullOptions.builder().parallelism(4).progress(ProgressListener { if (it.kind == ProgressEvent.Kind.STARTED) started += it.descriptor.digest }).build()

        assertThatThrownBy {
            runBlocking {
                withTimeout(2_000) { images.pull(registry.reference("app"), dir, options) }
            }
        }.isInstanceOf(CancellationException::class.java)

        assertThat(started).containsAll(layers)
        assertThat(aborted.await(10, TimeUnit.SECONDS)).describedAs("the registry saw every download aborted").isTrue()
        Files.walk(dir).use { files -> assertThat(files.filter { it.fileName.toString().endsWith(".part") }.toList()).isEmpty() }
    }

    @Test
    fun `cancelling a push aborts its uploads`() {
        // larger than the socket buffers of client and server together, so the upload cannot complete into them
        val layer = ByteArray(32 shl 20)
        val image = ImageBuilder.image(amd64, layers = listOf(TestLayer(layer, Digest.of(layer), MediaTypes.OCI_LAYER_TAR)))
        val receiving = CountDownLatch(1)
        val aborted = CountDownLatch(1)
        registry.upload = { _, exchange ->
            val patch = exchange.requestMethod == "PATCH"
            if (patch) {
                receiving.countDown()
                // reading 32 MiB takes 20 s at this pace: the body only ends earlier if the client aborted it (what
                // the socket buffers hold when it does is read first, a few seconds)
                try {
                    val buffer = ByteArray(32 * 1024)
                    while (exchange.requestBody.read(buffer) >= 0) Thread.sleep(20)
                } catch (_: java.io.IOException) {
                    // the client aborted the upload
                } finally {
                    aborted.countDown()
                    exchange.close()
                }
            }
            patch
        }
        runBlocking {
            val job = launch(Dispatchers.Default) { images.push(registry.reference("app:v1"), image.source()) }
            assertThat(withContext(Dispatchers.IO) { receiving.await(10, TimeUnit.SECONDS) }).describedAs("the upload started").isTrue()
            withTimeout(10_000) { job.cancelAndJoinQuietly() }
            assertThat(job.isCancelled).isTrue()
        }
        assertThat(aborted.await(15, TimeUnit.SECONDS)).describedAs("the registry saw the upload aborted").isTrue()
        assertThat(registry.manifest("app", "v1")).isNull()
    }

    @Test
    fun `tag and catalog pages as flows, fetched on demand`() {
        TestServer.http().use { server ->
            server.handler = { exchange ->
                val last = exchange.requestURI.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("last=") }?.substringAfter('=')
                val (items, next) = when (last) {
                    null -> listOf("a", "b") to "b"
                    "b" -> listOf("c", "d") to "d"
                    else -> listOf("e") to null
                }
                val field = if (exchange.requestURI.rawPath.endsWith("_catalog")) "repositories" else "tags"
                val link = next?.let { arrayOf("Link" to "<${exchange.requestURI.rawPath}?n=2&last=$it>; rel=\"next\"") } ?: emptyArray()
                exchange.json(200, """{"$field":[${items.joinToString { "\"$it\"" }}]}""", *link)
            }
            val hosts = de.cmdjulian.kirc.transport.RegistryHosts.builder().endpoint(server.authority, server.base).build()
            RegistryClient.builder().registryHosts(hosts).build().suspending().use { own ->
                val repository = RepositoryRef(Registry(server.authority), de.cmdjulian.kirc.model.Repository("a/b"))
                runBlocking {
                    assertThat(own.tagPages(repository, 2).toList().map { it.items }).containsExactly(listOf("a", "b"), listOf("c", "d"), listOf("e"))
                    assertThat(own.catalogPages(Registry(server.authority), 2).toList().flatMap { it.items }).containsExactly("a", "b", "c", "d", "e")
                    server.requests.clear()
                    assertThat(own.tagPages(repository, 2).first().items).containsExactly("a", "b")
                    assertThat(server.requests.filter { it.path.endsWith("/tags/list") }).hasSize(1)
                }
            }
        }
    }

    @Test
    fun `archives - open, metadata, verify and push suspend`(@TempDir dir: Path) = runBlocking {
        val spooled = spoolFiles()
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val file = dir.resolve("app.tar.gz")
        images.export(registry.reference("app:v1"), file, ExportOptions.builder().compression(Compression.GZIP).build())

        SuspendingImageArchive.open(file).use { archive ->
            assertThat(archive.compression).isEqualTo(Compression.GZIP)
            assertThat(archive.repoTags()).containsExactly("${registry.registry}/app:v1")
            assertThat(archive.metadata().manifest.digest).isEqualTo(image.digest)
            assertThat(archive.metadata(archive.image(), amd64).platform).isEqualTo(amd64)
            archive.verify()
            val config = ImageManifest.parse(image.manifestBytes()).config.digest
            assertThat(archive.blob(config, BlobReader { it.readAllBytes() })).isEqualTo(image.blobs.getValue(config))
            assertThat(images.push(registry.reference("imported:v1"), archive.source()).digest).isEqualTo(image.digest)
        }
        Files.newInputStream(file).use { input ->
            SuspendingImageArchive.open(input).use { archive -> assertThat(archive.metadata().manifest.digest).isEqualTo(image.digest) }
        }
        assertThat(spoolFiles()).describedAs("spooled archives are deleted").isSubsetOf(spooled)
    }

    @Test
    fun `a closed facade closes the client and rejects calls with IllegalStateException`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        // a client with a transport of its own: closing the facade closes it
        val own = registry.client().suspending()
        runBlocking { own.manifest(reference) }

        own.close()

        assertThatThrownBy { runBlocking { own.manifest(reference) } }.isExactlyInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { runBlocking { own.images().resolve(reference) } }.isExactlyInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { own.blocking.manifest(reference) }.describedAs("the blocking client is closed").hasMessageContaining("closed")
        // not a cancellation: a launched coroutine fails with it instead of ending quietly
        val failure = AtomicReference<Throwable>()
        runBlocking {
            launch(CoroutineExceptionHandler { _, e -> failure.set(e) } + SupervisorJob()) { own.manifest(reference) }.join()
        }
        assertThat(failure.get()).isExactlyInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `cancelling an export aborts it and leaves no file`(@TempDir dir: Path) {
        // a layer that takes minutes at the registry's pace, with its true size (the archive entry is written with it)
        val bytes = ByteArray(8 shl 20).also { java.util.Random(1).nextBytes(it) }
        val image = ImageBuilder.image(amd64, layers = listOf(TestLayer(bytes, Digest.of(bytes), MediaTypes.OCI_LAYER_TAR)))
        registry.put("app", image, "v1")
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()
        val aborted = CountDownLatch(1)
        // the layer's GET, not just any blob GET: cancelled while the config is fetched, the layer would never be
        // requested, and so never aborted (seen with a slow CPU)
        val layerRequested = CountDownLatch(1)
        registry.blobGet = { _, digest, exchange ->
            if (digest == layer.digest) {
                layerRequested.countDown()
                dribble(exchange, layer.size, aborted)
            }
            digest == layer.digest
        }
        val target = dir.resolve("app.tar.gz")
        runBlocking {
            val job = launch(Dispatchers.Default) {
                images.export(registry.reference("app:v1"), target, ExportOptions.builder().compression(Compression.GZIP).build())
            }
            assertThat(withContext(Dispatchers.IO) { layerRequested.await(10, TimeUnit.SECONDS) }).describedAs("the layer download started").isTrue()
            withTimeout(10_000) { job.cancelAndJoinQuietly() }
            assertThat(job.isCancelled).isTrue()
        }
        assertThat(aborted.await(10, TimeUnit.SECONDS)).describedAs("the registry saw the download aborted").isTrue()
        transport.awaitThreadsEnded()
        assertThat(target).doesNotExist()
        Files.list(dir).use { files -> assertThat(files.toList()).describedAs("no partial archive").isEmpty() }
    }

    @Test
    fun `cancelling the opening of an archive deletes its spool file and closes it`() {
        val spooled = spoolFiles()
        val reading = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        // an archive stream that delivers 1 MiB and then hangs
        val input = object : java.io.InputStream() {
            private var sent = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent < 1 shl 20) {
                    val n = minOf(len, (1 shl 20) - sent)
                    java.util.Arrays.fill(b, off, off + n, 0)
                    sent += n
                    return n
                }
                reading.countDown()
                try {
                    Thread.sleep(60_000)
                } catch (e: InterruptedException) {
                    interrupted.countDown()
                    throw java.io.InterruptedIOException("interrupted")
                }
                return -1
            }
        }
        runBlocking {
            val job = launch(Dispatchers.Default) { SuspendingImageArchive.open(input).close() }
            assertThat(withContext(Dispatchers.IO) { reading.await(10, TimeUnit.SECONDS) }).describedAs("spooling started").isTrue()
            assertThat(spoolFiles() - spooled).describedAs("the spool file").isNotEmpty()
            withTimeout(10_000) { job.cancelAndJoinQuietly() }
            assertThat(job.isCancelled).isTrue()
        }
        assertThat(interrupted.await(10, TimeUnit.SECONDS)).describedAs("the spooling was interrupted").isTrue()
        assertThat(spoolFiles()).describedAs("spool files left").isSubsetOf(spooled)
    }

    private suspend fun kotlinx.coroutines.Job.cancelAndJoinQuietly() {
        cancel()
        join()
    }
}

/** Names of the threads the dispatchers of kotlinx.coroutines use; the core must never run there. */
private fun isDispatcherThread(thread: Thread): Boolean = thread.name.startsWith("DefaultDispatcher-worker")
