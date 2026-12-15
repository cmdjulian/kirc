package de.cmdjulian.kirc.transport

import java.io.IOException
import java.io.InputStream
import java.io.UncheckedIOException
import java.nio.ByteBuffer
import java.util.concurrent.Flow
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * A request body read from the stream [opener] returns, in chunks of [chunkSize] bytes: what
 * `BodyPublishers.ofInputStream` does, but with chunks of our size instead of the JDK `HttpClient`'s JVM-wide
 * `jdk.httpclient.bufsize` (16 KiB by default). Fewer, larger chunks mean fewer buffers and socket writes per upload.
 *
 * A chunk holds what one read returns plus what is then available without waiting, so a slow source is sent as it arrives.
 *
 * It behaves like `ofInputStream`: every subscription (a retry sends the body again) opens the stream when it
 * subscribes, letting an exception of [opener] propagate; chunks are read on the thread that requests them; the
 * stream is closed at its end and after a read error, which is signalled as `UncheckedIOException`; a cancelled
 * subscription leaves the stream to its owner.
 */
internal class StreamBodyPublisher(private val opener: () -> InputStream, private val chunkSize: Int = CHUNK_SIZE) :
    Flow.Publisher<ByteBuffer> {
    init {
        require(chunkSize > 0) { "chunkSize must be positive" }
    }

    override fun subscribe(subscriber: Flow.Subscriber<in ByteBuffer>) {
        val subscription = Subscription(subscriber, opener())
        subscriber.onSubscribe(subscription)
    }

    private inner class Subscription(private val subscriber: Flow.Subscriber<in ByteBuffer>, private val input: InputStream) :
        Flow.Subscription {
        private val demand = AtomicLong()

        /** Drain passes requested while one runs; only the thread that raised it from 0 emits (signals stay serial). */
        private val work = AtomicInteger()

        @Volatile
        private var cancelled = false

        @Volatile
        private var done = false

        @Volatile
        private var error: Throwable? = null

        override fun request(n: Long) {
            if (cancelled || done) return
            if (n <= 0) {
                error = IllegalArgumentException("non-positive subscription request: $n")
            } else {
                demand.getAndAccumulate(n) { current, add -> if (current + add < 0) Long.MAX_VALUE else current + add }
            }
            drain()
        }

        override fun cancel() {
            cancelled = true
        }

        private fun drain() {
            if (work.getAndIncrement() != 0) return
            var missed = 1
            while (true) {
                emit()
                missed = work.addAndGet(-missed)
                if (missed == 0) return
            }
        }

        /** The chunk read ahead (as `ofInputStream` does, so the end is signalled without further demand). */
        private var next: ByteArray? = null
        private var nextLength = 0

        /** The buffer reads go to, reused until a full chunk is handed over. */
        private var scratch: ByteArray? = null

        /** Runs on one thread at a time (see [drain]). */
        private fun emit() {
            error?.let { fail(it) }
            while (!cancelled && !done) {
                val chunk = next ?: readAhead() ?: return
                if (nextLength < 0) {
                    done = true
                    close()?.let { subscriber.onError(it) } ?: subscriber.onComplete()
                    return
                }
                if (demand.get() == 0L) return
                demand.decrementAndGet()
                next = null
                subscriber.onNext(ByteBuffer.wrap(chunk, 0, nextLength))
            }
        }

        /** Reads the next chunk into [next] and [nextLength]; `null` if the read failed (and was signalled). */
        private fun readAhead(): ByteArray? {
            val buffer = scratch ?: ByteArray(chunkSize).also { scratch = it }
            nextLength = try {
                fill(buffer)
            } catch (e: IOException) {
                fail(UncheckedIOException(e))
                return null
            } catch (e: Throwable) {
                fail(e)
                return null
            }
            // the HttpClient keeps a chunk until it is written: a full one is handed over, a partial one (a source
            // that delivers less at a time, e.g. a download in 16 KiB buffers) is copied to its size, so no more is
            // allocated than is sent
            val chunk = when {
                nextLength == chunkSize -> buffer.also { scratch = null }
                nextLength > 0 -> buffer.copyOf(nextLength)
                else -> buffer
            }
            next = chunk
            return chunk
        }

        /**
         * Reads into [chunk]: waits for the first bytes like one `read`, then adds only what is available without
         * waiting, so a slow source (a download being copied) is sent as it arrives, not held back to fill the chunk.
         * Returns the bytes read, `-1` at the end of the stream.
         */
        private fun fill(chunk: ByteArray): Int {
            var n = input.read(chunk, 0, chunk.size)
            if (n <= 0) return n
            while (n < chunk.size && available() > 0) {
                val more = input.read(chunk, n, chunk.size - n)
                if (more <= 0) break
                n += more
            }
            return n
        }

        /** What [input] has available; 0 if it cannot tell, so what was read is sent and the next read reports why. */
        private fun available(): Int = try {
            input.available()
        } catch (_: IOException) {
            0
        }

        private fun fail(e: Throwable) {
            if (done) return
            done = true
            close()?.let(e::addSuppressed)
            if (!cancelled) subscriber.onError(e)
        }

        /** Closes the stream; returns what closing threw. */
        private fun close(): Throwable? = try {
            input.close()
            null
        } catch (e: IOException) {
            UncheckedIOException(e)
        }
    }

    internal companion object {
        /** The chunk size: 64 KiB was the fastest `jdk.httpclient.bufsize` in a registry-to-registry copy. */
        const val CHUNK_SIZE = 64 * 1024
    }
}
