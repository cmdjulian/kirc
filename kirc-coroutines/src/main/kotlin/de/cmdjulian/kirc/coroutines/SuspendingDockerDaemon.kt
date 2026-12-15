// SpreadOperator: the functions forward their options to the vararg core API; copying a handful of options costs nothing.
@file:Suppress("SpreadOperator")

package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.docker.DaemonImageSource
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ExportOption
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.image.TransferOption
import de.cmdjulian.kirc.image.TransferResult
import de.cmdjulian.kirc.model.ImageReference
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * Coroutine facade for [DockerDaemon]: every blocking daemon operation runs on a virtual thread this facade owns
 * (cancelling the coroutine interrupts it). Progress callbacks of [load] run in the caller's coroutine context.
 */
public class SuspendingDockerDaemon private constructor(
    /** The blocking daemon client this facade calls. */
    public val blocking: DockerDaemon,
    private val threads: VirtualThreads,
) : AutoCloseable {
    /** See [DockerDaemon.source]. */
    public suspend fun source(image: ImageReference): DaemonImageSource {
        val produced = AtomicReference<DaemonImageSource>()
        try {
            return threads.onVirtualThread { blocking.source(image).also(produced::set) }
        } catch (e: Throwable) {
            // a cancellation discarded the produced source: it is closed (its spool file deleted) on a virtual thread,
            // like the facades' close(), so the cleanup never blocks the caller's dispatcher thread
            produced.get()?.let { source -> Thread.ofVirtual().name("kirc-daemon-source-close").start { runCatching(source::close) } }
            throw e
        }
    }

    /** See [DockerDaemon.load]. */
    public suspend fun load(stream: InputStream): Unit = threads.onVirtualThread { blocking.load(stream) }

    /**
     * Exports [reference] from [client] in Docker 25 format and streams it directly into the Docker daemon
     * (`POST /images/load`), with [compression] compressing the whole tar stream sent to the daemon and [progress]
     * running in the caller's coroutine context.
     */
    public suspend fun load(
        client: SuspendingRegistryClient,
        reference: ImageReference,
        platforms: PlatformFilter? = null,
        compression: Compression = Compression.NONE,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = withProgress(progress) { listener ->
        val options = buildList<ExportOption> {
            platforms?.let(::add)
            if (compression != Compression.NONE) add(compression)
            listener?.let { add(TransferOption.progress(it)) }
        }.toTypedArray()
        threads.onVirtualThread { blocking.load(client.blocking, reference, *options) }
    }

    /**
     * Exports [reference] from [client] in Docker 25 format and streams it directly into the Docker daemon
     * (`POST /images/load`), where it is tagged as [savedAs] instead of [reference] (like `docker pull` + `docker tag`,
     * see [ExportOption.savedAs]), with [compression] compressing the whole tar stream sent to the daemon and
     * [progress] running in the caller's coroutine context.
     */
    @Suppress("LongParameterList") // mirrors the core's options as parameters with defaults, like the other loads
    public suspend fun load(
        client: SuspendingRegistryClient,
        reference: ImageReference,
        savedAs: ImageReference,
        platforms: PlatformFilter? = null,
        compression: Compression = Compression.NONE,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = withProgress(progress) { listener ->
        val options = buildList<ExportOption> {
            platforms?.let(::add)
            if (compression != Compression.NONE) add(compression)
            add(ExportOption.savedAs(savedAs))
            listener?.let { add(TransferOption.progress(it)) }
        }.toTypedArray()
        threads.onVirtualThread { blocking.load(client.blocking, reference, *options) }
    }

    /**
     * Exports [source] in Docker 25 format and streams it directly into the Docker daemon (`POST /images/load`),
     * with [compression] compressing the whole tar stream sent to the daemon and [progress] running in the caller's
     * coroutine context.
     */
    public suspend fun load(
        source: ImageSource,
        reference: ImageReference,
        platforms: PlatformFilter? = null,
        compression: Compression = Compression.NONE,
        progress: (suspend (ProgressEvent) -> Unit)? = null,
    ): TransferResult = withProgress(progress) { listener ->
        val options = buildList<ExportOption> {
            platforms?.let(::add)
            if (compression != Compression.NONE) add(compression)
            listener?.let { add(TransferOption.progress(it)) }
        }.toTypedArray()
        threads.onVirtualThread { blocking.load(source, reference, *options) }
    }

    /** See [DockerDaemon.exists]. */
    public suspend fun exists(image: ImageReference): Boolean = threads.onVirtualThread { blocking.exists(image) }

    /** See [DockerDaemon.remove]. */
    public suspend fun remove(image: ImageReference, force: Boolean = false): Unit =
        threads.onVirtualThread { blocking.remove(image, force) }

    override fun close() {
        try {
            blocking.close()
        } finally {
            threads.close()
        }
    }

    public companion object {
        /** Connects using `DOCKER_HOST` if set, otherwise [DockerDaemon.DEFAULT_HOST]. */
        public fun connect(): SuspendingDockerDaemon = SuspendingDockerDaemon(DockerDaemon.connect(), VirtualThreads("kirc-daemon"))

        /** Connects to [host] (`unix:///path/to/socket`, `tcp://host:port`, or `http://host:port`). */
        public fun connect(host: String): SuspendingDockerDaemon =
            SuspendingDockerDaemon(DockerDaemon.connect(host), VirtualThreads("kirc-daemon"))

        /** Connects to the Unix domain socket at [socket]. */
        public fun connect(socket: Path): SuspendingDockerDaemon =
            SuspendingDockerDaemon(DockerDaemon.connect(socket), VirtualThreads("kirc-daemon"))
    }
}
