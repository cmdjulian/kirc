package de.cmdjulian.kirc.kotlin

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.CopyOption
import de.cmdjulian.kirc.image.ExportOption
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.image.ProgressListener
import de.cmdjulian.kirc.image.PullOption
import de.cmdjulian.kirc.image.PushOption
import de.cmdjulian.kirc.image.TransferOption
import de.cmdjulian.kirc.image.TransferResult
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.RepositoryRef
import java.io.OutputStream
import java.nio.file.Path

// Named arguments for the options of the image operations: each extension translates its arguments to the options of
// the member it calls (`null`, `false` for `referrers` and `true` for `mount` add none, so the core's defaults apply).
// A call without named options or trailing lambda resolves to the member, which takes the same arguments.
//
// The trailing `progress` lambda is a ProgressListener: it runs on the transfer threads, several at once, so it must
// be thread-safe and fast; an exception thrown by it fails the transfer.

/**
 * Pulls [reference] into the OCI image layout directory [target], see [ImageOperations.pull].
 *
 * @param platforms which platforms to pull; `null` for this machine's, like `docker pull`
 * @param parallelism how many blobs are downloaded at once; `null` for the default (3)
 * @param progress receives the progress of every blob, on the transfer threads (several at once)
 */
public fun ImageOperations.pull(
    reference: ImageReference,
    target: Path,
    platforms: PlatformFilter? = null,
    parallelism: Int? = null,
    progress: ProgressListener? = null,
): TransferResult = pull(reference, target, *pullOptions(platforms, parallelism, progress))

/** See [pull]; [reference] is parsed with [ImageReference.parse]. */
public fun ImageOperations.pull(
    reference: String,
    target: Path,
    platforms: PlatformFilter? = null,
    parallelism: Int? = null,
    progress: ProgressListener? = null,
): TransferResult = pull(reference, target, *pullOptions(platforms, parallelism, progress))

/** Pulls [reference] into [sink], see [ImageOperations.pull] and the overload with a layout directory for the arguments. */
public fun ImageOperations.pull(
    reference: ImageReference,
    sink: ImageSink,
    platforms: PlatformFilter? = null,
    parallelism: Int? = null,
    progress: ProgressListener? = null,
): TransferResult = pull(reference, sink, *pullOptions(platforms, parallelism, progress))

/** See [pull]; [reference] is parsed with [ImageReference.parse]. */
public fun ImageOperations.pull(
    reference: String,
    sink: ImageSink,
    platforms: PlatformFilter? = null,
    parallelism: Int? = null,
    progress: ProgressListener? = null,
): TransferResult = pull(reference, sink, *pullOptions(platforms, parallelism, progress))

/**
 * Pushes the image archive file or OCI layout directory [source] to [reference], see [ImageOperations.push].
 *
 * @param platforms which platforms of the source to push; `null` for all
 * @param parallelism how many blobs are uploaded at once; `null` for [RegistryClient.maxParallelTransfers]
 * @param layerCompression how uncompressed layers of an image archive are compressed while they are pushed; `null`
 *   for [Compression.GZIP], see [PushOption]
 * @param mountFrom a repository of the target registry to mount blobs from instead of uploading them, see
 *   [PushOption.mountFrom]; for a name use [RepositoryRef.parse], e.g.
 *   `mountFrom = RepositoryRef.parse("registry.example.com/team/base")` (it takes no `String`, so that
 *   the push overloads stay unambiguous)
 * @param progress receives the progress of every blob, on the transfer threads (several at once)
 */
public fun ImageOperations.push(
    reference: ImageReference,
    source: Path,
    platforms: PlatformFilter? = null,
    parallelism: Int? = null,
    layerCompression: Compression? = null,
    mountFrom: RepositoryRef? = null,
    progress: ProgressListener? = null,
): TransferResult = push(reference, source, *pushOptions(platforms, parallelism, layerCompression, mountFrom, progress))

/** See [push]; [reference] is parsed with [ImageReference.parse]. */
public fun ImageOperations.push(
    reference: String,
    source: Path,
    platforms: PlatformFilter? = null,
    parallelism: Int? = null,
    layerCompression: Compression? = null,
    mountFrom: RepositoryRef? = null,
    progress: ProgressListener? = null,
): TransferResult = push(reference, source, *pushOptions(platforms, parallelism, layerCompression, mountFrom, progress))

