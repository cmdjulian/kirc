package de.cmdjulian.kirc.cli.supplychain.sbom

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** The build information Go embeds in its binaries: the toolchain version and the module list of `go version -m`. */
internal class GoBuildInfo(
    /** The toolchain version, e.g. `go1.22.5`. */
    val goVersion: String,
    /** The main package path (`path` line), e.g. `github.com/google/go-containerregistry/cmd/crane`. */
    val mainPath: String?,
    /** The main module as path to version (`mod` line); the version is `(devel)` for local builds. */
    val main: Pair<String, String>?,
    /** The dependencies as path to version, replacements (`=>`) applied. */
    val deps: List<Pair<String, String>>,
)

/** The outcome of [scanGoBinary]. */
internal sealed interface GoBinaryScan {
    /** Not an ELF file or no build information in it. */
    data object NotGo : GoBinaryScan

    /** A Go binary built before Go 1.18, whose build information is pointer-based and not read. */
    data object Unsupported : GoBinaryScan

    /** The binary's build information. */
    class Found(val info: GoBuildInfo) : GoBinaryScan
}

private val ELF_MAGIC = byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())
private val BUILDINFO_MAGIC = "ÿ Go buildinf:".toByteArray(Charsets.ISO_8859_1)
private const val BUILDINFO_HEADER = 32
private const val FLAG_INLINE_STRINGS = 2
private const val MAX_BUILDINFO_BYTES = 4 shl 20
private const val SCAN_CHUNK = 256 * 1024

/**
 * Streams [input] (an ELF file) looking for the `\xff Go buildinf:` blob and decodes it (Go 1.18+ layout with inline
 * varint-prefixed strings): the toolchain version and the module list. Reads at most [maxBytes] bytes; nothing but the
 * blob itself is buffered.
 */
internal fun scanGoBinary(input: InputStream, maxBytes: Long = Long.MAX_VALUE): GoBinaryScan {
    val head = input.readNBytes(ELF_MAGIC.size)
    if (!head.contentEquals(ELF_MAGIC)) return GoBinaryScan.NotGo
    val blob = captureAfterMagic(input, maxBytes) ?: return GoBinaryScan.NotGo
    if (blob.size < BUILDINFO_HEADER) return GoBinaryScan.NotGo
    if (blob[BUILDINFO_MAGIC.size + 1].toInt() and FLAG_INLINE_STRINGS == 0) return GoBinaryScan.Unsupported
    var at = BUILDINFO_HEADER
    val version = readVarString(blob, at) ?: return GoBinaryScan.NotGo
    at = version.second
    val modinfo = readVarString(blob, at)?.first.orEmpty()
    return GoBinaryScan.Found(parseGoModInfo(version.first, modinfo))
}

/** Reads [input] until [BUILDINFO_MAGIC], returning the magic and up to [MAX_BUILDINFO_BYTES] after it. */
private fun captureAfterMagic(input: InputStream, maxBytes: Long): ByteArray? {
    val overlap = BUILDINFO_MAGIC.size - 1
    val buffer = ByteArray(SCAN_CHUNK + overlap)
    var filled = 0
    var total = ELF_MAGIC.size.toLong()
    while (total < maxBytes) {
        val read = input.read(buffer, filled, minOf(SCAN_CHUNK.toLong(), maxBytes - total).toInt().coerceAtMost(buffer.size - filled))
        if (read < 0) return null
        total += read
        filled += read
        val found = indexOf(buffer, filled)
        if (found >= 0) {
            val out = ByteArrayOutputStream()
            out.write(buffer, found, filled - found)
            val rest = input.readNBytes(MAX_BUILDINFO_BYTES - out.size())
            out.write(rest)
            return out.toByteArray()
        }
        // keep the tail: the magic may straddle two chunks
        val keep = minOf(overlap, filled)
        System.arraycopy(buffer, filled - keep, buffer, 0, keep)
        filled = keep
    }
    return null
}

private fun indexOf(buffer: ByteArray, length: Int): Int {
    val first = BUILDINFO_MAGIC[0]
    var i = 0
    while (i <= length - BUILDINFO_MAGIC.size) {
        if (buffer[i] == first) {
            var j = 1
            while (j < BUILDINFO_MAGIC.size && buffer[i + j] == BUILDINFO_MAGIC[j]) j++
            if (j == BUILDINFO_MAGIC.size) return i
        }
        i++
    }
    return -1
}

/** A uvarint-length-prefixed string at [offset] of [blob] and the offset after it, or null when it does not fit. */
private fun readVarString(blob: ByteArray, offset: Int): Pair<String, Int>? {
    var length = 0L
    var shift = 0
    var at = offset
    while (true) {
        if (at >= blob.size || shift > 63) return null
        val b = blob[at++].toInt() and 0xff
        length = length or ((b and 0x7f).toLong() shl shift)
        if (b and 0x80 == 0) break
        shift += 7
    }
    if (length < 0 || at + length > blob.size) return null
    return String(blob, at, length.toInt(), Charsets.UTF_8) to at + length.toInt()
}

/** Parses the module info text of a Go binary (`path`, `mod`, `dep` and `=>` lines between 16-byte sentinels). */
internal fun parseGoModInfo(goVersion: String, raw: String): GoBuildInfo {
    // the text is framed by two 16-byte sentinels, recognizable by the newline before the closing one
    val text = if (raw.length >= 33 && raw[raw.length - 17] == '\n') raw.substring(16, raw.length - 16) else raw
    var mainPath: String? = null
    var main: Pair<String, String>? = null
    val deps = ArrayList<Pair<String, String>>()
    var lastWasMain = false
    for (line in text.lineSequence()) {
        val parts = line.split('\t')
        when (parts[0]) {
            "path" -> mainPath = parts.getOrNull(1)

            "mod" -> if (parts.size >= 3) {
                main = parts[1] to parts[2]
                lastWasMain = true
            }

            "dep" -> if (parts.size >= 3) {
                deps += parts[1] to parts[2]
                lastWasMain = false
            }

            "=>" -> if (parts.size >= 3) {
                if (lastWasMain) {
                    main = parts[1] to parts[2]
                } else if (deps.isNotEmpty()) {
                    deps[deps.lastIndex] = parts[1] to parts[2]
                }
            }
        }
    }
    return GoBuildInfo(goVersion, mainPath, main, deps)
}

/** The packages of a Go binary at [location]: the standard library (as `stdlib`), the main module (unless `(devel)`), its deps. */
internal fun goPackages(info: GoBuildInfo, location: String): List<SbomPackage> = buildList {
    // "go1.22.5 X:boringcrypto": experiments follow the version
    val goVersion = info.goVersion.substringBefore(' ')
    if (goVersion.startsWith("go")) add(SbomPackage(name = "stdlib", version = goVersion, type = PackageTypes.GOLANG, location = location))
    info.main?.takeIf { it.second.isNotEmpty() && it.second != "(devel)" }?.let { (path, version) ->
        add(SbomPackage(name = path, version = version, type = PackageTypes.GOLANG, location = location))
    }
    for ((path, version) in info.deps) add(SbomPackage(name = path, version = version, type = PackageTypes.GOLANG, location = location))
}
