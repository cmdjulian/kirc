package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.cli.service.CACHE_MAX_ENV
import de.cmdjulian.kirc.cli.service.DiskBlobCache
import de.cmdjulian.kirc.cli.service.PruneResult
import de.cmdjulian.kirc.cli.service.USER_CACHE_DIR_HELP
import kotlinx.serialization.Serializable
import java.nio.file.Path

/** `kirc cache`: the local blob cache that layer reads of registry images go through. */
internal class CacheCommand : CoreSuspendingCliktCommand(name = "cache") {
    init {
        subcommands(CacheLsCommand(), CachePruneCommand())
    }

    override fun help(context: Context): String = "Show or prune the local blob cache."

    override fun helpEpilog(context: Context): String = """
        |Layers and configs read from registries (analyze, diff, dive, scan, inspect, ls, verify, artifact
        |sbom/provenance/list/show/cache/cat/pull, copy/sync from a registry, and the sources of mutate and index create)
        |are kept in `blobs` under $USER_CACHE_DIR_HELP, checked against their digest, so reading them again costs no
        |download (`kirc cache ls` shows the path). Manifests always come from the registry.
        |
        |The cache holds at most 10 GiB; `$CACHE_MAX_ENV` sets another limit (e.g. `500M`, `20G`; `0` adds nothing).
        |The least recently used blobs are removed first. `--no-cache` on a command neither reads nor adds blobs.
    """.trimMargin()

    override suspend fun run() = Unit
}

/** The result of `cache ls`: where the cache is, its blobs and their size, and its limit. */
@Serializable
internal data class CacheLsOutput(val path: String, val blobs: Int, val bytes: Long, val limit: Long)

/** The result of `cache prune`: what was removed and what is left. */
@Serializable
internal data class CachePruneOutput(
    val path: String,
    val removed: Int,
    val freedBytes: Long,
    val blobs: Int,
    val bytes: Long,
    val limit: Long,
    val all: Boolean,
)

/** The blob cache of the hidden `--cache-dir` (tests), else of the environment. */
private fun cacheAt(dir: Path?): DiskBlobCache = usageErrors { DiskBlobCache.fromEnvironment(dir) }
    ?: throw CliExecutionError("no cache directory: neither XDG_CACHE_HOME nor HOME is set")

/** The limit as `10.0 GiB`, or what `0` means. */
private fun limitText(limit: Long): String = if (limit == 0L) "0 (no blobs are added)" else ProgressRenderer.formatBytes(limit)

/** `kirc cache ls`: the blobs in the cache, their size, the limit and the path. */
private class CacheLsCommand : CoreSuspendingCliktCommand(name = "ls") {
    private val cacheDir: Path? by option("--cache-dir", hidden = true, help = "Directory of the blob cache").path()
    private val jsonOutput: Boolean by option("--json", help = "Output the cache state as JSON").flag()

    override fun help(context: Context): String = "Show how many blobs the cache holds, their size, the limit and the path."

    override suspend fun run() {
        val cache = cacheAt(cacheDir)
        val stats = cache.stats()
        val output = CacheLsOutput(cache.root.toString(), stats.count, stats.bytes, cache.maxBytes)
        if (jsonOutput || globalConfig().json) {
            println(CliJson.encodeToString(CacheLsOutput.serializer(), output))
            return
        }
        println("Path:   ${sanitizeForTerminal(output.path)}")
        println("Blobs:  ${output.blobs}")
        println("Size:   ${ProgressRenderer.formatBytes(output.bytes)}")
        println("Limit:  ${limitText(output.limit)}")
    }
}

/** `kirc cache prune`: evicts the least recently used blobs down to the limit, or all of them. */
private class CachePruneCommand : CoreSuspendingCliktCommand(name = "prune") {
    private val cacheDir: Path? by option("--cache-dir", hidden = true, help = "Directory of the blob cache").path()
    private val all: Boolean by option("--all", help = "Remove every blob, not only those over the limit").flag()
    private val jsonOutput: Boolean by option("--json", help = "Output a JSON receipt").flag()

    override fun help(context: Context): String = "Remove the least recently used blobs until the cache fits its limit."

    override suspend fun run() {
        val cache = cacheAt(cacheDir)
        val result: PruneResult = cache.evict(if (all) 0L else cache.maxBytes)
        val output = CachePruneOutput(
            path = cache.root.toString(),
            removed = result.removed,
            freedBytes = result.freed,
            blobs = result.remaining,
            bytes = result.remainingBytes,
            limit = cache.maxBytes,
            all = all,
        )
        if (jsonOutput || globalConfig().json) {
            println(CliJson.encodeToString(CachePruneOutput.serializer(), output))
            return
        }
        val removed = if (output.removed == 1) "1 blob" else "${output.removed} blobs"
        val left = if (output.blobs == 1) "1 blob" else "${output.blobs} blobs"
        println(
            "Removed $removed (${ProgressRenderer.formatBytes(output.freedBytes)}), $left " +
                "(${ProgressRenderer.formatBytes(output.bytes)}) left, limit ${limitText(output.limit)}",
        )
    }
}
