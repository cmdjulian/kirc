package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.archive.ArchiveImageSource
import de.cmdjulian.kirc.archive.ArchiveWriter
import de.cmdjulian.kirc.archive.ExportImage
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.client.BlobReader
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.ConfigResponse
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import de.cmdjulian.kirc.model.RepositoryRef
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong

/**
 * High-level image operations like the Docker daemon performs them: resolve a platform, pull, push and copy images,
 * and export images to or import them from archives like `docker save` and `docker load` (see [export], [push] with
 * a [Path] and [ImageArchive]). Get it from [RegistryClient.images]; it uses that client's connections, credentials
 * and settings.
 *
 * Transfers move blobs in parallel on virtual threads (3 downloads, 5 uploads by default, like Docker; see the
 * options), stream every blob through a fixed buffer (never into memory or temporary files, except where an
 * [ImageSink] writes them), verify every digest, resume broken downloads with `Range` requests and report progress
 * to a [ProgressListener]. The first failing blob cancels the others and its exception is thrown; interrupting the
 * calling thread aborts all transfers and throws `InterruptedException`, no thread outlives a call.
 *
 * Every operation that takes an [ImageReference] has an overload taking a `String` (parsed with
 * [ImageReference.parse]) for the variants taking a [Path] or no further arguments, a [Platform] or options; custom
 * [ImageSource]s, [ImageSink]s and [PlatformMatcher]s take an [ImageReference].
 *
 * Thread-safe; all methods block.
 */
public class ImageOperations internal constructor(private val client: RegistryClient) {
    // ------------------------------------------------------------------------------------------------------ resolve

    /**
     * The image [reference] points to for the platform of this machine, chosen like `docker pull` does
     * ([PlatformFilter.current]): from an index, the best match of [PlatformMatcher.current]; a single image manifest
     * whatever its platform.
     *
     * Nested indexes are followed, attestation manifests skipped, index entries without platform get the platform of
     * their config.
     *
     * @throws NotFoundException if the reference does not exist
     * @throws PlatformNotFoundException if an index has no manifest for this machine; it lists the available ones
     */
    @Throws(InterruptedException::class)
    public fun resolve(reference: ImageReference): ResolvedImage = resolve(reference, PlatformFilter.current())

    /** See [resolve]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(InterruptedException::class)
    public fun resolve(reference: String): ResolvedImage = resolve(ImageReference.parse(reference))

    /**
     * The image [reference] points to for [platform], chosen like `docker pull --platform` ([PlatformMatcher.only]:
     * `linux/arm64` also accepts `linux/arm/v8` and lower if there is no `arm64` image, the closest first). A single
     * image manifest must match too.
     *
     * @throws NotFoundException if the reference does not exist
     * @throws PlatformNotFoundException if there is no manifest for [platform]; it lists the available ones
     */
    @Throws(InterruptedException::class)
    public fun resolve(reference: ImageReference, platform: Platform): ResolvedImage =
        resolve(reference, PlatformFilter.single(platform))

    /** The image of [reference] [matcher] prefers, see [resolve]. */
    @Throws(InterruptedException::class)
    public fun resolve(reference: ImageReference, matcher: PlatformMatcher): ResolvedImage =
        resolve(reference, PlatformFilter.single(matcher))

    /** See [resolve]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(InterruptedException::class)
    public fun resolve(reference: String, platform: Platform): ResolvedImage =
        resolve(ImageReference.parse(reference), platform)

    private fun resolve(reference: ImageReference, filter: PlatformFilter): ResolvedImage {
        val root = client.manifest(reference)
        return resolver(reference.repositoryRef, root).resolve(reference, root, filter)
    }

    /**
     * Every platform image of [reference]: all image manifests of its index (nested indexes flattened, attestations
     * skipped), in index order, or the one image manifest it points to.
     *
     * @throws NotFoundException if the reference does not exist
     */
    @Throws(InterruptedException::class)
    public fun resolveAll(reference: ImageReference): List<ResolvedImage> {
        val root = client.manifest(reference)
        val resolver = resolver(reference.repositoryRef, root)
        if (!root.isIndex) return listOf(resolver.resolve(reference, root, PlatformFilter.all()))
        return resolver.candidates(root).map { resolver.image(reference, root, it) }
    }

