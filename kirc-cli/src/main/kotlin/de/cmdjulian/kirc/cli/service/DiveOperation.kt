package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.PlatformNotFoundException
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.cli.DEFAULT_PARALLELISM
import de.cmdjulian.kirc.cli.DiveAnalysis
import de.cmdjulian.kirc.cli.DiveLimitExceededException
import de.cmdjulian.kirc.cli.DiveLimits
import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.analyzeDirLayout
import de.cmdjulian.kirc.cli.analyzeImageSource
import de.cmdjulian.kirc.cli.analyzeOciLayout
import de.cmdjulian.kirc.cli.analyzeOwnedImageSource
import de.cmdjulian.kirc.cli.displayLocation
import de.cmdjulian.kirc.cli.openArchive
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.cli.withDiveTempDirectory
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Platform
import kotlinx.coroutines.asCoroutineDispatcher
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * Analyzes the layers, file changes and wasted space of [image] (registry, `oci:`, `dir:`, archive, `docker-daemon:`).
 * [platform] selects one platform (default: the current one, else the first of the index); [parallelism] layers are
 * downloaded and analyzed at once; [maxEntries] and [maxPathLength] guard memory against crafted layers.
 */
internal data class DiveRequest(
    val image: String,
    val platform: String? = null,
    val parallelism: Int = DEFAULT_PARALLELISM,
    val maxEntries: Long = DiveLimits.DEFAULT_MAX_ENTRIES,
    val maxPathLength: Int = DiveLimits.DEFAULT_MAX_PATH_LENGTH,
    val access: RegistryAccess = RegistryAccess(),
) {
    /** Checks [parallelism]; [validate] checks it too. */
    fun validateParallelism() {
        if (parallelism < 1) throw InvalidRequestException("--parallelism must be at least 1")
    }

    /** Checks the numbers of this request. */
    fun validate() {
        validateParallelism()
        if (maxEntries < 1) throw InvalidRequestException("--max-entries must be at least 1")
        if (maxPathLength < 1) throw InvalidRequestException("--max-path-length must be at least 1")
    }
}

/** The `--ci` thresholds of a dive analysis; `null` thresholds are not checked. */
internal data class DiveThresholds(
    val lowestEfficiency: Double? = null,
    val highestWastedBytes: Long? = null,
    val highestUserWastedPercent: Double? = null,
)

/** Analyzes the image of [request]; the pull of a registry image reports to [progress]. */
internal suspend fun analyzeImage(request: DiveRequest, progress: OperationProgress = OperationProgress.None): DiveAnalysis {
    request.validate()
    val selected = request.platform?.let(::parsePlatform)
    @Suppress("SwallowedException")
    return try {
        DiveLoader(request).load(selected, progress)
    } catch (e: DiveLimitExceededException) {
        throw OperationFailedException(e.message ?: "image exceeds kirc dive limits")
    }
}

/** The thresholds of [thresholds] that [analysis] exceeds, as `FAIL:` lines without the prefix; empty if it passes. */
internal fun diveFailures(analysis: DiveAnalysis, thresholds: DiveThresholds): List<String> {
    val wastedPct = (100.0 - analysis.efficiencyPercent).coerceAtLeast(0.0)
    return buildList {
        val lowestEfficiency = thresholds.lowestEfficiency
        val highestWastedBytes = thresholds.highestWastedBytes
        val highestUserWastedPercent = thresholds.highestUserWastedPercent
        if (lowestEfficiency != null && analysis.efficiencyPercent < lowestEfficiency) {
            add("efficiency ${"%.1f".format(Locale.ROOT, analysis.efficiencyPercent)}% < lowest-efficiency $lowestEfficiency%")
        }
        if (highestWastedBytes != null && analysis.wastedBytes > highestWastedBytes) {
            add("wasted bytes ${analysis.wastedBytes} > highest-wasted-bytes $highestWastedBytes")
        }
        if (highestUserWastedPercent != null && wastedPct > highestUserWastedPercent) {
            add("wasted percent ${"%.1f".format(Locale.ROOT, wastedPct)}% > highest-user-wasted-percent $highestUserWastedPercent%")
        }
    }
}

