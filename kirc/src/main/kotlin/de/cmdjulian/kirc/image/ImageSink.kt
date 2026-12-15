package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path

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
         * reference) and `org.opencontainers.image.ref.name` (the tag), replacing an entry of the same full name. Images
         * of several repositories with the same tag are all kept; their tag alone is then ambiguous, so they are read
         * back by full name (see [ImageSource.ociLayout]). A reference whose full name reads back as another image
         * (a single-label registry such as `registry/team/app:1`, see [ImageReference]) is refused with an
         * [IllegalArgumentException] before a pull or copy writes anything. Pulls
         * into the same directory may run concurrently within one JVM; other processes must not write it meanwhile.
         */
        @JvmStatic
        public fun ociLayout(directory: Path): ImageSink = OciLayoutSink(directory)
    }
}
