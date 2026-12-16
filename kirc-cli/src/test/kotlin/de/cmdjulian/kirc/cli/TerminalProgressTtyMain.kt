package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.LayerProgress
import de.cmdjulian.kirc.image.ProgressEvent

/**
 * Shows a step and a transfer of a few layers with a [TerminalProgress] built with its defaults (shown when stderr is a
 * terminal, width detected from the real terminal). [TerminalProgressTtyTest] runs it in a pseudo terminal, so the
 * defaults see a real TTY.
 */
internal object TerminalProgressTtyMain {
    @JvmStatic
    fun main(args: Array<String>) {
        TerminalProgress(frameMillis = 0L).use { progress ->
            progress.step("Resolving registry.example.com/some/rather/long/repository/name:with-a-long-tag")
            progress.transfer("Copying", finalizing = "writing layout...")
            val total = 1023L * 1024L * 1024L
            for (key in listOf("aaaaaaaaaaaa", "bbbbbbbbbbbb", "cccccccccccc")) {
                progress.layer(LayerProgress(ProgressEvent.Kind.STARTED, key, 0L, total, totalBlobs = 3))
                progress.layer(LayerProgress(ProgressEvent.Kind.PROGRESS, key, total / 2, total, totalBlobs = 3))
                progress.tick()
            }
            for (key in listOf("aaaaaaaaaaaa", "bbbbbbbbbbbb", "cccccccccccc")) {
                progress.layer(LayerProgress(ProgressEvent.Kind.COMPLETED, key, total, total, totalBlobs = 3))
            }
        }
    }
}
