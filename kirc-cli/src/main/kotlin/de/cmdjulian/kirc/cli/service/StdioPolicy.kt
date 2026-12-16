package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.STDIN_STDOUT_PATH
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * Whether this process's stdin and stdout belong to a protocol (`kirc mcp`), so no operation may read an archive from
 * stdin or write one to stdout: either would corrupt the JSON-RPC stream.
 */
internal object StdioPolicy {
    private val reservations = AtomicInteger()

    @Volatile
    private var owner: String = ""

    /** The protocol stdin and stdout are reserved for, `null` if none. */
    val reservedFor: String?
        get() = owner.takeIf { reservations.get() > 0 }

    /**
     * Takes one reservation for [protocol]; pair it with [release]. Reservations are counted, so a server that ends while
     * another one already runs (e.g. in tests) cannot lift the other's reservation.
     */
    fun reserve(protocol: String) {
        owner = protocol
        reservations.incrementAndGet()
    }

    /** Gives one reservation back. */
    fun release() {
        reservations.decrementAndGet()
    }

    private val DEV_STDIN: Path = Path.of("/dev/stdin")
    private val DEV_STDOUT: Path = Path.of("/dev/stdout")

    /** Refuses to read [path] while stdin is reserved and [path] is stdin (`-`, `/dev/stdin`, `/dev/fd/0`). */
    fun checkReadable(path: Path) {
        val owner = reservedFor ?: return
        if (path == STDIN_STDOUT_PATH || isSame(path, DEV_STDIN)) {
            throw InvalidRequestException("stdin carries the $owner protocol, so '$path' cannot be read; pass an archive file instead")
        }
    }

    /** Refuses to write [path] while stdout is reserved and [path] is stdout (`-`, `/dev/stdout`, `/dev/fd/1`). */
    fun checkWritable(path: Path) {
        val owner = reservedFor ?: return
        if (path == STDIN_STDOUT_PATH || isSame(path, DEV_STDOUT)) {
            throw InvalidRequestException("stdout carries the $owner protocol, so '$path' cannot be written; pass an archive file instead")
        }
    }

    private fun isSame(path: Path, device: Path): Boolean =
        runCatching { Files.exists(path) && Files.isSameFile(path, device) }.getOrDefault(false)
}
