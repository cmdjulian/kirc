package de.cmdjulian.kirc.cli.supplychain.sbom

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.io.ByteArrayInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Properties
import java.util.jar.Manifest
import java.util.zip.ZipInputStream

private val lenientJson = Json { ignoreUnknownKeys = true }

/** Parses an npm `package.json`: name, version and `license` (a string, `{type}` or a legacy `licenses` array). */
internal fun parseNpmPackageJson(text: String, location: String): SbomPackage? {
    val json = try {
        lenientJson.parseToJsonElement(text) as? JsonObject
    } catch (_: SerializationException) {
        null
    } ?: return null
    val name = json.string("name")?.takeIf { it.isNotEmpty() } ?: return null
    val version = json.string("version")?.takeIf { it.isNotEmpty() } ?: return null
    val licenses = buildList {
        when (val license = json["license"]) {
            is JsonPrimitive -> license.contentOrNull?.let(::add)
            is JsonObject -> license.string("type")?.let(::add)
            else -> Unit
        }
        (json["licenses"] as? JsonArray)?.forEach { entry ->
            when (entry) {
                is JsonPrimitive -> entry.contentOrNull?.let(::add)
                is JsonObject -> entry.string("type")?.let(::add)
                else -> Unit
            }
        }
    }.filter { it.isNotEmpty() }.distinct()
    return SbomPackage(name = name, version = version, type = PackageTypes.NPM, licenses = licenses, location = location)
}

/**
 * Parses Python core metadata (`*.dist-info/METADATA`, `*.egg-info/PKG-INFO`): the `Name`, `Version` and
 * `License-Expression` or `License` headers, or the `License ::` classifiers without either.
 */
internal fun parsePythonMetadata(text: String, location: String): SbomPackage? {
    val headers = HashMap<String, String>()
    val classifiers = ArrayList<String>()
    for (line in text.lineSequence()) {
        if (line.isEmpty()) break // the description body follows the headers
        if (line.startsWith(" ") || line.startsWith("\t") || ':' !in line) continue
        val key = line.substringBefore(':').trim().lowercase()
        val value = line.substringAfter(':').trim()
        if (key == "classifier") {
            if (value.startsWith("License ::")) classifiers += value.substringAfterLast("::").trim()
        } else {
            headers.putIfAbsent(key, value)
        }
    }
    val name = headers["name"]?.takeIf { it.isNotEmpty() } ?: return null
    val license = headers["license-expression"] ?: headers["license"]?.takeIf { it.isNotEmpty() && it != "UNKNOWN" && '\n' !in it }
    return SbomPackage(
        name = name,
        version = headers["version"],
        type = PackageTypes.PYPI,
        licenses = license?.let(::listOf) ?: classifiers,
        location = location,
    )
}

/** Caps of [scanJavaArchive]. */
internal class JavaArchiveLimits(
    /** How deep archives nested in archives are opened (Spring Boot `BOOT-INF/lib`, `WEB-INF/lib` are depth 1). */
    val maxDepth: Int = 2,
    /** The most entries read per archive. */
    val maxEntries: Int = 100_000,
    /** The largest `pom.properties` or `MANIFEST.MF` read. */
    val maxMetadataBytes: Int = 256 * 1024,
)

/**
 * Collects the Maven packages of a Java archive (jar, war, ear) read as a stream, nested archives included: every
 * `META-INF/maven/<group>/<artifact>/pom.properties` is a package (shaded jars carry several); an archive without one
 * falls back to its manifest (`Implementation-Title`/`-Version`, else `Bundle-SymbolicName`/`Bundle-Version`). Nested
 * archives are located as `outer.jar!/BOOT-INF/lib/inner.jar`. Problems are added to [notes]; what was read is kept.
 */
internal fun scanJavaArchive(
    input: InputStream,
    location: String,
    notes: MutableList<String>,
    limits: JavaArchiveLimits = JavaArchiveLimits(),
    depth: Int = 0,
): List<SbomPackage> {
    val packages = ArrayList<SbomPackage>()
    var manifest: Manifest? = null
    var entries = 0
    val zip = ZipInputStream(nonClosing(input))
    try {
        while (true) {
            val entry = zip.nextEntry ?: break
            if (++entries > limits.maxEntries) {
                notes += "$location: more than ${limits.maxEntries} archive entries, the rest was not read"
                break
            }
            val name = entry.name
            when {
                entry.isDirectory -> Unit

                POM_PROPERTIES.matches(name) -> pomPackage(readCapped(zip, limits.maxMetadataBytes), location)?.let(packages::add)

                name.equals("META-INF/MANIFEST.MF", ignoreCase = true) ->
                    manifest = Manifest(ByteArrayInputStream(readCapped(zip, limits.maxMetadataBytes)))

                depth < limits.maxDepth && isJavaArchive(name) ->
                    packages += scanJavaArchive(zip, "$location!/$name", notes, limits, depth + 1)
            }
        }
    } catch (e: IOException) {
        notes += "$location: archive not fully readable (${e.message})"
    }
    val own = packages.any { it.location == location }
    if (!own) manifest?.let { manifestPackage(it, location) }?.let(packages::add)
    return packages
}

private val POM_PROPERTIES = Regex("META-INF/maven/[^/]+/[^/]+/pom\\.properties")

/** Whether [name] is a Java archive by its extension. */
internal fun isJavaArchive(name: String): Boolean {
    val lower = name.lowercase()
    return lower.endsWith(".jar") || lower.endsWith(".war") || lower.endsWith(".ear") || lower.endsWith(".jpi") || lower.endsWith(".hpi")
}

private fun pomPackage(bytes: ByteArray, location: String): SbomPackage? {
    val properties = Properties()
    properties.load(ByteArrayInputStream(bytes))
    val group = properties.getProperty("groupId")?.trim()?.takeIf { it.isNotEmpty() }
    val artifact = properties.getProperty("artifactId")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val version = properties.getProperty("version")?.trim()?.takeIf { it.isNotEmpty() }
    return SbomPackage(name = artifact, version = version, type = PackageTypes.MAVEN, location = location, namespace = group)
}

private fun manifestPackage(manifest: Manifest, location: String): SbomPackage? {
    val attributes = manifest.mainAttributes
    fun value(key: String): String? = attributes.getValue(key)?.trim()?.takeIf { it.isNotEmpty() }
    val title = value("Implementation-Title")
    val symbolicName = value("Bundle-SymbolicName")?.substringBefore(';')?.trim()
    val name = title ?: symbolicName ?: return null
    val version = value("Implementation-Version") ?: value("Bundle-Version")
    return SbomPackage(
        name = name,
        version = version ?: return null,
        type = PackageTypes.MAVEN,
        licenses = value("Bundle-License")?.let(::listOf).orEmpty(),
        location = location,
        namespace = value("Implementation-Vendor-Id"),
    )
}

/** Reads at most [max] bytes of [input] (the rest is left unread). */
internal fun readCapped(input: InputStream, max: Int): ByteArray = input.readNBytes(max)

/** [input] with a no-op close, for readers that must not close the stream they were given. */
internal fun nonClosing(input: InputStream): InputStream = object : FilterInputStream(input) {
    override fun close() = Unit
}

private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
