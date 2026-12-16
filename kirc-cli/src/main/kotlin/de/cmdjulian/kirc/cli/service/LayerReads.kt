package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.model.Descriptor
import java.io.FilterInputStream
import java.io.InputStream

/**
 * [input], the blob of [layer], reporting what is read of it to [progress] as one layer of the running transfer:
 * started at the first byte, advanced every [ProgressEvent.PROGRESS_STEP] bytes, done at its end or when closed (a
 * walk that stops early). [totalLayers] is the number of layers the transfer reads, when known. A [CachedBlobStream]
 * is reported as cached.
 */
internal fun reportingRead(input: InputStream, layer: Descriptor, progress: OperationProgress, totalLayers: Int? = null): InputStream =
    if (progress === OperationProgress.None) {
        input
    } else {
        val key = layer.digest.hex.take(LayerProgress.KEY_LENGTH)
        ReportingInputStream(input, key, layer.size, totalLayers, progress, cached = input is CachedBlobStream)
    }

@Suppress("LongParameterList") // the layer's key, size and cache state, and where it reports to
private class ReportingInputStream(
    input: InputStream,
    private val key: String,
    private val total: Long,
    private val totalLayers: Int?,
    private val progress: OperationProgress,
    private val cached: Boolean,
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
        progress.layer(LayerProgress(ProgressEvent.Kind.COMPLETED, key, total, total, totalLayers, cached = cached))
    }

    private fun report(kind: ProgressEvent.Kind) =
        progress.layer(LayerProgress(kind, key, minOf(bytes, total), total, totalLayers, cached = cached))
}
