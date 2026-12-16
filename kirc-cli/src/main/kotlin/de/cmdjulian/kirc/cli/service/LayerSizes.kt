package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.InspectViewData
import de.cmdjulian.kirc.cli.runInterruptibly
import de.cmdjulian.kirc.model.Descriptor
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Estimates the uncompressed size of a layer from a few bytes of its blob instead of the whole blob:
 * - an uncompressed tar is its blob size;
 * - gzip ends with ISIZE, the input size modulo 2^32 (RFC 1952), read from the last 4 bytes ([tail]). That is exact for
 *   one gzip member, which docker, buildkit, pigz and kirc write; layers above 4 GiB wrap, so the smallest value not
 *   below the compressed size is taken (tar layers hardly ever grow when compressed). eStargz layers (several members)
 *   have no single ISIZE and stay unknown, as do other multi-member layers whose last ISIZE is below the blob size;
 * - zstd frames may name their content size in the frame header ([head], first 18 bytes). zstd:chunked layers (many
 *   frames) stay unknown, like any frame without a content size.
 *
 * `null` when the size cannot be told from those bytes. [tail] and [head] are only called when needed.
 */
internal fun estimateUncompressedSize(layer: Descriptor, tail: (Int) -> ByteArray, head: (Int) -> ByteArray): Long? {
    val type = layer.mediaType
    return when {
        type.endsWith("+gzip") || type.endsWith(".tar.gzip") -> {
            if (STARGZ_TOC in layer.annotations) return null
            gzipSize(layer.size, tail(GZIP_TRAILER_ISIZE))
        }

        type.endsWith("+zstd") || type.endsWith(".tar.zstd") -> {
            if (layer.annotations.keys.any { it.startsWith(ZSTD_CHUNKED_PREFIX) }) return null
            zstdFrameContentSize(head(ZSTD_MAX_HEADER))
        }

        type.endsWith(".tar") || type.endsWith(".diff.tar") -> layer.size

        else -> null
    }
}

/**
 * [this] view with the estimated uncompressed size of each of its [layers] (the manifest's layer descriptors, in the
 * order of the view's rows). [read] returns `length` bytes of a blob from `offset` (a range request, a file read);
 * at most [SIZE_PARALLELISM] reads run at once.
 */
internal suspend fun InspectViewData.withUncompressedSizes(
    layers: List<Descriptor>,
    read: (layer: Descriptor, offset: Long, length: Int) -> ByteArray,
): InspectViewData = coroutineScope {
    val permits = Semaphore(SIZE_PARALLELISM)
    val sizes = layers.map { layer ->
        async {
            permits.withPermit {
                runInterruptibly {
                    estimateUncompressedSize(
                        layer,
                        tail = { length -> read(layer, (layer.size - length).coerceAtLeast(0), length) },
                        head = { length -> read(layer, 0, minOf(length.toLong(), layer.size).toInt()) },
                    )
                }
            }
        }
    }.awaitAll()
    copy(layers = this@withUncompressedSizes.layers.mapIndexed { i, row -> row.copy(uncompressedSizeBytes = sizes.getOrNull(i)) })
}

/** The input size of a one-member gzip stream of [compressedSize] bytes whose last 4 bytes are [trailer]. */
internal fun gzipSize(compressedSize: Long, trailer: ByteArray): Long? {
    if (trailer.size < GZIP_TRAILER_ISIZE) return null
    val isize =
        (0 until GZIP_TRAILER_ISIZE).fold(0L) { acc, i ->
            acc or ((trailer[trailer.size - GZIP_TRAILER_ISIZE + i].toLong() and BYTE) shl (i * 8))
        }
    // a stream of more than 4 GiB keeps only the low 32 bits. Deflate grows incompressible input by about 0.03% at most
    // (zlib's deflateBound), so the true size is at least the blob size minus 0.1% and the member's header/trailer
    val minimum = compressedSize - GZIP_OVERHEAD - compressedSize / EXPANSION_SLACK_DIVISOR
    var size = isize
    while (size < minimum) size += WRAP
    // more than deflate can expand the blob to: no wrapped size but the ISIZE of the last of several members (apko
    // writes such layers), which tells nothing about the whole
    if (size > compressedSize * MAX_DEFLATE_RATIO) return null
    return size
}

/** The frame content size of the zstd frame starting with [header], `null` if it names none (RFC 8878 3.1.1.1). */
internal fun zstdFrameContentSize(header: ByteArray): Long? {
    if (header.size < MIN_ZSTD_HEADER) return null
    val magic = (0 until 4).fold(0L) { acc, i -> acc or ((header[i].toLong() and BYTE) shl (i * 8)) }
    if (magic != ZSTD_MAGIC) return null
    val descriptor = header[4].toInt() and 0xFF
    val contentSizeFlag = descriptor shr 6
    val singleSegment = (descriptor shr 5) and 1 == 1
    val dictionaryIdBytes = intArrayOf(0, 1, 2, 4)[descriptor and 3]
    val contentSizeBytes = when (contentSizeFlag) {
        0 -> if (singleSegment) 1 else 0
        1 -> 2
        2 -> 4
        else -> 8
    }
    if (contentSizeBytes == 0) return null
    val offset = 5 + (if (singleSegment) 0 else 1) + dictionaryIdBytes
    if (header.size < offset + contentSizeBytes) return null
    val value = (0 until contentSizeBytes).fold(0L) { acc, i -> acc or ((header[offset + i].toLong() and BYTE) shl (i * 8)) }
    return if (contentSizeBytes == 2) value + ZSTD_TWO_BYTE_OFFSET else value
}

private const val SIZE_PARALLELISM = 8
private const val GZIP_TRAILER_ISIZE = 4
private const val GZIP_OVERHEAD = 18L // header and trailer of a gzip member
private const val EXPANSION_SLACK_DIVISOR = 1000L
private const val WRAP = 1L shl 32

/** Deflate expands its input by at most about 1032:1. */
private const val MAX_DEFLATE_RATIO = 1032L
private const val BYTE = 0xFFL
private const val ZSTD_MAGIC = 0xFD2FB528L
private const val MIN_ZSTD_HEADER = 6
private const val ZSTD_MAX_HEADER = 18
private const val ZSTD_TWO_BYTE_OFFSET = 256L
private const val STARGZ_TOC = "containerd.io/snapshot/stargz/toc.digest"
private const val ZSTD_CHUNKED_PREFIX = "io.github.containers.zstd-chunked."