    /** See [resolveAll]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(InterruptedException::class)
    public fun resolveAll(reference: String): List<ResolvedImage> = resolveAll(ImageReference.parse(reference))

    /** Whether [reference] exists (a `HEAD` of the manifest). */
    @Throws(InterruptedException::class)
    public fun exists(reference: ImageReference): Boolean = client.headManifest(reference) != null

    /** See [exists]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(InterruptedException::class)
    public fun exists(reference: String): Boolean = exists(ImageReference.parse(reference))

    /**
     * The digest of the manifest or index [reference] points to: `HEAD`, or a `GET` and its sha256 if the registry
     * does not send `Docker-Content-Digest`. This is the digest `docker pull` prints and `crane digest` returns.
     *
     * @throws NotFoundException if the reference does not exist
     */
    @Throws(InterruptedException::class)
    public fun manifestDigest(reference: ImageReference): Digest =
        client.headManifest(reference)?.digest ?: throw NotFoundException("manifest $reference not found")

    /** See [manifestDigest]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(InterruptedException::class)
    public fun manifestDigest(reference: String): Digest = manifestDigest(ImageReference.parse(reference))

    /** The config of the image of [reference] for this machine, see [resolve]. */
    @Throws(InterruptedException::class)
    public fun config(reference: ImageReference): ConfigResponse = resolve(reference).config

    /** See [config]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(InterruptedException::class)
    public fun config(reference: String): ConfigResponse = config(ImageReference.parse(reference))

    /** The config of the image of [reference] for [platform], see [resolve]. */
    @Throws(InterruptedException::class)
    public fun config(reference: ImageReference, platform: Platform): ConfigResponse =
        resolve(reference, platform).config

    /** See [config]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(InterruptedException::class)
    public fun config(reference: String, platform: Platform): ConfigResponse =
        config(ImageReference.parse(reference), platform)

    /** The config of the image of [reference] [matcher] prefers, see [resolve]. */
    @Throws(InterruptedException::class)
    public fun config(reference: ImageReference, matcher: PlatformMatcher): ConfigResponse =
        resolve(reference, matcher).config

    /** Deletes the manifest [reference] points to; a tag is resolved to its digest first, see [RegistryClient.deleteManifest]. */
    @Throws(InterruptedException::class)
    public fun deleteManifest(reference: ImageReference) {
        client.deleteManifest(reference)
    }

    // --------------------------------------------------------------------------------------------------------- pull

    /** Pulls [reference] for this machine into the OCI image layout directory [target], see the overload with options. */
    @Throws(IOException::class, InterruptedException::class)
    public fun pull(reference: ImageReference, target: Path): TransferResult =
        pull(reference, ImageSink.ociLayout(target), PullOptions.DEFAULT)

    /** See [pull]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(IOException::class, InterruptedException::class)
    public fun pull(reference: String, target: Path): TransferResult = pull(ImageReference.parse(reference), target)

    /**
     * Pulls [reference] into the OCI image layout directory [target] (created if needed; an existing layout is added
     * to, blobs it has are not downloaded again), see [ImageSink.ociLayout].
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun pull(reference: ImageReference, target: Path, options: PullOptions): TransferResult =
        pull(reference, ImageSink.ociLayout(target), options)

    /** See [pull]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(IOException::class, InterruptedException::class)
    public fun pull(reference: String, target: Path, options: PullOptions): TransferResult =
        pull(ImageReference.parse(reference), target, options)

    /** Pulls [reference] for this machine into [sink], see the overload with options. */
    @Throws(IOException::class, InterruptedException::class)
    public fun pull(reference: ImageReference, sink: ImageSink): TransferResult =
        pull(reference, sink, PullOptions.DEFAULT)

