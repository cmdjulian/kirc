package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.cli.service.DiveRequest
import de.cmdjulian.kirc.cli.service.analyzeImage
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/** `kirc dive`; [progressView] creates the progress view, shown when `enabled` (replaceable in tests). */
internal class DiveCommand(private val progressView: (enabled: Boolean) -> TerminalProgress = { TerminalProgress(enabled = it) }) :
    CoreSuspendingCliktCommand(name = "dive") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("dive")
    private val jsonOutput: Boolean by option("--json", help = "Output layer and efficiency analysis as JSON").flag()
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress download progress output").flag()
    private val targetRaw: String by argument("IMAGE", help = "Image to explore")

    override fun help(context: Context): String = "Explore an image's layers, files and wasted space interactively."

    override fun helpEpilog(context: Context): String = locationsEpilog(
        Location.REGISTRY,
        Location.OCI,
        Location.DIR,
        Location.ARCHIVE,
        Location.TYPED_ARCHIVE,
        Location.DAEMON,
    )

    override suspend fun run() {
        val global = globalConfig()
        val config = loadConfig()
        val effectiveJson = jsonOutput || global.json
        val effectiveQuiet = quiet || global.quiet || effectiveJson
        val request = DiveRequest(
            image = targetRaw,
            platform = platform.resolvedPlatform(config),
            parallelism = config.effectiveParallelism(),
            maxEntries = config.effectiveMaxEntries(),
            maxPathLength = config.effectiveMaxPathLength(),
            access = registryAccess(auth, tls, cache, config),
        )
        usageErrors { request.validate() }
        val interactive = !effectiveJson
        if (global.noInput && interactive) {
            throw CliExecutionError("cannot run interactive TUI with --no-input (use --json)")
        }
        // fail before the image is pulled and analysed, which can take minutes for a large one
        if (interactive) DiveTui.requireStdoutTerminal()

        // use: a failed pull stops the spinner and shows the cursor before the error is printed
        val analysis = progressView(progressEnabled(effectiveQuiet)).track { usageErrors { analyzeImage(request, it) } }

        if (effectiveJson) {
            println(CliJson.encodeToString(DiveJsonOutput.serializer(), analysis.toJsonOutput()))
            return
        }

        DiveTui.run(analysis)
    }
}

/** Registers and removes JVM shutdown hooks; replaceable in tests. */
internal interface ShutdownHooks {
    fun add(hook: Thread)

    fun remove(hook: Thread)
}

private object RuntimeShutdownHooks : ShutdownHooks {
    override fun add(hook: Thread) = Runtime.getRuntime().addShutdownHook(hook)

    override fun remove(hook: Thread) {
        Runtime.getRuntime().removeShutdownHook(hook)
    }
}

/**
 * Runs [block] with a fresh temp directory and deletes it afterwards, also when the process is interrupted.
 *
 * `finally` does not run when the process is terminated (Ctrl+C, SIGTERM), but shutdown hooks do (the JVM and native
 * executables both run them on these signals), so a shutdown hook deleting the directory is registered via [hooks]
 * while [block] runs. A failure of [deleter] never masks an exception thrown by [block]; it is added as suppressed,
 * and after a successful [block] it is ignored (cleanup is best effort).
 */
internal suspend fun <T> withDiveTempDirectory(
    hooks: ShutdownHooks = RuntimeShutdownHooks,
    deleter: (Path) -> Unit = ::deleteRecursively,
    block: suspend (Path) -> T,
): T {
    val tempDir = Files.createTempDirectory("kirc-dive-")
    val cleanup = Thread { val _ = runCatching { deleter(tempDir) } }
    hooks.add(cleanup)
    var primary: Throwable? = null
    try {
        return block(tempDir)
    } catch (e: Throwable) {
        primary = e
        throw e
    } finally {
        try {
            deleter(tempDir)
        } catch (e: Exception) {
            primary?.addSuppressed(e)
        }
        try {
            hooks.remove(cleanup)
        } catch (_: IllegalStateException) {
            // the JVM is already shutting down, the hook runs anyway
        }
    }
}

/** Human-readable `--ci` summary lines for [analysis]; untrusted image strings are passed through [sanitizeForTerminal]. */
internal fun ciSummaryLines(analysis: DiveAnalysis): List<String> = buildList {
    add("Image: ${sanitizeForTerminal("${analysis.imageName} (${platformText(analysis.os, analysis.architecture, analysis.variant)})")}")
    add("Digest: ${analysis.digest}")
    add("Total Image Size: ${ProgressRenderer.formatBytes(analysis.totalSizeBytes)} (${analysis.totalSizeBytes} bytes)")
    add("Potential Wasted Space: ${ProgressRenderer.formatBytes(analysis.wastedBytes)} (${analysis.wastedBytes} bytes)")
    add("Image Efficiency: ${"%.1f".format(Locale.ROOT, analysis.efficiencyPercent)}%")
    if (analysis.wastedPaths.isNotEmpty()) {
        add("Top Wasted Paths:")
        for (wp in analysis.wastedPaths.take(10)) {
            add("  ${wp.count}x  ${ProgressRenderer.formatBytes(wp.wastedBytes)}  ${sanitizeForTerminal(wp.path)}")
        }
    }
}

/** Deletes [root] and everything below it, if it exists. */
internal fun deleteRecursively(root: Path) {
    if (!Files.exists(root)) return
    Files.walk(root).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}
