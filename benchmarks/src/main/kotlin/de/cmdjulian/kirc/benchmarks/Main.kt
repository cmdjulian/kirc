package de.cmdjulian.kirc.benchmarks

import de.cmdjulian.kirc.KircVersion
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.system.exitProcess

const val IMAGE_REPOSITORY = "bench/image"

/** Benchmark settings, overridable as `key=value` program arguments. */
data class Settings(
    val layers: Int = 8,
    val layerMiB: Long = 192,
    val seed: Long = 42,
    val warmups: Int = 2,
    val iterations: Int = 5,
    val rounds: Int = 2,
    val heap: String = "256m",
    val jvmArgs: List<String> = emptyList(), // extra child JVM flags, comma separated
    val operations: List<Operation> = Operation.entries,
    val variants: List<Variant> = Variant.entries,
    val registry: String? = null, // use an already running registry instead of starting a container
    val maxIdleBusyCores: Double = 1.5, // before each child JVM, wait until the idle machine uses at most this many cores
    val childCpus: String? = null, // taskset CPU list for the child JVMs, e.g. 4-15
    val registryCpus: String? = null, // docker --cpuset-cpus for the registry, e.g. 0-3
) {
    companion object {
        fun parse(args: List<String>): Settings = args.fold(Settings()) { s, arg ->
            val [key, value] = arg.split('=', limit = 2)
            when (key) {
                "layers" -> s.copy(layers = value.toInt())
                "layerMiB" -> s.copy(layerMiB = value.toLong())
                "seed" -> s.copy(seed = value.toLong())
                "warmups" -> s.copy(warmups = value.toInt())
                "iterations" -> s.copy(iterations = value.toInt())
                "rounds" -> s.copy(rounds = value.toInt())
                "heap" -> s.copy(heap = value)
                "jvmArgs" -> s.copy(jvmArgs = value.split(',').filter(String::isNotBlank))
                "operations" -> s.copy(operations = value.split(',').map { Operation.valueOf(it.uppercase()) })
                "variants" -> s.copy(variants = value.split(',').map { Variant.valueOf(it.uppercase()) })
                "registry" -> s.copy(registry = value)
                "maxIdleBusyCores" -> s.copy(maxIdleBusyCores = value.toDouble())
                "childCpus" -> s.copy(childCpus = value)
                "registryCpus" -> s.copy(registryCpus = value)
                else -> error("unknown setting $key")
            }
        }
    }
}

/**
 * Phase 0 transport benchmark.
 *
 * Without arguments (or with `key=value` settings) it starts a registry, pushes the test image and runs every
 * operation/variant in its own fresh JVM, rotating the variant order per round. `measure ...` is the child entry.
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == "measure") {
        val [_, operation, variant, registry, warmups, iterations] = args.toList()
        val layers = args.drop(6).map(Layer::parse)
        measure(Operation.valueOf(operation), Variant.valueOf(variant), URI(registry), layers, warmups.toInt(), iterations.toInt())
        exitProcess(0)
    }
    val settings = Settings.parse(args.toList())
    println("kirc benchmarks (${KircVersion.USER_AGENT}), $settings")

    val container = if (settings.registry == null) RegistryContainer.start(settings.registryCpus) else null
    container.use {
        val registry = URI(settings.registry ?: checkNotNull(container) { "no registry container started" }.url)
        val layers = createLayers(settings)
        pushImage(registry, layers)
        val samples = runAll(settings, registry, layers)
        println()
        println(report(settings, samples))
    }
}

// used by the six-entry positional destructuring in main (detekt does not see uses by `val [...]`)
@Suppress("UnusedPrivateFunction")
private operator fun <T> List<T>.component6(): T = this[5]

private fun createLayers(settings: Settings): List<Layer> {
    val started = System.nanoTime()
    val layers = Executors.newVirtualThreadPerTaskExecutor().use { threads ->
        (0 until settings.layers).map { i ->
            threads.submit<Layer> { Layer.create(settings.seed + i, settings.layerMiB * 1024 * 1024) }
        }
    }.map { it.get() }
    println("generated ${layers.size} layer digests in %.1f s".format(Locale.ROOT, (System.nanoTime() - started) / 1e9))
    return layers
}

/** Pushes the image that the pull benchmarks read: 8 random layers, a minimal config and an OCI manifest. */
private fun pushImage(registry: URI, layers: List<Layer>) {
    JdkTransport(registry).use { transport ->
        transport.pushAll(IMAGE_REPOSITORY, layers)
        val config = """{"architecture":"amd64","os":"linux","rootfs":{"type":"layers","diff_ids":[${
            layers.joinToString(",") { "\"${it.digest}\"" }
        }]}}""".toByteArray()
        val configDigest = sha256().also { it.update(config) }.digestString()
        transport.putSmall(registry.resolve("/v2/$IMAGE_REPOSITORY/blobs/uploads/"), "", config, true, configDigest)
        val manifest = """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json",""" +
            """"config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"$configDigest","size":${config.size}},""" +
            """"layers":[${layers.joinToString(",") { (val digest, val size) ->
                """{"mediaType":"application/vnd.oci.image.layer.v1.tar","digest":"$digest","size":$size}"""
            }}]}"""
        transport.putSmall(
            registry.resolve("/v2/$IMAGE_REPOSITORY/manifests/latest"),
            "application/vnd.oci.image.manifest.v1+json",
            manifest.toByteArray(),
            false,
            "",
        )
    }
    println("pushed $IMAGE_REPOSITORY:latest to $registry")
}