    /**
     * Pulls the platforms [PullOptions.platforms] of [reference] into [sink]: downloads every blob the sink lacks
     * ([PullOptions.parallelism] at once, digests verified, streamed into [ImageSink.writeBlob]), then hands it the
     * manifests and calls [ImageSink.finish].
     *
     * @throws NotFoundException if the reference or one of its blobs does not exist
     * @throws PlatformNotFoundException if the image has no manifest for the requested platforms
     * @throws DigestMismatchException if content does not match its digest
     * @throws IOException if the sink fails
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun pull(reference: ImageReference, sink: ImageSink, options: PullOptions): TransferResult {
        val repository = reference.repositoryRef
        val root = client.manifest(reference)
        val resolver = resolver(repository, root)
        val graph = resolver.graph(descriptorOf(root), root, options.platforms)
        val transferred = AtomicLong()
        Transfers.run(
            options.parallelism ?: minOf(DOWNLOADS, client.maxParallelTransfers),
            graph.blobs.map { descriptor ->
                {
                    transferred.addAndGet(
                        download(
                            repository,
                            descriptor,
                            sink,
                            resolver,
                            options.progress,
                        ),
                    )
                }
            },
        )
        graph.manifests.forEach { sink.writeManifest(it.descriptor, it.bytes) }
        sink.finish(reference, graph.root)
        return TransferResult(
            reference,
            graph.root,
            graph.manifests.map { it.descriptor },
            graph.blobs,
            transferred.get(),
        )
    }

    /** Downloads one blob into [sink]; returns the number of bytes downloaded. */
    private fun download(
        repository: RepositoryRef,
        descriptor: Descriptor,
        sink: ImageSink,
        resolver: Resolver,
        listener: ProgressListener,
    ): Long {
        val progress = BlobProgress(listener, descriptor)
        if (sink.contains(descriptor)) {
            progress.finished(ProgressEvent.Kind.EXISTED)
            return 0
        }
        val config = resolver.cachedConfig(descriptor.digest)
        if (config != null) {
            sink.writeBlob(descriptor, progress.track(ByteArrayInputStream(config.rawBytes)))
        } else {
            client.blob(repository, descriptor.digest) { sink.writeBlob(descriptor, progress.track(it)) }
        }
        progress.finished(ProgressEvent.Kind.COMPLETED)
        return descriptor.size
    }

    // --------------------------------------------------------------------------------------------------------- push

    /**
     * Pushes the image of [source] to [reference]: an OCI image layout directory ([ImageSource.ociLayout]) or an image
     * archive file ([ImageArchive], e.g. from `docker save`, plain, gzip or zstd compressed), see the overload with
     * options.
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun push(reference: ImageReference, source: Path): TransferResult =
        push(reference, source, PushOptions.DEFAULT)

    /** See [push]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(IOException::class, InterruptedException::class)
    public fun push(reference: String, source: Path): TransferResult = push(ImageReference.parse(reference), source)

    /**
     * Pushes the image of [source] to [reference]: an OCI image layout directory ([ImageSource.ociLayout], which must
     * hold one image) or an image archive file ([ImageArchive.source], which must hold one image; for several, open
     * it and push [ImageArchive.ArchiveImage.source]).
     *
     * @throws de.cmdjulian.kirc.CorruptArchiveException if the archive or layout is malformed
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun push(reference: ImageReference, source: Path, options: PushOptions): TransferResult {
        if (!Files.isRegularFile(source)) return push(reference, ImageSource.ociLayout(source), options)
        return ImageArchive.open(source).use { push(reference, it.source(), options) }
    }

    /** See [push]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(IOException::class, InterruptedException::class)
    public fun push(reference: String, source: Path, options: PushOptions): TransferResult =
        push(ImageReference.parse(reference), source, options)

    /**
     * Pushes the image of [source] (an image archive file or OCI layout directory, see the overload with a reference)
     * to the reference it was saved as: the repository tag of the archive's image (`busybox:1.37.0` becomes
     * `docker.io/library/busybox:1.37.0`) or the `io.containerd.image.name` of the layout's image.
     *
     * @throws IllegalArgumentException if the image has no name
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun push(source: Path): TransferResult = push(source, PushOptions.DEFAULT)

    /** See [push] without reference, with [options]. */
    @Throws(IOException::class, InterruptedException::class)
    public fun push(source: Path, options: PushOptions): TransferResult {
        if (!Files.isRegularFile(source)) {
            val layout = ImageSource.ociLayout(source)
            val name = layout.root().annotations[Annotations.CONTAINERD_IMAGE_NAME]
                ?: throw IllegalArgumentException("the image of $source has no ${Annotations.CONTAINERD_IMAGE_NAME} annotation, pass a reference")
            return push(ImageReference.parse(name), layout, options)
        }
        return ImageArchive.open(source).use { archive ->
            val image = archive.image()
            val reference = image.reference
                ?: throw IllegalArgumentException("the image of $source has no repository tag, pass a reference")
            push(reference, image.source(), options)
        }
    }

