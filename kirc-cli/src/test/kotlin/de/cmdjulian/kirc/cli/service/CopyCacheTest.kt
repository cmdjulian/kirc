package de.cmdjulian.kirc.cli.service

import com.sun.net.httpserver.HttpServer
import de.cmdjulian.kirc.cli.MiniRegistry
import de.cmdjulian.kirc.cli.runKirc
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

/** Copies and syncs from a registry read blobs through the blob cache; only local destinations (or `--cache`) add them. */
@Timeout(120)
class CopyCacheTest {
    @TempDir
    lateinit var dir: Path

    private val cache: DiskBlobCache by lazy { DiskBlobCache(dir.resolve("cache")) }
    private val insecure = RegistryAccess(insecure = true)

    /** Records the layer updates of a transfer. */
    private class Recording : OperationProgress {
        val updates = CopyOnWriteArrayList<LayerProgress>()

        override fun layer(update: LayerProgress) {
            updates += update
        }
    }

    private fun MiniRegistry.app(repository: String = "app"): String {
        tagImage(repository, "1", Platform("linux", "amd64"))
        return "$authority/$repository:1"
    }

    private suspend fun copy(
        source: String,
        destination: String,
        progress: OperationProgress = OperationProgress.None,
        cache: DiskBlobCache? = this.cache,
        cacheRegistryCopy: Boolean = false,
        operation: CopyOperation = CopyOperation(),
    ) = operation.copy(
        CopyRequest(
            source,
            destination,
            srcAccess = insecure,
            destAccess = insecure,
            cache = cache,
            cacheRegistryCopy = cacheRegistryCopy,
        ),
        progress,
    )

    @Test
    fun `a copy to an OCI layout adds the blobs, the next copy reads them from the cache`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val image = registry.app()

            copy(image, "oci:${dir.resolve("one")}").blobs shouldBe 2
            cache.stats().count shouldBe 2
            val reads = registry.blobReads

            val progress = Recording()
            val receipt = copy(image, "oci:${dir.resolve("two")}", progress)

