package de.cmdjulian.kirc.image

import java.io.IOException
import java.io.OutputStream
import java.util.Objects
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.concurrent.withLock

/**
 * gzip compressed on several cores, the way `pigz` does it: the input is cut into blocks of [BLOCK_SIZE] bytes, each
 * compressed on its own virtual thread as raw deflate at level 6 with the last 32 KiB of the block before it as preset
 * dictionary, every block but the last ending byte aligned (sync flush), the last one finishing the deflate stream.
 * One gzip member (no name, modification time 0, the header of the JDK's `GZIPOutputStream`) holds the blocks in
 * order, followed by the CRC-32 and size of the whole input.
 *
 * The output depends only on the input: never on [parallelism] or timing. [BLOCK_SIZE] is part of that format and
 * must never change, or the digests of every layer kirc compresses change with it. An input of one block is
 * compressed on the calling thread and is byte for byte what `GZIPOutputStream` writes at level 6.
 *
 * At most [window] blocks are in flight, so memory stays bounded (about 2 x 128 KiB per block): two per core, at most
 * [MAX_WINDOW], and at most one per [HEAP_PER_BLOCK] of the maximum heap, so a small heap (e.g. 48 MiB) is not filled
 * with blocks that outlive young collections. [write] waits for the oldest block only when the window is full; an interrupt while waiting aborts the stream and throws
 * `InterruptedException`. [abort] (also called on any failure) stops the blocks in flight without waiting for them
 * and frees every `Deflater`. Not thread-safe, like any `OutputStream`.
 */