    /** Pushes [source] to [reference] with the default options. */
    @Throws(IOException::class, InterruptedException::class)
    public fun push(reference: ImageReference, source: ImageSource): TransferResult =
        push(reference, source, PushOptions.DEFAULT)

    /**
     * Pushes [source] to [reference] like `docker push`: every blob ([PushOptions.parallelism] at once) is checked
     * with `HEAD` and skipped if the repository has it, mounted from [PushOptions.mountFrom] if possible, else
     * uploaded; then the manifests are pushed byte-exact, children by digest and the root by the tag of [reference]
     * (by digest if it has none). A manifest with a `subject` pushed to a registry without referrers API is added to
     * the referrers tag (`sha256-<hex>`) of its subject, as the distribution spec asks clients to.
     *
     * @throws DigestMismatchException if content of [source] does not match its digest
     * @throws IOException if [source] cannot be read
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun push(reference: ImageReference, source: ImageSource, options: PushOptions): TransferResult {
        val root = source.root()
        val resolver = Resolver(SourceReader(source))
        val graph = resolver.graph(root, resolver.manifest(root), options.platforms)
        val parallelism = options.parallelism ?: client.maxParallelTransfers
        if (source is ArchiveImageSource) {
            // layers compressed on the fly, diff ids checked; a compressed archive is read one blob at a time, at most
            // two layers are compressed with zstd at once (its encoder buffers 8 MiB)
            val plan = source.plan(graph, resolver, options.layerCompression)
            val pusher =
                Pusher(client, reference, minOf(parallelism, plan.maxParallel), options.progress, options.mountFrom)
            return pusher.push(plan.graph, plan.blobs)
        }
        val pusher = Pusher(client, reference, parallelism, options.progress, options.mountFrom)
        return pusher.push(
            graph,
            object : BlobProvider {
                override fun open(descriptor: Descriptor): BlobSource =
                    resolver.cachedBlob(descriptor) ?: source.blob(descriptor)
            },
        )
    }

    // ------------------------------------------------------------------------------------------------------- export

    /** Exports [reference] for this machine as a Docker 25+ archive (`docker save`) to [output], see the overload with options. */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(reference: ImageReference, output: OutputStream): TransferResult =
        export(reference, output, ExportOptions.DEFAULT)

    /** See [export]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(reference: String, output: OutputStream): TransferResult =
        export(ImageReference.parse(reference), output)

    /** Exports [reference] to [output], see the overload with several references. */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(reference: ImageReference, output: OutputStream, options: ExportOptions): TransferResult =
        export(listOf(reference), output, options).single()

    /** See [export]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(reference: String, output: OutputStream, options: ExportOptions): TransferResult =
        export(ImageReference.parse(reference), output, options)

    /**
     * Exports [references] into one image archive written to [output] (not closed), like `docker save` does with
     * local images: [ExportOptions.format] (Docker 25+ by default, which every Docker version loads), optionally
     * gzip or zstd compressed as a whole ([ExportOptions.compression]), the platforms [ExportOptions.platforms]
     * (this machine's by default) of every reference. Blobs shared by the images are written once.
     *
     * Every blob is streamed from the registry straight into the archive, one after the other, and verified (no
     * temporary files, memory independent of layer sizes); manifests and indexes keep their original bytes, layers
     * are written as the registry stores them (gzip or zstd). `index.json` names each reference with the
     * annotations `io.containerd.image.name` and `org.opencontainers.image.ref.name`, `manifest.json` lists its tag
     * as `RepoTags`. The output is deterministic: equal images give equal archives.
     *
     * If a blob fails (e.g. [DigestMismatchException]), the exception is thrown and [output] holds an incomplete
     * archive.
     *
     * @return one result per reference, in order; [TransferResult.transferredBytes] counts the blob bytes downloaded
     *   for it (blobs shared with an earlier reference count there)
     * @throws NotFoundException if a reference or one of its blobs does not exist
     * @throws PlatformNotFoundException if an image has no manifest for the requested platforms
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(
        references: List<ImageReference>,
        output: OutputStream,
        options: ExportOptions,
    ): List<TransferResult> {
        require(references.isNotEmpty()) { "no references to export" }
        val images = references.map { reference ->
            val root = client.manifest(reference)
            val resolver = resolver(reference.repositoryRef, root)
            ExportImage(reference, resolver.graph(descriptorOf(root), root, options.platforms), resolver)
        }
        val transferred = ArchiveWriter(options).write(output, images) { image, descriptor, consumer ->
            client.blob(image.reference.repositoryRef, descriptor.digest, consumer)
        }
        return images.mapIndexed { i, image ->
            TransferResult(
                image.reference,
                image.graph.root,
                image.graph.manifests.map { it.descriptor },
                image.graph.blobs,
                transferred[i],
            )
        }
    }

    /** Exports [reference] for this machine as a Docker 25+ archive to the file [target], see the overload with options. */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(reference: ImageReference, target: Path): TransferResult =
        export(reference, target, ExportOptions.DEFAULT)