private fun runAll(settings: Settings, registry: URI, layers: List<Layer>): List<Sample> {
    val java = ProcessHandle.current().info().command().orElseThrow()
    val classpath = System.getProperty("java.class.path")
    val samples = mutableListOf<Sample>()
    for (round in 0 until settings.rounds) {
        for (operation in settings.operations) {
            val order = settings.variants.indices.map { settings.variants[(it + round) % settings.variants.size] }
            for (variant in order) {
                println("round ${round + 1}/${settings.rounds}: $operation ${variant.label}")
                awaitQuietMachine(settings.maxIdleBusyCores)
                val command = buildList {
                    settings.childCpus?.let { addAll(listOf("taskset", "-c", it)) }
                    addAll(listOf(java, "-Xmx${settings.heap}"))
                    addAll(settings.jvmArgs)
                    addAll(
                        listOf(
                            "-cp", classpath, "de.cmdjulian.kirc.benchmarks.MainKt",
                            "measure", operation.name, variant.name, registry.toString(),
                            settings.warmups.toString(), settings.iterations.toString(),
                        ),
                    )
                    addAll(layers.map(Layer::toString))
                }
                val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
                process.inputReader().forEachLine { line ->
                    if (line.startsWith("SAMPLE ")) {
                        val sample = Sample.parse(line)
                        samples += sample.copy(round = round)
                        println(
                            "  %.0f MiB/s, cpu %.2f s, other cores %.1f, heap %.0f MiB, old gen %.1f MiB, threads %d".format(
                                Locale.ROOT,
                                sample.mibPerSecond,
                                sample.cpuNanos / 1e9,
                                sample.otherCores,
                                sample.peakHeapBytes / MIB,
                                sample.peakOldGenBytes / MIB,
                                sample.peakThreads,
                            ),
                        )
                    } else {
                        println("  $line")
                    }
                }
                check(process.waitFor() == 0) { "$operation $variant failed" }
            }
        }
    }
    return samples
}

/**
 * Waits (up to a minute) until the machine is quiet, measured as busy cores over two seconds from `/proc/stat`.
 * Only warns if it stays busy: the `Other cores` column then shows how much the samples were disturbed.
 */
private fun awaitQuietMachine(maxBusyCores: Double) {
    var busy = 0.0
    repeat(30) {
        val before = systemBusyNanos()
        Thread.sleep(2000)
        busy = (systemBusyNanos() - before) / 2e9
        if (busy <= maxBusyCores) return
    }
    println("  WARNING: machine still busy (%.1f cores used while idle), results will be noisy".format(Locale.ROOT, busy))
}

