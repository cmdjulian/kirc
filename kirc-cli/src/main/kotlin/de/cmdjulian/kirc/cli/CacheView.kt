package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import de.cmdjulian.kirc.cli.service.CachedBlob
import de.cmdjulian.kirc.cli.service.plural
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** The width of the usage bar of the cache views. */
private const val USAGE_BAR_WIDTH = 24

/** The largest blobs `cache ls` lists. */
private const val LARGEST_BLOBS = 5

private const val PERCENT = 100.0
private const val WARN_SHARE = 0.75
private const val FULL_SHARE = 0.9
private const val SHORT_DIGEST = 12

/**
 * The view of `cache ls`: where the cache is, a bar of its size against the limit, its blobs (when the oldest and the
 * newest was last used) and the largest of [blobs]. [now] is the current time in epoch millis.
 */
internal fun renderCacheLs(
    output: CacheLsOutput,
    blobs: List<CachedBlob>,
    view: ReportView = ReportView(),
    now: Long = System.currentTimeMillis(),
): String {
    view.section("Blob cache")
    val lastUsed = blobs.map { it.lastUsed }
    view.keyValues(
        listOf(
            "Path" to sanitizeForTerminal(output.path),
            "Used" to usage(output.bytes, output.limit, view.colored),
            "Blobs" to buildString {
                append(output.blobs)
                if (lastUsed.isNotEmpty()) {
                    append(gray(" · last used ${ago(lastUsed.max(), now)}, least recently ${ago(lastUsed.min(), now)}"))
                }
            },
            "Limit" to limitText(output.limit) + gray("  (kirc system config set cache.max; the least recently used blobs go first)"),
        ),
    )
    if (blobs.isNotEmpty()) {
        val largest = blobs.take(LARGEST_BLOBS)
        view.section(if (blobs.size > largest.size) "Largest blobs (${largest.size} of ${blobs.size})" else "Blobs (${blobs.size})")
        view.table(
            listOf(
                TableColumn("Digest", whole = true),
                TableColumn("Size", whole = true, right = true, style = { green(it) }),
                TableColumn("Share", whole = true, right = true),
                TableColumn("Last used", style = { gray(it) }),
            ),
            largest.map { blob ->
                listOf(
                    blob.digest.substringAfter(':').take(SHORT_DIGEST),
                    ProgressRenderer.formatBytes(blob.size),
                    if (output.bytes > 0) String.format(Locale.ROOT, "%5.1f%%", blob.size * PERCENT / output.bytes) else "",
                    "${timestamp(blob.lastUsed)} (${ago(blob.lastUsed, now)})",
                )
            },
        )
    }
    return view.text()
}

/** The receipt of `cache prune`: what was removed, and the cache's usage before and after. */
internal fun renderCachePrune(output: CachePruneOutput, view: ReportView = ReportView()): String {
    view.section("Blob cache pruned")
    view.keyValues(
        listOf(
            "Removed" to "${bold(blobCount(output.removed))} · ${ProgressRenderer.formatBytes(output.freedBytes)}" +
                if (output.all) gray("  (--all)") else "",
            "Before" to "${usage(output.bytesBefore, output.limit, view.colored)} ${gray("· ${blobCount(output.blobsBefore)}")}",
            "After" to "${usage(output.bytes, output.limit, view.colored)} ${gray("· ${blobCount(output.blobs)}")}",
            "Path" to sanitizeForTerminal(output.path),
        ),
    )
    return view.text()
}

/**
 * `██████░░░░  3.2 GiB of 10.0 GiB (32%)`: [bytes] against [limit], the bar green, yellow from 75% and red from 90%; a
 * cache over its limit shows a full bar. Without colors the bar alone carries it. A limit of 0 has no bar.
 */
internal fun usage(bytes: Long, limit: Long, colored: Boolean = true): String {
    if (limit <= 0L) return "${ProgressRenderer.formatBytes(bytes)} ${gray("(limit 0: no blobs are added)")}"
    val share = bytes.toDouble() / limit
    val filled = (share * USAGE_BAR_WIDTH).let { if (bytes > 0) maxOf(it.toInt(), 1) else 0 }.coerceAtMost(USAGE_BAR_WIDTH)
    val style = when {
        share >= FULL_SHARE -> red
        share >= WARN_SHARE -> yellow
        else -> green
    }
    val bar = (if (colored) style("█".repeat(filled)) else "█".repeat(filled)) + gray("░".repeat(USAGE_BAR_WIDTH - filled))
    val percent = String.format(Locale.ROOT, "%.0f%%", share * PERCENT)
    return "$bar  ${bold(ProgressRenderer.formatBytes(bytes))} of ${ProgressRenderer.formatBytes(limit)} ($percent)"
}

/** The limit as `10.0 GiB`, or what `0` means. */
internal fun limitText(limit: Long): String = if (limit == 0L) "0 (no blobs are added)" else ProgressRenderer.formatBytes(limit)

private fun blobCount(count: Int): String = plural(count, "blob")

private val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT)

private fun timestamp(millis: Long): String = TIMESTAMP.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()))

/** `just now`, `5 min ago`, `3 h ago`, `2 days ago`: how long before [now] [millis] was. */
internal fun ago(millis: Long, now: Long): String {
    val elapsed = Duration.ofMillis((now - millis).coerceAtLeast(0))
    return when {
        elapsed.toMinutes() < 1 -> "just now"
        elapsed.toHours() < 1 -> "${elapsed.toMinutes()} min ago"
        elapsed.toDays() < 1 -> "${elapsed.toHours()} h ago"
        elapsed.toDays() == 1L -> "1 day ago"
        else -> "${elapsed.toDays()} days ago"
    }
}
