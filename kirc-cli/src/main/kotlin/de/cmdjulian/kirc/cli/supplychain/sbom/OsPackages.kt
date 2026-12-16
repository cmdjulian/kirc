package de.cmdjulian.kirc.cli.supplychain.sbom

/**
 * Parses an `os-release` file (`KEY=value` lines, values optionally quoted with shell escapes), or returns null without
 * an `ID`.
 */
internal fun parseOsRelease(text: String): OsRelease? {
    val values = HashMap<String, String>()
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#") || '=' !in line) continue
        values[line.substringBefore('=').trim()] = unquote(line.substringAfter('=').trim())
    }
    val id = values["ID"]?.takeIf { it.isNotEmpty() }?.lowercase() ?: return null
    return OsRelease(id, values["VERSION_ID"]?.takeIf { it.isNotEmpty() }, values["PRETTY_NAME"]?.takeIf { it.isNotEmpty() })
}

private fun unquote(value: String): String {
    if (value.length < 2) return value
    val quote = value.first()
    if ((quote != '"' && quote != '\'') || value.last() != quote) return value
    val inner = value.substring(1, value.length - 1)
    return if (quote == '"') inner.replace(Regex("""\\(.)"""), "$1") else inner
}

/**
 * Parses the apk database (`/lib/apk/db/installed`): blank-line separated records of `X:value` lines with `P` the name,
 * `V` the version, `A` the architecture, `L` the license and `o` the origin (source) package.
 */
internal fun parseApkInstalled(text: String, location: String): List<SbomPackage> {
    val packages = ArrayList<SbomPackage>()
    val fields = HashMap<Char, String>()
    fun flush() {
        val name = fields['P']
        if (!name.isNullOrEmpty()) {
            val origin = fields['o']?.takeIf { it.isNotEmpty() }
            packages += SbomPackage(
                name = name,
                version = fields['V'],
                type = PackageTypes.APK,
                licenses = fields['L']?.takeIf { it.isNotEmpty() }?.let(::listOf).orEmpty(),
                location = location,
                arch = fields['A'],
                sourceName = origin,
            )
        }
        fields.clear()
    }
    for (line in text.lineSequence()) {
        if (line.isBlank()) {
            flush()
        } else if (line.length >= 2 && line[1] == ':') {
            fields.putIfAbsent(line[0], line.substring(2))
        }
    }
    flush()
    return packages
}

/**
 * Parses dpkg status paragraphs (`/var/lib/dpkg/status`, or one file of distroless' `/var/lib/dpkg/status.d`): only
 * packages whose `Status` is `install ok installed` (a paragraph without `Status`, as in `status.d`, counts as installed).
 * `Source: name (version)` gives the source package and, when it differs, its version.
 */
internal fun parseDpkgStatus(text: String, location: String): List<SbomPackage> {
    val packages = ArrayList<SbomPackage>()
    for (paragraph in debianParagraphs(text)) {
        val name = paragraph["package"]?.takeIf { it.isNotEmpty() } ?: continue
        val status = paragraph["status"]
        if (status != null && status.split(' ').filter { it.isNotEmpty() } != listOf("install", "ok", "installed")) continue
        val version = paragraph["version"]
        val source = paragraph["source"]?.takeIf { it.isNotEmpty() }
        val sourceName = source?.substringBefore(' ')?.trim()
        val sourceVersion = source?.substringAfter('(', "")?.substringBefore(')')?.trim()?.takeIf { it.isNotEmpty() && it != version }
        packages += SbomPackage(
            name = name,
            version = version,
            type = PackageTypes.DEB,
            location = location,
            arch = paragraph["architecture"],
            sourceName = sourceName,
            sourceVersion = sourceVersion,
        )
    }
    return packages
}

/** The paragraphs of a Debian control file as lower-cased field name to the field's first line. */
private fun debianParagraphs(text: String): List<Map<String, String>> {
    val paragraphs = ArrayList<Map<String, String>>()
    val current = HashMap<String, String>()
    for (line in text.lineSequence()) {
        when {
            line.isBlank() -> {
                if (current.isNotEmpty()) paragraphs += HashMap(current)
                current.clear()
            }

            // continuation lines (descriptions, conffiles) are not needed
            line.startsWith(" ") || line.startsWith("\t") -> Unit

            ':' in line -> current.putIfAbsent(line.substringBefore(':').trim().lowercase(), line.substringAfter(':').trim())
        }
    }
    if (current.isNotEmpty()) paragraphs += current
    return paragraphs
}
