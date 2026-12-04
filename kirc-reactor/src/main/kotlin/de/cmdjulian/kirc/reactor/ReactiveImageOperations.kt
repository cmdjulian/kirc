package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.image.CopyOption
import de.cmdjulian.kirc.image.ExportOption
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.PullOption
import de.cmdjulian.kirc.image.PushOption
import de.cmdjulian.kirc.image.ResolvedImage
import de.cmdjulian.kirc.image.TransferResult
import de.cmdjulian.kirc.model.ConfigResponse
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.model.PlatformMatcher
import reactor.core.publisher.Mono
import java.io.OutputStream
import java.nio.file.Path

/**
 * The [ImageOperations] for Reactor: a twin returning a lazy [Mono] with the same name and parameters for every
 * method, run on the virtual threads of the [ReactiveRegistryClient] it came from ([ReactiveRegistryClient.images]).
 * Threads, cancellation and thread locals behave as described there: disposing a pull, push, copy or export interrupts
 * its transfers and aborts their HTTP exchanges; a disposed export to a [Path] leaves no file, one to an
 * [OutputStream] leaves it incomplete. Progress listeners, sinks and sources run on virtual threads and may block.
 */
public class ReactiveImageOperations internal constructor(
    /** The blocking operations this facade calls. */
    public val blocking: ImageOperations,
    private val threads: VirtualThreadScheduler,
) {
    /** See [ImageOperations.resolve]. */
    public fun resolve(reference: ImageReference): Mono<ResolvedImage> = threads.mono { blocking.resolve(reference) }

    /** See [ImageOperations.resolve]. */
    public fun resolve(reference: String): Mono<ResolvedImage> = threads.mono { blocking.resolve(reference) }

    /** See [ImageOperations.resolve]. */
    public fun resolve(reference: ImageReference, platform: Platform): Mono<ResolvedImage> =
        threads.mono { blocking.resolve(reference, platform) }

    /** See [ImageOperations.resolve]. */
    public fun resolve(reference: ImageReference, matcher: PlatformMatcher): Mono<ResolvedImage> =
        threads.mono { blocking.resolve(reference, matcher) }

    /** See [ImageOperations.resolve]. */
    public fun resolve(reference: String, platform: Platform): Mono<ResolvedImage> = threads.mono { blocking.resolve(reference, platform) }

    /** See [ImageOperations.resolve]. */
    public fun resolve(reference: String, matcher: PlatformMatcher): Mono<ResolvedImage> =
        threads.mono { blocking.resolve(reference, matcher) }

    /** See [ImageOperations.resolveAll]. */
    public fun resolveAll(reference: ImageReference): Mono<List<ResolvedImage>> = threads.mono { blocking.resolveAll(reference) }

    /** See [ImageOperations.resolveAll]. */
    public fun resolveAll(reference: String): Mono<List<ResolvedImage>> = threads.mono { blocking.resolveAll(reference) }

    /** See [ImageOperations.exists]. */
    public fun exists(reference: ImageReference): Mono<Boolean> = threads.mono { blocking.exists(reference) }

    /** See [ImageOperations.exists]. */
    public fun exists(reference: String): Mono<Boolean> = threads.mono { blocking.exists(reference) }

    /** See [ImageOperations.manifestDigest]. */
    public fun manifestDigest(reference: ImageReference): Mono<Digest> = threads.mono { blocking.manifestDigest(reference) }

    /** See [ImageOperations.manifestDigest]. */
    public fun manifestDigest(reference: String): Mono<Digest> = threads.mono { blocking.manifestDigest(reference) }

    /** See [ImageOperations.config]. */
    public fun config(reference: ImageReference): Mono<ConfigResponse> = threads.mono { blocking.config(reference) }

    /** See [ImageOperations.config]. */
    public fun config(reference: String): Mono<ConfigResponse> = threads.mono { blocking.config(reference) }

    /** See [ImageOperations.config]. */
    public fun config(reference: ImageReference, platform: Platform): Mono<ConfigResponse> =
        threads.mono { blocking.config(reference, platform) }

    /** See [ImageOperations.config]. */
    public fun config(reference: String, platform: Platform): Mono<ConfigResponse> = threads.mono { blocking.config(reference, platform) }

    /** See [ImageOperations.config]. */
    public fun config(reference: ImageReference, matcher: PlatformMatcher): Mono<ConfigResponse> =
        threads.mono { blocking.config(reference, matcher) }

    /** See [ImageOperations.config]. */
    public fun config(reference: String, matcher: PlatformMatcher): Mono<ConfigResponse> =
        threads.mono { blocking.config(reference, matcher) }

    /** See [ImageOperations.deleteManifest]. */
    public fun deleteManifest(reference: ImageReference): Mono<Void> = threads.void { blocking.deleteManifest(reference) }

    /** See [ImageOperations.deleteManifest]. */
    public fun deleteManifest(reference: String): Mono<Void> = threads.void { blocking.deleteManifest(reference) }

    /** See [ImageOperations.pull]. */
    public fun pull(reference: ImageReference, target: Path, vararg options: PullOption): Mono<TransferResult> =
        threads.mono { blocking.pull(reference, target, *options) }

    /** See [ImageOperations.pull]. */
    public fun pull(reference: String, target: Path, vararg options: PullOption): Mono<TransferResult> =
        threads.mono { blocking.pull(reference, target, *options) }

    /** See [ImageOperations.pull]; [sink] is called on virtual threads. */
    public fun pull(reference: ImageReference, sink: ImageSink, vararg options: PullOption): Mono<TransferResult> =
        threads.mono { blocking.pull(reference, sink, *options) }

    /** See [ImageOperations.pull]; [sink] is called on virtual threads. */
    public fun pull(reference: String, sink: ImageSink, vararg options: PullOption): Mono<TransferResult> =
        threads.mono { blocking.pull(reference, sink, *options) }

    /** See [ImageOperations.push]. */
    public fun push(reference: ImageReference, source: Path, vararg options: PushOption): Mono<TransferResult> =
        threads.mono { blocking.push(reference, source, *options) }

    /** See [ImageOperations.push]. */
    public fun push(reference: String, source: Path, vararg options: PushOption): Mono<TransferResult> =
        threads.mono { blocking.push(reference, source, *options) }

    /** See [ImageOperations.push]. */
    public fun push(source: Path, vararg options: PushOption): Mono<TransferResult> = threads.mono { blocking.push(source, *options) }

    /** See [ImageOperations.push]; [source] is read on virtual threads. */
    public fun push(reference: ImageReference, source: ImageSource, vararg options: PushOption): Mono<TransferResult> =
        threads.mono { blocking.push(reference, source, *options) }

    /** See [ImageOperations.push]; [source] is read on virtual threads. */
    public fun push(reference: String, source: ImageSource, vararg options: PushOption): Mono<TransferResult> =
        threads.mono { blocking.push(reference, source, *options) }

    /** See [ImageOperations.export]; [output] is written on a virtual thread. */
    public fun export(reference: ImageReference, output: OutputStream, vararg options: ExportOption): Mono<TransferResult> =
        threads.mono { blocking.export(reference, output, *options) }

    /** See [ImageOperations.export]; [output] is written on a virtual thread. */
    public fun export(reference: String, output: OutputStream, vararg options: ExportOption): Mono<TransferResult> =
        threads.mono { blocking.export(reference, output, *options) }

    /** See [ImageOperations.export]; [output] is written on a virtual thread. */
    public fun export(references: List<ImageReference>, output: OutputStream, vararg options: ExportOption): Mono<List<TransferResult>> =
        threads.mono { blocking.export(references, output, *options) }

    /** See [ImageOperations.export]. */
    public fun export(reference: ImageReference, target: Path, vararg options: ExportOption): Mono<TransferResult> =
        threads.mono { blocking.export(reference, target, *options) }

    /** See [ImageOperations.export]. */
    public fun export(reference: String, target: Path, vararg options: ExportOption): Mono<TransferResult> =
        threads.mono { blocking.export(reference, target, *options) }

    /** See [ImageOperations.export]. */
    public fun export(references: List<ImageReference>, target: Path, vararg options: ExportOption): Mono<List<TransferResult>> =
        threads.mono { blocking.export(references, target, *options) }

    /** See [ImageOperations.copy]. */
    public fun copy(source: ImageReference, destination: ImageReference, vararg options: CopyOption): Mono<TransferResult> =
        threads.mono { blocking.copy(source, destination, *options) }

    /** See [ImageOperations.copy]. */
    public fun copy(source: String, destination: String, vararg options: CopyOption): Mono<TransferResult> =
        threads.mono { blocking.copy(source, destination, *options) }

    override fun toString(): String = "ReactiveImageOperations($blocking)"
}
