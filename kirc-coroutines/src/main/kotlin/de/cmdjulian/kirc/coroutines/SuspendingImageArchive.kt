package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.archive.ArchiveFormat
import de.cmdjulian.kirc.archive.ArchiveMetadata
import de.cmdjulian.kirc.archive.ArchiveOptions
import de.cmdjulian.kirc.archive.Compression
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.archive.ImageArchive.ArchiveImage
import de.cmdjulian.kirc.client.BlobReader
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import java.io.InputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference

/**
 * An [ImageArchive] for coroutines: what reads the archive ([open], [metadata], [blob], [verify]) suspends and runs
 * on a virtual thread this facade owns (cancelling the coroutine interrupts it); what only looks at the index read by
 * [open] ([images], [image], [repoTags], [source], [format], [compression]) is a plain call. Push an image of it with
 * [SuspendingImageOperations.push] and [source]. Close it when done; that closes the archive (and deletes the
 * spooled copy of an `InputStream`).
 *
 * [ArchiveImage.metadata] reads the archive and blocks; call the [metadata] overloads taking an [ArchiveImage]
 * instead.
 */
public class SuspendingImageArchive private constructor(
    /** The blocking archive this facade calls. */
    public val blocking: ImageArchive,
    private val threads: VirtualThreads,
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

    /** See [ImageArchive.source]; push it with [SuspendingImageOperations.push]. */
    public fun source(): ImageSource = blocking.source()

    /** See [ImageArchive.metadata]. */
    public suspend fun metadata(): ArchiveMetadata = threads.onVirtualThread { blocking.metadata() }

    /** See [ImageArchive.metadata]. */
    public suspend fun metadata(platform: Platform): ArchiveMetadata = threads.onVirtualThread { blocking.metadata(platform) }

    /** See [ImageArchive.metadata]. */
    public suspend fun metadata(matcher: PlatformMatcher): ArchiveMetadata = threads.onVirtualThread { blocking.metadata(matcher) }

    /** The metadata of [image] (one of [images]) for this machine, see [ArchiveImage.metadata]. */
    public suspend fun metadata(image: ArchiveImage): ArchiveMetadata = threads.onVirtualThread { image.metadata() }

    /** The metadata of [image] for [platform], see [ArchiveImage.metadata]. */
    public suspend fun metadata(image: ArchiveImage, platform: Platform): ArchiveMetadata = threads.onVirtualThread { image.metadata(platform) }

    /** The metadata of [image] for the platform [matcher] prefers, see [ArchiveImage.metadata]. */
    public suspend fun metadata(image: ArchiveImage, matcher: PlatformMatcher): ArchiveMetadata = threads.onVirtualThread { image.metadata(matcher) }

    /** Calls [reader] on a virtual thread with the verifying stream of blob [digest], see [ImageArchive.blob]. */
    public suspend fun <T> blob(digest: Digest, reader: BlobReader<T>): T = threads.onVirtualThread { blocking.blob(digest, reader) }

    /** See [ImageArchive.verify]. */
    public suspend fun verify(): Unit = threads.onVirtualThread { blocking.verify() }

    /** Closes the archive and this facade's threads; later calls that read the archive throw `IllegalStateException`. */
    override fun close() {
        threads.close()
        blocking.close()
    }

    override fun toString(): String = "SuspendingImageArchive($blocking)"

    public companion object {
        /** Opens the archive file [path], see [ImageArchive.open]. */
        public suspend fun open(path: Path): SuspendingImageArchive = open { ImageArchive.open(path) }

        /** Opens the archive file [path] with [options], see [ImageArchive.open]. */
        public suspend fun open(path: Path, options: ArchiveOptions): SuspendingImageArchive = open { ImageArchive.open(path, options) }

        /** Opens the archive read from [input] (spooled to a temporary file on a virtual thread), see [ImageArchive.open]. */
        public suspend fun open(input: InputStream): SuspendingImageArchive = open { ImageArchive.open(input) }

        /** Opens the archive read from [input] with [options], see [ImageArchive.open]. */
        public suspend fun open(input: InputStream, options: ArchiveOptions): SuspendingImageArchive = open { ImageArchive.open(input, options) }

        private suspend fun open(open: () -> ImageArchive): SuspendingImageArchive {
            val threads = VirtualThreads("kirc-archive")
            // a cancellation can discard the result after the archive was opened; it is closed then
            val opened = AtomicReference<ImageArchive>()
            try {
                threads.onVirtualThread { open().also(opened::set) }
                return SuspendingImageArchive(opened.get(), threads)
            } catch (e: Throwable) {
                opened.get()?.close()
                threads.close()
                throw e
            }
        }
    }
}
