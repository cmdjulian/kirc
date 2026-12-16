package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.RepositoryRef
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * At most this much of a registry blob is still read when its stream is closed, so the client's blob cache gets the
 * whole blob: a decompressor stops before the end of the compressed stream (a gzip trailer, the padding of a tar); a
 * walk that stops early leaves more, which is not read.
 */
private const val DRAIN_LIMIT_BYTES: Long = 1L shl 20
private const val DRAIN_BUFFER = 64 * 1024

/**
 * [input], the blob of [layer], reporting what is read of it to [progress] as one layer of the running transfer:
 * started at the first byte, advanced every [ProgressEvent.PROGRESS_STEP] bytes, done at its end or when closed (a
 * walk that stops early). [totalLayers] is the number of layers the transfer reads, when known. A [RegistryBlobStream]
 * the library reports as read from the blob cache is reported as cached.
 */
internal fun reportingRead(input: InputStream, layer: Descriptor, progress: OperationProgress, totalLayers: Int? = null): InputStream =
    if (progress === OperationProgress.None) {
        input
    } else {
        val key = layer.digest.hex.take(LayerProgress.KEY_LENGTH)
        val cached: () -> Boolean = if (input is RegistryBlobStream) input::cached else { -> false }
        ReportingInputStream(input, key, layer.size, totalLayers, progress, cached)
    }

@Suppress("LongParameterList") // the layer's key, size and cache state, and where it reports to
private class ReportingInputStream(
    input: InputStream,
    private val key: String,
    private val total: Long,
    private val totalLayers: Int?,
    private val progress: OperationProgress,
    private val cached: () -> Boolean,
) : FilterInputStream(input) {
    private var bytes = 0L
    private var reported = 0L
    private var started = false
    private var done = false

    override fun read(): Int = super.read().also { if (it < 0) complete() else count(1) }

    override fun read(b: ByteArray, off: Int, len: Int): Int =
        super.read(b, off, len).also { if (it < 0) complete() else count(it.toLong()) }

    override fun skip(n: Long): Long = super.skip(n).also(::count)

    override fun close() {
        try {
            super.close()
        } finally {
            complete()
        }
    }

    private fun count(n: Long) {
        if (done) return
        bytes += n
        if (!started) {
            started = true
            report(ProgressEvent.Kind.STARTED)
        } else if (bytes - reported >= ProgressEvent.PROGRESS_STEP) {
            reported = bytes
            report(ProgressEvent.Kind.PROGRESS)
        }
    }

    private fun complete() {
        if (done) return
        done = true
        if (!started) report(ProgressEvent.Kind.STARTED)
        progress.layer(LayerProgress(ProgressEvent.Kind.COMPLETED, key, total, total, totalLayers, cached = cached()))
    }

    private fun report(kind: ProgressEvent.Kind) =
        progress.layer(LayerProgress(kind, key, minOf(bytes, total), total, totalLayers, cached = cached()))
}

/**
 * Blob [descriptor] of [repository], read with [client] (through its blob cache, if it has one). With [drain] (the
 * client has a cache), a stream closed less than [DRAIN_LIMIT_BYTES] before its end reads the rest first, so the cache
 * gets the whole blob; see [RegistryBlobStream].
 */
internal fun openRegistryBlob(client: RegistryClient, repository: RepositoryRef, descriptor: Descriptor, drain: Boolean): InputStream {
    val cached = AtomicBoolean()
    val input = client.blob(repository, descriptor) { event -> if (event.isCached) cached.set(true) }
    return RegistryBlobStream(input, descriptor.size, drain, cached)
}

/**
 * The blob stream [input] of a registry client: [cached] tells whether the library reported it as read from the client's blob
 * cache. With [drain], closing it less than [DRAIN_LIMIT_BYTES] before the end of the blob ([size]) reads the rest
 * (which verifies the blob and lets the cache keep it); a failure doing so only leaves the blob uncached. Draining
 * blocks the closing thread for at most that much of a read, which is why only the CLI does it, on streams it owns.
 */
internal class RegistryBlobStream(
    input: InputStream,
    private val size: Long,
    private val drain: Boolean,
    private val cachedFlag: AtomicBoolean,
) : FilterInputStream(input) {
    /** Whether the library reported the blob as read from the client's blob cache (known from the first read on). */
    val cached: Boolean get() = cachedFlag.get()

    private var bytes = 0L
    private var ended = false

    override fun read(): Int = super.read().also { if (it < 0) ended = true else bytes++ }

    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it < 0) ended = true else bytes += it }

    // skipped bytes are read, so a drain on close still knows where the blob ends
    override fun skip(n: Long): Long {
        if (n <= 0) return 0
        val buffer = ByteArray(minOf(n, DRAIN_BUFFER.toLong()).toInt())
        val read = read(buffer, 0, buffer.size)
        return if (read < 0) 0 else read.toLong()
    }

    override fun markSupported(): Boolean = false

    override fun close() {
        try {
            if (drain && !ended && nearEnd()) drainRest()
        } finally {
            super.close()
        }
    }

    /** Whether less than [DRAIN_LIMIT_BYTES] of the blob are left, and the closing thread is not cancelled. */
    private fun nearEnd(): Boolean = size - bytes in 1..DRAIN_LIMIT_BYTES && !Thread.currentThread().isInterrupted

    private fun drainRest() {
        val buffer = ByteArray(DRAIN_BUFFER)
        try {
            while (read(buffer, 0, buffer.size) >= 0) {
                // reading to the end verifies the blob and commits it to the cache
            }
        } catch (_: IOException) {
            // the read already got what it wanted
        } catch (_: KircException) {
            // a mismatch at the end: the library did not cache it
        }
    }
}
