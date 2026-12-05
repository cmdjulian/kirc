package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.CorruptArchiveException
import java.io.IOException
import java.nio.channels.ClosedByInterruptException

internal object ArchiveErrors {
    /** Throws a [CorruptArchiveException] with [message] and [cause]. */
    internal fun corrupt(message: String, cause: Throwable? = null): Nothing = throw CorruptArchiveException(message, cause)

    /**
     * The `InterruptedException` of a read that was aborted by an interrupt (a file channel's
     * [ClosedByInterruptException], a stream's `InterruptedIOException`); the thread stays interrupted.
     */
    internal fun interrupted(cause: IOException): InterruptedException {
        Thread.currentThread().interrupt()
        return InterruptedException("interrupted while reading an archive").apply { initCause(cause) }
    }
}
