package de.cmdjulian.kirc.samples.cli

import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream

private const val STDOUT_BUFFER_SIZE = 64 * 1024

/**
 * Returns the stream that archive exports to `-` write to.
 *
 * [PrintStream] never throws: it swallows every [IOException] (for example `ENOSPC` on a full disk or
 * `EPIPE` after the reading end of a pipe has gone away) and only records it in [PrintStream.checkError].
 * Writing an archive straight into [System.out] would therefore report a truncated archive as a success.
 * The returned stream checks the error flag after every chunk it hands to [stdout] and on [OutputStream.flush],
 * and throws an [IOException] as soon as a write fails, so the export aborts with a non-zero exit code.
 * Writes are buffered, so the error check (which flushes [stdout]) runs once per buffer, not per tar header.
 *
 * The caller must [flush][OutputStream.flush] the returned stream after the export. Closing it does not close [stdout].
 */
internal fun stdoutArchiveSink(stdout: PrintStream = System.out): OutputStream =
    BufferedOutputStream(CheckedPrintStreamOutputStream(stdout), STDOUT_BUFFER_SIZE)

private class CheckedPrintStreamOutputStream(private val stdout: PrintStream) : OutputStream() {
    override fun write(b: Int) {
        stdout.write(b)
        checkError()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        stdout.write(b, off, len)
        checkError()
    }

    override fun flush() = checkError()

    override fun close() = flush()

    // checkError() flushes stdout before reporting whether any write or flush has failed so far.
    private fun checkError() {
        if (stdout.checkError()) throw IOException("Failed to write archive to stdout (disk full or pipe closed?)")
    }
}
