package de.cmdjulian.kirc.benchmarks

import java.io.File
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.net.URI
import java.util.Locale
import com.sun.management.OperatingSystemMXBean as SunOperatingSystemMXBean
import com.sun.management.ThreadMXBean as SunThreadMXBean

enum class Operation { PULL, PUSH }

enum class Variant(val label: String) {
    A("A blocking JDK HttpClient on virtual threads"),
    B("B coroutine facade over A (VT dispatcher)"),
    C("C Ktor CIO"),
    D("D = A with one HttpClient per layer"),
}

/** One measured iteration, as printed by a child JVM and parsed by the orchestrator. */
data class Sample(
    val operation: Operation,
    val variant: Variant,
    val bytes: Long,
    val wallNanos: Long,
    val cpuNanos: Long,
    val peakHeapBytes: Long,
    val peakOldGenBytes: Long,
    val peakThreads: Int,
    val startedThreads: Long,
    val allocatedBytes: Long,
    /** CPU time used on the whole machine by everything except this JVM (registry, docker, unrelated load). */
    val otherCpuNanos: Long,
    /** Set by the orchestrator, not transmitted. */
    val round: Int = 0,
) {
    val mibPerSecond get() = bytes / MIB / (wallNanos / 1e9)

    /** Average number of cores busy outside this JVM while the iteration ran. */
    val otherCores get() = otherCpuNanos / wallNanos.toDouble()

    fun format() =
        "SAMPLE $operation $variant $bytes $wallNanos $cpuNanos $peakHeapBytes $peakOldGenBytes $peakThreads $startedThreads $allocatedBytes $otherCpuNanos"

    companion object {
        fun parse(line: String): Sample = line.split(' ').let { f ->
            Sample(
                Operation.valueOf(f[1]), Variant.valueOf(f[2]), f[3].toLong(), f[4].toLong(), f[5].toLong(),
                f[6].toLong(), f[7].toLong(), f[8].toInt(), f[9].toLong(), f[10].toLong(), f[11].toLong(),
            )
        }
    }
}

const val MIB = 1024.0 * 1024.0

/** Busy CPU time of the whole machine from the first line of `/proc/stat` (all fields except idle and iowait). */
fun systemBusyNanos(): Long {
    val ticks = File("/proc/stat").useLines { it.first() }.trim().split(Regex(" +")).drop(1).map(String::toLong)
    val busy = ticks.filterIndexed { i, _ -> i != 3 && i != 4 && i < 8 }.sum() // user nice system [idle iowait] irq softirq steal
    return busy * 10_000_000 // USER_HZ is 100 on Linux
}

/** Runs inside a fresh JVM: warm-up iterations first, then prints one [Sample] line per measured iteration. */
@Suppress("LongParameterList") // the child JVM's command-line arguments, one parameter each
fun measure(operation: Operation, variant: Variant, registry: URI, layers: List<Layer>, warmups: Int, iterations: Int) {
    val os = ManagementFactory.getOperatingSystemMXBean() as SunOperatingSystemMXBean
    val threads = ManagementFactory.getThreadMXBean() as SunThreadMXBean
    val heapPools = ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }
    // The old generation peak shows retained data; the sum of all pool peaks is dominated by young-gen sizing.
    val oldGen = heapPools.single { "Old Gen" in it.name || "Tenured" in it.name }
    val bytes = layers.sumOf { it.size }
    val pid = ProcessHandle.current().pid()

    val action: (String) -> Unit = when (variant) {
        Variant.A -> JdkTransport(registry).let { t ->
            if (operation == Operation.PULL) { repo -> t.pullAll(repo, layers) } else { repo -> t.pushAll(repo, layers) }
        }

        Variant.B -> CoroutineFacade(registry).let { t ->
            if (operation == Operation.PULL) { repo -> t.pullAllBlocking(repo, layers) } else { repo -> t.pushAllBlocking(repo, layers) }
        }

        Variant.D -> JdkTransport(registry, clients = layers.size).let { t ->
            if (operation == Operation.PULL) { repo -> t.pullAll(repo, layers) } else { repo -> t.pushAll(repo, layers) }
        }

        Variant.C -> KtorTransport(registry).let { t ->
            if (operation == Operation.PULL) { repo -> t.pullAllBlocking(repo, layers) } else { repo -> t.pushAllBlocking(repo, layers) }
        }
    }

    repeat(warmups + iterations) { i ->
        // Pull reads the prepared image; every push goes to a fresh repository.
        val repository = if (operation == Operation.PULL) IMAGE_REPOSITORY else "push/${variant.name.lowercase()}-$pid-$i"
        System.gc()
        heapPools.forEach { it.resetPeakUsage() }
        threads.resetPeakThreadCount()
        val startedBefore = threads.totalStartedThreadCount
        val allocatedBefore = threads.totalThreadAllocatedBytes
        val cpuBefore = os.processCpuTime
        val systemBefore = systemBusyNanos()
        val wallBefore = System.nanoTime()

        action(repository)
        val wall = System.nanoTime() - wallBefore
        val cpu = os.processCpuTime - cpuBefore
        val system = systemBusyNanos() - systemBefore

        val sample = Sample(
            operation = operation,
            variant = variant,
            bytes = bytes,
            wallNanos = wall,
            cpuNanos = cpu,
            peakHeapBytes = heapPools.sumOf { it.peakUsage.used },
            peakOldGenBytes = oldGen.peakUsage.used,
            peakThreads = threads.peakThreadCount,
            startedThreads = threads.totalStartedThreadCount - startedBefore,
            allocatedBytes = threads.totalThreadAllocatedBytes - allocatedBefore,
            otherCpuNanos = (system - cpu).coerceAtLeast(0),
        )
        if (i >=
            warmups
        ) {
            println(sample.format())
        } else {
            System.err.println("warm-up ${i + 1}: %.0f MiB/s".format(Locale.ROOT, sample.mibPerSecond))
        }
    }
}
