package de.cmdjulian.kirc.transport

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/**
 * The body of an [HttpRequest]. Every body can be sent more than once (for retries, redirects and authentication).
 *
 * @property contentType the `Content-Type` sent with the body, unless the request headers set one
 */
public sealed interface RequestBody {
    public val contentType: String?

    /** The length in bytes, or `null` if unknown (sent with chunked transfer encoding). */
    public val length: Long?

    /** No body. */
    public data object Empty : RequestBody {
        override val contentType: String? get() = null
        override val length: Long get() = 0
    }

    /** A body held in memory. Use it for small payloads such as manifests only. */
    public class Bytes @JvmOverloads constructor(public val bytes: ByteArray, override val contentType: String? = null) : RequestBody {
        override val length: Long get() = bytes.size.toLong()

        override fun toString(): String = "Bytes(${bytes.size} bytes, $contentType)"
    }

    /**
     * A body streamed from a file. Its length is read when the body is created; the file must not change until the
     * request has been sent.
     *
     * @throws IOException if the size of the file cannot be read, e.g. because it does not exist
     */
    public class File
    @Throws(IOException::class)
    @JvmOverloads
    constructor(
        public val path: Path,
        override val contentType: String? = null,
    ) : RequestBody {
        override val length: Long = Files.size(path)

        override fun toString(): String = "File($path, $contentType)"
    }

    /**
     * A body streamed from an [InputStream] that [opener] opens. The opener is called again for every attempt and
     * must return the same content each time; the transport closes every stream it opens.
     *
     * @property length the exact length in bytes, or `null` to send the body chunked
     */
    public class Stream @JvmOverloads constructor(
        override val length: Long?,
        public val opener: InputStreamOpener,
        override val contentType: String? = null,
    ) : RequestBody {
        init {
            require(length == null || length >= 0) { "negative length: $length" }
        }

        override fun toString(): String = "Stream(${length ?: "chunked"}, $contentType)"
    }

    /** Factories for Java callers; Kotlin can use the constructors directly. */
    public companion object {
        /** [Empty]. */
        @JvmStatic
        public fun empty(): RequestBody = Empty

        /** A [Bytes] body without content type. */
        @JvmStatic
        public fun bytes(bytes: ByteArray): RequestBody = Bytes(bytes)

        /** A [Bytes] body. */
        @JvmStatic
        public fun bytes(bytes: ByteArray, contentType: String?): RequestBody = Bytes(bytes, contentType)

        /** A [File] body without content type. */
        @JvmStatic
        @Throws(IOException::class)
        public fun file(path: Path): RequestBody = File(path)

        /** A [File] body. */
        @JvmStatic
        @Throws(IOException::class)
        public fun file(path: Path, contentType: String?): RequestBody = File(path, contentType)

        /** A [Stream] body without content type; a `null` [length] sends it chunked. */
        @JvmStatic
        public fun stream(length: Long?, opener: InputStreamOpener): RequestBody = Stream(length, opener)

        /** A [Stream] body; a `null` [length] sends it chunked. */
        @JvmStatic
        public fun stream(length: Long?, opener: InputStreamOpener, contentType: String?): RequestBody = Stream(length, opener, contentType)
    }
}

/** Opens a fresh [InputStream] with the same content on every call. */
public fun interface InputStreamOpener {
    /** Opens the stream; the caller closes it. */
    @Throws(IOException::class)
    public fun open(): InputStream
}
