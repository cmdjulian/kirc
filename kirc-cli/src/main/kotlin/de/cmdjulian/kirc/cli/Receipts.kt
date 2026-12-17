package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand

/**
 * Whether a write command (`copy`, `sync`, `delete`) prints its one-line receipt on stdout: not with `--quiet`, and
 * on a terminal only when no progress view already showed the finished steps. A script or CI log (stdout not a
 * terminal) always gets it, so it can tell what was written without `--json`.
 */
internal fun CoreSuspendingCliktCommand.printsReceipt(quiet: Boolean, stdoutIsTerminal: () -> Boolean = ::stdoutIsTerminal): Boolean =
    !quiet && !globalConfig().quiet && (!stdoutIsTerminal() || !progressEnabled())

/** Whether stdout is a terminal. */
internal fun stdoutIsTerminal(): Boolean = DiveTui.isStdoutTerminal()

/** The one-line receipt of a copy: `Copied SRC -> DEST (1 manifest, 3 blobs, 3.2 MiB transferred)`. */
internal fun copyReceiptLine(receipt: CopyOutput): String {
    val verb = when (receipt.action) {
        "transferred" -> "Copied"
        else -> receipt.action.replaceFirstChar { it.uppercase() }
    }
    return "$verb ${receipt.source} -> ${receipt.destination} " +
        "(${transferText(receipt.manifests, receipt.blobs, receipt.transferredBytes)})"
}

/** The one-line receipt of a sync: `Synced 2 tags from SRC to DEST (2 manifests, 6 blobs, 7.1 MiB transferred)`. */
internal fun syncReceiptLine(receipt: SyncOutput): String {
    val tags = receipt.tags
    val transfer = transferText(tags.sumOf { it.manifests }, tags.sumOf { it.blobs }, tags.sumOf { it.transferredBytes })
    return "Synced ${counted(tags.size, "tag", "tags")} from ${receipt.source} to ${receipt.destination} ($transfer)"
}

/**
 * Whether `delete` prints its receipt: always unless `--quiet`, since its line says what the progress view cannot
 * (the tags a digest delete took along).
 */
internal fun CoreSuspendingCliktCommand.printsDeleteReceipt(quiet: Boolean = false): Boolean = !quiet && !globalConfig().quiet

/**
 * The one-line receipt of a delete, [deleteSummary] as a sentence: `Deleted ghcr.io/org/app:old (sha256:…)`, plus the
 * tags a digest delete took along.
 */
internal fun deleteReceiptLine(receipt: DeleteOutput): String = deleteSummary(receipt).replaceFirstChar { it.uppercase() }

private fun transferText(manifests: Int, blobs: Int, bytes: Long): String =
    "${counted(manifests, "manifest", "manifests")}, ${counted(blobs, "blob", "blobs")}, ${ProgressRenderer.formatBytes(bytes)} transferred"

private fun counted(count: Int, one: String, many: String): String = "$count ${if (count == 1) one else many}"
