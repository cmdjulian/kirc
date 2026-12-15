package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.archive.ArchiveImageSource
import de.cmdjulian.kirc.archive.ArchiveWriter
import de.cmdjulian.kirc.archive.ExportImage
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.docker.DaemonImageSource
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.ConfigResponse
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.DigestingInputStream
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import de.cmdjulian.kirc.model.RepositoryRef
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong

/**
 * High-level image operations like the Docker daemon performs them: resolve a platform, pull, push and copy images,
 * and export images to or import them from archives like `docker save` and `docker load` (see [export], [push] with
 * a [Path] and [ImageArchive]). Get it from [RegistryClient.images]; it uses that client's connections, credentials
 * and settings.
 *
 * Transfers move blobs in parallel on virtual threads (3 downloads, 5 uploads by default, like Docker; see
 * [TransferOption.parallelism]), stream every blob through a fixed buffer (never into memory, and without temporary
 * files except where an [ImageSink] writes them or when [export] prefetches additional blobs in parallel into
 * owner-only spool files), verify every digest, resume broken downloads with `Range` requests and report progress to a
 * [ProgressListener]. The first failing blob cancels the others and its exception is thrown; interrupting the calling
 * thread aborts all transfers and throws `InterruptedException`, no thread outlives a call.
 *
 * References are passed parsed: turn a `String` into an [ImageReference] with [ImageReference.parse]. Pulls, pushes,
 * copies and exports take their options as trailing arguments, like `java.nio.file.Files.copy` does ([PullOption],
 * [PushOption], [CopyOption], [ExportOption]):
 * `images.pull(ImageReference.parse("busybox"), target, PlatformFilter.all(), TransferOption.parallelism(4))` in Kotlin and
 * Java alike; options left out keep their defaults, an option kind given twice throws `IllegalArgumentException`.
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

    /**
     * The image [reference] points to for [platform], chosen like `docker pull --platform` ([PlatformMatcher.only]:
     * `linux/arm64` also accepts `linux/arm/v8` and lower if there is no `arm64` image, the closest first). A single
     * image manifest must match too.
     *
     * @throws NotFoundException if the reference does not exist
     * @throws PlatformNotFoundException if there is no manifest for [platform]; it lists the available ones
     */
    @Throws(InterruptedException::class)
    public fun resolve(reference: ImageReference, platform: Platform): ResolvedImage = resolve(reference, PlatformFilter.single(platform))

    /** The image of [reference] [matcher] prefers, see [resolve]. */
    @Throws(InterruptedException::class)
    public fun resolve(reference: ImageReference, matcher: PlatformMatcher): ResolvedImage =
        resolve(reference, PlatformFilter.single(matcher))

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

    /** Whether [reference] exists (a `HEAD` of the manifest). */
    @Throws(InterruptedException::class)
    public fun exists(reference: ImageReference): Boolean = client.headManifest(reference) != null

    /**
     * The digest of the manifest or index [reference] points to: `HEAD`, or a `GET` and its sha256 if the registry
     * does not send `Docker-Content-Digest`. This is the digest `docker pull` prints and `crane digest` returns.
     *
     * @throws NotFoundException if the reference does not exist
     */
    @Throws(InterruptedException::class)
    public fun manifestDigest(reference: ImageReference): Digest =
        client.headManifest(reference)?.digest ?: throw NotFoundException("manifest $reference not found")

    /** The config of the image of [reference] for this machine, see [resolve]. */
    @Throws(InterruptedException::class)
    public fun config(reference: ImageReference): ConfigResponse = resolve(reference).config

    /** The config of the image of [reference] for [platform], see [resolve]. */
    @Throws(InterruptedException::class)
    public fun config(reference: ImageReference, platform: Platform): ConfigResponse = resolve(reference, platform).config

    /** The config of the image of [reference] [matcher] prefers, see [resolve]. */
    @Throws(InterruptedException::class)
    public fun config(reference: ImageReference, matcher: PlatformMatcher): ConfigResponse = resolve(reference, matcher).config

    /** Deletes the manifest [reference] points to; a tag is resolved to its digest first, see [RegistryClient.deleteManifest]. */
    @Throws(InterruptedException::class)
    public fun deleteManifest(reference: ImageReference) {
        client.deleteManifest(reference)
    }

    // --------------------------------------------------------------------------------------------------------- pull

    /**
     * Pulls [reference] into the OCI image layout directory [target] (created if needed; an existing layout is added
     * to, blobs it has are not downloaded again), see [ImageSink.ociLayout] and the overload with a sink.
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun pull(reference: ImageReference, target: Path, vararg options: PullOption): TransferResult {
        // resolved first, so invalid options fail before the layout is created
        val settings = PullSettings.of(options)
        return pull(reference, ImageSink.ociLayout(target), settings)
    }

    /**
     * Pulls [reference] into [sink]: downloads every blob the sink lacks (in parallel, digests verified, streamed into
     * [ImageSink.writeBlob]), then hands it the manifests and calls [ImageSink.finish]. Without [options] it pulls the
     * image for this machine like `docker pull`; see [PullOption] for what they change.
     *
     * @throws NotFoundException if the reference or one of its blobs does not exist
     * @throws PlatformNotFoundException if the image has no manifest for the requested platforms
     * @throws DigestMismatchException if content does not match its digest
     * @throws IOException if the sink fails
     * @throws IllegalArgumentException if [options] holds an option kind twice
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun pull(reference: ImageReference, sink: ImageSink, vararg options: PullOption): TransferResult =
        pull(reference, sink, PullSettings.of(options))

    private fun pull(reference: ImageReference, sink: ImageSink, settings: PullSettings): TransferResult {
        val repository = reference.repositoryRef
        val root = client.manifest(reference)
        val resolver = resolver(repository, root)
        val graph = resolver.graph(descriptorOf(root), root, settings.platforms)
        return pullGraph(
            reference,
            graph,
            resolver,
            sink,
            settings.parallelism?.let { minOf(it, client.maxParallelTransfers) } ?: minOf(DOWNLOADS, client.maxParallelTransfers),
            settings.progress,
        ) { descriptor, consumer ->
            client.blob(repository, descriptor.digest, descriptor.size, consumer)
        }
    }

    // --------------------------------------------------------------------------------------------------------- push

    /**
     * Pushes the image of [source] to [reference]: an OCI image layout directory ([ImageSource.ociLayout], which must
     * hold one image) or an image archive file ([ImageArchive.source], e.g. from `docker save`, plain, gzip or zstd
     * compressed, which must hold one image; for several, open it and push [ImageArchive.ArchiveImage.source]).
     * Uncompressed archive layers are compressed with gzip by default (`Compression.GZIP`); pass [Compression.NONE] for
     * a byte-identical push. See the overload with an [ImageSource] and [PushOption].
     *
     * @throws de.cmdjulian.kirc.CorruptArchiveException if the archive or layout is malformed
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun push(reference: ImageReference, source: Path, vararg options: PushOption): TransferResult {
        val settings = PushSettings.of(options)
        if (!Files.isRegularFile(source)) return push(reference, ImageSource.ociLayout(source), settings)
        return ImageArchive.open(source).use { push(reference, it.source(), settings) }
    }

    /**
     * Pushes the image of [source] (an image archive file or OCI layout directory, see the overload with a reference)
     * to the reference it was saved as: the repository tag of the archive's image (`busybox:1.37.0` becomes
     * `docker.io/library/busybox:1.37.0`) or the `io.containerd.image.name` of the layout's image.
     *
     * @throws IllegalArgumentException if the image has no name
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun push(source: Path, vararg options: PushOption): TransferResult {
        val settings = PushSettings.of(options)
        if (!Files.isRegularFile(source)) {
            val layout = ImageSource.ociLayout(source)
            val name = layout.root().annotations[Annotations.CONTAINERD_IMAGE_NAME]
                ?: throw IllegalArgumentException(
                    "the image of $source has no ${Annotations.CONTAINERD_IMAGE_NAME} annotation, pass a reference",
                )
            return push(ImageReference.parse(name), layout, settings)
        }
        return ImageArchive.open(source).use { archive ->
            val image = archive.image()
            val reference = image.reference
                ?: throw IllegalArgumentException("the image of $source has no repository tag, pass a reference")
            push(reference, image.source(), settings)
        }
    }

    /**
     * Pushes [source] to [reference] like `docker push`: every blob (in parallel) is checked with `HEAD` and skipped
     * if the repository has it, mounted from [PushOption.mountFrom] if possible, else uploaded; then the manifests
     * are pushed byte-exact, children by digest and the root by the tag of [reference] (by digest if it has none). A
     * manifest with a `subject` pushed to a registry without referrers API is added to the referrers tag
     * (`sha256-<hex>`) of its subject, as the distribution spec asks clients to. Without [options] it pushes all
     * platforms; see [PushOption] for what they change.
     *
     * @throws DigestMismatchException if content of [source] does not match its digest
     * @throws IOException if [source] cannot be read
     * @throws IllegalArgumentException if [options] holds an option kind twice
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun push(reference: ImageReference, source: ImageSource, vararg options: PushOption): TransferResult =
        push(reference, source, PushSettings.of(options))

    private fun push(reference: ImageReference, source: ImageSource, settings: PushSettings): TransferResult {
        val root = source.root()
        val resolver = Resolver(SourceReader(source))
        val graph = resolver.graph(root, resolver.manifest(root), settings.platforms)
        val parallelism = minOf(settings.parallelism ?: client.maxParallelTransfers, client.maxParallelTransfers)
        val archiveSource = when (source) {
            is ArchiveImageSource -> source
            is DaemonImageSource -> source.archiveSource
            else -> null
        }
        if (archiveSource != null) {
            // layers compressed on the fly, diff ids checked; a compressed archive is read one blob at a time, at most
            // two layers are compressed with zstd at once (its encoder buffers 8 MiB)
            val plan = archiveSource.plan(graph, resolver, settings.layerCompression)
            val pusher =
                Pusher(client, reference, minOf(parallelism, plan.maxParallel), settings.progress, settings.mountFrom)
            return pusher.push(plan.graph, plan.blobs)
        }
        val pusher = Pusher(client, reference, parallelism, settings.progress, settings.mountFrom)
        return pusher.push(
            graph,
            object : BlobProvider {
                override fun open(descriptor: Descriptor): BlobSource = resolver.cachedBlob(descriptor) ?: source.blob(descriptor)
            },
        )
    }

    // ------------------------------------------------------------------------------------------------------- export

    /** Exports [reference] to [output], see the overload with several references. */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(reference: ImageReference, output: OutputStream, vararg options: ExportOption): TransferResult =
        export(listOf(reference), output, *options).single()

    /**
     * Exports [references] into one image archive written to [output] (not closed), like `docker save` does with
     * local images. Without [options] it writes a Docker 25+ archive (which every Docker version loads), uncompressed,
     * with the image for this machine of every reference; see [ExportOption] for the format, the compression of the
     * whole archive and the platforms. Blobs shared by the images are written once.
     *
     * With default download parallelism (3, or [TransferOption.parallelism] > 1), the largest blob is streamed directly
     * into the archive while up to `N - 1` further blobs are prefetched concurrently into owner-only temporary spool
     * files (capped by a 512 MiB byte budget), verified before they are appended, and deleted as soon as they are
     * written or on any error/interrupt; `TransferOption.parallelism(1)` streams every blob directly with no temporary
     * files and deterministic entry order. Manifests and indexes keep their original bytes, layers are written as the
     * registry stores them (gzip or zstd). `index.json` names each reference with the annotations
     * `io.containerd.image.name` and `org.opencontainers.image.ref.name`, `manifest.json` lists its tag as `RepoTags`.
     *
     * If a blob fails (e.g. [DigestMismatchException]), the exception is thrown and [output] holds an incomplete
     * archive.
     *
     * @return one result per reference, in order; [TransferResult.transferredBytes] counts the blob bytes downloaded
     *   for it (blobs shared with an earlier reference count there)
     * @throws NotFoundException if a reference or one of its blobs does not exist
     * @throws PlatformNotFoundException if an image has no manifest for the requested platforms
     * @throws IllegalArgumentException if [references] is empty or [options] holds an option kind twice
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(references: List<ImageReference>, output: OutputStream, vararg options: ExportOption): List<TransferResult> =
        export(references, output, ExportSettings.of(options))

    private fun export(references: List<ImageReference>, output: OutputStream, settings: ExportSettings): List<TransferResult> {
        require(references.isNotEmpty()) { "no references to export" }
        require(references.size == 1 || settings.savedAs == null) {
            "ExportOption.savedAs requires a single reference (got ${references.size})"
        }
        val images = references.map { reference ->
            val root = client.manifest(reference)
            val resolver = resolver(reference.repositoryRef, root)
            ExportImage(reference, resolver.graph(descriptorOf(root), root, settings.platforms), resolver)
        }
        val parallelism =
            settings.parallelism?.let { minOf(it, client.maxParallelTransfers) } ?: minOf(DOWNLOADS, client.maxParallelTransfers)
        val transferred = ArchiveWriter(settings, parallelism).write(output, images) { image, descriptor, consumer ->
            client.blob(image.reference.repositoryRef, descriptor.digest, descriptor.size, consumer)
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

    /** Exports [reference] to the file [target], see the overload with several references. */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(reference: ImageReference, target: Path, vararg options: ExportOption): TransferResult =
        export(listOf(reference), target, *options).single()

    /**
     * Exports [references] into the archive file [target], see the overload with an `OutputStream`. The archive is
     * written next to [target] and moved into place when it is complete, so a failed export leaves no file behind. A
     * [target] that exists and is no regular file (a pipe such as `/dev/fd/63` or `/dev/null`) or is a link to an open
     * file descriptor (`/dev/stdout`) is written directly; a symbolic link to a file is kept and the file it points to
     * replaced.
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun export(references: List<ImageReference>, target: Path, vararg options: ExportOption): List<TransferResult> {
        // resolved first, so invalid options fail before a file is created
        val settings = ExportSettings.of(options)
        var results: List<TransferResult> = emptyList()
        OciLayout.writeAtomically(target.toAbsolutePath()) { results = export(references, it, settings) }
        return results
    }

    // --------------------------------------------------------------------------------------------------------- copy

    /**
     * Copies [source] to [destination], registry to registry, like `crane copy`: every blob is streamed from the
     * source's `GET` straight into the destination's upload (no temporary files, a fixed buffer per transfer), or
     * mounted if both repositories are in the same registry; manifests are copied byte-exact, so without a
     * [PlatformFilter] (all platforms) the digest stays the same. A platform subset is copied as a new index (or a
     * single manifest for [PlatformFilter.single]), which **changes the digest**. [CopyOption.INCLUDE_REFERRERS]
     * copies signatures, SBOMs and other referrers too; see [CopyOption] for all options.
     *
     * The source is read with this client, the destination written with [CopyOption.destinationClient] if given.
     *
     * @throws NotFoundException if the source or one of its blobs does not exist
     * @throws PlatformNotFoundException if the image has no manifest for the requested platforms
     * @throws DigestMismatchException if source content does not match its digest
     * @throws IllegalArgumentException if [options] holds an option kind twice
     */
    @Throws(InterruptedException::class)
    public fun copy(source: ImageReference, destination: ImageReference, vararg options: CopyOption): TransferResult {
        val settings = CopySettings.of(options)
        val target = settings.destination ?: client
        val repository = source.repositoryRef
        val root = client.manifest(source)
        val resolver = resolver(repository, root)
        val graph = resolver.graph(descriptorOf(root), root, settings.platforms)
        val sameRegistry =
            settings.mount && repository.registry == destination.registry && repository != destination.repositoryRef
        val mountFrom = repository.takeIf { sameRegistry }
        val parallelism =
            settings.parallelism?.let { minOf(it, client.maxParallelTransfers) } ?: minOf(DOWNLOADS, client.maxParallelTransfers)
        val result = copyGraph(
            graph,
            resolver,
            repository,
            Pusher(target, destination, parallelism, settings.progress, mountFrom),
        )
        if (settings.referrers) {
            copyReferrers(graph, repository, destination, target, parallelism, settings.progress, mountFrom)
        }
        return result
    }

    private fun copyGraph(graph: ImageGraph, resolver: Resolver, repository: RepositoryRef, pusher: Pusher): TransferResult =
        pusher.push(graph, SourceStreams(client, repository, resolver))

    /** Copies the referrers of every manifest of [graph], and theirs, to the repository of [destination]. */
    @Suppress("LongParameterList") // the copy's settings, passed down from copy()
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

    private fun descriptorOf(manifest: ManifestResponse) = Descriptor(manifest.mediaType, manifest.digest, manifest.size.toLong())

    override fun toString(): String = "ImageOperations($client)"

    public companion object {
        /** Parallel downloads of `docker pull`. */
        private const val DOWNLOADS = 3

        /** Copies an image from [source] into the OCI image layout directory [target] without a registry. */
        @Throws(IOException::class, InterruptedException::class)
        public fun copy(source: ImageSource, target: Path, reference: ImageReference, vararg options: PullOption): TransferResult {
            val settings = PullSettings.of(options)
            return copy(source, ImageSink.ociLayout(target), reference, settings)
        }

        /** Copies an image from [source] into [sink] without a registry. */
        @Throws(IOException::class, InterruptedException::class)
        public fun copy(source: ImageSource, sink: ImageSink, reference: ImageReference, vararg options: PullOption): TransferResult =
            copy(source, sink, reference, PullSettings.of(options))

        private fun copy(source: ImageSource, sink: ImageSink, reference: ImageReference, settings: PullSettings): TransferResult {
            val root = source.root()
            val resolver = Resolver(SourceReader(source))
            val graph = resolver.graph(root, resolver.manifest(root), settings.platforms)
            val archiveSource = when (source) {
                is ArchiveImageSource -> source
                is DaemonImageSource -> source.archiveSource
                else -> null
            }
            val sequential = archiveSource != null && !archiveSource.archive.randomAccess
            val ordered = if (sequential) {
                ImageGraph(graph.root, graph.manifests, graph.blobs.sortedBy { archiveSource.archive.ordinal(it.digest) })
            } else {
                graph
            }
            return pullGraph(
                reference,
                ordered,
                resolver,
                sink,
                if (sequential) 1 else (settings.parallelism ?: DOWNLOADS),
                settings.progress,
            ) { descriptor, consumer ->
                readVerified(resolver, source, descriptor, consumer)
            }
        }

        /** Exports an image from [source] into an archive file [target] without a registry. */
        @Throws(IOException::class, InterruptedException::class)
        public fun export(source: ImageSource, reference: ImageReference, target: Path, vararg options: ExportOption): TransferResult {
            val settings = ExportSettings.of(options)
            lateinit var result: TransferResult
            OciLayout.writeAtomically(target.toAbsolutePath()) { out ->
                result = export(source, reference, out, settings)
            }
            return result
        }

        /** Exports an image from [source] into an archive written to [output] (not closed) without a registry. */
        @Throws(IOException::class, InterruptedException::class)
        public fun export(
            source: ImageSource,
            reference: ImageReference,
            output: OutputStream,
            vararg options: ExportOption,
        ): TransferResult = export(source, reference, output, ExportSettings.of(options))

        private fun export(
            source: ImageSource,
            reference: ImageReference,
            output: OutputStream,
            settings: ExportSettings,
        ): TransferResult {
            val root = source.root()
            val resolver = Resolver(SourceReader(source))
            val graph = resolver.graph(root, resolver.manifest(root), settings.platforms)
            val archiveSource = when (source) {
                is ArchiveImageSource -> source
                is DaemonImageSource -> source.archiveSource
                else -> null
            }
            val ordered = if (archiveSource != null && !archiveSource.archive.randomAccess) {
                ImageGraph(graph.root, graph.manifests, graph.blobs.sortedBy { archiveSource.archive.ordinal(it.digest) })
            } else {
                graph
            }
            val transferred =
                ArchiveWriter(settings).write(output, listOf(ExportImage(reference, ordered, resolver))) { _, descriptor, consumer ->
                    readVerified(resolver, source, descriptor, consumer)
                }
            return TransferResult(reference, ordered.root, ordered.manifests.map { it.descriptor }, ordered.blobs, transferred.single())
        }

        private fun readVerified(resolver: Resolver, source: ImageSource, descriptor: Descriptor, consumer: (InputStream) -> Unit) {
            val blob = resolver.cachedBlob(descriptor) ?: source.blob(descriptor)
            val stream = DigestingInputStream(blob.open(0L, null), descriptor.digest, descriptor.size)
            var ok = false
            try {
                consumer(stream)
                ok = true
            } finally {
                if (ok) stream.close() else stream.abort()
            }
        }

        @Suppress("LongParameterList") // the pull's settings, shared by pull() and copy()
        private fun pullGraph(
            reference: ImageReference,
            graph: ImageGraph,
            resolver: Resolver,
            sink: ImageSink,
            parallelism: Int,
            listener: ProgressListener,
            fetchBlob: (Descriptor, (InputStream) -> Unit) -> Unit,
        ): TransferResult {
            // a name the layout cannot store fails before the first blob is written, not after the whole transfer
            (sink as? OciLayoutSink)?.requireStorable(reference)
            val transferred = AtomicLong()
            graph.blobs.forEach { BlobProgress(listener, it, graph.blobs.size).queued() }
            Transfers.run(
                parallelism,
                graph.blobs.map { descriptor ->
                    {
                        val progress = BlobProgress(listener, descriptor, graph.blobs.size)
                        if (sink.contains(descriptor)) {
                            progress.finished(ProgressEvent.Kind.EXISTED)
                        } else {
                            val config = resolver.cachedConfig(descriptor.digest)
                            if (config != null) {
                                sink.writeBlob(descriptor, progress.track(ByteArrayInputStream(config.rawBytes)))
                            } else {
                                fetchBlob(descriptor) { sink.writeBlob(descriptor, progress.track(it)) }
                            }
                            progress.finished(ProgressEvent.Kind.COMPLETED)
                            transferred.addAndGet(descriptor.size)
                        }
                    }
                },
            )
            graph.manifests.forEach { sink.writeManifest(it.descriptor, it.bytes) }
            sink.finish(reference, graph.root)
            return TransferResult(reference, graph.root, graph.manifests.map { it.descriptor }, graph.blobs, transferred.get())
        }
    }
}
