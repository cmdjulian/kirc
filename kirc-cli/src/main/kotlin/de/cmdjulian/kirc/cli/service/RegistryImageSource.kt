package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * The image [reference] of a registry as an [ImageSource], so code written against sources (OCI layouts, archives,
 * the Docker daemon) reads registry images too. Manifests are fetched on demand and blobs streamed lazily: a sink that
 * already holds a blob, or only wants some, reads nothing else. With a [cache], blobs are read through it (see
 * [BlobCache.open]); [isCached] tells which ones it served.
 */
internal class RegistryImageSource(
    private val client: RegistryClient,
    private val reference: ImageReference,
    private val cache: CacheUse? = null,
) : ImageSource {
    private val cached = ConcurrentHashMap.newKeySet<Digest>()

    private val rootResponse: ManifestResponse by lazy { client.manifest(reference) }

    private val root: Descriptor by lazy {
        val response = rootResponse
        Descriptor(response.mediaType, response.digest, response.size.toLong())
    }

    override fun root(): Descriptor = root

    override fun manifest(descriptor: Descriptor): ByteArray {
        // the root fetched by tag is not fetched again by its digest
        if (descriptor.digest == root.digest) return rootResponse.bytes()
        return client.manifest(reference.withDigest(descriptor.digest)).bytes()
    }

    override fun blob(descriptor: Descriptor): BlobSource = BlobSource.of({ open(descriptor) }, descriptor.size, descriptor.digest)

    private fun open(descriptor: Descriptor): InputStream {
        val download = { client.blob(reference.repositoryRef, descriptor.digest) }
        val cache = cache ?: return download()
        return cache.open(descriptor, download).also { if (it is CachedBlobStream) cached += descriptor.digest }
    }

    /** Whether blob [digest] was read from the cache, not downloaded. */
    fun isCached(digest: Digest): Boolean = digest in cached

    /** The progress events of a transfer from this source for [progress], blobs read from the cache marked as cached. */
    fun progressTo(progress: OperationProgress): (ProgressEvent) -> Unit = { event ->
        val update = LayerProgress.of(event)
        progress.layer(
            if (event.kind == ProgressEvent.Kind.COMPLETED && isCached(event.descriptor.digest)) update.copy(cached = true) else update,
        )
    }
}

/** What a transfer would move: [manifests] and the distinct [blobs] with their sizes. */
internal data class TransferPlan(val manifests: Int, val blobs: Int, val bytes: Long)

/**
 * Claims to hold every blob, so a copy into it walks the image graph (manifests only, filtered by platform like the
 * real transfer) and reads no blob; it records what the transfer would have moved.
 */
internal class PlanningSink : ImageSink {
    private val blobs = ConcurrentHashMap<String, Long>()
    private val manifests = ConcurrentHashMap.newKeySet<String>()

    /** The sizes of the distinct blobs recorded so far, by digest. */
    val blobSizes: Map<String, Long>
        get() = blobs.toMap()

    /** The plan recorded so far. */
    val plan: TransferPlan
        get() = TransferPlan(manifests.size, blobs.size, blobs.values.sum())

    override fun contains(descriptor: Descriptor): Boolean {
        blobs[descriptor.digest.toString()] = descriptor.size
        return true
    }

    override fun writeBlob(descriptor: Descriptor, content: InputStream) {
        content.use { it.transferTo(OutputStream.nullOutputStream()) }
    }

    override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) {
        manifests += descriptor.digest.toString()
    }

    override fun finish(reference: ImageReference, root: Descriptor) = Unit
}