private const val ANALYZING = "Analyzing the layers"

private class DiveLoader(private val request: DiveRequest) {
    private val limits = DiveLimits(request.maxEntries, request.maxPathLength)
    private val raw = request.image
    private val name = displayLocation(raw) // the analysis shows the latest tag a reference without tag defaulted to
    private val parallelism = request.parallelism

    suspend fun load(selected: Platform?, progress: OperationProgress): DiveAnalysis = when (val target = parseImageLocation(raw)) {
        is ImageLocation.RegistryRefLoc -> withDiveTempDirectory { tempDir ->
            progress.step("Resolving $name")
            createClient(request.access, listOf(target.reference.registry), maxParallel = parallelism).use { client ->
                val resolved = if (selected != null) {
                    client.images().resolve(target.reference, selected)
                } else {
                    // like the local paths (resolveImage): the host platform, else the first image of the index
                    try {
                        client.images().resolve(target.reference)
                    } catch (e: PlatformNotFoundException) {
                        val first = e.available.firstOrNull() ?: throw e
                        client.images().resolve(target.reference, first)
                    }
                }
                // pull only the resolved platform's manifest (not the whole index), so the layout holds exactly the
                // image resolve() chose and no other platform's layers are downloaded
                val digestRef = target.reference.repositoryRef.withDigest(resolved.manifestDigest)
                progress.transfer("Pulling", finalizing = "writing layout...")
                val result = request.access.cache?.let { cache ->
                    CachedRegistryTransfer(client, digestRef, cache, progress).pull(
                        ImageSink.ociLayout(tempDir),
                        PlatformFilter.all(),
                        parallelism,
                    )
                } ?: client.images().pull(
                    digestRef,
                    tempDir,
                    platforms = PlatformFilter.all(),
                    parallelism = parallelism,
                    progress = progress::onEvent,
                )
                progress.finish("pulled", result)
            }
            // resolve() already matched the platform (against the index entry, or the config of a single manifest);
            // checking the config again would reject e.g. an arm/v6 entry whose config has no variant
            progress.step(ANALYZING)
            analyzeOciLayout(name, tempDir, null, null, parallelism, limits)
        }

        is ImageLocation.OciDir -> {
            progress.step(ANALYZING)
            analyzeOciLayout(name, target.path, target.selector, selected, parallelism, limits)
        }

        is ImageLocation.DirLoc -> {
            progress.step(ANALYZING)
            analyzeDirLayout(name, target.path, selected, parallelism, limits)
        }

        is ImageLocation.Archive -> {
            progress.step(ANALYZING)
            loadArchive(target.path, target.tag, selected)
        }

        is ImageLocation.DockerDaemonLoc -> {
            progress.step("Exporting $name from the Docker daemon")
            val source = openInterruptibly("kirc-dive-daemon-") {
                DockerDaemon.connect().use { daemon -> daemon.source(target.reference) }
            }
            progress.step(ANALYZING)
            analyzeOwnedImageSource(name, source, target.reference, selected, parallelism, limits)
        }
    }

    private suspend fun loadArchive(path: Path, tag: String?, selected: Platform?): DiveAnalysis {
        val archive = openInterruptibly("kirc-dive-archive-") {
            openArchive(path, { ImageArchive.open(it) }, { ImageArchive.open(it) })
        }
        return archive.use {
            val img = if (tag != null) it.image(tag) else it.image()
            analyzeImageSource(name, img.source(), img.reference, selected, parallelism, limits)
        }
    }
}

/**
 * Runs the blocking [open] (spooling a `docker save` stream or a piped archive) on a virtual thread that a cancel
 * (Ctrl+C, SIGTERM, an MCP cancellation) interrupts, so the spool is deleted at once. A result that a cancel
 * discards is closed.
 */
internal suspend fun <T : AutoCloseable> openInterruptibly(threadName: String, open: () -> T): T {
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