            receipt.blobs shouldBe 2
            registry.blobReads shouldBe reads
            progress.updates.filter { it.kind == ProgressEvent.Kind.COMPLETED && it.cached } shouldHaveSize 2
            Files.list(dir.resolve("two/blobs/sha256")).use { it.count() } shouldBe 3
        }
    }

    @Test
    fun `copies to dir, an archive file and stdout add the blobs`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val image = registry.app()
            copy(image, "dir:${dir.resolve("plain")}").blobs shouldBe 2
            cache.stats().count shouldBe 2
            val reads = registry.blobReads

            copy(image, dir.resolve("app.tar").toString()).action shouldBe "exported"
            Files.size(dir.resolve("app.tar")).toInt() shouldBeGreaterThan 0
            val out = ByteArrayOutputStream()
            copy(image, "-", operation = CopyOperation(stdout = { out })).action shouldBe "exported"
            out.size() shouldBeGreaterThan 0

            registry.blobReads shouldBe reads
        }
    }

    @Test
    fun `a copy to the docker daemon adds the blobs`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val loads = CopyOnWriteArrayList<Int>()
            val daemon = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            daemon.createContext("/") { exchange ->
                exchange.use {
                    loads += exchange.requestBody.readAllBytes().size
                    val body = "{\"stream\":\"Loaded image\\n\"}\n".encodeToByteArray()
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.write(body)
                }
            }
            daemon.start()
            try {
                val operation = CopyOperation(connectDaemon = { SuspendingDockerDaemon.connect("http://127.0.0.1:${daemon.address.port}") })
                copy(registry.app(), "docker-daemon:app:dev", operation = operation).action shouldBe "loaded"
            } finally {
                daemon.stop(0)
            }
            loads shouldHaveSize 1
            cache.stats().count shouldBe 2
        }
    }

    @Test
    fun `a registry to registry copy reads the cache but adds to it only with --cache`(): Unit = runBlocking {
        MiniRegistry().use { source ->
            MiniRegistry().use { target ->
                val image = source.app()
                copy(image, "${target.authority}/a:1").action shouldBe "transferred"
                cache.stats().count shouldBe 0

                copy(image, "${target.authority}/b:1", cacheRegistryCopy = true)
                cache.stats().count shouldBe 2

                val reads = source.blobReads
                val progress = Recording()
                copy(image, "${target.authority}/c:1", progress)
                source.blobReads shouldBe reads
                target.manifest("c", "1").shouldNotBeNull()
                progress.updates.count { it.cached } shouldBeGreaterThan 0
            }
        }
    }

    @Test
    fun `a copy without a cache bypasses it, a copy with referrers goes through it`(): Unit = runBlocking {
        MiniRegistry().use { source ->
            MiniRegistry().use { target ->
                val image = source.app()
                copy(image, "oci:${dir.resolve("none")}", cache = null)
                Files.exists(dir.resolve("cache")) shouldBe false

                CopyOperation().copy(
                    CopyRequest(
                        image,
                        "${target.authority}/r:1",
                        srcAccess = insecure,
                        destAccess = insecure,
                        includeReferrers = true,
                        cache = cache,
                        cacheRegistryCopy = true,
                    ),
                ).action shouldBe "transferred"
                cache.stats().count shouldBe 2
            }
        }
    }

    @Test
    fun `a sync to OCI layouts adds the blobs, a sync to a registry only with --cache`(): Unit = runBlocking {
        MiniRegistry().use { source ->
            MiniRegistry().use { target ->
                source.app("repo")
                val docker = SyncRequest(
                    "${source.authority}/repo",
                    "${target.authority}/mirror",
                    srcAccess = insecure,
                    destAccess = insecure,
                    cache = cache,
                )
                syncRepository(docker).tags shouldHaveSize 1
                cache.stats().count shouldBe 0
                // another repository: the first one has the blobs already, nothing would be read
                syncRepository(docker.copy(destination = "${target.authority}/other", cacheRegistryCopy = true))
                cache.stats().count shouldBe 2

                val reads = source.blobReads
                val oci = SyncRequest("${source.authority}/repo", "oci:${dir.resolve("mirror")}", srcAccess = insecure, cache = cache)
                syncRepository(oci).tags.single().blobs shouldBe 2
                source.blobReads shouldBe reads
            }
        }
    }

    @Test
    fun `index create and mutate read their sources through the cache without adding to it`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            val image = registry.app()
            copy(image, "oci:${dir.resolve("warm")}")
            cache.stats().count shouldBe 2
            val reads = registry.blobReads

            createIndex(
                IndexCreateRequest("${registry.authority}/index:1", listOf(image), insecure = true, cache = cache),
            ).manifestsCount shouldBe 1
            MutateOperation().mutate(
                MutateRequest(image, tag = "${registry.authority}/mutated:1", labels = listOf("a=b"), insecure = true, cache = cache),
            )

            registry.blobReads shouldBe reads
            cache.stats().count shouldBe 2

            // without the cache the sources are downloaded
            createIndex(IndexCreateRequest("${registry.authority}/uncached:1", listOf(image), insecure = true))
            registry.blobReads shouldBeGreaterThan reads
        }
    }

    @Test
    fun `the copy and sync commands take --no-cache and --cache, not both`() {
        MiniRegistry().use { registry ->
            val image = registry.app()
            val cacheDir = dir.resolve("cli-cache").toString()
            runKirc("copy", "-q", "--src-insecure", "--no-cache", image, "oci:${dir.resolve("a")}").status shouldBe 0
            Files.exists(dir.resolve("cli-cache")) shouldBe false
            runKirc("copy", "-q", "--src-insecure", "--cache-dir", cacheDir, image, "oci:${dir.resolve("b")}").status shouldBe 0
            DiskBlobCache(Path.of(cacheDir)).stats().count shouldBe 2

            val both = runKirc("copy", "--cache", "--no-cache", image, "oci:${dir.resolve("c")}")
            both.status shouldBe 2
            both.stderr shouldContain "--cache and --no-cache exclude each other"
            runKirc("sync", "--cache", "--no-cache", "${registry.authority}/app", "oci:${dir.resolve("d")}").status shouldBe 2
        }
    }
}
