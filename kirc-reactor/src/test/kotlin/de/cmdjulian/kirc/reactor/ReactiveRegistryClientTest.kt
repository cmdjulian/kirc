package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.InvalidReferenceException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.RecordingTransport
import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.dribble
import de.cmdjulian.kirc.spoolFiles
import de.cmdjulian.kirc.tempFileDirectory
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
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import de.cmdjulian.kirc.client.Page
import org.reactivestreams.Subscription
import reactor.core.publisher.BaseSubscriber
import reactor.core.publisher.Flux
import reactor.core.publisher.Hooks
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference

/** The Reactor facade against a mock registry: results, threads, disposal and closing. */
@Timeout(60)
class ReactiveRegistryClientTest {
    private val baseline = TestThreads.platformThreads()
    private val registry = FakeRegistry()
    private val transport = RecordingTransport()
    private val client: ReactiveRegistryClient = registry.client { transport(transport) }.reactive()
    private val images = client.images()
    private val amd64 = Platform("linux", "amd64")

    /** Errors Reactor dropped (signalled after a subscriber was gone); a disposed call must not cause any. */
    private val dropped = CopyOnWriteArrayList<Throwable>()

    init {
        Hooks.onErrorDropped { dropped += it }
    }

    @AfterEach
    fun close() {
        Hooks.resetOnErrorDropped()
        client.close()
        transport.close()
        registry.close()
        TestThreads.awaitEnded(baseline)
        assertThat(dropped).describedAs("dropped errors").isEmpty()
    }

    private fun assertCoreRanOnVirtualThreads() {
        assertThat(transport.threads).isNotEmpty()
        assertThat(transport.threads).allSatisfy { thread ->
            assertThat(thread.isVirtual).describedAs("$thread is virtual").isTrue()
            assertThat(thread.name).matches("kirc-reactor-\\d+|kirc-transfer-\\d+")
        }
    }

    @Test
    fun `calls return what the blocking client returns, lazily`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()

        val manifest = client.manifest(reference)
        assertThat(transport.threads).describedAs("nothing happens before subscribing").isEmpty()
        assertThat(manifest.block()!!.digest).isEqualTo(image.digest)
        val exchanges = transport.threads.size
        assertThat(manifest.block()!!.digest).describedAs("every subscription calls again").isEqualTo(image.digest)
        assertThat(transport.threads).hasSize(exchanges + 1)

        assertThat(client.headManifest(reference).block()!!.digest).isEqualTo(image.digest)
        assertThat(client.headManifest(registry.reference("app:missing")).blockOptional()).isEmpty()
        assertThat(client.tags(registry.repository("app")).block()).containsExactly("v1")
        assertThat(client.blob(registry.repository("app"), layer.digest, dir.resolve("layer")).block()).isEqualTo(layer.size)
        val output = ByteArrayOutputStream()
        client.blob(registry.repository("app"), layer.digest, output).block()
        assertThat(output.toByteArray()).isEqualTo(image.blobs.getValue(layer.digest))
        val readerThread = AtomicReference<Thread>()
        val read = client.blob(registry.repository("app"), layer.digest, BlobReader { input ->
            readerThread.set(Thread.currentThread())
            input.readAllBytes()
        }).block()
        assertThat(read).isEqualTo(image.blobs.getValue(layer.digest))
        assertThat(readerThread.get().isVirtual).isTrue()