private fun report(settings: Settings, samples: List<Sample>): String = buildString {
    appendLine(
        "${settings.layers} layers x ${settings.layerMiB} MiB, -Xmx${settings.heap}, ${settings.rounds} fresh JVMs x " +
            "${settings.iterations} measured iterations per row (after ${settings.warmups} warm-ups); median (min-max)",
    )
    appendLine()
    appendLine(
        "| Op | Variant | MiB/s | CPU s per GiB | Other busy cores | Peak heap MiB | Peak old gen MiB | Peak platform threads | Started threads | Allocated MiB |",
    )
    appendLine("|---|---|---|---|---|---|---|---|---|---|")
    for (operation in settings.operations) {
        for (variant in settings.variants) {
            val rows = samples.filter { (val sampleOperation = operation, val sampleVariant = variant) ->
                sampleOperation == operation && sampleVariant == variant
            }
            if (rows.isEmpty()) continue
            val gib = rows.first().bytes / (MIB * 1024)
            appendLine(
                "| $operation | ${variant.label} | ${stat(rows) { it.mibPerSecond }} | " +
                    "${stat(rows) { it.cpuNanos / 1e9 / gib }} | ${stat(rows) { it.otherCores }} | " +
                    "${stat(rows) { it.peakHeapBytes / MIB }} | " +
                    "${stat(rows) { it.peakOldGenBytes / MIB }} | " +
                    "${stat(rows, "%.0f") { it.peakThreads.toDouble() }} | ${stat(rows, "%.0f") { it.startedThreads.toDouble() }} | " +
                    "${stat(rows) { it.allocatedBytes / MIB }} |",
            )
        }
    }
    appendLine()
    appendLine("Median MiB/s per round (fresh JVM), to show drift between rounds:")
    appendLine()
    appendLine("| Op | Variant | ${(1..settings.rounds).joinToString(" | ") { "Round $it" }} |")
    appendLine("|---|---|${"---|".repeat(settings.rounds)}")
    for (operation in settings.operations) {
        for (variant in settings.variants) {
            val rows = samples.filter { (val sampleOperation = operation, val sampleVariant = variant) ->
                sampleOperation == operation && sampleVariant == variant
            }
            if (rows.isEmpty()) continue
            val perRound = (0 until settings.rounds).map { round ->
                median(rows.filter { it.round == round }.map { it.mibPerSecond }.sorted())
            }
            appendLine("| $operation | ${variant.label} | ${perRound.joinToString(" | ") { "%.0f".format(Locale.ROOT, it) }} |")
        }
    }
}

private fun median(sorted: List<Double>): Double =
    if (sorted.size % 2 == 1) sorted[sorted.size / 2] else (sorted[sorted.size / 2 - 1] + sorted[sorted.size / 2]) / 2

private fun stat(rows: List<Sample>, format: String = "", value: (Sample) -> Double): String {
    val values = rows.map(value).sorted()
    val median = median(values)
    val f = format.ifEmpty {
        if (values.last() >= 100) {
            "%.0f"
        } else if (values.last() >= 10) {
            "%.1f"
        } else {
            "%.2f"
        }
    }
    return "${f.format(Locale.ROOT, median)} (${f.format(Locale.ROOT, values.first())}-${f.format(Locale.ROOT, values.last())})"
}

/**
 * A throwaway `registry:2` container with its storage in tmpfs, so disk speed does not dominate. It is reached on its
 * bridge network IP, not on a published port, so the traffic does not pass through the userland `docker-proxy`.
 */
class RegistryContainer private constructor(private val id: String, val url: String) : AutoCloseable {
    override fun close() {
        docker("rm", "-f", id)
        println("removed registry container ${id.take(12)}")
    }

    companion object {
        fun start(cpus: String?): RegistryContainer {
            val id = docker(
                buildList {
                    addAll(listOf("run", "-d", "--rm"))
                    cpus?.let { addAll(listOf("--cpuset-cpus", it)) }
                    addAll(listOf("--tmpfs", "/var/lib/registry:size=8g"))
                    addAll(listOf("-e", "REGISTRY_LOG_LEVEL=warn", "-e", "REGISTRY_LOG_ACCESSLOG_DISABLED=true"))
                    add("registry:2")
                },
            )
            val container = runCatching {
                val ip = docker("inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}", id)
                check(ip.isNotBlank()) { "registry container has no IP address" }
                RegistryContainer(id, "http://$ip:5000")
            }.getOrElse {
                docker("rm", "-f", id)
                throw it
            }
            Runtime.getRuntime().addShutdownHook(
                Thread {
                    try {
                        docker("rm", "-f", id)
                    } catch (_: Exception) {
                        // best effort: the container may already be gone
                    }
                },
            )
            container.awaitReady()
            println("started registry:2 ${id.take(12)} at ${container.url}")
            return container
        }

        private fun docker(vararg args: String): String = docker(args.asList())

        private fun docker(args: List<String>): String {
            val process = ProcessBuilder(listOf("docker") + args).redirectErrorStream(true).start()
            val output = process.inputReader().readText().trim()
            check(process.waitFor() == 0) { "docker ${args.joinToString(" ")} failed: $output" }
            return output
        }
    }

    private fun awaitReady() {
        HttpClient.newHttpClient().use { client ->
            repeat(100) {
                val ok = runCatching {
                    client.send(HttpRequest.newBuilder(URI("$url/v2/")).build(), BodyHandlers.discarding()).statusCode() == 200
                }.getOrDefault(false)
                if (ok) return
                Thread.sleep(100)
            }
        }
        error("registry at $url did not become ready")
    }
}
