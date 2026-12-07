package de.cmdjulian.kirc.samples.cli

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
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.Platform
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.Executors

internal class DiveCommand : CoreSuspendingCliktCommand(name = "dive") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val platform by PlatformOptions()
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
    private val quiet: Boolean by option("-q", "--quiet", help = "Suppress download progress output").flag()
    private val targetRaw: String by argument("IMAGE", help = "Image to explore")

    override fun help(context: Context): String = "Explore image layers, file trees, and wasted space interactively (dive-style)."

    override fun helpEpilog(context: Context): String = """
        |**Transports:**
        |
        || Prefix | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || oci: | Local OCI image layout directory | oci:/tmp/alpine-layout |
        || dir: | Plain directory (manifest.json + blobs) | dir:/tmp/alpine-dir |
        || oci-archive: | OCI archive (.tar, .tar.gz, .tar.zst, or - for stdin) | oci-archive:alpine.tar.zst |
        || docker-archive: | Docker archive (.tar, .tar.gz, .tar.zst, or - for stdin) | docker-archive:alpine.tar.gz |
        || docker-daemon: | Local Docker daemon | docker-daemon:alpine:3.21 |
    """.trimMargin()

    override suspend fun run() {
        if (parallelism < 1) throw UsageError("--parallelism must be at least 1")
        if (ci && jsonOutput) throw UsageError("--ci and --json exclude each other")

        val selectedPlatform = platform.selectedPlatform()
        val analysis = loadAnalysis(selectedPlatform)

        if (jsonOutput) {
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

    private suspend fun loadAnalysis(selectedPlatform: Platform?): DiveAnalysis = when (val target = parseImageLocation(targetRaw)) {
        is ImageLocation.RegistryRefLoc -> {
            val tempDir = Files.createTempDirectory("kirc-dive-")
            try {
                val renderer = ProgressRenderer(quiet || jsonOutput)
                createClient(auth, tls.verifyTls).use { client ->
                    val resolved = if (selectedPlatform != null) {
                        client.images().resolve(target.reference, selectedPlatform)
                    } else {
                        client.images().resolve(target.reference)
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
                analyzeOciLayout(targetRaw, tempDir, null, selectedPlatform, parallelism)
            } finally {
                deleteRecursively(tempDir)
            }
        }

        is ImageLocation.OciDir -> {
            analyzeOciLayout(targetRaw, target.path, target.tag?.value, selectedPlatform, parallelism)
        }

        is ImageLocation.DirLoc -> {
            analyzeDirLayout(targetRaw, target.path, selectedPlatform, parallelism)
        }

        is ImageLocation.OciArchive -> {
            loadArchiveAnalysis(target.path, target.tag, selectedPlatform)
        }

        is ImageLocation.DockerArchive -> {
            loadArchiveAnalysis(target.path, target.tag, selectedPlatform)
        }

        is ImageLocation.DockerDaemonLoc -> {
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("kirc-dive-daemon-", 0).factory())
                .asCoroutineDispatcher()
                .use { virtualDispatcher ->
                    withContext(virtualDispatcher) {
                        DockerDaemon.connect().use { daemon ->
                            analyzeImageSource(targetRaw, daemon.source(target.reference), target.reference, selectedPlatform, parallelism)
                        }
                    }
                }
        }
    }

    private suspend fun loadArchiveAnalysis(path: Path, tag: String?, selectedPlatform: Platform?): DiveAnalysis {
        val archive = Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("kirc-dive-archive-", 0).factory())
            .asCoroutineDispatcher()
            .use { virtualDispatcher ->
                withContext(virtualDispatcher) {
                    if (path == STDIN_STDOUT_PATH) {
                        ImageArchive.open(System.`in`)
                    } else {
                        ImageArchive.open(path)
                    }
                }
            }
        return archive.use {
            val img = if (tag != null) it.image(tag) else it.image()
            analyzeImageSource(targetRaw, img.source(), img.reference, selectedPlatform, parallelism)
        }
    }

    private fun printCiSummary(analysis: DiveAnalysis): Boolean {
        val wastedPct = (100.0 - analysis.efficiencyPercent).coerceAtLeast(0.0)
        println("Image: ${analysis.imageName} (${analysis.os}/${analysis.architecture})")
        println("Digest: ${analysis.digest}")
        println("Total Image Size: ${ProgressRenderer.formatBytes(analysis.totalSizeBytes)} (${analysis.totalSizeBytes} bytes)")
        println("Potential Wasted Space: ${ProgressRenderer.formatBytes(analysis.wastedBytes)} (${analysis.wastedBytes} bytes)")
        println("Image Efficiency: ${"%.1f".format(Locale.ROOT, analysis.efficiencyPercent)}%")
        if (analysis.wastedPaths.isNotEmpty()) {
            println("Top Wasted Paths:")
            for (wp in analysis.wastedPaths.take(10)) {
                println("  ${wp.count}x  ${ProgressRenderer.formatBytes(wp.wastedBytes)}  ${wp.path}")
            }
        }

        val failures = ArrayList<String>()
        if (lowestEfficiency != null && analysis.efficiencyPercent < lowestEfficiency!!) {
            failures += "efficiency ${"%.1f".format(Locale.ROOT, analysis.efficiencyPercent)}% < lowest-efficiency $lowestEfficiency%"
        }
        if (highestWastedBytes != null && analysis.wastedBytes > highestWastedBytes!!) {
            failures += "wasted bytes ${analysis.wastedBytes} > highest-wasted-bytes $highestWastedBytes"
        }
        if (highestUserWastedPercent != null && wastedPct > highestUserWastedPercent!!) {
            failures += "wasted percent ${"%.1f".format(Locale.ROOT, wastedPct)}% > highest-user-wasted-percent $highestUserWastedPercent%"
        }
        for (f in failures) {
            System.err.println("FAIL: $f")
        }
        return failures.isEmpty()
    }
}

private fun deleteRecursively(root: Path) {
    if (!Files.exists(root)) return
    Files.walk(root).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
    }
}