    /** See [export]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(reference: String, target: Path): TransferResult = export(ImageReference.parse(reference), target)

    /** Exports [reference] to the file [target], see the overload with several references. */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(reference: ImageReference, target: Path, options: ExportOptions): TransferResult =
        export(listOf(reference), target, options).single()

    /** See [export]; [reference] is parsed with [ImageReference.parse]. */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(reference: String, target: Path, options: ExportOptions): TransferResult =
        export(ImageReference.parse(reference), target, options)

    /**
     * Exports [references] into the archive file [target], see the overload with an `OutputStream`. The archive is
     * written next to [target] and moved into place when it is complete, so a failed export leaves no file behind.
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(references: List<ImageReference>, target: Path, options: ExportOptions): List<TransferResult> {
        var results: List<TransferResult> = emptyList()
        OciLayout.writeAtomically(target.toAbsolutePath()) { results = export(references, it, options) }
        return results
    }

    // --------------------------------------------------------------------------------------------------------- copy

    /** Copies all platforms of [source] to [destination], see the overload with options. */
    @Throws(InterruptedException::class)
    public fun copy(source: ImageReference, destination: ImageReference): TransferResult =
        copy(source, destination, CopyOptions.DEFAULT)

    /** See [copy]; the references are parsed with [ImageReference.parse]. */
    @Throws(InterruptedException::class)
    public fun copy(source: String, destination: String): TransferResult =
        copy(ImageReference.parse(source), ImageReference.parse(destination))

    /** See [copy]; the references are parsed with [ImageReference.parse]. */
    @Throws(InterruptedException::class)
    public fun copy(source: String, destination: String, options: CopyOptions): TransferResult =
        copy(ImageReference.parse(source), ImageReference.parse(destination), options)

    /**
     * Copies [source] to [destination], registry to registry, like `crane copy`: every blob is streamed from the
     * source's `GET` straight into the destination's upload (no temporary files, a fixed buffer per transfer), or
     * mounted if both repositories are in the same registry; manifests are copied byte-exact, so with
     * [PlatformFilter.all] (the default) the digest stays the same. A platform subset ([CopyOptions.platforms]) is
     * copied as a new index (or a single manifest for [PlatformFilter.single]), which **changes the digest**.
     * [CopyOptions.referrers] copies signatures, SBOMs and other referrers too.
     *
     * The source is read with this client, the destination written with [CopyOptions.destination] if set.
     *
     * @throws NotFoundException if the source or one of its blobs does not exist
     * @throws PlatformNotFoundException if the image has no manifest for the requested platforms
     * @throws DigestMismatchException if source content does not match its digest
     */
    @Throws(InterruptedException::class)
    public fun copy(source: ImageReference, destination: ImageReference, options: CopyOptions): TransferResult {
        val target = options.destination ?: client
        val repository = source.repositoryRef
        val root = client.manifest(source)
        val resolver = resolver(repository, root)
        val graph = resolver.graph(descriptorOf(root), root, options.platforms)
        val sameRegistry =
            options.mount && repository.registry == destination.registry && repository != destination.repositoryRef
        val mountFrom = repository.takeIf { sameRegistry }
        val parallelism = options.parallelism ?: minOf(DOWNLOADS, client.maxParallelTransfers)
        val result = copyGraph(
            graph,
            resolver,
            repository,
            Pusher(target, destination, parallelism, options.progress, mountFrom),
        )
        if (options.referrers) copyReferrers(
            graph,
            repository,
            destination,
            target,
            parallelism,
            options.progress,
            mountFrom,
        )
        return result
    }