        assertThat(images.resolve(reference).block()!!.digest).isEqualTo(image.digest)
        assertThat(images.exists("${registry.registry}/app:v1").block()).isTrue()
        assertThat(images.pull(reference, dir.resolve("layout")).block()!!.digest).isEqualTo(image.digest)
        assertThat(images.push(registry.reference("copy:v1"), ImageSource.ociLayout(dir.resolve("layout"))).block()!!.digest).isEqualTo(image.digest)
        assertThat(images.copy(reference, registry.reference("copied:v1")).block()!!.digest).isEqualTo(image.digest)
        val archive = ByteArrayOutputStream()
        assertThat(images.export(reference, archive).block()!!.digest).isEqualTo(image.digest)
        assertThat(archive.size()).isGreaterThan(0)
        assertCoreRanOnVirtualThreads()
    }

    @Test
    fun `errors are signalled unchanged`() {
        assertThatThrownBy { client.manifest(registry.reference("missing:v1")).block() }.isExactlyInstanceOf(NotFoundException::class.java)
        assertThatThrownBy { images.resolve("not a reference").block() }.isExactlyInstanceOf(InvalidReferenceException::class.java)
    }

    @Test
    fun `the core never runs on a Reactor scheduler thread, whichever one subscribes`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..3).map { ImageBuilder.layer("l$it") })
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        val listenerThreads = CopyOnWriteArrayList<Thread>()
        val options = PullOptions.builder().progress(ProgressListener { listenerThreads += Thread.currentThread() }).build()

        Mono.defer { images.pull(reference, dir.resolve("parallel"), options) }.subscribeOn(Schedulers.parallel()).block()
        Mono.defer { images.pull(reference, dir.resolve("elastic"), options) }.subscribeOn(Schedulers.boundedElastic()).block()
        Mono.just(reference).publishOn(Schedulers.single()).flatMap { images.resolve(it) }.block()
        images.export(reference, dir.resolve("image.tar")).block()

        assertCoreRanOnVirtualThreads()
        assertThat(transport.threads).noneMatch(::isReactorThread)
        assertThat(listenerThreads).isNotEmpty().allMatch { it.isVirtual }
    }

    @Test
    fun `100 concurrent resolves`() {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image, "v1")

        val resolved = Flux.range(1, 100).flatMap({ images.resolve(registry.reference("app:v1"), amd64) }, 100).collectList().block()!!

        assertThat(resolved).hasSize(100)
        assertThat(resolved.map { it.platform }.toSet()).containsExactly(amd64)
        assertCoreRanOnVirtualThreads()
    }

    @Test
    fun `disposing a call aborts its HTTP exchange`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image)
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()
        val aborted = CountDownLatch(1)
        registry.blobGet = { _, digest, exchange ->
            if (digest == layer.digest) dribble(exchange, 1L shl 30, aborted)
            digest == layer.digest
        }
        val signals = CopyOnWriteArrayList<String>()

        val subscription = client.blob(registry.repository("app"), layer.digest, OutputStream.nullOutputStream())
            .subscribe({ signals += "next" }, { signals += "error $it" }, { signals += "complete" })
        waitUntil { registry.blobGetsInFlight.get() == 1 }
        subscription.dispose()

        assertThat(aborted.await(10, TimeUnit.SECONDS)).describedAs("the registry saw the connection closed").isTrue()
        transport.awaitThreadsEnded()
        assertThat(signals).describedAs("nothing is signalled after dispose").isEmpty()
    }

    @Test
    fun `a timeout disposes a pull, which aborts all transfers`(@TempDir dir: Path) {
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

        assertThatThrownBy { images.pull(registry.reference("app"), dir, options).timeout(Duration.ofSeconds(2)).block() }
            .hasCauseInstanceOf(TimeoutException::class.java)

        assertThat(started).containsAll(layers)
        assertThat(aborted.await(10, TimeUnit.SECONDS)).describedAs("the registry saw every download aborted").isTrue()
        transport.awaitThreadsEnded()
        Files.walk(dir).use { files -> assertThat(files.filter { it.fileName.toString().endsWith(".part") }.toList()).isEmpty() }
    }

    @Test
    fun `disposing a push aborts its uploads`() {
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
                } catch (_: IOException) {
                    // the client aborted the upload
                } finally {
                    aborted.countDown()
                    exchange.close()
                }
            }
            patch
        }

        val subscription = images.push(registry.reference("app:v1"), image.source()).subscribe()
        assertThat(receiving.await(10, TimeUnit.SECONDS)).describedAs("the upload started").isTrue()
        subscription.dispose()

        assertThat(aborted.await(15, TimeUnit.SECONDS)).describedAs("the registry saw the upload aborted").isTrue()
        transport.awaitThreadsEnded()
        assertThat(registry.manifest("app", "v1")).isNull()
    }

    @Test
    fun `tag and catalog pages as Flux, fetched on demand`() {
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
            val hosts = RegistryHosts.builder().endpoint(server.authority, server.base).build()
            RegistryClient.builder().registryHosts(hosts).build().reactive().use { own ->
                val repository = RepositoryRef(Registry(server.authority), Repository("a/b"))
                assertThat(own.tagPages(repository, 2).map { it.items }.collectList().block()).containsExactly(listOf("a", "b"), listOf("c", "d"), listOf("e"))
                assertThat(own.catalogPages(Registry(server.authority), 2).flatMapIterable { it.items }.collectList().block()).containsExactly("a", "b", "c", "d", "e")
                server.requests.clear()
                assertThat(own.tagPages(repository, 2).blockFirst()!!.items).containsExactly("a", "b")
                assertThat(server.requests.filter { it.path.endsWith("/tags/list") }).hasSize(1)

                // a subscriber that requests one page at a time gets them one fetch each, none ahead
                server.requests.clear()
                val received = CopyOnWriteArrayList<List<String>>()
                val subscriber = object : BaseSubscriber<Page>() {
                    override fun hookOnSubscribe(subscription: Subscription) = request(1)

                    override fun hookOnNext(value: Page) {
                        received += value.items
                    }
                }
                own.tagPages(repository, 2).subscribe(subscriber)
                waitUntil { received.size == 1 }
                Thread.sleep(300)
                assertThat(server.requests.filter { it.path.endsWith("/tags/list") }).describedAs("fetches for one requested page").hasSize(1)
                subscriber.request(1)
                waitUntil { received.size == 2 }
                Thread.sleep(300)
                assertThat(server.requests.filter { it.path.endsWith("/tags/list") }).describedAs("fetches for two requested pages").hasSize(2)
                subscriber.request(5)
                waitUntil { received.size == 3 }
                assertThat(received).containsExactly(listOf("a", "b"), listOf("c", "d"), listOf("e"))
                subscriber.dispose()
            }
        }
    }

    @Test
    fun `archives - open, metadata, verify and push as Monos`(@TempDir dir: Path) {
        val spooled = spoolFiles()
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val file = dir.resolve("app.tar.zst")
        images.export(registry.reference("app:v1"), file, ExportOptions.builder().compression(Compression.ZSTD).build()).block()

        val opened = ReactiveImageArchive.open(file)
        ReactiveImageArchive.open(file).block()!!.use { archive ->
            assertThat(archive.compression).isEqualTo(Compression.ZSTD)
            assertThat(archive.repoTags()).containsExactly("${registry.registry}/app:v1")
            assertThat(archive.metadata().block()!!.manifest.digest).isEqualTo(image.digest)
            assertThat(archive.metadata(archive.image(), amd64).block()!!.platform).isEqualTo(amd64)
            archive.verify().block()
            val config = ImageManifest.parse(image.manifestBytes()).config.digest
            assertThat(archive.blob(config, BlobReader { it.readAllBytes() }).block()).isEqualTo(image.blobs.getValue(config))
            assertThat(images.push(registry.reference("imported:v1"), archive.source()).block()!!.digest).isEqualTo(image.digest)
        }
        // with Reactor's resource handling: closed when the pipeline ends
        val digest = Mono.usingWhen(opened, { archive -> archive.metadata().map { it.manifest.digest } }, { archive -> Mono.fromRunnable<Void>(archive::close) }).block()
        assertThat(digest).isEqualTo(image.digest)
        Files.newInputStream(file).use { input ->
            ReactiveImageArchive.open(input).block()!!.use { archive -> assertThat(archive.metadata().block()!!.manifest.digest).isEqualTo(image.digest) }
        }
        assertThat(spoolFiles()).describedAs("spooled archives are deleted").isSubsetOf(spooled)
    }

    @Test
    fun `closing an archive on its own thread, as Mono_usingWhen does, leaves the thread usable`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val file = dir.resolve("app.tar")
        images.export(registry.reference("app:v1"), file).block()
        val written = dir.resolve("written")

        // the cleanup runs on the archive's thread, which emitted the result; what follows runs there too
        val result = Mono.usingWhen(ReactiveImageArchive.open(file), { it.metadata() }, { archive -> Mono.fromRunnable<Void>(archive::close) })
            .map { metadata ->
                FileChannel.open(written, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { it.write(ByteBuffer.wrap(metadata.manifest.digest.toString().toByteArray())) }
                Thread.currentThread()
            }
            .block()!!
        assertThat(result.isVirtual).isTrue()
        assertThat(Files.readString(written)).isEqualTo(image.digest.toString())

        // the same on the error path of open: the fallback runs on the thread whose scheduler was just closed
        val notAnArchive = Files.writeString(dir.resolve("not-an-archive.tar"), "no tar")
        val fallback = ReactiveImageArchive.open(notAnArchive)
            .map { "opened" }
            .onErrorResume { Mono.fromCallable { FileChannel.open(written, StandardOpenOption.WRITE).use { it.write(ByteBuffer.wrap(byteArrayOf(1))) }; "fallback" } }
            .block()
        assertThat(fallback).isEqualTo("fallback")
    }

    @Test
    fun `disposing an export aborts it and leaves no file`(@TempDir dir: Path) {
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

        val subscription = images.export(registry.reference("app:v1"), target, ExportOptions.builder().compression(Compression.GZIP).build()).subscribe()
        assertThat(layerRequested.await(10, TimeUnit.SECONDS)).describedAs("the layer download started").isTrue()
        subscription.dispose()

        assertThat(aborted.await(10, TimeUnit.SECONDS)).describedAs("the registry saw the download aborted").isTrue()
        transport.awaitThreadsEnded()
        assertThat(target).doesNotExist()
        Files.list(dir).use { files -> assertThat(files.toList()).describedAs("no partial archive").isEmpty() }
    }

    @Test
    fun `disposing the opening of an archive deletes its spool file`() {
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
        val signals = CopyOnWriteArrayList<String>()

        val subscription = ReactiveImageArchive.open(input).subscribe({ signals += "next"; it.close() }, { signals += "error $it" })
        assertThat(reading.await(10, TimeUnit.SECONDS)).describedAs("spooling started").isTrue()
        assertThat(spoolFiles() - spooled).describedAs("the spool file in $tempFileDirectory").isNotEmpty()
        subscription.dispose()

        assertThat(interrupted.await(10, TimeUnit.SECONDS)).describedAs("the spooling was interrupted").isTrue()
        waitUntil { spoolFiles().all { it in spooled } }
        assertThat(signals).describedAs("nothing is signalled after dispose").isEmpty()
    }

    @Test
    fun `a closed facade closes the client and rejects calls with IllegalStateException`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        // a client with a transport of its own: closing the facade closes it
        val own = registry.client().reactive()
        own.manifest(reference).block()

        own.close()

        assertThatThrownBy { own.manifest(reference).block() }.isExactlyInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { own.images().resolve(reference).block() }.isExactlyInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy { own.blocking.manifest(reference) }.describedAs("the blocking client is closed").hasMessageContaining("closed")
    }
}

/** Threads of Reactor's own schedulers (parallel, boundedElastic, single); the core must never run there. */
private fun isReactorThread(thread: Thread): Boolean = listOf("parallel-", "boundedElastic-", "single-").any { thread.name.startsWith(it) }
