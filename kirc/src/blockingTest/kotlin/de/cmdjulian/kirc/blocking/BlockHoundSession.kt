package de.cmdjulian.kirc.blocking

import org.junit.platform.launcher.LauncherSession
import org.junit.platform.launcher.LauncherSessionListener
import reactor.blockhound.BlockHound
import reactor.blockhound.BlockingOperationError
import reactor.blockhound.integration.BlockHoundIntegration
import java.io.File

/**
 * Installs BlockHound for the `blockingTest` task of the facade modules (see `blockingGuard` in build.gradle.kts), which
 * runs their tests a second time to check that kirc's facades never block a thread that must not block.
 *
 * Non-blocking threads are those BlockHound's integrations name (the worker threads of `Dispatchers.Default` through
 * kotlinx-coroutines-debug, Reactor's `parallel` and `single` schedulers) and the test thread itself: JUnit runs a
 * `suspend` test in `runBlocking` there and the Reactor tests subscribe there, so it stands for a caller on such a
 * thread.
 *
 * Tests block on purpose (latches, files they assert on, servers, `runBlocking` and Reactor's `block` for their result),
 * so a blocking call counts only when a facade call makes it: the nearest frame of a `de.cmdjulian.kirc` class on the
 * stack (other than this listener's) is main code, not a test class, and the coroutines or Reactor facade's main code is
 * on the stack. Building a client (a kirc constructor or `Builder` below the facade) is synchronous by contract and
 * stays out, as does a JDK or library class initialiser
 * (`<clinit>`) between the blocking call and kirc, a one-time cost rather than a blocked call. The test classes are read
 * from the class directories in the system property `kirc.blockhound.testClassDirs`, not through reflection.
 */
class BlockHoundSession : LauncherSessionListener {
    override fun launcherSessionOpened(session: LauncherSession) {
        if (System.getProperty(ENABLED) != "true") return
        val testClasses = System.getProperty(TEST_CLASS_DIRS).orEmpty().split(File.pathSeparator)
            .filter(String::isNotBlank).flatMap(::classNames).toSet()
        BlockHound.install(KircIntegration(testClasses))
    }

    private class KircIntegration(private val testClasses: Set<String>) : BlockHoundIntegration {
        override fun applyTo(builder: BlockHound.Builder) {
            // BlockHound 1.0.19 knows FileInputStream but not the NIO file API (Files.*, FileChannel): on JDK 25 it ends in natives
            // its built-in list does not name, so they are added here (stat and close stay out: too fine-grained)
            JDK25_BLOCKING.forEach { (owner, methods) ->
                methods.forEach { (name, signature) -> builder.markAsBlocking(owner, name, signature) }
            }
            builder
                .nonBlockingThreadPredicate { current -> current.or { it.name.startsWith(TEST_THREAD) } }
                // no allowBlockingCallsInside for runBlocking or block(): a suspend test runs inside runBlocking, so it
                // would exempt the whole test body; the nearest kirc frame tells a test's own wait from kirc's instead
                .blockingMethodCallback { method -> if (byKirc()) throw BlockingOperationError(method) }
        }

        /**
         * Whether a facade call blocks: a frame of the coroutines or Reactor facade is on the stack, the nearest kirc frame
         * is main code (not a test), and no class is being initialised in between (a one-time cost, not a blocked call).
         */
        private fun byKirc(): Boolean {
            val frames = Thread.currentThread().stackTrace.filterNot { it.className.startsWith(SELF) }
            val nearest = frames.indexOfFirst { it.className.startsWith(KIRC) }
            if (nearest < 0 || frames[nearest].isTest()) return false
            if (frames.take(nearest).any { it.methodName == CLASS_INIT }) return false
            val facade = frames.indexOfFirst { frame -> FACADES.any(frame.className::startsWith) && !frame.isTest() }
            if (facade < 0) return false
            // building a client or an archive is synchronous by contract, also through a facade's factory
            return frames.subList(nearest, facade + 1).none { it.methodName == CONSTRUCTOR || it.className.endsWith(BUILDER) }
        }

        private fun StackTraceElement.isTest() = className.substringBefore(LAMBDA) in testClasses
    }

    private companion object {
        const val ENABLED = "kirc.blockhound"
        const val TEST_CLASS_DIRS = "kirc.blockhound.testClassDirs"
        const val TEST_THREAD = "Test worker"
        const val KIRC = "de.cmdjulian.kirc."
        const val LAMBDA = "$\$Lambda"
        const val SELF = "de.cmdjulian.kirc.blocking.BlockHoundSession"
        const val CLASS_INIT = "<clinit>"
        const val CONSTRUCTOR = "<init>"
        const val BUILDER = "\$Builder"
        val FACADES = listOf("de.cmdjulian.kirc.coroutines.", "de.cmdjulian.kirc.reactor.")
        const val FD = "Ljava/io/FileDescriptor;"

        val JDK25_BLOCKING: Map<String, List<Pair<String, String>>> = mapOf(
            "sun.nio.ch.UnixFileDispatcherImpl" to listOf(
                "read0" to "(${FD}JI)I",
                "pread0" to "(${FD}JIJ)I",
                "readv0" to "(${FD}JI)J",
                "write0" to "(${FD}JI)I",
                "pwrite0" to "(${FD}JIJ)I",
                "writev0" to "(${FD}JI)J",
                "force0" to "(${FD}Z)I",
                "truncate0" to "(${FD}J)I",
                "lock0" to "(${FD}ZJJZ)I",
            ),
            "sun.nio.ch.FileDispatcherImpl" to listOf(
                "transferTo0" to "(${FD}JJ${FD}Z)J",
                "transferFrom0" to "(${FD}${FD}JJZ)J",
            ),
            "sun.nio.fs.UnixNativeDispatcher" to listOf(
                "open0" to "(JII)I",
                "openat0" to "(IJII)I",
                "read0" to "(IJI)I",
                "write0" to "(IJI)I",
                "unlink0" to "(J)V",
                "unlinkat0" to "(IJI)V",
                "rename0" to "(JJ)V",
                "renameat0" to "(IJIJ)V",
                "mkdir0" to "(JI)V",
                "rmdir0" to "(J)V",
            ),
        )

        fun classNames(dir: String): List<String> {
            val root = File(dir)
            if (!root.isDirectory) return emptyList()
            return root.walk().filter { it.isFile && it.name.endsWith(".class") }
                .map { it.relativeTo(root).path.removeSuffix(".class").replace(File.separatorChar, '.') }.toList()
        }
    }
}
