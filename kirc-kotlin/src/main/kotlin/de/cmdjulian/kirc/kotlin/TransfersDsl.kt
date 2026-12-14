package de.cmdjulian.kirc.kotlin

import de.cmdjulian.kirc.client.RegistryClient

/** The blob transfers of the high-level operations. `null` keeps the default. */
@KircDsl
public class TransfersDsl internal constructor() {
    /**
     * The maximum number of parallel blob transfers (default 5), also the size of the default transport's client pool;
     * see [RegistryClient.Builder.maxParallelTransfers]. A cap per operation: the `parallelism` of an operation
     * ([de.cmdjulian.kirc.image.TransferOption.parallelism]) is clamped to it. Operations running at the same time each
     * get their own transfers, so two concurrent pulls can run up to twice this many.
     */
    public var maxParallel: Int? = null

    /**
     * Uploads blobs of known size in chunks of this many bytes instead of one streamed request; `null` (default)
     * streams. See [RegistryClient.Builder.chunkSize].
     */
    public var chunkSize: Long? = null

    internal fun applyTo(builder: RegistryClient.Builder) {
        maxParallel?.let(builder::maxParallelTransfers)
        chunkSize?.let(builder::chunkSize)
    }
}
