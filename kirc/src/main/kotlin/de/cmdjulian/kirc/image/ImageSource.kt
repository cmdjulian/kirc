package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.model.Descriptor
import java.io.IOException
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
         * `docker.io/library/alpine:latest`) annotation is [name]. An exact `io.containerd.image.name` match wins;
         * a [name] that several entries carry fails with an [IllegalArgumentException] listing them.
         */
        @JvmStatic
        public fun ociLayout(directory: Path, name: String): ImageSource = OciLayoutSource(directory, name)
    }
}
