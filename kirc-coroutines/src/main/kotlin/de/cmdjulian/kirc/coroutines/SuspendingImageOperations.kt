package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.image.CopyOptions
import de.cmdjulian.kirc.image.ExportOptions
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PullOptions
import de.cmdjulian.kirc.image.PushOptions
import de.cmdjulian.kirc.image.ResolvedImage
import de.cmdjulian.kirc.image.TransferResult
import de.cmdjulian.kirc.model.ConfigResponse
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import java.io.OutputStream
import java.nio.file.Path

/**
 * The [ImageOperations] for coroutines: a `suspend` twin with the same name and parameters for every method, run on
 * the virtual threads of the [SuspendingRegistryClient] it came from ([SuspendingRegistryClient.images]). Threads,
 * cancellation and thread locals behave as described there: cancelling a pull, push, copy or export interrupts its
 * transfers and aborts their HTTP exchanges; a cancelled export to a [Path] leaves no file, one to an [OutputStream]
 * leaves it incomplete. Progress listeners, sinks and sources run on virtual threads and may block.
 */
public class SuspendingImageOperations internal constructor(
    /** The blocking operations this facade calls. */
    public val blocking: ImageOperations,
    private val threads: VirtualThreads,
) {
    /** See [ImageOperations.resolve]. */
    public suspend fun resolve(reference: ImageReference): ResolvedImage = threads.onVirtualThread { blocking.resolve(reference) }

    /** See [ImageOperations.resolve]. */
    public suspend fun resolve(reference: String): ResolvedImage = threads.onVirtualThread { blocking.resolve(reference) }

    /** See [ImageOperations.resolve]. */
    public suspend fun resolve(reference: ImageReference, platform: Platform): ResolvedImage = threads.onVirtualThread { blocking.resolve(reference, platform) }

    /** See [ImageOperations.resolve]. */
    public suspend fun resolve(reference: ImageReference, matcher: PlatformMatcher): ResolvedImage = threads.onVirtualThread { blocking.resolve(reference, matcher) }

    /** See [ImageOperations.resolve]. */
    public suspend fun resolve(reference: String, platform: Platform): ResolvedImage = threads.onVirtualThread { blocking.resolve(reference, platform) }

    /** See [ImageOperations.resolveAll]. */
    public suspend fun resolveAll(reference: ImageReference): List<ResolvedImage> = threads.onVirtualThread { blocking.resolveAll(reference) }

    /** See [ImageOperations.resolveAll]. */
    public suspend fun resolveAll(reference: String): List<ResolvedImage> = threads.onVirtualThread { blocking.resolveAll(reference) }

    /** See [ImageOperations.exists]. */
    public suspend fun exists(reference: ImageReference): Boolean = threads.onVirtualThread { blocking.exists(reference) }

    /** See [ImageOperations.exists]. */
    public suspend fun exists(reference: String): Boolean = threads.onVirtualThread { blocking.exists(reference) }

    /** See [ImageOperations.manifestDigest]. */
    public suspend fun manifestDigest(reference: ImageReference): Digest = threads.onVirtualThread { blocking.manifestDigest(reference) }

    /** See [ImageOperations.manifestDigest]. */
    public suspend fun manifestDigest(reference: String): Digest = threads.onVirtualThread { blocking.manifestDigest(reference) }

    /** See [ImageOperations.config]. */
    public suspend fun config(reference: ImageReference): ConfigResponse = threads.onVirtualThread { blocking.config(reference) }

    /** See [ImageOperations.config]. */
    public suspend fun config(reference: String): ConfigResponse = threads.onVirtualThread { blocking.config(reference) }

    /** See [ImageOperations.config]. */
    public suspend fun config(reference: ImageReference, platform: Platform): ConfigResponse = threads.onVirtualThread { blocking.config(reference, platform) }

    /** See [ImageOperations.config]. */
    public suspend fun config(reference: String, platform: Platform): ConfigResponse = threads.onVirtualThread { blocking.config(reference, platform) }

    /** See [ImageOperations.config]. */
    public suspend fun config(reference: ImageReference, matcher: PlatformMatcher): ConfigResponse = threads.onVirtualThread { blocking.config(reference, matcher) }

    /** See [ImageOperations.deleteManifest]. */
    public suspend fun deleteManifest(reference: ImageReference): Unit = threads.onVirtualThread { blocking.deleteManifest(reference) }

    /** See [ImageOperations.pull]. */
    public suspend fun pull(reference: ImageReference, target: Path): TransferResult = threads.onVirtualThread { blocking.pull(reference, target) }

    /** See [ImageOperations.pull]. */
    public suspend fun pull(reference: String, target: Path): TransferResult = threads.onVirtualThread { blocking.pull(reference, target) }

    /** See [ImageOperations.pull]. */
    public suspend fun pull(reference: ImageReference, target: Path, options: PullOptions): TransferResult =
        threads.onVirtualThread { blocking.pull(reference, target, options) }

    /** See [ImageOperations.pull]. */
    public suspend fun pull(reference: String, target: Path, options: PullOptions): TransferResult =
        threads.onVirtualThread { blocking.pull(reference, target, options) }

    /** See [ImageOperations.pull]; [sink] is called on virtual threads. */
    public suspend fun pull(reference: ImageReference, sink: ImageSink): TransferResult = threads.onVirtualThread { blocking.pull(reference, sink) }

    /** See [ImageOperations.pull]; [sink] is called on virtual threads. */
    public suspend fun pull(reference: ImageReference, sink: ImageSink, options: PullOptions): TransferResult =
        threads.onVirtualThread { blocking.pull(reference, sink, options) }

    /** See [ImageOperations.push]. */
    public suspend fun push(reference: ImageReference, source: Path): TransferResult = threads.onVirtualThread { blocking.push(reference, source) }

    /** See [ImageOperations.push]. */
    public suspend fun push(reference: String, source: Path): TransferResult = threads.onVirtualThread { blocking.push(reference, source) }

    /** See [ImageOperations.push]. */
    public suspend fun push(reference: ImageReference, source: Path, options: PushOptions): TransferResult =
        threads.onVirtualThread { blocking.push(reference, source, options) }

    /** See [ImageOperations.push]. */
    public suspend fun push(reference: String, source: Path, options: PushOptions): TransferResult =
        threads.onVirtualThread { blocking.push(reference, source, options) }

    /** See [ImageOperations.push]. */
    public suspend fun push(source: Path): TransferResult = threads.onVirtualThread { blocking.push(source) }

    /** See [ImageOperations.push]. */
    public suspend fun push(source: Path, options: PushOptions): TransferResult = threads.onVirtualThread { blocking.push(source, options) }

    /** See [ImageOperations.push]; [source] is read on virtual threads. */
    public suspend fun push(reference: ImageReference, source: ImageSource): TransferResult = threads.onVirtualThread { blocking.push(reference, source) }

    /** See [ImageOperations.push]; [source] is read on virtual threads. */
    public suspend fun push(reference: ImageReference, source: ImageSource, options: PushOptions): TransferResult =
        threads.onVirtualThread { blocking.push(reference, source, options) }

    /** See [ImageOperations.export]; [output] is written on a virtual thread. */
    public suspend fun export(reference: ImageReference, output: OutputStream): TransferResult = threads.onVirtualThread { blocking.export(reference, output) }

    /** See [ImageOperations.export]; [output] is written on a virtual thread. */
    public suspend fun export(reference: String, output: OutputStream): TransferResult = threads.onVirtualThread { blocking.export(reference, output) }

    /** See [ImageOperations.export]; [output] is written on a virtual thread. */
    public suspend fun export(reference: ImageReference, output: OutputStream, options: ExportOptions): TransferResult =
        threads.onVirtualThread { blocking.export(reference, output, options) }

    /** See [ImageOperations.export]; [output] is written on a virtual thread. */
    public suspend fun export(reference: String, output: OutputStream, options: ExportOptions): TransferResult =
        threads.onVirtualThread { blocking.export(reference, output, options) }

    /** See [ImageOperations.export]; [output] is written on a virtual thread. */
    public suspend fun export(references: List<ImageReference>, output: OutputStream, options: ExportOptions): List<TransferResult> =
        threads.onVirtualThread { blocking.export(references, output, options) }

    /** See [ImageOperations.export]. */
    public suspend fun export(reference: ImageReference, target: Path): TransferResult = threads.onVirtualThread { blocking.export(reference, target) }

    /** See [ImageOperations.export]. */
    public suspend fun export(reference: String, target: Path): TransferResult = threads.onVirtualThread { blocking.export(reference, target) }

    /** See [ImageOperations.export]. */
    public suspend fun export(reference: ImageReference, target: Path, options: ExportOptions): TransferResult =
        threads.onVirtualThread { blocking.export(reference, target, options) }

    /** See [ImageOperations.export]. */
    public suspend fun export(reference: String, target: Path, options: ExportOptions): TransferResult =
        threads.onVirtualThread { blocking.export(reference, target, options) }

    /** See [ImageOperations.export]. */
    public suspend fun export(references: List<ImageReference>, target: Path, options: ExportOptions): List<TransferResult> =
        threads.onVirtualThread { blocking.export(references, target, options) }

    /** See [ImageOperations.copy]. */
    public suspend fun copy(source: ImageReference, destination: ImageReference): TransferResult = threads.onVirtualThread { blocking.copy(source, destination) }

    /** See [ImageOperations.copy]. */
    public suspend fun copy(source: String, destination: String): TransferResult = threads.onVirtualThread { blocking.copy(source, destination) }

    /** See [ImageOperations.copy]. */
    public suspend fun copy(source: String, destination: String, options: CopyOptions): TransferResult =
        threads.onVirtualThread { blocking.copy(source, destination, options) }

    /** See [ImageOperations.copy]. */
    public suspend fun copy(source: ImageReference, destination: ImageReference, options: CopyOptions): TransferResult =
        threads.onVirtualThread { blocking.copy(source, destination, options) }

    override fun toString(): String = "SuspendingImageOperations($blocking)"
}
