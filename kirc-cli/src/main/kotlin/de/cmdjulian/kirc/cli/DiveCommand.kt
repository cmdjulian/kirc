package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.double
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.long
import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Platform
import kotlinx.coroutines.asCoroutineDispatcher
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/** `kirc dive`; [progressRenderer] creates the download progress renderer of a registry image (replaceable in tests). */
internal class DiveCommand(private val progressRenderer: (quiet: Boolean) -> ProgressRenderer = { ProgressRenderer(it) }) :
    CoreSuspendingCliktCommand(name = "dive") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions("dive")
    private val ci: Boolean by option("--ci", help = "Run in non-interactive CI mode and print efficiency summary").flag()
    private val jsonOutput: Boolean by option("--json", help = "Output layer and efficiency analysis as JSON").flag()
    private val lowestEfficiency: Double? by option(
        "--lowest-efficiency",
        help = "Fail in --ci mode if image efficiency (%) is below this threshold",
    ).double()
    private val highestWastedBytes: Long? by option(
        "--highest-wasted-bytes",
        help = "Fail in --ci mode if wasted bytes exceed this threshold",
    ).long()
    private val highestUserWastedPercent: Double? by option(
        "--highest-user-wasted-percent",
        help = "Fail in --ci mode if wasted percentage (%) exceeds this threshold",
    ).double()
    private val parallelism: Int by option(
        "--parallelism",
        help = "Concurrent layer downloads / analyses",
    ).int().default(DEFAULT_PARALLELISM)
    private val maxEntries: Long by option(
        "--max-entries",
        help = "Abort if the image has more layer entries than this in total (guards memory against crafted layers)",
    ).long().default(DiveLimits.DEFAULT_MAX_ENTRIES)
    private val maxPathLength: Int by option(
        "--max-path-length",
        help = "Abort if a layer entry path or symlink target is longer than this many characters",
    ).int().default(DiveLimits.DEFAULT_MAX_PATH_LENGTH)
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress download progress output").flag()
    private val targetRaw: String by argument("IMAGE", help = "Image to explore")

    override fun help(context: Context): String = "Explore image layers, file trees, and wasted space interactively (dive-style)."

    override fun helpEpilog(context: Context): String = """
        |**Locations:**
        |
        || Prefix / Syntax | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || ./dir / oci: | Local OCI image layout directory | ./alpine-layout |
        || dir: | Plain directory (manifest.json + blobs) | dir:/tmp/alpine-dir |
        || *.tar / archive: | Image archive (.tar, .tar.gz/.tgz, .tar.zst/.tar.zstd/.tzst, or - for stdin) | alpine.tar.gz |
        || docker-daemon: | Local Docker daemon | docker-daemon:alpine:3.21 |
    """.trimMargin()

    override suspend fun run() {
        val global = globalConfig()
        val effectiveJson = jsonOutput || global.json
        val effectiveQuiet = quiet || global.quiet || effectiveJson
        if (parallelism < 1) throw UsageError("--parallelism must be at least 1")
        if (ci && effectiveJson) throw UsageError("--ci and --json exclude each other")
        if (maxEntries < 1) throw UsageError("--max-entries must be at least 1")
        if (maxPathLength < 1) throw UsageError("--max-path-length must be at least 1")
        val interactive = !ci && !effectiveJson
        if (global.noInput && interactive) {
            throw CliExecutionError("cannot run interactive TUI with --no-input (use --ci or --json)")
        }
        // fail before the image is pulled and analysed, which can take minutes for a large one
        if (interactive) DiveTui.requireStdoutTerminal()

        val selectedPlatform = platform.selectedPlatform()

        @Suppress("SwallowedException")
        val analysis = try {
            loadAnalysis(selectedPlatform, effectiveQuiet)
        } catch (e: DiveLimitExceededException) {
            throw CliExecutionError(e.message ?: "image exceeds kirc dive limits")
        }

        if (effectiveJson) {
            println(CliJson.encodeToString(DiveJsonOutput.serializer(), analysis.toJsonOutput()))
            return
        }

        if (ci) {
            val passed = printCiSummary(analysis)
            if (!passed) throw ProgramResult(1)
            return
        }

        DiveTui.run(analysis)
    }

    private val limits: DiveLimits by lazy { DiveLimits(maxEntries, maxPathLength) }

    private suspend fun loadAnalysis(selectedPlatform: Platform?, effectiveQuiet: Boolean): DiveAnalysis =
        when (val target = parseImageLocation(targetRaw)) {
            is ImageLocation.RegistryRefLoc -> {
                withDiveTempDirectory { tempDir ->
                    // use: a failed pull stops the spinner and shows the cursor before the error is printed
                    progressRenderer(effectiveQuiet).use { renderer ->
                        createClient(auth, tls, listOf(target.reference.registry), maxParallel = parallelism).use { client ->
                            val resolved = if (selectedPlatform != null) {
                                client.images().resolve(target.reference, selectedPlatform)
                            } else {
                                // like the local paths (resolveImage): the host platform, else the first image of the index
                                try {
                                    client.images().resolve(target.reference)
                                } catch (e: PlatformNotFoundException) {
                                    val first = e.available.firstOrNull() ?: throw e
                                    client.images().resolve(target.reference, first)
                                }
                            }
                            // pull only the resolved platform's manifest (not the whole index), so the layout holds exactly
                            // the image resolve() chose and no other platform's layers are downloaded
                            val digestRef = target.reference.repositoryRef.withDigest(resolved.manifestDigest)
                            val result = client.images().pull(
                                digestRef,
                                tempDir,
                                platforms = PlatformFilter.all(),
                                parallelism = parallelism,
                                progress = renderer::onEvent,
                            )
                            renderer.finish("pulled", result)
                        }
                    }
                    // resolve() already matched --platform (against the index entry, or the config of a single manifest);
                    // checking the config again would reject e.g. an arm/v6 entry whose config has no variant
                    analyzeOciLayout(targetRaw, tempDir, null, null, parallelism, limits)
                }
            }

            is ImageLocation.OciDir -> {
                analyzeOciLayout(targetRaw, target.path, target.tag?.value, selectedPlatform, parallelism, limits)
            }

            is ImageLocation.DirLoc -> {
                analyzeDirLayout(targetRaw, target.path, selectedPlatform, parallelism, limits)
            }

            is ImageLocation.Archive -> {
                loadArchiveAnalysis(target.path, target.tag, selectedPlatform)
            }

            is ImageLocation.DockerDaemonLoc -> {
                val source = openInterruptibly("kirc-dive-daemon-") {
                    DockerDaemon.connect().use { daemon -> daemon.source(target.reference) }
                }
                analyzeOwnedImageSource(targetRaw, source, target.reference, selectedPlatform, parallelism, limits)
            }
        }

    private suspend fun loadArchiveAnalysis(path: Path, tag: String?, selectedPlatform: Platform?): DiveAnalysis {
        val archive = openInterruptibly("kirc-dive-archive-") {
            openArchive(path, { ImageArchive.open(it) }, { ImageArchive.open(it) })
        }
        return archive.use {
            val img = if (tag != null) it.image(tag) else it.image()
            analyzeImageSource(targetRaw, img.source(), img.reference, selectedPlatform, parallelism, limits)
        }
    }

    /**
     * Runs the blocking [open] (spooling a `docker save` stream or a piped archive) on a virtual thread that a cancel
     * (Ctrl+C, SIGTERM) interrupts, so the spool is deleted before the JVM halts. A result that a cancel discards is
     * closed.
     */
    private suspend fun <T : AutoCloseable> openInterruptibly(threadName: String, open: () -> T): T {
        val opened = AtomicReference<T>()
        return Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name(threadName, 0).factory())
            .asCoroutineDispatcher()
            .use { virtualDispatcher ->
                try {
                    runInterruptibly(virtualDispatcher) { open().also(opened::set) }
                } catch (e: Throwable) {
                    opened.get()?.close()
                    throw e
                }
            }
    }

    private fun printCiSummary(analysis: DiveAnalysis): Boolean {
        val wastedPct = (100.0 - analysis.efficiencyPercent).coerceAtLeast(0.0)
        ciSummaryLines(analysis).forEach(::println)

        val failures = ArrayList<String>()
        val lowestEfficiency = lowestEfficiency
        val highestWastedBytes = highestWastedBytes
        val highestUserWastedPercent = highestUserWastedPercent
        if (lowestEfficiency != null && analysis.efficiencyPercent < lowestEfficiency) {
            failures += "efficiency ${"%.1f".format(Locale.ROOT, analysis.efficiencyPercent)}% < lowest-efficiency $lowestEfficiency%"
        }
        if (highestWastedBytes != null && analysis.wastedBytes > highestWastedBytes) {
            failures += "wasted bytes ${analysis.wastedBytes} > highest-wasted-bytes $highestWastedBytes"
        }
        if (highestUserWastedPercent != null && wastedPct > highestUserWastedPercent) {
            failures += "wasted percent ${"%.1f".format(Locale.ROOT, wastedPct)}% > highest-user-wasted-percent $highestUserWastedPercent%"
        }
        for (f in failures) {
            System.err.println("FAIL: $f")
        }
        return failures.isEmpty()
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

private fun deleteRecursively(root: Path) {
    if (!Files.exists(root)) return
    Files.walk(root).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}