    private fun copyGraph(
        graph: ImageGraph,
        resolver: Resolver,
        repository: RepositoryRef,
        pusher: Pusher,
    ): TransferResult =
        pusher.push(graph, SourceStreams(client, repository, resolver))

    /** Copies the referrers of every manifest of [graph], and theirs, to the repository of [destination]. */
    private fun copyReferrers(
        graph: ImageGraph,
        repository: RepositoryRef,
        destination: ImageReference,
        target: RegistryClient,
        parallelism: Int,
        progress: ProgressListener,
        mountFrom: RepositoryRef?,
    ) {
        val seen = graph.manifests.mapTo(HashSet()) { it.descriptor.digest }
        val subjects = ArrayDeque(seen)
        while (subjects.isNotEmpty()) {
            val subject = subjects.removeFirst()
            for (referrer in client.referrers(repository, subject)) {
                if (!seen.add(referrer.digest)) continue
                val manifest = client.manifest(repository.withDigest(referrer.digest))
                val resolver = resolver(repository, manifest)
                val referrerGraph = resolver.graph(descriptorOf(manifest), manifest, PlatformFilter.all())
                val pusher = Pusher(
                    target,
                    destination.repositoryRef.withDigest(referrer.digest),
                    parallelism,
                    progress,
                    mountFrom,
                )
                copyGraph(referrerGraph, resolver, repository, pusher)
                subjects += referrer.digest
                referrerGraph.manifests.forEach { if (seen.add(it.descriptor.digest)) subjects += it.descriptor.digest }
            }
        }
    }

    private fun resolver(repository: RepositoryRef, root: ManifestResponse): Resolver =
        Resolver(RegistryReader(client, repository)).also { it.remember(root) }

    private fun descriptorOf(manifest: ManifestResponse) =
        Descriptor(manifest.mediaType, manifest.digest, manifest.size.toLong())

    override fun toString(): String = "ImageOperations($client)"

    private companion object {
        /** Parallel downloads of `docker pull`. */
        const val DOWNLOADS = 3
    }
}

/**
 * The blobs of a copy: configs from the [resolver]'s cache, everything else as verifying blob streams of the source
 * registry. Remembers the failure a source stream threw, so the copy reports it instead of the broken upload it
 * caused, and closes what is left open after each blob.
 */
private class SourceStreams(
    private val client: RegistryClient,
    private val repository: RepositoryRef,
    private val resolver: Resolver,
) : BlobProvider {
    private val open = ConcurrentHashMap<Digest, ConcurrentLinkedQueue<InputStream>>()
    private val failures = ConcurrentHashMap<Digest, KircException>()

    /**
     * The whole blob is a verifying stream; a part (a chunk of a chunked upload, or a retry from an offset) is
     * requested with `Range` and not verified by the client, the destination verifies the digest of the whole blob
     * when the upload completes.
     */
    override fun open(descriptor: Descriptor): BlobSource = resolver.cachedBlob(descriptor) ?: BlobSource.ranged(
        { offset, length ->
            val input = if (offset == 0L && (length == null || length == descriptor.size)) {
                client.blob(repository, descriptor.digest)
            } else {
                client.blobRange(repository, descriptor.digest, offset, length)
            }
            val stream = Recording(descriptor.digest, input)
            open.computeIfAbsent(descriptor.digest) { ConcurrentLinkedQueue() } += stream
            stream
        },
        descriptor.size, descriptor.digest,
    )

    override fun release(descriptor: Descriptor) {
        open.remove(descriptor.digest)?.forEach {
            try {
                it.close()
            } catch (_: IOException) {
                // nothing left to release
            } catch (_: KircException) {
                // the failure was already reported by the read
            }
        }
    }

    override fun failure(descriptor: Descriptor, error: Throwable): Throwable =
        if (error is InterruptedException) error else failures.remove(descriptor.digest) ?: error

    private inner class Recording(private val digest: Digest, input: InputStream) : FilterInputStream(input) {
        override fun read(): Int = record { super.read() }

        override fun read(b: ByteArray, off: Int, len: Int): Int = record { super.read(b, off, len) }

        override fun skip(n: Long): Long = record { super.skip(n) }

        override fun markSupported(): Boolean = false

        private inline fun <T> record(block: () -> T): T = try {
            block()
        } catch (e: KircException) {
            failures.putIfAbsent(digest, e)
            throw e
        }
    }
}
