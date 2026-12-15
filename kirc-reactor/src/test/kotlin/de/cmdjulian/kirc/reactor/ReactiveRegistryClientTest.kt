package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.RecordingTransport
import de.cmdjulian.kirc.TestThreads
import de.cmdjulian.kirc.client.Page
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.dribble
import de.cmdjulian.kirc.exportSpoolDirs
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.FakeRegistry
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.TestLayer
import de.cmdjulian.kirc.image.TransferOption
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.Repository
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.spoolFiles
import de.cmdjulian.kirc.tempFileDirectory
import de.cmdjulian.kirc.transport.RegistryHosts
import de.cmdjulian.kirc.transport.TestServer
import de.cmdjulian.kirc.transport.json
import de.cmdjulian.kirc.trickle
import de.cmdjulian.kirc.waitUntil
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
import io.kotest.matchers.optional.shouldBeEmpty
import io.kotest.matchers.paths.shouldNotExist
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.throwable.shouldHaveCauseInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.reactivestreams.Subscription
import reactor.core.publisher.BaseSubscriber
import reactor.core.publisher.Flux
import reactor.core.publisher.Hooks
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.Arrays
import java.util.Random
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
        withClue("dropped errors") { dropped.shouldBeEmpty() }
    }

    private fun assertCoreRanOnVirtualThreads() {
        transport.threads.shouldNotBeEmpty()
        transport.threads.forAll { thread ->
            withClue("$thread is virtual") { thread.isVirtual.shouldBeTrue() }
            thread.name shouldMatch "kirc-reactor-\\d+|kirc-transfer-\\d+|kirc-exchange"
        }
    }

    @Test
    fun `calls return what the blocking client returns, lazily`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        (val layerDigest = digest, val layerSize = size) = ImageManifest.parse(image.manifestBytes()).layers.single()

        val manifest = client.manifest(reference)
        withClue("nothing happens before subscribing") { transport.threads.shouldBeEmpty() }
        manifest.block()!!.digest shouldBe image.digest
        val exchanges = transport.threads.size
        withClue("every subscription calls again") { manifest.block()!!.digest shouldBe image.digest }
        transport.threads shouldHaveSize exchanges + 1

        client.headManifest(reference).block()!!.digest shouldBe image.digest
        client.headManifest(registry.reference("app:missing")).blockOptional().shouldBeEmpty()
        client.tags(registry.repository("app")).block().shouldContainExactly("v1")
        client.blob(registry.repository("app"), layerDigest, dir.resolve("layer")).block() shouldBe layerSize
        val output = ByteArrayOutputStream()
        client.blob(registry.repository("app"), layerDigest, output).block()
        output.toByteArray() shouldBe image.blobs.getValue(layerDigest)
        val readerThread = AtomicReference<Thread>()
        val read = client.blob(registry.repository("app"), layerDigest) { input ->
            readerThread.set(Thread.currentThread())
            input.readAllBytes()
        }.block()
        read shouldBe image.blobs.getValue(layerDigest)
        readerThread.get().isVirtual.shouldBeTrue()

        images.resolve(reference).block()!!.digest shouldBe image.digest
        images.exists(registry.reference("app:v1")).block().shouldBeTrue()
        images.pull(reference, dir.resolve("layout")).block()!!.digest shouldBe image.digest
        images.push(registry.reference("copy:v1"), ImageSource.ociLayout(dir.resolve("layout"))).block()!!.digest shouldBe image.digest
        images.copy(reference, registry.reference("copied:v1")).block()!!.digest shouldBe image.digest
        val archive = ByteArrayOutputStream()
        images.export(reference, archive).block()!!.digest shouldBe image.digest
        archive.size() shouldBeGreaterThan 0
        assertCoreRanOnVirtualThreads()
    }

    @Test
    fun `errors are signalled unchanged`() {
        shouldThrowExactly<NotFoundException> { client.manifest(registry.reference("missing:v1")).block() }
    }

    @Test
    fun `the core never runs on a Reactor scheduler thread, whichever one subscribes`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..3).map { ImageBuilder.layer("l$it") })
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        val listenerThreads = CopyOnWriteArrayList<Thread>()
        val options = TransferOption.progress { listenerThreads += Thread.currentThread() }

        Mono.defer { images.pull(reference, dir.resolve("parallel"), options) }.subscribeOn(Schedulers.parallel()).block()
        Mono.defer { images.pull(reference, dir.resolve("elastic"), options) }.subscribeOn(Schedulers.boundedElastic()).block()
        Mono.just(reference).publishOn(Schedulers.single()).flatMap { images.resolve(it) }.block()
        images.export(reference, dir.resolve("image.tar")).block()

        assertCoreRanOnVirtualThreads()
        transport.threads.filter(::isReactorThread).shouldBeEmpty()
        listenerThreads.shouldNotBeEmpty().forAll { it.isVirtual.shouldBeTrue() }
    }

    @Test
    fun `100 concurrent resolves`() {
        val image = ImageBuilder.multiPlatform()
        registry.put("app", image, "v1")

        val resolved = Flux.range(1, 100).flatMap({ images.resolve(registry.reference("app:v1"), amd64) }, 100).collectList().block()!!

        resolved shouldHaveSize 100
        resolved.map { it.platform }.toSet().shouldContainExactly(amd64)
        assertCoreRanOnVirtualThreads()
    }

    @Test
    fun `disposing a call aborts its HTTP exchange`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image)
        val layer = ImageManifest.parse(image.manifestBytes()).layers.single()
        val aborted = CountDownLatch(1)
        registry.blobGet = { _, digest, exchange ->
            if (digest == layer.digest) trickle(exchange, aborted)
            digest == layer.digest
        }
        val signals = CopyOnWriteArrayList<String>()

        val subscription = client.blob(registry.repository("app"), layer.digest, OutputStream.nullOutputStream())
            .subscribe({ signals += "next" }, { signals += "error $it" }, { signals += "complete" })
        waitUntil { registry.blobGetsInFlight.get() == 1 }
        subscription.dispose()

        withClue("the registry saw the connection closed") { aborted.await(10, TimeUnit.SECONDS).shouldBeTrue() }
        transport.awaitThreadsEnded()
        withClue("nothing is signalled after dispose") { signals.shouldBeEmpty() }
    }

    @Test
    fun `a timeout disposes a pull, which aborts all transfers`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64, layers = (1..4).map { ImageBuilder.layer("l$it") })
        registry.put("app", image)
        val layers = ImageManifest.parse(image.manifestBytes()).layers.map { it.digest }
        val aborted = CountDownLatch(layers.size)
        registry.blobGet = { _, digest, exchange ->
            if (digest in layers) trickle(exchange, aborted)
            digest in layers
        }
        val started = CopyOnWriteArrayList<Digest>()
        val progress = TransferOption.progress { if (it.kind == ProgressEvent.Kind.STARTED) started += it.descriptor.digest }

        shouldThrowAny {
            images.pull(registry.reference("app"), dir, TransferOption.parallelism(4), progress).timeout(Duration.ofSeconds(2)).block()
        }.shouldHaveCauseInstanceOf<TimeoutException>()

        started shouldContainAll layers
        withClue("the registry saw every download aborted") { aborted.await(10, TimeUnit.SECONDS).shouldBeTrue() }
        transport.awaitThreadsEnded()
        leftovers(dir, Int.MAX_VALUE) { it.fileName.toString().endsWith(".part") }.shouldBeEmpty()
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
        withClue("the upload started") { receiving.await(10, TimeUnit.SECONDS).shouldBeTrue() }
        subscription.dispose()

        withClue("the registry saw the upload aborted") { aborted.await(15, TimeUnit.SECONDS).shouldBeTrue() }
        transport.awaitThreadsEnded()
        registry.manifest("app", "v1").shouldBeNull()
    }

    @Test
    fun `tag and catalog pages as Flux, fetched on demand`() {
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
            RegistryClient.builder().registryHosts(hosts).build().reactive().use { own ->
                val repository = RepositoryRef(Registry(server.authority), Repository("a/b"))
                own.tagPages(repository, 2).map { it.items }.collectList().block().shouldContainExactly(
                    listOf("a", "b"),
                    listOf("c", "d"),
                    listOf("e"),
                )
                own.catalogPages(Registry(server.authority), 2).flatMapIterable {
                    it.items
                }.collectList().block().shouldContainExactly("a", "b", "c", "d", "e")
                server.requests.clear()
                own.tagPages(repository, 2).blockFirst()!!.items.shouldContainExactly("a", "b")
                server.requests.filter { it.path.endsWith("/tags/list") } shouldHaveSize 1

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
                withClue("fetches for one requested page") { server.requests.filter { it.path.endsWith("/tags/list") } shouldHaveSize 1 }
                subscriber.request(1)
                waitUntil { received.size == 2 }
                Thread.sleep(300)
                withClue("fetches for two requested pages") { server.requests.filter { it.path.endsWith("/tags/list") } shouldHaveSize 2 }
                subscriber.request(5)
                waitUntil { received.size == 3 }
                received.shouldContainExactly(listOf("a", "b"), listOf("c", "d"), listOf("e"))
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
        images.export(registry.reference("app:v1"), file, Compression.ZSTD).block()

        val opened = ReactiveImageArchive.open(file)
        ReactiveImageArchive.open(file).block()!!.use { archive ->
            archive.compression shouldBe Compression.ZSTD
            archive.repoTags().shouldContainExactly("${registry.registry}/app:v1")
            archive.metadata().block()!!.manifest.digest shouldBe image.digest
            archive.metadata(archive.image(), amd64).block()!!.platform shouldBe amd64
            archive.verify().block()
            val config = ImageManifest.parse(image.manifestBytes()).config.digest
            archive.blob(config) { it.readAllBytes() }.block() shouldBe image.blobs.getValue(config)
            images.push(registry.reference("imported:v1"), archive.source()).block()!!.digest shouldBe image.digest
        }
        // with Reactor's resource handling: closed when the pipeline ends
        val digest =
            Mono.usingWhen(
                opened,
                { archive -> archive.metadata().map { it.manifest.digest } },
                { archive -> Mono.fromRunnable<Void>(archive::close) },
            ).block()
        digest shouldBe image.digest
        Files.newInputStream(file).use { input ->
            ReactiveImageArchive.open(input).block()!!.use { archive -> archive.metadata().block()!!.manifest.digest shouldBe image.digest }
        }
        // closing a facade archive deletes its spool file on a virtual thread, without waiting
        withClue("spooled archives are deleted") { waitUntil { (spoolFiles() - spooled).isEmpty() } }
    }

    @Test
    fun `closing an archive on its own thread, as Mono_usingWhen does, leaves the thread usable`(@TempDir dir: Path) {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val file = dir.resolve("app.tar")
        images.export(registry.reference("app:v1"), file).block()
        val written = dir.resolve("written")

        // the cleanup runs on the archive's thread, which emitted the result; what follows runs there too
        val result = Mono.usingWhen(
            ReactiveImageArchive.open(file),
            { it.metadata() },
            { archive -> Mono.fromRunnable<Void>(archive::close) },
        )
            .map { metadata ->
                FileChannel.open(written, StandardOpenOption.CREATE, StandardOpenOption.WRITE).use {
                    it.write(ByteBuffer.wrap(metadata.manifest.digest.toString().toByteArray()))
                }
                Thread.currentThread()
            }
            .block()!!
        result.isVirtual.shouldBeTrue()
        Files.readString(written) shouldBe image.digest.toString()

        // the same on the error path of open: the fallback runs on the thread whose scheduler was just closed
        val notAnArchive = Files.writeString(dir.resolve("not-an-archive.tar"), "no tar")
        val fallback = ReactiveImageArchive.open(notAnArchive)
            .map { "opened" }
            .onErrorResume {
                Mono.fromCallable {
                    FileChannel.open(written, StandardOpenOption.WRITE).use { it.write(ByteBuffer.wrap(byteArrayOf(1))) }
                    "fallback"
                }
            }
            .block()
        fallback shouldBe "fallback"
    }

    @Test
    fun `fast-failing open does not interrupt its onErrorResume fallback`(@TempDir dir: Path) {
        val notAnArchive = Files.writeString(dir.resolve("not-an-archive.tar"), "no tar")
        val target = Files.createFile(dir.resolve("written"))
        repeat(200) {
            val fallback = ReactiveImageArchive.open(notAnArchive)
                .map { "opened" }
                .onErrorResume {
                    Mono.fromCallable {
                        FileChannel.open(target, StandardOpenOption.WRITE).use { it.write(ByteBuffer.wrap(byteArrayOf(1))) }
                        "fallback"
                    }
                }
                .block()
            fallback shouldBe "fallback"
        }
    }

    @Test
    fun `disposing an export aborts it and leaves no file`(@TempDir dir: Path) {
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

        val subscription = images.export(registry.reference("app:v1"), target, Compression.GZIP).subscribe()
        withClue("the layer download started") { layerRequested.await(10, TimeUnit.SECONDS).shouldBeTrue() }
        subscription.dispose()

        withClue("the registry saw the download aborted") { aborted.await(10, TimeUnit.SECONDS).shouldBeTrue() }
        transport.awaitThreadsEnded()
        withClue("no partial archive") { leftovers(dir, 1) { true }.shouldBeEmpty() }
        target.shouldNotExist()
    }

    @Test
    fun `disposing a parallel export aborts all downloads and deletes spool files`(@TempDir dir: Path) {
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
        val subscription = images.export(registry.reference("app:v1"), target, TransferOption.parallelism(3)).subscribe()
        withClue("all three downloads started") { allStarted.await(10, TimeUnit.SECONDS).shouldBeTrue() }
        subscription.dispose()

        withClue("all downloads aborted") { aborted.await(10, TimeUnit.SECONDS).shouldBeTrue() }
        transport.awaitThreadsEnded()
        target.shouldNotExist()
        waitUntil { exportSpoolDirs().all { it in spooledBefore } }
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
        val signals = CopyOnWriteArrayList<String>()

        val subscription = ReactiveImageArchive.open(input).subscribe({
            signals += "next"
            it.close()
        }, { signals += "error $it" })
        withClue("spooling started") { reading.await(10, TimeUnit.SECONDS).shouldBeTrue() }
        withClue("the spool file in $tempFileDirectory") { (spoolFiles() - spooled).shouldNotBeEmpty() }
        subscription.dispose()

        withClue("the spooling was interrupted") { interrupted.await(10, TimeUnit.SECONDS).shouldBeTrue() }
        waitUntil { spoolFiles().all { it in spooled } }
        withClue("nothing is signalled after dispose") { signals.shouldBeEmpty() }
    }

    @Test
    fun `a closed facade closes the client and rejects calls with IllegalStateException`() {
        val image = ImageBuilder.image(amd64)
        registry.put("app", image, "v1")
        val reference = registry.reference("app:v1")
        // a client with a transport of its own: closing the facade closes it
        val own = registry.client().reactive()
        own.verifyCredentials(registry.registry).block()
        own.manifest(reference).block()

        own.close()

        shouldThrowExactly<IllegalStateException> { own.manifest(reference).block() }
        shouldThrowExactly<IllegalStateException> { own.images().resolve(reference).block() }
        withClue("the blocking client is closed") { shouldThrowAny { own.blocking.manifest(reference) }.message shouldContain "closed" }
    }

    /**
     * The files under [dir] (to [depth]) matching [filter], once none are left or after 10 s. A disposed (or timed out)
     * call returns right away, while its transfer threads only notice the interrupt and delete their temporary files a
     * moment later. [RecordingTransport.awaitThreadsEnded] does not cover them: it joins the exchange threads.
     */
    private fun leftovers(dir: Path, depth: Int, filter: (Path) -> Boolean): List<Path> {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            val found = Files.walk(dir, depth).use { files -> files.filter { it != dir && filter(it) }.toList() }
            if (found.isEmpty() || System.nanoTime() > deadline) return found
            Thread.sleep(20)
        }
    }
}

/** Threads of Reactor's own schedulers (parallel, boundedElastic, single); the core must never run there. */
private fun isReactorThread(thread: Thread): Boolean = listOf("parallel-", "boundedElastic-", "single-").any { thread.name.startsWith(it) }
