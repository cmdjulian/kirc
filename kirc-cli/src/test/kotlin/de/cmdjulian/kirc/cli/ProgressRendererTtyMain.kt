package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.image.ProgressEvent

/**
 * Renders a few blobs with a [ProgressRenderer] built with its defaults (console mode and width detected from the real
 * terminal). [ProgressRendererTtyTest] runs it in a pseudo terminal, so the defaults see a real TTY.
 */
internal object ProgressRendererTtyMain {
    @JvmStatic
    fun main(args: Array<String>) {
        ProgressRenderer(quiet = false, spinnerIntervalMs = 0L).use { renderer ->
            val total = 1023L * 1024L * 1024L
            for (key in listOf("aaaaaaaaaaaa", "bbbbbbbbbbbb", "cccccccccccc")) {
                renderer.onBlobEvent(ProgressEvent.Kind.STARTED, key, 0L, total, totalBlobs = 3)
                renderer.onBlobEvent(ProgressEvent.Kind.PROGRESS, key, total / 2, total, totalBlobs = 3)
            }
            for (key in listOf("aaaaaaaaaaaa", "bbbbbbbbbbbb", "cccccccccccc")) {
                renderer.onBlobEvent(ProgressEvent.Kind.COMPLETED, key, total, total, totalBlobs = 3)
            }
            renderer.finish(ProgressRenderer.formatSummary(1, 3, 3 * total, "pulled"))
        }
    }
}
