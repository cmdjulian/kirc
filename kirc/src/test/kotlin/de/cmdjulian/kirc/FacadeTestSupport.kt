package de.cmdjulian.kirc

import com.sun.net.httpserver.HttpExchange
import de.cmdjulian.kirc.transport.HttpRequest
import de.cmdjulian.kirc.transport.HttpResponse
import de.cmdjulian.kirc.transport.HttpTransport
import de.cmdjulian.kirc.transport.JdkHttpTransport
import java.io.IOException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Test helpers shared by the facade modules (kirc-coroutines, kirc-reactor), which depend on kirc's test output.

/** A [JdkHttpTransport] that records the thread of every exchange, to check where the core runs. */
class RecordingTransport : HttpTransport {
    private val delegate = JdkHttpTransport.create()
    val threads: MutableList<Thread> = CopyOnWriteArrayList()

    override fun execute(request: HttpRequest): HttpResponse {
        threads += Thread.currentThread()
        return delegate.execute(request)
    }

    /** Waits until every thread that ran an exchange has ended, and fails if one is still alive after [timeout]. */
    fun awaitThreadsEnded(timeout: Duration = Duration.ofSeconds(10)) {
        val deadline = System.nanoTime() + timeout.toNanos()
        threads.toSet().forEach { it.join(Duration.ofNanos(maxOf(1, deadline - System.nanoTime()))) }
        val alive = threads.toSet().filter { it.isAlive }
        check(alive.isEmpty()) {
            "threads still running after $timeout: ${alive.joinToString { "$it at ${it.stackTrace.take(6).joinToString(" <- ")}" }}"
        }
    }

    override fun close() = delegate.close()
}

/** Sends a response of [size] bytes very slowly until the client aborts the exchange, then counts down [aborted]. */
fun dribble(exchange: HttpExchange, size: Long, aborted: CountDownLatch) {
    try {
        exchange.sendResponseHeaders(200, size)
        while (true) {
            exchange.responseBody.write(ByteArray(1024))
            exchange.responseBody.flush()
            Thread.sleep(50)
        }
    } catch (e: IOException) {
        aborted.countDown()
        throw e
    }
}

/**
 * Sends a chunked body (no `Content-Length`, which would have to match the descriptor size) one byte every 50 ms until
 * the client aborts the exchange, then counts down [aborted]. A small layer (about 100 bytes) takes seconds to fail.
 */
fun trickle(exchange: HttpExchange, aborted: CountDownLatch) {
    try {
        exchange.sendResponseHeaders(200, 0)
        while (true) {
            exchange.responseBody.write(ByteArray(1))
            exchange.responseBody.flush()
            Thread.sleep(50)
        }
    } catch (e: IOException) {
        aborted.countDown()
        throw e
    }
}

/** Polls [condition] every 20 ms and fails if it is not met within 20 s. */
fun waitUntil(condition: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
    while (!condition()) {
        check(System.nanoTime() < deadline) { "condition not met in time" }
        Thread.sleep(20)
    }
}

/**
 * Where `Files.createTempFile` puts files, as archive spool files: `java.io.tmpdir`, as it was at image build time in a
 * native image.
 */
val tempFileDirectory: Path by lazy { Files.createTempFile("kirc-probe-", ".tmp").also(Files::delete).parent }

/** The names of the archive spool files (`kirc-archive-*`) in the temporary directory. */
fun spoolFiles(): Set<String> = Files.list(tempFileDirectory).use { files ->
    files.map { it.fileName.toString() }.filter { it.startsWith("kirc-archive-") }.toList().toSet()
}

/** The names of the export prefetch spool directories (`kirc-export-*`) in the temporary directory. */
fun exportSpoolDirs(): Set<String> = Files.list(tempFileDirectory).use { files ->
    files.map { it.fileName.toString() }.filter { it.startsWith("kirc-export-") }.toList().toSet()
}

/**
 * `java.lang.reflect` helpers for the facades' parity tests. JVM only: a native image supports reflection only for
 * registered classes, and kirc registers none.
 */
object ApiMethods {
    private val OBJECT_METHODS = setOf("toString", "equals", "hashCode")

    /** Static methods that create the blocking type itself; the facades wrap an existing one. */
    private val FACTORIES = setOf("builder", "create")

    /** The public API methods of [type]: no Kotlin-internal (mangled), synthetic or `Object` methods, no factories. */
    fun publicMethods(type: Class<*>, static: Boolean): List<Method> = type.declaredMethods.filter {
        Modifier.isPublic(it.modifiers) && Modifier.isStatic(it.modifiers) == static && !it.isSynthetic && !it.isBridge &&
            '$' !in it.name && it.name !in OBJECT_METHODS && !(static && it.name in FACTORIES)
    }

    fun signature(method: Method): String = "${method.name}(${method.parameterTypes.joinToString { it.simpleName }})"
}
