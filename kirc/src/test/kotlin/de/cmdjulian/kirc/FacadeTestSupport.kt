package de.cmdjulian.kirc

import com.sun.net.httpserver.HttpExchange
import de.cmdjulian.kirc.transport.HttpRequest
import de.cmdjulian.kirc.transport.HttpResponse
import de.cmdjulian.kirc.transport.HttpTransport
import de.cmdjulian.kirc.transport.JdkHttpTransport
import java.io.IOException
import java.lang.classfile.ClassFile
import java.lang.classfile.ClassModel
import java.lang.constant.ClassDesc
import java.lang.constant.MethodTypeDesc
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
 * Reads the API of a class from its compiled class file with the JDK ClassFile API, without reflection (kirc uses none,
 * not even in tests). JVM only: a native image has no class files to read.
 */
object ApiMethods {
    private val OBJECT_METHODS = setOf("toString", "equals", "hashCode")

    /** Static methods that create the blocking type itself; the facades wrap an existing one. */
    private val FACTORIES = setOf("builder", "create")

    /** A method as declared in a class file. */
    class ApiMethod(val name: String, type: MethodTypeDesc, private val flags: Int) {
        val parameterTypes: List<ClassDesc> = type.parameterList()
        val returnType: ClassDesc = type.returnType()
        val isPublic: Boolean get() = flags and ClassFile.ACC_PUBLIC != 0
        val isStatic: Boolean get() = flags and ClassFile.ACC_STATIC != 0
        val isSynthetic: Boolean get() = flags and ClassFile.ACC_SYNTHETIC != 0
        val isBridge: Boolean get() = flags and ClassFile.ACC_BRIDGE != 0
        val isVarArgs: Boolean get() = flags and ClassFile.ACC_VARARGS != 0
    }

    /** The type descriptor of [type], to compare with [ApiMethod.parameterTypes] and [ApiMethod.returnType]. */
    fun desc(type: Class<*>): ClassDesc = ClassDesc.ofDescriptor(type.descriptorString())

    private fun model(internalName: String): ClassModel {
        val bytes = ClassLoader.getSystemClassLoader().getResourceAsStream("$internalName.class")?.use { it.readAllBytes() }
            ?: error("class file of $internalName not found")
        return ClassFile.of().parse(bytes)
    }

    private fun internalName(type: Class<*>): String = type.name.replace('.', '/')

    private fun declared(internalName: String): List<ApiMethod> = model(internalName).methods()
        .filter { !it.methodName().stringValue().startsWith("<") }
        .map { ApiMethod(it.methodName().stringValue(), it.methodTypeSymbol(), it.flags().flagsMask()) }

    /** All methods declared by [type] (like `Class.getDeclaredMethods`), constructors excluded. */
    fun declaredMethods(type: Class<*>): List<ApiMethod> = declared(internalName(type))

    /** The public methods of [type] including inherited ones (like `Class.getMethods`). */
    fun allMethods(type: Class<*>): List<ApiMethod> {
        val seen = mutableSetOf<String>()
        val result = mutableListOf<ApiMethod>()
        val queue = ArrayDeque(listOf(internalName(type)))
        while (queue.isNotEmpty()) {
            val name = queue.removeFirst()
            if (!seen.add(name)) continue
            val model = model(name)
            result += declared(name).filter { it.isPublic }
            model.superclass().ifPresent { queue += it.asInternalName() }
            model.interfaces().forEach { queue += it.asInternalName() }
        }
        return result
    }

    /** The public method [name] of [type] with exactly [parameterTypes]. */
    fun method(type: Class<*>, name: String, vararg parameterTypes: Class<*>): ApiMethod =
        allMethods(type).single { it.name == name && it.parameterTypes == parameterTypes.map(::desc) }

    /** The public API methods of [type]: no Kotlin-internal (mangled), synthetic or `Object` methods, no factories. */
    fun publicMethods(type: Class<*>, static: Boolean): List<ApiMethod> = declaredMethods(type).filter {
        it.isPublic && it.isStatic == static && !it.isSynthetic && !it.isBridge &&
            '$' !in it.name && it.name !in OBJECT_METHODS && !(static && it.name in FACTORIES)
    }

    /** `name(SimpleType, ...)`, with the simple names `Class.getSimpleName` gives. */
    fun signature(method: ApiMethod): String =
        "${method.name}(${method.parameterTypes.joinToString { it.displayName().substringAfterLast('$') }})"
}