/**
 * Pushes the image archive file or OCI layout directory [source] to the reference it was saved as, see
 * [ImageOperations.push] and the overload with a reference for the arguments.
 */
public fun ImageOperations.push(
    source: Path,
    platforms: PlatformFilter? = null,
    parallelism: Int? = null,
    layerCompression: Compression? = null,
    mountFrom: RepositoryRef? = null,
    progress: ProgressListener? = null,
): TransferResult = push(source, *pushOptions(platforms, parallelism, layerCompression, mountFrom, progress))

/** Pushes [source] to [reference], see [ImageOperations.push] and the overload with a [Path] for the arguments. */
public fun ImageOperations.push(
    reference: ImageReference,
    source: ImageSource,
    platforms: PlatformFilter? = null,
    parallelism: Int? = null,
    layerCompression: Compression? = null,
    mountFrom: RepositoryRef? = null,
    progress: ProgressListener? = null,
): TransferResult = push(reference, source, *pushOptions(platforms, parallelism, layerCompression, mountFrom, progress))

/** See [push]; [reference] is parsed with [ImageReference.parse]. */
public fun ImageOperations.push(
    reference: String,
    source: ImageSource,
    platforms: PlatformFilter? = null,
    parallelism: Int? = null,
    layerCompression: Compression? = null,
    mountFrom: RepositoryRef? = null,
    progress: ProgressListener? = null,
): TransferResult = push(reference, source, *pushOptions(platforms, parallelism, layerCompression, mountFrom, progress))

/**
 * Copies [source] to [destination], registry to registry, see [ImageOperations.copy].
 *
 * @param platforms which platforms to copy; `null` for all (keeps the digest), a subset changes the digest
 * @param parallelism how many blobs are copied at once; `null` for the default (3)
 * @param referrers whether referrers (signatures, SBOMs, attestations) are copied too, see [CopyOption.INCLUDE_REFERRERS]
 * @param mount whether blobs are mounted when both repositories are in the same registry, see [CopyOption.NO_MOUNT]
 * @param destinationClient the client that writes [destination] (not closed), see [CopyOption.destinationClient];
 *   `null` for this one
 * @param progress receives the progress of every blob, on the transfer threads (several at once)
 */
public fun ImageOperations.copy(
    source: ImageReference,
    destination: ImageReference,
    platforms: PlatformFilter? = null,
    parallelism: Int? = null,
    referrers: Boolean = false,
    mount: Boolean = true,
    destinationClient: RegistryClient? = null,
    progress: ProgressListener? = null,
): TransferResult = copy(source, destination, *copyOptions(platforms, parallelism, referrers, mount, destinationClient, progress))

/** See [copy]; the references are parsed with [ImageReference.parse]. */
public fun ImageOperations.copy(
    source: String,
    destination: String,
    platforms: PlatformFilter? = null,
    parallelism: Int? = null,
    referrers: Boolean = false,
    mount: Boolean = true,
    destinationClient: RegistryClient? = null,
    progress: ProgressListener? = null,
): TransferResult = copy(source, destination, *copyOptions(platforms, parallelism, referrers, mount, destinationClient, progress))

/**
 * Exports [reference] into the image archive file [target], see [ImageOperations.export].
 *
 * @param format the layout of the archive; `null` for [ArchiveFormat.DOCKER_25]
 * @param compression the compression of the whole archive; `null` for [Compression.NONE]
 * @param platforms which platforms to export; `null` for this machine's
 * @param progress receives the progress of every blob, on the transfer thread
 */
public fun ImageOperations.export(
    reference: ImageReference,
    target: Path,
    format: ArchiveFormat? = null,
    compression: Compression? = null,
    platforms: PlatformFilter? = null,
    progress: ProgressListener? = null,
): TransferResult = export(reference, target, *exportOptions(format, compression, platforms, progress))

/** See [export]; [reference] is parsed with [ImageReference.parse]. */
public fun ImageOperations.export(
    reference: String,
    target: Path,
    format: ArchiveFormat? = null,
    compression: Compression? = null,
    platforms: PlatformFilter? = null,
    progress: ProgressListener? = null,
): TransferResult = export(reference, target, *exportOptions(format, compression, platforms, progress))

