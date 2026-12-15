package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.NetworkException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.archive.ArchiveImageSource
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.ExportOption
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.image.TransferResult
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.nio.channels.ClosedByInterruptException
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * High-level client for the local Docker Engine daemon over a Unix domain socket (`unix:///var/run/docker.sock`) or
 * `tcp://` (`DOCKER_HOST`). Streams `docker save` (`GET /images/{name}/get`) and `docker load` (`POST /images/load`)
 * without holding images in memory; pure JDK 21 NIO, native-image safe.
 */
public class DockerDaemon private constructor(private val engine: DockerEngineClient) : AutoCloseable {
    private val closed = AtomicBoolean()

    /**
     * Streams [image] from the Docker daemon (`GET /images/{name}/get`) into a temporary [ImageArchive] and returns a
     * [DaemonImageSource] ready to pass to `client.images().push(...)`. Close the returned source when done to delete
     * the temporary spool file.
     *
     * @throws NotFoundException if [image] does not exist in the daemon
     * @throws de.cmdjulian.kirc.NetworkException if the daemon cannot be reached
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun source(image: ImageReference): DaemonImageSource {
        checkOpen()
        image.requireSavableName()
        val path = "/images/${encode(image.familiarString)}/get"
        val response = engine.request("GET", path)
        return response.use { res ->
            if (res.status !in 200..299) throw engine.errorOf("GET", path, res)
            // the daemon reports an export error after the 200 as a JSON error object at the end of the tar stream
            val tail = TailBuffer(ERROR_TAIL_SIZE)
            val body = object : FilterInputStream(res.body) {
                override fun read(): Int = mapped { super.read() }.also { if (it >= 0) tail.add(it) }

                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    mapped { super.read(b, off, len) }.also { if (it > 0) tail.add(b, off, it) }

                private inline fun <T> mapped(block: () -> T): T = try {
                    block()
                } catch (e: ClosedByInterruptException) {
                    throw InterruptedException(e.message).apply { initCause(e) }
                } catch (e: IOException) {
                    if (Thread.interrupted()) throw InterruptedException(e.message).apply { initCause(e) }
                    throw NetworkException("docker daemon GET $path: ${e.message}", e)
                }
            }
            try {
                val archive = ImageArchive.open(body)
                try {
                    DaemonImageSource(archive, archive.image().source() as ArchiveImageSource)
                } catch (t: Throwable) {
                    try {
                        archive.close()
                    } catch (_: Throwable) {
                    }
                    throw t
                }
            } catch (e: CorruptArchiveException) {
                val error = streamError(tail.bytes()) ?: throw e
                throw UnexpectedStatusException("docker daemon GET $path: $error", res.status, cause = e)
            }
        }
    }

    /**
     * Loads a `docker save` tar stream into the Docker daemon (`POST /images/load`).
     *
     * @throws UnexpectedStatusException if the daemon rejects the archive or reports a load error
     * @throws de.cmdjulian.kirc.NetworkException if the daemon cannot be reached
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun load(stream: InputStream) {
        checkOpen()
        val path = "/images/load"
        val response = engine.request("POST", path, contentType = "application/x-tar") { out ->
            stream.copyTo(out, COPY_BUFFER_SIZE)
        }
        response.use { res ->
            if (res.status !in 200..299) throw engine.errorOf("POST", path, res)
            val body = try {
                res.body.readAllBytes().decodeToString()
            } catch (e: ClosedByInterruptException) {
                throw InterruptedException(e.message).apply { initCause(e) }
            } catch (e: IOException) {
                if (Thread.interrupted()) throw InterruptedException(e.message).apply { initCause(e) }
                throw NetworkException("docker daemon POST $path: ${e.message}", e)
            }
            checkLoadErrors(res.status, body)
        }
    }

    /**
     * Exports [reference] from [client] in Docker 25 format and streams it directly into the Docker daemon
     * (`POST /images/load`) via a pipe, without writing a temporary archive file.
     *
     * @throws InterruptedException if the calling thread is interrupted; the export is stopped and its thread joined
     *   before this returns, and the cancel is reported in place of any failure the aborted export ran into
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun load(client: RegistryClient, reference: ImageReference, vararg options: ExportOption): TransferResult =
        streamLoad { out -> client.images().export(reference, out, ArchiveFormat.DOCKER_25, *options) }

    /**
     * Exports [source] in Docker 25 format and streams it directly into the Docker daemon (`POST /images/load`) via a
     * pipe, without writing a temporary archive file.
     *
     * @throws InterruptedException if the calling thread is interrupted; the export is stopped and its thread joined
     *   before this returns, and the cancel is reported in place of any failure the aborted export ran into
     */
    @Throws(IOException::class, InterruptedException::class)
    public fun load(source: ImageSource, reference: ImageReference, vararg options: ExportOption): TransferResult =
        streamLoad { out -> ImageOperations.export(source, reference, out, ArchiveFormat.DOCKER_25, *options) }

