package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.RecordingTransport
import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.dribble
import de.cmdjulian.kirc.exportSpoolDirs
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.TestLayer
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.RelativeReference
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.spoolFiles
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import de.cmdjulian.kirc.trickle
import de.cmdjulian.kirc.waitUntil
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.assertions.withClue
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.paths.shouldNotExist
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeTypeOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Arrays
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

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

    /** The core ran on virtual threads only: the facade's, or the transfer and exchange threads the core started from them. */
    private fun assertCoreRanOnVirtualThreads() {
        transport.threads.shouldNotBeEmpty()
        transport.threads.forAll { thread ->
            withClue("$thread is virtual") { thread.isVirtual.shouldBeTrue() }
            // with assertions on, kotlinx.coroutines' debug mode appends " @coroutine#N" to the name while a coroutine
            // runs on the thread, and the name may still carry it when it is read here
            thread.name shouldMatch "(kirc-coroutines-\\d+|kirc-transfer-\\d+|kirc-exchange)( @coroutine#\\d+)?"
        }
    }

    @Test
    suspend fun `calls return what the blocking client returns`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        (val layerDigest = digest, val layerSize = size) = ImageManifest.parse(image.manifestBytes()).layers.single()

        client.manifest(reference).digest shouldBe image.digest
        client.headManifest(reference)!!.digest shouldBe image.digest
        client.headManifest(registry.reference("app:missing")).shouldBeNull()
        client.tags(registry.repository("app")).shouldContainExactly("v1")
        client.blob(registry.repository("app"), layerDigest, dir.resolve("layer")) shouldBe layerSize
        withContext(Dispatchers.IO) { Files.readAllBytes(dir.resolve("layer")) } shouldBe image.blobs.getValue(layerDigest)
        val output = ByteArrayOutputStream()
        client.blob(registry.repository("app"), layerDigest, output)
        output.toByteArray() shouldBe image.blobs.getValue(layerDigest)
        val readerThread = AtomicReference<Thread>()
        val read = client.blob(registry.repository("app"), layerDigest) { input ->
            readerThread.set(Thread.currentThread())
            input.readAllBytes()
        }
        read shouldBe image.blobs.getValue(layerDigest)
        withClue("the reader runs on a virtual thread") { readerThread.get().isVirtual.shouldBeTrue() }

        images.resolve(reference).digest shouldBe image.digest
        images.exists(registry.reference("app:v1")).shouldBeTrue()
        images.manifestDigest(reference) shouldBe image.digest
        val pulled = images.pull(reference, dir.resolve("layout"))
        pulled.digest shouldBe image.digest
        val pushed = images.push(registry.reference("copy:v1"), ImageSource.ociLayout(dir.resolve("layout")))
        pushed.digest shouldBe image.digest
        images.copy(reference, registry.reference("copied:v1")).digest shouldBe image.digest
        val archive = ByteArrayOutputStream()
        images.export(reference, archive).digest shouldBe image.digest
        archive.size() shouldBeGreaterThan 0
        assertCoreRanOnVirtualThreads()
    }

    @Test
    suspend fun `exceptions are thrown unchanged`() {
        shouldThrowExactly<NotFoundException> { client.manifest(registry.reference("missing:v1")) }
    }

    @Test
    suspend fun `the core never runs on a dispatcher thread, whichever dispatcher calls`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..3).map { ImageBuilder.layer("l$it") })
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        val listenerThreads = CopyOnWriteArrayList<Thread>()
        withContext(Dispatchers.Default) {
            images.resolve(reference)
            withContext(Dispatchers.IO) { images.pull(reference, dir.resolve("io")) { listenerThreads += Thread.currentThread() } }
            images.pull(reference, dir.resolve("default")) { listenerThreads += Thread.currentThread() }
        }
        // and from the test's own event loop (the test thread)
        images.export(reference, dir.resolve("image.tar"))

        assertCoreRanOnVirtualThreads()
        transport.threads.filter(::isDispatcherThread).shouldBeEmpty()
        withClue("the progress lambda runs in the caller's context") {
            listenerThreads.shouldNotBeEmpty().forAll { isDispatcherThread(it).shouldBeTrue() }
        }
    }

    @Test
    suspend fun `100 concurrent resolves`() {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image, "v1")

        val resolved = coroutineScope {
            (1..100).map { async(Dispatchers.Default) { images.resolve(registry.reference("app:v1"), amd64) } }.awaitAll()
        }

        resolved.map { it.platform }.toSet().shouldContainExactly(amd64)
        assertCoreRanOnVirtualThreads()
    }

    @Test
    suspend fun `cancelling a call aborts its HTTP exchange`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image)
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()
        val aborted = CountDownLatch(1)
        registry.blobGet = { _, digest, exchange ->
            if (digest == layer.digest) trickle(exchange, aborted)
            digest == layer.digest
        }
        val failure = AtomicReference<Throwable>()
        coroutineScope {
            val job = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try {
                    client.blob(registry.repository("app"), layer.digest, OutputStream.nullOutputStream())
                } catch (e: Throwable) {
                    failure.set(e)
                    throw e
                }
            }
            waitUntil { registry.blobGetsInFlight.get() == 1 }

            withTimeout(10.seconds) { job.cancelAndJoinQuietly() }
        }
        failure.get().shouldBeInstanceOf<CancellationException>()
        withClue("the registry saw the connection closed") {
            withContext(Dispatchers.IO) { aborted.await(10, TimeUnit.SECONDS) }.shouldBeTrue()
        }
    }

    @Test
    suspend fun `cancelling a pull aborts all transfers, withTimeout too`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..4).map { ImageBuilder.layer("l$it") })
        registry.put("app", image)
        val layers = ImageManifest.parse(image.manifestBytes()).layers.map { it.digest }
        val aborted = CountDownLatch(layers.size)
        registry.blobGet = { _, digest, exchange ->
            if (digest in layers) trickle(exchange, aborted)
            digest in layers
        }
        val started = CopyOnWriteArrayList<Digest>()

        shouldThrow<CancellationException> {
            withTimeout(2.seconds) {
                images.pull(registry.reference("app"), dir, parallelism = 4) {
                    if (it.kind == ProgressEvent.Kind.STARTED) started += it.descriptor.digest
                }
            }
        }

        started shouldContainAll layers
        withClue("the registry saw every download aborted") {
            withContext(Dispatchers.IO) { aborted.await(10, TimeUnit.SECONDS) }.shouldBeTrue()
        }
        withContext(Dispatchers.IO) {
            Files.walk(dir).use { files -> files.filter { it.fileName.toString().endsWith(".part") }.toList() }
        }.shouldBeEmpty()
    }

    @Test
    suspend fun `cancelling a push aborts its uploads`() {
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
                    // the registry's handler thread, not a coroutine (the test function around it is suspend)
                    @Suppress("SleepInsteadOfDelay")
                    while (exchange.requestBody.read(buffer) >= 0) Thread.sleep(20)
                } catch (_: IOException) {
                    // the client aborted the upload
                } finally {
                    aborted.countDown()
                    exchange.close()
                }
            }
            patch
        }
        coroutineScope {
            val job = launch(Dispatchers.Default) { images.push(registry.reference("app:v1"), image.source()) }
            withClue("the upload started") { withContext(Dispatchers.IO) { receiving.await(10, TimeUnit.SECONDS) }.shouldBeTrue() }
            withTimeout(10.seconds) { job.cancelAndJoinQuietly() }
            job.isCancelled.shouldBeTrue()
        }
        withClue("the registry saw the upload aborted") {
            withContext(Dispatchers.IO) { aborted.await(15, TimeUnit.SECONDS) }.shouldBeTrue()
        }
        registry.manifest("app", "v1").shouldBeNull()
    }

    @Test
    suspend fun `tag and catalog pages as flows, fetched on demand`() {
        TestServer.http().use { server ->
            server.handler = { exchange ->
                val last = exchange.requestURI.rawQuery.orEmpty().split('&').firstOrNull { it.startsWith("last=") }?.substringAfter('=')
                val [items, next] = when (last) {
                    null -> listOf("a", "b") to "b"
                    "b" -> listOf("c", "d") to "d"
                    else -> listOf("e") to null
                }
                val field = if (exchange.requestURI.rawPath.endsWith("_catalog")) "repositories" else "tags"
                val link = next?.let { arrayOf("Link" to "<${exchange.requestURI.rawPath}?n=2&last=$it>; rel=\"next\"") }.orEmpty()
                exchange.json(200, """{"$field":[${items.joinToString { "\"$it\"" }}]}""", *link)
            }
            val hosts = RegistryHosts.builder().endpoint(server.authority, server.base).build()
            RegistryClient.builder().registryHosts(hosts).build().suspending().use { own ->
                val repository = RepositoryRef(Registry(server.authority), Repository("a/b"))
                own.tagPages(repository, 2).toList().map { it.items }.shouldContainExactly(
                    listOf("a", "b"),
                    listOf("c", "d"),
                    listOf("e"),
                )
                own.catalogPages(Registry(server.authority), 2).toList().flatMap { it.items }.shouldContainExactly(
                    "a",
                    "b",
                    "c",
                    "d",
                    "e",
                )
                server.requests.clear()
                own.tagPages(repository, 2).first().items.shouldContainExactly("a", "b")
                server.requests.filter { it.path.endsWith("/tags/list") } shouldHaveSize 1
            }
        }
    }

    @Test
    suspend fun `archives - open, metadata, verify and push suspend`(@TempDir dir: Path) {
        val spooled = spoolFiles()
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val file = dir.resolve("app.tar.gz")
        images.export(registry.reference("app:v1"), file, compression = Compression.GZIP)

        SuspendingImageArchive.open(file).use { archive ->
            archive.compression shouldBe Compression.GZIP
            archive.repoTags().shouldContainExactly("${registry.registry}/app:v1")
            archive.metadata().manifest.digest shouldBe image.digest
            archive.metadata(archive.image(), amd64).platform shouldBe amd64
            archive.verify()
            val config = ImageManifest.parse(image.manifestBytes()).config.digest
            archive.blob(config) { it.readAllBytes() } shouldBe image.blobs.getValue(config)
            images.push(registry.reference("imported:v1"), archive.source()).digest shouldBe image.digest
        }
        withContext(Dispatchers.IO) { Files.newInputStream(file) }.use { input ->
            SuspendingImageArchive.open(input).use { archive -> archive.metadata().manifest.digest shouldBe image.digest }
        }
        // closing a facade archive deletes its spool file on a virtual thread, without waiting
        withClue("spooled archives are deleted") { waitUntil { (spoolFiles() - spooled).isEmpty() } }
    }

    @Test
    suspend fun `a closed facade closes the client and rejects calls with IllegalStateException`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        // a client with a transport of its own: closing the facade closes it
        val own = registry.client().suspending()
        own.manifest(reference)

        own.close()

        shouldThrowExactly<IllegalStateException> { own.manifest(reference) }
        shouldThrowExactly<IllegalStateException> { own.images().resolve(reference) }
        withClue("the blocking client is closed") { shouldThrowAny { own.blocking.manifest(reference) }.message shouldContain "closed" }
        // not a cancellation: a launched coroutine fails with it instead of ending quietly
        val failure = AtomicReference<Throwable>()
        supervisorScope { launch(CoroutineExceptionHandler { _, e -> failure.set(e) }) { own.manifest(reference) } }
        failure.get().shouldBeTypeOf<IllegalStateException>()
    }

    @Test
    suspend fun `cancelling an export aborts it and leaves no file`(@TempDir dir: Path) {
        // a layer that takes minutes at the registry's pace, with its true size (the archive entry is written with it)
        val bytes = ByteArray(8 shl 20).also { Random(1).nextBytes(it) }
        val image = ImageBuilder.image(amd64, layers = listOf(TestLayer(bytes, Digest.of(bytes), MediaTypes.OCI_LAYER_TAR)))
        registry.put("app", image, "v1")
        (val layerDigest = digest, val layerSize = size) = ImageManifest.parse(image.manifestBytes()).layers.single()
        val aborted = CountDownLatch(1)
        // the layer's GET, not just any blob GET: cancelled while the config is fetched, the layer would never be
        // requested, and so never aborted (seen with a slow CPU)
        val layerRequested = CountDownLatch(1)
        registry.blobGet = { _, digest, exchange ->
            if (digest == layerDigest) {
                layerRequested.countDown()
                dribble(exchange, layerSize, aborted)
            }
            digest == layerDigest
        }
        val target = dir.resolve("app.tar.gz")
        coroutineScope {
            val job = launch(Dispatchers.Default) {
                images.export(registry.reference("app:v1"), target, compression = Compression.GZIP)
            }
            withClue("the layer download started") {
                withContext(Dispatchers.IO) { layerRequested.await(10, TimeUnit.SECONDS) }.shouldBeTrue()
            }
            withTimeout(10.seconds) { job.cancelAndJoinQuietly() }
            job.isCancelled.shouldBeTrue()
        }
        withClue("the registry saw the download aborted") {
            withContext(Dispatchers.IO) { aborted.await(10, TimeUnit.SECONDS) }.shouldBeTrue()
        }
        transport.awaitThreadsEnded()
        target.shouldNotExist()
        withClue("no partial archive") { withContext(Dispatchers.IO) { Files.list(dir).use { it.toList() } }.shouldBeEmpty() }
    }

    @Test
    suspend fun `cancelling a parallel export aborts all downloads and deletes spool files`(@TempDir dir: Path) {
        val spooledBefore = exportSpoolDirs()
        val layers = (1..3).map { i ->
            // layers that take minutes at the registry's pace: smaller ones are fully sent within the test's
            // timeouts and fail on their own (digest mismatch), so the test would pass even without any abort
            val bytes = ByteArray(8 shl 20).also { Random(i.toLong()).nextBytes(it) }
            TestLayer(bytes, Digest.of(bytes), MediaTypes.OCI_LAYER_TAR)
        }
        val image = ImageBuilder.image(amd64, layers = layers)
        registry.put("app", image, "v1")
        val layerDigests = layers.map { it.descriptor.digest }.toSet()
        val allStarted = CountDownLatch(3)
        val aborted = CountDownLatch(3)
        registry.blobGet = { _, digest, exchange ->
            if (digest in layerDigests) {
                allStarted.countDown()
                dribble(exchange, 8L shl 20, aborted)
            }
            digest in layerDigests
        }
        val target = dir.resolve("app.tar")
        coroutineScope {
            val job = launch(Dispatchers.Default) {
                images.export(registry.reference("app:v1"), target, parallelism = 3)
            }
            withClue("all three downloads started") {
                withContext(Dispatchers.IO) { allStarted.await(10, TimeUnit.SECONDS) }.shouldBeTrue()
            }
            withTimeout(10.seconds) { job.cancelAndJoinQuietly() }
            job.isCancelled.shouldBeTrue()
        }
        withClue("all downloads aborted") {
            withContext(Dispatchers.IO) { aborted.await(10, TimeUnit.SECONDS) }.shouldBeTrue()
        }
        transport.awaitThreadsEnded()
        target.shouldNotExist()
        exportSpoolDirs() shouldBe spooledBefore
    }

    @Test
    suspend fun `cancelling the opening of an archive deletes its spool file and closes it`() {
        val spooled = spoolFiles()
        val reading = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        // an archive stream that delivers 1 MiB and then hangs
        val input = object : InputStream() {
            private var sent = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent < 1 shl 20) {
                    val n = minOf(len, (1 shl 20) - sent)
                    Arrays.fill(b, off, off + n, 0)
                    sent += n
                    return n
                }
                reading.countDown()
                try {
                    Thread.sleep(60_000)
                } catch (_: InterruptedException) {
                    interrupted.countDown()
                    throw InterruptedIOException("interrupted")
                }
                return -1
            }
        }
        coroutineScope {
            val job = launch(Dispatchers.Default) { SuspendingImageArchive.open(input).close() }
            withClue("spooling started") { withContext(Dispatchers.IO) { reading.await(10, TimeUnit.SECONDS) }.shouldBeTrue() }
            withClue("the spool file") { (spoolFiles() - spooled).shouldNotBeEmpty() }
            withTimeout(10.seconds) { job.cancelAndJoinQuietly() }
            job.isCancelled.shouldBeTrue()
        }
        withClue("the spooling was interrupted") { withContext(Dispatchers.IO) { interrupted.await(10, TimeUnit.SECONDS) }.shouldBeTrue() }
        withClue("spool files left") { (spoolFiles() - spooled).shouldBeEmpty() }
    }

    @Test
    suspend fun `the configuration DSL and the named options of every transfer`(@TempDir dir: Path) {
        // with this machine's platform, which the transfers without platforms select (darwin/arm64 on a Mac)
        val image = ImageBuilder.multiPlatformWithHost(attestations = false)
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        val dsl = SuspendingRegistryClient {
            hosts { endpoint(registry.registry.value, registry.server.base) }
            maxAttempts = 1
            transfers { maxParallel = 6 }
        }
        dsl.use { own ->
            own.verifyCredentials(registry.registry)
            own.maxParallelTransfers shouldBe 6
            val ops = own.images()
            val events = CopyOnWriteArrayList<ProgressEvent>()
            ops.pull(reference, dir.resolve("all"), platforms = PlatformFilter.all(), parallelism = 2).manifests shouldHaveSize
                image.manifests.size
            ops.pull(reference, ImageSink.ociLayout(dir.resolve("sink"))) { events += it }
            ops.push(registry.reference("pushed:v1"), dir.resolve("all"), mountFrom = registry.repository("app")) { events += it }
            events.map { it.kind } shouldContainAll listOf(ProgressEvent.Kind.COMPLETED, ProgressEvent.Kind.MOUNTED)
            ops.push(registry.reference("source:v1"), image.source(), platforms = PlatformFilter.all()).digest shouldBe image.digest
            ops.copy(reference, registry.reference("copied:v1"), mount = false, referrers = true).digest shouldBe image.digest
            ops.copy(reference, registry.reference("copied2:v1"), destinationClient = own.blocking).digest shouldBe image.digest
            ops.export(listOf(reference), dir.resolve("a.tar.zst"), compression = Compression.ZSTD) shouldHaveSize 1
            ops.export(reference, dir.resolve("b.tar"), format = ArchiveFormat.OCI, platforms = PlatformFilter.all())
            ops.export(listOf(reference), ByteArrayOutputStream()) { events += it } shouldHaveSize 1
            SuspendingImageArchive.open(dir.resolve("a.tar.zst"), maxEntries = 1_000, verifyDiffIds = true).use {
                it.compression shouldBe Compression.ZSTD
            }
            SuspendingImageArchive.open(dir.resolve("b.tar")).use { it.format shouldBe ArchiveFormat.OCI }
            shouldThrow<CorruptArchiveException> { SuspendingImageArchive.open(dir.resolve("b.tar"), maxEntries = 1) }
            // the archive was exported for all platforms, without its layout (a.tar.zst) this machine's only
            ops.push(dir.resolve("b.tar"), layerCompression = Compression.GZIP).reference shouldBe reference
            // local-to-local copy and export
            SuspendingImageOperations.copy(
                image.source(),
                dir.resolve("local-copy"),
                reference,
                platforms = PlatformFilter.all(),
            ).digest shouldBe image.digest
            SuspendingImageOperations.copy(
                image.source(),
                ImageSink.ociLayout(dir.resolve("local-sink")),
                reference,
                platforms = PlatformFilter.all(),
            ).digest shouldBe image.digest
            SuspendingImageOperations.export(
                image.source(),
                reference,
                dir.resolve("local.tar"),
                platforms = PlatformFilter.all(),
            ).digest shouldBe image.digest
            val streamOut = ByteArrayOutputStream()
            SuspendingImageOperations.export(
                image.source(),
                reference,
                streamOut,
                platforms = PlatformFilter.all(),
            ).digest shouldBe image.digest
            streamOut.size() shouldBe dir.resolve("local.tar").toFile().length().toInt()
        }
        // closing the facade closed the DSL's client
        shouldThrowAny { dsl.blocking.manifest(reference) }.message shouldContain "closed"
    }

    @Test
    suspend fun `suspending docker daemon works over a Unix domain socket`() {
        val ref = de.cmdjulian.kirc.model.ImageReference.parse("alpine:3.21")
        val tarBytes = ByteArrayOutputStream().also { out ->
            SuspendingImageOperations.export(ImageBuilder.image(amd64).source(), ref, out, format = ArchiveFormat.DOCKER_25)
        }.toByteArray()
        val sockDir = java.nio.file.Files.createTempDirectory(Path.of("/tmp"), "kirc-sock-")
        val socketPath = sockDir.resolve("docker.sock")
        val server = java.net.UnixDomainSocketAddress.of(socketPath).let { addr ->
            java.nio.channels.ServerSocketChannel.open(java.net.StandardProtocolFamily.UNIX).apply { bind(addr) }
        }
        val thread = Thread.ofPlatform().daemon().start {
            try {
                while (true) {
                    server.accept().use { ch ->
                        val input = java.nio.channels.Channels.newInputStream(ch).bufferedReader()
                        val req = input.readLine() ?: return@use
                        var chunked = false
                        while (true) {
                            val h = input.readLine() ?: break
                            if (h.isEmpty()) break
                            if (h.equals("Transfer-Encoding: chunked", ignoreCase = true)) chunked = true
                        }
                        if (chunked) {
                            while (true) {
                                val size = (input.readLine() ?: break).trim().toInt(16)
                                if (size == 0) {
                                    input.readLine()
                                    break
                                }
                                repeat(size) { input.read() }
                                input.readLine()
                            }
                        }
                        val out = java.nio.channels.Channels.newOutputStream(ch)
                        when {
                            req.startsWith("GET /images/alpine%3A3.21/json") ->
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".encodeToByteArray())

                            req.startsWith("GET /images/alpine%3A3.21/get") -> {
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: ${tarBytes.size}\r\n\r\n".encodeToByteArray())
                                out.write(tarBytes)
                            }

                            req.startsWith("POST /images/load") ->
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".encodeToByteArray())

                            req.startsWith("DELETE /images/alpine%3A3.21") ->
                                out.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n[]".encodeToByteArray())

                            else ->
                                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".encodeToByteArray())
                        }
                        out.flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            val image = ImageBuilder.image(amd64)
            registry.put("app", image, "v1")
            SuspendingDockerDaemon.connect(socketPath).use { daemon ->
                daemon.exists(ref).shouldBeTrue()
                daemon.source(ref).use { src ->
                    src.root().size shouldBe src.manifest(src.root()).size.toLong()
                }
                daemon.load(client, registry.reference("app:v1"))
                daemon.load(image.source(), ref)
                daemon.load(ByteArrayInputStream(byteArrayOf(1, 2)))
                daemon.remove(ref, force = true)
            }
        } finally {
            server.close()
            thread.interrupt()
            sockDir.toFile().deleteRecursively()
        }
    }

    @Test
    suspend fun `suspending docker daemon connects over tcp`() {
        // a platform thread with timeouts: a stalled mock server fails fast instead of hanging the test
        val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress()).apply { soTimeout = 10_000 }
        val port = server.localPort
        val thread = Thread.ofPlatform().daemon().start {
            try {
                server.accept().use { sock ->
                    sock.soTimeout = 10_000
                    val input = sock.inputStream.bufferedReader()
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    sock.outputStream.apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\n{}".encodeToByteArray())
                        flush()
                    }
                }
            } catch (_: Throwable) {
                // server closed
            }
        }
        try {
            SuspendingDockerDaemon.connect("tcp://127.0.0.1:$port").use { daemon ->
                daemon.exists(ImageReference.parse("alpine:3.21")).shouldBeTrue()
            }
        } finally {
            server.close()
            thread.interrupt()
        }
    }

    @Test
    suspend fun `suspending export supports savedAs with ImageReference and RelativeReference`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("src", image, "v1")
        val src = registry.reference("src:v1")

        val relFile = dir.resolve("rel.tar")
        client.images().export(src, relFile, savedAs = RelativeReference.parse("env/app:latest"))
        ImageArchive.open(relFile).use { it.repoTags() shouldBe listOf("env/app:latest") }

        val imgFile = dir.resolve("img.tar")
        client.images().export(src, imgFile, savedAs = ImageReference.parse("ghcr.io/org/app:2.0"))
        ImageArchive.open(imgFile).use { it.repoTags() shouldBe listOf("ghcr.io/org/app:2.0") }

        val relOut = ByteArrayOutputStream()
        client.images().export(src, relOut, savedAs = RelativeReference.parse("env/stream:1"))
        ImageArchive.open(ByteArrayInputStream(relOut.toByteArray())).use {
            it.repoTags() shouldBe listOf("env/stream:1")
        }

        val imgOut = ByteArrayOutputStream()
        client.images().export(src, imgOut, savedAs = ImageReference.parse("docker.io/library/stream:2"))
        ImageArchive.open(ByteArrayInputStream(imgOut.toByteArray())).use {
            it.repoTags() shouldBe listOf("stream:2")
        }
    }

    private suspend fun Job.cancelAndJoinQuietly() {
        cancel()
        join()
    }
}

/** Names of the threads the dispatchers of kotlinx.coroutines use; the core must never run there. */
private fun isDispatcherThread(thread: Thread): Boolean = thread.name.startsWith("DefaultDispatcher-worker")
