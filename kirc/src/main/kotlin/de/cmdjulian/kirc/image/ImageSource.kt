package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path

/**
 * Where [ImageOperations.push] takes an image from: an OCI image layout ([ociLayout]), an image archive
 * ([de.cmdjulian.kirc.archive.ImageArchive.ArchiveImage.source]) or anything else that can name its root manifest and
 * serve manifests and blobs by descriptor.
 *
 * Implementations are called from several threads at once (blobs are pushed in parallel) and must be thread-safe.
 */
public interface ImageSource {
    /** The descriptor of the manifest or index to push (tagged at the destination). */
    @Throws(IOException::class)
    public fun root(): Descriptor

    /** The bytes of the manifest or index [descriptor], at most 4 MiB. They are verified against its digest. */
    @Throws(IOException::class)
    public fun manifest(descriptor: Descriptor): ByteArray

    /**
     * The content of blob [descriptor] (a config or layer) with its digest and size, e.g. `BlobSource.of(path,
     * digest)`. It may be opened several times (retries) and is never read into memory.
     */
    @Throws(IOException::class)
    public fun blob(descriptor: Descriptor): BlobSource

    public companion object {
        /**
         * The image of the OCI image layout directory [directory] (`oci-layout`, `index.json`, `blobs/`). Its
         * `index.json` must list exactly one manifest, see the overload with a name otherwise.
         */
        @JvmStatic
        public fun ociLayout(directory: Path): ImageSource = OciLayoutSource(directory, null)

        /**
         * The image named [name] in the OCI image layout directory [directory]: the entry of `index.json` whose
         * `org.opencontainers.image.ref.name` (e.g. `latest`) or `io.containerd.image.name` (e.g.
         * `docker.io/library/alpine:latest`) annotation is [name].
         */
        @JvmStatic
        public fun ociLayout(directory: Path, name: String): ImageSource = OciLayoutSource(directory, name)
    }
}

/**
 * Where [ImageOperations.pull] stores an image: an OCI image layout ([ociLayout]) or a custom callback sink.
 *
 * A pull calls [contains] and [writeBlob] for every blob (several at once from different threads), then
 * [writeManifest] for every manifest, children first, and finally [finish] once. Implementations must be thread-safe.
 */
public interface ImageSink {
    /** Whether the sink already has blob [descriptor]; then it is not downloaded again. */
    @Throws(IOException::class)
    public fun contains(descriptor: Descriptor): Boolean

    /**
     * Stores blob [descriptor] from [content], which streams the download. [content] verifies the blob: reading its
     * end throws [de.cmdjulian.kirc.DigestMismatchException] if it does not match the digest. So the sink must read
     * [content] to its end before it keeps the blob, and drop what it wrote if reading throws.
     */
    @Throws(IOException::class)
    public fun writeBlob(descriptor: Descriptor, content: InputStream)

    /** Stores the manifest or index [descriptor] with its verified [bytes]. */
    @Throws(IOException::class)
    public fun writeManifest(descriptor: Descriptor, bytes: ByteArray)

    /**
     * Called after all blobs and manifests were written: [root] is the top-level manifest or index that was pulled
     * for [reference] (with its platform if a single platform was taken from an index).
     */
    @Throws(IOException::class)
    public fun finish(reference: ImageReference, root: Descriptor)

    public companion object {
        /**
         * Writes into the OCI image layout directory [directory], creating it on the first write (creating the sink
         * touches nothing, so a failing pull of a missing reference leaves no directory behind). Blobs it has already are
         * not downloaded again; blobs are written to temporary files first and moved into place once verified.
         * [finish] adds the image to `index.json` with the annotations `io.containerd.image.name` (the full
         * reference) and `org.opencontainers.image.ref.name` (the tag), replacing an entry of the same name. Pulls
         * into the same directory may run concurrently within one JVM; other processes must not write it meanwhile.
         */
        @JvmStatic
        public fun ociLayout(directory: Path): ImageSink = OciLayoutSink(directory)
    }
}

internal fun corrupt(message: String, cause: Throwable? = null): Nothing = throw CorruptArchiveException(message, cause)