    /**
     * Runs [export] on a virtual thread and streams its output into [load]. If the export fails first, its error is
     * thrown; if the upload fails first (daemon error, caller interrupt), that error is thrown and the failure the
     * aborted export runs into is only added as suppressed.
     */
    internal fun streamLoad(export: (OutputStream) -> TransferResult): TransferResult {
        checkOpen()
        val pipeIn = PipedInputStream(PIPE_BUFFER_SIZE)
        val pipeOut = PipedOutputStream(pipeIn)
        val result = AtomicReference<TransferResult>()
        val exportError = AtomicReference<Throwable>()
        // The error is recorded before the pipe is closed, and the reader waits for the exporter to finish before it
        // accepts an EOF: otherwise a failed (or self-closing) export could be read as a clean end of upload and the
        // daemon would receive a properly terminated but truncated tar.
        val exporter = Thread.startVirtualThread {
            try {
                result.set(export(pipeOut))
            } catch (t: Throwable) {
                exportError.set(t)
            } finally {
                try {
                    pipeOut.close()
                } catch (_: Throwable) {
                }
            }
        }
        val wrappedIn = object : FilterInputStream(pipeIn) {
            override fun read(): Int = checked { super.read() }

            override fun read(b: ByteArray, off: Int, len: Int): Int = checked { super.read(b, off, len) }

            private inline fun checked(block: () -> Int): Int {
                exportError.get()?.let { throw IOException("export failed", it) }
                val n = try {
                    block()
                } catch (e: SocketTimeoutException) {
                    throw e
                } catch (e: InterruptedIOException) {
                    // PipedInputStream turns an interrupt into a bare InterruptedIOException and clears the flag;
                    // restore it so DockerEngineClient.request maps the cancel to InterruptedException.
                    Thread.currentThread().interrupt()
                    throw e
                }
                if (n < 0) {
                    try {
                        exporter.join()
                    } catch (e: InterruptedException) {
                        // join cleared the flag; restore it for the same reason as above
                        Thread.currentThread().interrupt()
                        throw InterruptedIOException(e.message).apply { initCause(e) }
                    }
                    exportError.get()?.let { throw IOException("export failed", it) }
                }
                return n
            }
        }
        @Suppress("InstanceOfCheckForException") // one cleanup for every failure; only what is rethrown depends on the type
        try {
            wrappedIn.use { input -> load(input) }
        } catch (t: Throwable) {
            // Only an export error recorded before the abort below can be the cause of the failure; anything the
            // exporter fails with after pipeIn is closed and it is interrupted ("Pipe closed", an interrupted read)
            // is a consequence of the abort and must not hide the real cause.
            val early = exportError.get()
            try {
                pipeIn.close()
            } catch (_: Throwable) {
            }
            exporter.interrupt()
            val interrupted = joinUninterruptibly(exporter)
            // The caller's cancel wins over whatever the interrupted exporter failed with.
            if (t !is InterruptedException) {
                if (interrupted) Thread.currentThread().interrupt()
                if (early != null) {
                    if (early !== t) early.addSuppressed(t)
                    throw early
                }
            }
            exportError.get()?.let { if (it !== t) t.addSuppressed(it) }
            throw t
        }
        exporter.join()
        exportError.get()?.let { throw it }
        return result.get()
    }