/** Exports [references] into one image archive file [target], see [ImageOperations.export] and the overload with one reference. */
public fun ImageOperations.export(
    references: List<ImageReference>,
    target: Path,
    format: ArchiveFormat? = null,
    compression: Compression? = null,
    platforms: PlatformFilter? = null,
    progress: ProgressListener? = null,
): List<TransferResult> = export(references, target, *exportOptions(format, compression, platforms, progress))

/** See [export]; [references] are parsed with [ImageReference.parse]. */
@JvmName("exportNames")
public fun ImageOperations.export(
    references: List<String>,
    target: Path,
    format: ArchiveFormat? = null,
    compression: Compression? = null,
    platforms: PlatformFilter? = null,
    progress: ProgressListener? = null,
): List<TransferResult> = export(references.map(ImageReference::parse), target, *exportOptions(format, compression, platforms, progress))

/** Exports [reference] into an image archive written to [output] (not closed), see [ImageOperations.export]. */
public fun ImageOperations.export(
    reference: ImageReference,
    output: OutputStream,
    format: ArchiveFormat? = null,
    compression: Compression? = null,
    platforms: PlatformFilter? = null,
    progress: ProgressListener? = null,
): TransferResult = export(reference, output, *exportOptions(format, compression, platforms, progress))

/** See [export]; [reference] is parsed with [ImageReference.parse]. */
public fun ImageOperations.export(
    reference: String,
    output: OutputStream,
    format: ArchiveFormat? = null,
    compression: Compression? = null,
    platforms: PlatformFilter? = null,
    progress: ProgressListener? = null,
): TransferResult = export(reference, output, *exportOptions(format, compression, platforms, progress))

/** Exports [references] into one image archive written to [output] (not closed), see [ImageOperations.export]. */
public fun ImageOperations.export(
    references: List<ImageReference>,
    output: OutputStream,
    format: ArchiveFormat? = null,
    compression: Compression? = null,
    platforms: PlatformFilter? = null,
    progress: ProgressListener? = null,
): List<TransferResult> = export(references, output, *exportOptions(format, compression, platforms, progress))

/** See [export]; [references] are parsed with [ImageReference.parse]. */
@JvmName("exportNames")
public fun ImageOperations.export(
    references: List<String>,
    output: OutputStream,
    format: ArchiveFormat? = null,
    compression: Compression? = null,
    platforms: PlatformFilter? = null,
    progress: ProgressListener? = null,
): List<TransferResult> = export(references.map(ImageReference::parse), output, *exportOptions(format, compression, platforms, progress))

private fun pullOptions(platforms: PlatformFilter?, parallelism: Int?, progress: ProgressListener?): Array<PullOption> =
    listOfNotNull<PullOption>(
        platforms,
        parallelism?.let(TransferOption::parallelism),
        progress?.let(TransferOption::progress),
    ).toTypedArray()

private fun pushOptions(
    platforms: PlatformFilter?,
    parallelism: Int?,
    layerCompression: Compression?,
    mountFrom: RepositoryRef?,
    progress: ProgressListener?,
): Array<PushOption> = listOfNotNull<PushOption>(
    platforms,
    parallelism?.let(TransferOption::parallelism),
    layerCompression,
    mountFrom?.let { PushOption.mountFrom(it) },
    progress?.let(TransferOption::progress),
).toTypedArray()

private fun copyOptions(
    platforms: PlatformFilter?,
    parallelism: Int?,
    referrers: Boolean,
    mount: Boolean,
    destinationClient: RegistryClient?,
    progress: ProgressListener?,
): Array<CopyOption> = listOfNotNull<CopyOption>(
    platforms,
    parallelism?.let(TransferOption::parallelism),
    CopyOption.INCLUDE_REFERRERS.takeIf { referrers },
    CopyOption.NO_MOUNT.takeUnless { mount },
    destinationClient?.let(CopyOption::destinationClient),
    progress?.let(TransferOption::progress),
).toTypedArray()

private fun exportOptions(
    format: ArchiveFormat?,
    compression: Compression?,
    platforms: PlatformFilter?,
    progress: ProgressListener?,
): Array<ExportOption> = listOfNotNull<ExportOption>(format, compression, platforms, progress?.let(TransferOption::progress)).toTypedArray()