internal class ParallelGzipOutputStream(
    private val output: OutputStream,
    parallelism: Int = Runtime.getRuntime().availableProcessors(),
    maxHeap: Long = Runtime.getRuntime().maxMemory(),
) : OutputStream() {
    init {
        require(parallelism > 0) { "parallelism must be positive" }
    }

    /** The most blocks compressed or waiting to be written at once. */
    internal val window: Int = minOf(2L * parallelism, MAX_WINDOW.toLong(), maxHeap / HEAP_PER_BLOCK).toInt().coerceAtLeast(MIN_WINDOW)

    /** Blocks submitted and not yet written to [output], oldest first. */
    private val pending = ArrayDeque<Pending>()

    /** Blocks no longer needed (neither compressed, written, nor the dictionary of a later block), for reuse. */
    private val spare = ArrayDeque<Block>()
    private val crc = CRC32()
    private var size = 0L
    private var current = Block()

    /** The block submitted before [current], whose tail is the dictionary of [current]. */
    private var previous: Block? = null

    /** The last block written to [output]: the dictionary of the block after it, reused once that one is written. */
    private var lastWritten: Block? = null
    private var executor: ExecutorService? = null
    private var state = State.OPEN

    private val lock = ReentrantLock()
    private val idleDeflaters = ArrayDeque<Deflater>()

    /** Set once the stream is finished or aborted: deflaters given back are ended, none are handed out. */
    private var released = false
    private val liveDeflaters = AtomicInteger()

    /** The number of `Deflater`s created and not yet ended, for tests. */
    internal val deflaters: Int get() = liveDeflaters.get()

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        Objects.checkFromIndexSize(off, len, b.size)
        ensureOpen()
        if (len == 0) return
        guarded {
            crc.update(b, off, len)
            size += len
            var from = off
            var remaining = len
            while (remaining > 0) {
                // a full block is submitted only once more input follows: the last block must finish the stream
                if (current.length == BLOCK_SIZE) submit(last = false)
                val n = minOf(remaining, BLOCK_SIZE - current.length)
                System.arraycopy(b, from, current.input, current.length, n)
                current.length += n
                from += n
                remaining -= n
            }
        }
    }

    override fun flush() {
        ensureOpen()
        output.flush()
    }

    /** Writes the rest of the compressed stream and the gzip trailer, then closes [output]. */
    override fun close() {
        if (state == State.OPEN) {
            guarded {
                if (pending.isEmpty() && previous == null) {
                    // a single block: no thread needed, and no dictionary, so it equals GZIPOutputStream's output
                    output.write(HEADER)
                    compress(current, null, last = true)
                    output.write(current.output, 0, current.outputLength)
                } else {
                    submit(last = true)
                    while (pending.isNotEmpty()) writeOldest()
                }
                writeTrailer()
                state = State.FINISHED
                release()
            }
        }
        output.close()
    }

    /** Stops the blocks in flight (without waiting) and frees the deflaters; nothing can be written afterwards. */
    fun abort() {
        if (state == State.ABORTED) return
        state = State.ABORTED
        pending.forEach { it.future.cancel(true) }
        pending.clear()
        release()
    }

    private fun release() {
        executor?.shutdownNow()
        lock.withLock {
            released = true
            idleDeflaters.forEach(::end)
            idleDeflaters.clear()
        }
    }

    private fun ensureOpen() {
        if (state != State.OPEN) throw IOException("gzip stream is ${if (state == State.FINISHED) "closed" else "aborted"}")
    }

    /** Runs [block]; any failure (an interrupt too) aborts the stream. */
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            abort()
            throw e
        }
    }

    private fun submit(last: Boolean) {
        if (pending.size >= window) writeOldest()
        val block = current
        val dictionary = previous
        val executor = executor ?: Executors.newThreadPerTaskExecutor(Thread.ofVirtual().factory()).also { executor = it }
        val future = executor.submit { compress(block, dictionary, last) }
        if (previous == null) output.write(HEADER)
        pending.addLast(Pending(block, future))
        previous = block
        current = spare.removeLastOrNull() ?: Block()
        current.length = 0
        // write what is done already, so output flows while the window fills
        while (pending.isNotEmpty() && pending.first().future.isDone) writeOldest()
    }

    /** Waits for the oldest pending block and writes it. */
    private fun writeOldest() {
        val oldest = pending.first()
        try {
            oldest.future.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
        pending.removeFirst()
        output.write(oldest.block.output, 0, oldest.block.outputLength)
        lastWritten?.let { if (spare.size < window) spare.addLast(it) }
        lastWritten = oldest.block
    }

    private fun writeTrailer() {
        val trailer = ByteArray(TRAILER_SIZE)
        writeIntLe(trailer, 0, crc.value.toInt())
        writeIntLe(trailer, 4, size.toInt())
        output.write(trailer)
    }

    /** Compresses [block] into its output, primed with the end of [dictionary]; [last] finishes the deflate stream. */
    private fun compress(block: Block, dictionary: Block?, last: Boolean) {
        val deflater = borrow() ?: return
        try {
            if (dictionary != null) deflater.setDictionary(dictionary.input, BLOCK_SIZE - DICTIONARY_SIZE, DICTIONARY_SIZE)
            deflater.setInput(block.input, 0, block.length)
            if (last) deflater.finish()
            val mode = if (last) Deflater.NO_FLUSH else Deflater.SYNC_FLUSH
            var length = 0
            while (true) {
                if (length == block.output.size) block.output = block.output.copyOf(block.output.size * 2)
                val n = deflater.deflate(block.output, length, block.output.size - length, mode)
                length += n
                // a sync flush is complete once it leaves room in the output; the end of the stream says so itself
                if (if (last) deflater.finished() else length < block.output.size) break
            }
            block.outputLength = length
        } finally {
            giveBack(deflater)
        }
    }

    /** A deflater for one block, `null` if the stream was aborted or finished. */
    private fun borrow(): Deflater? = lock.withLock {
        if (released) return null
        idleDeflaters.removeLastOrNull()?.apply { reset() }
            ?: Deflater(LEVEL, true).also { liveDeflaters.incrementAndGet() }
    }

    private fun giveBack(deflater: Deflater) {
        val idle = lock.withLock { if (released) false else idleDeflaters.add(deflater) }
        if (!idle) end(deflater)
    }

    private fun end(deflater: Deflater) {
        deflater.end()
        liveDeflaters.decrementAndGet()
    }

    /** One block: up to [BLOCK_SIZE] bytes of input and its compressed form. */
    private class Block {
        val input = ByteArray(BLOCK_SIZE)
        var length = 0
        var output = ByteArray(BLOCK_SIZE + BLOCK_SIZE / 8)
        var outputLength = 0
    }

    private class Pending(val block: Block, val future: Future<*>)

    private enum class State { OPEN, FINISHED, ABORTED }

    internal companion object {
        /** The input of each deflate block. Part of the output format: never change it. */
        const val BLOCK_SIZE = 128 * 1024
        const val DICTIONARY_SIZE = 32 * 1024
        const val LEVEL = 6
        const val MAX_WINDOW = 32
        const val MIN_WINDOW = 2

        /** The maximum heap per block in flight. */
        const val HEAP_PER_BLOCK: Long = 8L shl 20
        private const val TRAILER_SIZE = 8

        /** The gzip header `GZIPOutputStream` writes: deflate, no flags, modification time 0, no extra flags, OS 255. */
        private val HEADER = byteArrayOf(0x1f, 0x8b.toByte(), Deflater.DEFLATED.toByte(), 0, 0, 0, 0, 0, 0, 0xff.toByte())

        private fun writeIntLe(target: ByteArray, offset: Int, value: Int) {
            for (i in 0 until 4) target[offset + i] = (value ushr (8 * i)).toByte()
        }
    }
}
