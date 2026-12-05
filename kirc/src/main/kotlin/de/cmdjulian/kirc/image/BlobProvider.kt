package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.model.Descriptor
import java.io.InputStream

/** The blob contents of a push. */
internal interface BlobProvider {
    /** The content of [descriptor]. */
    fun open(descriptor: Descriptor): BlobSource

    /** Called after the push of [descriptor] ended, also on failure, to release what [open] opened. */
    fun release(descriptor: Descriptor) {}

    /** The exception to throw when the push of [descriptor] failed with [error]. */
    fun failure(descriptor: Descriptor, error: Throwable): Throwable = error

    /**
     * How blob [descriptor] is converted while it is pushed (e.g. an uncompressed layer compressed on the fly, its
     * digest and size unknown until it was uploaded), `null` to push the content of [open] as it is.
     */
    fun conversion(descriptor: Descriptor): Conversion? = null
}

/**
 * A blob converted while it is pushed: [open] returns the converted content of the media type [mediaType], reading
 * the original content through the `track` function it is given (which reports the progress).
 */
internal class Conversion(val mediaType: String, val open: (track: (InputStream) -> InputStream) -> InputStream)
