package de.cmdjulian.kirc.cli.supplychain.sbom

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Renders [document] as a CycloneDX 1.6 JSON BOM: the image as `metadata.component` (a `container` named [document]'s
 * source), the OS as an `operating-system` component, every package as a `library` component with `bom-ref`, `group`,
 * `version`, `purl`, `cpe` (the first; further ones as `kirc:cpe` properties), `supplier`, licenses (as names: they are
 * not validated against the SPDX list) and its location as the `kirc:location` property; a Java runtime is a
 * `platform` component with its variant (`JDK`, `JRE`) as `kirc:variant`. [toolVersion] is the kirc version recorded in `metadata.tools`.
 */
internal fun toCycloneDx(
    document: SbomDocument,
    toolVersion: String,
    timestamp: Instant = Instant.now(),
    serialNumber: UUID = UUID.randomUUID(),
): JsonObject = buildJsonObject {
    put("\$schema", "http://cyclonedx.org/schema/bom-1.6.schema.json")
    put("bomFormat", "CycloneDX")
    put("specVersion", "1.6")
    put("serialNumber", "urn:uuid:$serialNumber")
    put("version", 1)
    putJsonObject("metadata") {
        put("timestamp", timestamp.truncatedTo(ChronoUnit.SECONDS).toString())
        putJsonObject("tools") {
            putJsonArray("components") {
                addJsonObject {
                    put("type", "application")
                    put("name", "kirc")
                    put("version", toolVersion)
                }
            }
        }
        putJsonObject("component") {
            put("type", "container")
            put("bom-ref", "image")
            put("name", document.source)
        }
    }
    val refs = HashMap<String, Int>()
    putJsonArray("components") {
        document.os?.let { os ->
            addJsonObject {
                put("type", "operating-system")
                put("bom-ref", "os:${os.id}")
                put("name", os.id)
                os.versionId?.let { put("version", it) }
                os.prettyName?.let { put("description", it) }
            }
        }
        for (pkg in document.packages) {
            addJsonObject { component(pkg, refs) }
        }
    }
}

private fun JsonObjectBuilder.component(pkg: SbomPackage, refs: MutableMap<String, Int>) {
    val base = pkg.purl ?: "${pkg.type}:${pkg.namespace?.let { "$it/" }.orEmpty()}${pkg.name}@${pkg.version.orEmpty()}"
    // bom-refs must be unique; the same package found at two locations gets a counter
    val count = refs.merge(base, 1, Int::plus)!!
    put("type", if (pkg.type == PackageTypes.JDK) "platform" else "library")
    put("bom-ref", if (count == 1) base else "$base#$count")
    pkg.supplier?.let { supplier -> putJsonObject("supplier") { put("name", supplier) } }
    pkg.namespace?.let { put("group", it) }
    put("name", pkg.name)
    pkg.version?.let { put("version", it) }
    if (pkg.licenses.isNotEmpty()) {
        putJsonArray("licenses") {
            for (license in pkg.licenses) addJsonObject { putJsonObject("license") { put("name", license) } }
        }
    }
    pkg.cpes.firstOrNull()?.let { put("cpe", it) }
    pkg.purl?.let { put("purl", it) }
    val properties = listOfNotNull(
        pkg.location?.let { "kirc:location" to it },
        pkg.arch?.let { "kirc:arch" to it },
        pkg.sourceName?.let { "kirc:sourceName" to it },
        pkg.sourceVersion?.let { "kirc:sourceVersion" to it },
        pkg.variant?.let { "kirc:variant" to it },
        "kirc:type" to pkg.type,
    ) + pkg.cpes.drop(1).map { "kirc:cpe" to it }
    putJsonArray("properties") {
        for ((name, value) in properties) {
            addJsonObject {
                put("name", name)
                put("value", value)
            }
        }
    }
}

/** The JSON list of [compactPackageList] for structured output: one object per package with the populated fields only. */
internal fun compactPackageJson(document: SbomDocument): JsonObject = buildJsonObject {
    put("format", document.format)
    put("source", document.source)
    document.os?.let { os ->
        putJsonObject("os") {
            put("id", os.id)
            os.versionId?.let { put("versionId", it) }
            os.prettyName?.let { put("prettyName", it) }
        }
    }
    put("packageCount", document.packages.size)
    putJsonArray("packages") {
        for (pkg in document.packages) {
            addJsonObject {
                put("name", pkg.namespace?.let { "$it:${pkg.name}" } ?: pkg.name)
                pkg.version?.let { put("version", it) }
                put("type", pkg.type)
                pkg.purl?.let { put("purl", it) }
                pkg.location?.let { put("location", it) }
                pkg.supplier?.let { put("supplier", it) }
                pkg.variant?.let { put("variant", it) }
                if (pkg.cpes.isNotEmpty()) putJsonArray("cpes") { pkg.cpes.forEach { add(it) } }
            }
        }
    }
    if (document.notes.isNotEmpty()) putJsonArray("notes") { document.notes.forEach { add(it) } }
}