    /**
     * Waits for [thread] to terminate even if the current thread is interrupted, so a cancelled [streamLoad] never
     * returns while its exporter is still running. Returns `true` if an interrupt was consumed while waiting.
     */
    private fun joinUninterruptibly(thread: Thread): Boolean {
        var interrupted = Thread.interrupted()
        while (true) {
            try {
                thread.join()
                return interrupted
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
    }

    /** Returns `true` if [image] exists in the Docker daemon (`GET /images/{name}/json`). */
    @Throws(InterruptedException::class)
    public fun exists(image: ImageReference): Boolean {
        checkOpen()
        image.requireSavableName()
        val path = "/images/${encode(image.familiarString)}/json"
        return engine.request("GET", path).use { res ->
            when (res.status) {
                in 200..299 -> true
                404 -> false
                else -> throw engine.errorOf("GET", path, res)
            }
        }
    }

    /**
     * Removes [image] from the Docker daemon (`DELETE /images/{name}`).
     *
     * @throws NotFoundException if [image] does not exist
     */
    @Throws(InterruptedException::class)
    public fun remove(image: ImageReference, force: Boolean = false) {
        checkOpen()
        image.requireSavableName()
        val path = "/images/${encode(image.familiarString)}?force=$force"
        engine.request("DELETE", path).use { res ->
            if (res.status !in 200..299) throw engine.errorOf("DELETE", path, res)
        }
    }

    override fun close() {
        closed.set(true)
    }

    private fun checkOpen() {
        check(!closed.get()) { "DockerDaemon is closed" }
    }

    public companion object {
        /** The default Docker Engine socket URI on Unix. */
        public const val DEFAULT_HOST: String = "unix:///var/run/docker.sock"

        private const val COPY_BUFFER_SIZE = 64 * 1024
        private const val PIPE_BUFFER_SIZE = 64 * 1024
        private const val ERROR_TAIL_SIZE = 8 * 1024

        /** Connects using `DOCKER_HOST` if set, otherwise [DEFAULT_HOST]. */
        public fun connect(): DockerDaemon {
            val env = System.getenv("DOCKER_HOST")?.takeIf { it.isNotBlank() } ?: DEFAULT_HOST
            return connect(env)
        }

        /** Connects to [host] (`unix:///path/to/socket`, `tcp://host:port`, or `http://host:port`). */
        public fun connect(host: String): DockerDaemon = DockerDaemon(DockerEngineClient.parse(host))

        /** Connects to the Unix domain socket at [socket]. */
        public fun connect(socket: Path): DockerDaemon = DockerDaemon(DockerEngineClient.socket(socket))

        private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

        /**
         * The message of the JSON error object (`{"errorDetail":{...},"error":"..."}`) that [tail], the end of a
         * response, ends with, `null` if it does not end with one.
         */
        private fun streamError(tail: ByteArray): String? {
            val text = tail.decodeToString().trimEnd()
            if (!text.endsWith('}')) return null
            var start = text.lastIndexOf('{')
            while (start >= 0) {
                val error = runCatching { Json.parseToJsonElement(text.substring(start)) as? JsonObject }.getOrNull()
                    ?.get("error")?.let { runCatching { it.jsonPrimitive.contentOrNull }.getOrNull() }
                if (!error.isNullOrEmpty()) return error
                start = text.lastIndexOf('{', start - 1)
            }
            return null
        }

        private fun checkLoadErrors(status: Int, body: String) {
            for (line in body.lineSequence()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                val obj = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: continue
                val error = obj["error"]?.jsonPrimitive?.contentOrNull
                if (!error.isNullOrEmpty()) {
                    throw UnexpectedStatusException("docker daemon POST /images/load: $error", status)
                }
            }
        }
    }
}

/**
 * An [ImageSource] backed by an image streamed from a [DockerDaemon]; [close] deletes the temporary archive spool file.
 */
public class DaemonImageSource internal constructor(private val archive: ImageArchive, internal val archiveSource: ArchiveImageSource) :
    ImageSource,
    AutoCloseable {
    override fun root(): Descriptor = archiveSource.root()

    override fun manifest(descriptor: Descriptor): ByteArray = archiveSource.manifest(descriptor)

    override fun blob(descriptor: Descriptor): BlobSource = archiveSource.blob(descriptor)

    override fun close() {
        archive.close()
    }
}

/** The last [capacity] bytes written to it. */
private class TailBuffer(private val capacity: Int) {
    private val buffer = ByteArray(capacity)
    private var size = 0L

    fun add(b: Int) {
        buffer[(size % capacity).toInt()] = b.toByte()
        size++
    }

    fun add(b: ByteArray, off: Int, len: Int) {
        val skip = maxOf(0, len - capacity)
        for (i in off + skip until off + len) add(b[i].toInt())
    }

    fun bytes(): ByteArray {
        if (size <= capacity) return buffer.copyOf(size.toInt())
        val start = (size % capacity).toInt()
        return buffer.copyOfRange(start, capacity) + buffer.copyOfRange(0, start)
    }
}
