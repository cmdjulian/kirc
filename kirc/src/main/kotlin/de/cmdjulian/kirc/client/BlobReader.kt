package de.cmdjulian.kirc.client

import java.io.IOException
import java.io.InputStream

/**
 * Reads a blob from a verifying stream, see [RegistryClient.blob]. The stream is closed (and verified) by the client
 * after [read] returns.
 */
public fun interface BlobReader<T> {
    /** Reads [input]; the input must not be used after returning. */
    @Throws(IOException::class)
    public fun read(input: InputStream): T
}
