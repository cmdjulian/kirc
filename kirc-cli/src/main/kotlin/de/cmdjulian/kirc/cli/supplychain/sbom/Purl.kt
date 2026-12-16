package de.cmdjulian.kirc.cli.supplychain.sbom

import java.io.ByteArrayOutputStream

/**
 * A package URL (https://github.com/package-url/purl-spec): `pkg:type/namespace/name@version?qualifiers#subpath`.
 * [toString] renders the canonical form: components percent-encoded (`:` kept), qualifiers sorted by key, empty
 * qualifier values left out.
 */
internal data class Purl(
    val type: String,
    val namespace: String?,
    val name: String,
    val version: String?,
    val qualifiers: Map<String, String> = emptyMap(),
    val subpath: String? = null,
) {
    override fun toString(): String = buildString {
        append("pkg:").append(type.lowercase()).append('/')
        namespace?.takeIf { it.isNotEmpty() }?.let { ns ->
            append(ns.split('/').filter { it.isNotEmpty() }.joinToString("/") { encode(it) }).append('/')
        }
        append(encode(name))
        version?.takeIf { it.isNotEmpty() }?.let { append('@').append(encode(it)) }
        val shown = qualifiers.filterValues { it.isNotEmpty() }.toSortedMap()
        if (shown.isNotEmpty()) {
            append('?').append(shown.entries.joinToString("&") { (key, value) -> "${key.lowercase()}=${encode(value)}" })
        }
        subpath?.takeIf { it.isNotEmpty() }?.let { sp -> append('#').append(sp.split('/').joinToString("/") { encode(it) }) }
    }

    companion object {
        /** Parses [value], or returns null when it is not a purl. Lenient: unencoded characters are accepted. */
        fun parse(value: String): Purl? {
            if (!value.startsWith("pkg:", ignoreCase = true)) return null
            var rest = value.substring(4).trimStart('/')
            val subpath = rest.substringAfter('#', "").takeIf { it.isNotEmpty() }?.let(::decode)
            rest = rest.substringBefore('#')
            val qualifiers = rest.substringAfter('?', "").split('&').filter { '=' in it }.associate {
                it.substringBefore('=').lowercase() to decode(it.substringAfter('='))
            }
            rest = rest.substringBefore('?')
            val type = rest.substringBefore('/', "").lowercase()
            if (type.isEmpty()) return null
            var path = rest.substringAfter('/').trimEnd('/')
            val at = path.lastIndexOf('@')
            // an npm scope ("@types/node") starts a component; only an '@' after the last slash starts the version
            val version = if (at > path.lastIndexOf('/')) decode(path.substring(at + 1)) else null
            if (version != null) path = path.substring(0, at)
            val name = decode(path.substringAfterLast('/'))
            if (name.isEmpty()) return null
            val namespace = path.substringBeforeLast('/', "").takeIf { it.isNotEmpty() }?.split('/')?.joinToString("/") { decode(it) }
            return Purl(type, namespace, name, version, qualifiers, subpath)
        }

        private fun encode(value: String): String {
            val out = StringBuilder()
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt() and 0xff
                if ((c < 0x80 && c.toChar().isLetterOrDigit()) || c.toChar() in ".-_~:") {
                    out.append(c.toChar())
                } else {
                    out.append('%').append("0123456789ABCDEF"[c shr 4]).append("0123456789ABCDEF"[c and 0xf])
                }
            }
            return out.toString()
        }

        private fun decode(value: String): String {
            if ('%' !in value) return value
            val out = ByteArrayOutputStream()
            var i = 0
            while (i < value.length) {
                val c = value[i]
                val hex = if (c == '%' && i + 2 < value.length) {
                    value.substring(i + 1, i + 3).toIntOrNull(16)
                } else {
                    null
                }
                if (hex != null) {
                    out.write(hex)
                    i += 3
                } else {
                    out.write(c.toString().toByteArray(Charsets.UTF_8))
                    i++
                }
            }
            return out.toString(Charsets.UTF_8)
        }
    }
}

/** Normalizes a Python distribution name as PEP 503 does (and the pypi purl type requires): lower case, `-` for runs of `-_.`. */
internal fun normalizePythonName(name: String): String = name.lowercase().replace(Regex("[-_.]+"), "-")
