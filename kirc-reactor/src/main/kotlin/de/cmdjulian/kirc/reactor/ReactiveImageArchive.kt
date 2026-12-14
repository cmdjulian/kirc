package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.archive.ArchiveMetadata
import de.cmdjulian.kirc.archive.ArchiveOption
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.archive.ImageArchive.ArchiveImage
import de.cmdjulian.kirc.client.BlobReader
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import reactor.core.publisher.Mono
import reactor.core.publisher.SignalType
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * An [ImageArchive] for Reactor: what reads the archive ([open], [metadata], [blob], [verify]) returns a lazy [Mono]
 * that runs on a virtual thread this facade owns (disposing interrupts it); what only looks at the index read by
 * [open] ([images], [image], [repoTags], [source], [format], [compression]) is a plain call. Push an image of it with
 * [ReactiveImageOperations.push] and [source]. Close it when done (e.g. with `Mono.usingWhen` or `Flux.using`); that
 * closes the archive (and deletes the spooled copy of an `InputStream`).
 *
 * An archive belongs to the subscriber once [open] emitted it, also when that subscriber cancels right after receiving
 * it (`next()`, `take(1)`, `blockFirst()`). A subscriber that cancels while the archive is on its way to it, before it
 * received the value (e.g. disposing from a `doOnNext` placed downstream of [open]), makes Reactor drop the archive to
 * `Hooks.onNextDropped`, which this facade cannot tell apart from a delivered value; it is not closed then. When a
 * subscription can be cancelled at that moment, use `Mono.usingWhen(open(...), use) { Mono.fromRunnable(it::close) }`
 * or close dropped archives in `Hooks.onNextDropped`.
 *
 * [ArchiveImage.metadata] reads the archive and blocks; use the [metadata] overloads taking an [ArchiveImage] instead.
 */
public class ReactiveImageArchive private constructor(
    /** The blocking archive this facade calls. */
    public val blocking: ImageArchive,
    private val threads: VirtualThreadScheduler,
) : AutoCloseable {
    /** See [ImageArchive.format]. */
    public val format: ArchiveFormat get() = blocking.format

    /** See [ImageArchive.compression]. */
    public val compression: Compression get() = blocking.compression

    /** See [ImageArchive.images]. */
    public fun images(): List<ArchiveImage> = blocking.images()

    /** See [ImageArchive.repoTags]. */
    public fun repoTags(): List<String> = blocking.repoTags()

    /** See [ImageArchive.image]. */
    public fun image(): ArchiveImage = blocking.image()

    /** See [ImageArchive.image]. */
    public fun image(name: String): ArchiveImage = blocking.image(name)

    /** See [ImageArchive.source]; push it with [ReactiveImageOperations.push]. */
    public fun source(): ImageSource = blocking.source()

    /** See [ImageArchive.metadata]. */
    public fun metadata(): Mono<ArchiveMetadata> = threads.mono { blocking.metadata() }

    /** See [ImageArchive.metadata]. */
    public fun metadata(platform: Platform): Mono<ArchiveMetadata> = threads.mono { blocking.metadata(platform) }

    /** See [ImageArchive.metadata]. */
    public fun metadata(matcher: PlatformMatcher): Mono<ArchiveMetadata> = threads.mono { blocking.metadata(matcher) }

    /** The metadata of [image] (one of [images]) for this machine, see [ArchiveImage.metadata]. */
    public fun metadata(image: ArchiveImage): Mono<ArchiveMetadata> = threads.mono { image.metadata() }

    /** The metadata of [image] for [platform], see [ArchiveImage.metadata]. */
    public fun metadata(image: ArchiveImage, platform: Platform): Mono<ArchiveMetadata> = threads.mono { image.metadata(platform) }

    /** The metadata of [image] for the platform [matcher] prefers, see [ArchiveImage.metadata]. */
    public fun metadata(image: ArchiveImage, matcher: PlatformMatcher): Mono<ArchiveMetadata> = threads.mono { image.metadata(matcher) }

    /** Calls [reader] on a virtual thread with the verifying stream of blob [digest], see [ImageArchive.blob]. */
    public fun <T : Any> blob(digest: Digest, reader: BlobReader<T>): Mono<T> = threads.mono { blocking.blob(digest, reader) }

    /** See [ImageArchive.verify]. */
    public fun verify(): Mono<Void> = threads.void { blocking.verify() }

    /**
     * Closes the archive and disposes this facade's scheduler; later subscriptions that read the archive fail with
     * `IllegalStateException`. It may be called on one of the facade's threads (e.g. as `Mono.usingWhen` cleanup): that
     * thread is not left interrupted. It does not wait: the [blocking] archive is closed and its spool file deleted on a
     * virtual thread, so closing never blocks a scheduler thread.
     */
    override fun close() {
        threads.close()
        Thread.ofVirtual().name("kirc-reactor-archive-close").start(blocking::close)
    }

    override fun toString(): String = "ReactiveImageArchive($blocking)"

    public companion object {
        /** Opens the archive file [path] with [options] (none for the defaults), see [ImageArchive.open]. */
        @JvmStatic
        public fun open(path: Path, vararg options: ArchiveOption): Mono<ReactiveImageArchive> = open { ImageArchive.open(path, *options) }

        /**
         * Opens the archive read from [input] (spooled to a temporary file on a virtual thread) with [options] (none
         * for the defaults), see [ImageArchive.open].
         */
        @JvmStatic
        public fun open(input: InputStream, vararg options: ArchiveOption): Mono<ReactiveImageArchive> =
            open { ImageArchive.open(input, *options) }

        /** The state of [open] before the archive was emitted. */
        private val NONE = Any()

        /** The state of [open] after its subscription was cancelled before the archive was emitted. */
        private val CANCELLED = Any()

        /**
         * Every subscription opens the archive on a scheduler of its own, which the archive owns from then on; if the
         * opening fails or the subscription is disposed, the scheduler is closed (after the cancellation reached the
         * call, so its failure is not signalled). Disposing interrupts the opening; an archive opened for a
         * subscription that was disposed before it was emitted is closed, also when the cancel races with the opening
         * call returning. One dropped downstream after it was emitted is not (see the class documentation).
         *
         * Emitting and cancelling hand over through one state: emitting claims it (`NONE` to the facade), a cancel
         * marks it `CANCELLED`; whichever comes second sees the other, so exactly one side closes what was opened.
         */
        private fun open(open: () -> ImageArchive): Mono<ReactiveImageArchive> = Mono.defer {
            val threads = VirtualThreadScheduler("kirc-archive")
            val state = AtomicReference<Any>(NONE)
            threads.mono(open)
                .handle<ReactiveImageArchive> { archive, sink ->
                    val facade = ReactiveImageArchive(archive, threads)
                    if (state.compareAndSet(NONE, facade)) sink.next(facade) else runCatching { facade.close() }
                }.doFinally {
                    when (it) {
                        SignalType.ON_COMPLETE -> Unit

                        SignalType.ON_ERROR -> (state.get() as? ReactiveImageArchive)?.let { a -> runCatching { a.close() } }
                            ?: threads.shutdown()

                        else -> if (state.getAndSet(CANCELLED) === NONE) threads.close()
                    }
                }
        }.doOnDiscard(AutoCloseable::class.java) { it.close() }
    }
}
