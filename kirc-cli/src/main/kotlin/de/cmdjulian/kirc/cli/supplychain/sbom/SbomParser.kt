package de.cmdjulian.kirc.cli.supplychain.sbom

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64

private val sbomJson = Json { ignoreUnknownKeys = true }

/** In-toto predicate types of SPDX documents (any version, e.g. `https://spdx.dev/Document/v2.3`). */
private const val SPDX_PREDICATE = "https://spdx.dev/Document"

/** In-toto predicate types of CycloneDX documents (any version, e.g. `https://cyclonedx.org/bom/v1.5`). */
private const val CYCLONEDX_PREDICATE = "https://cyclonedx.org/bom"

/** Whether [predicateType] (an in-toto predicate type or attestation annotation) names an SBOM [parseSbom] reads. */
internal fun isSbomPredicateType(predicateType: String): Boolean =
    predicateType.startsWith(SPDX_PREDICATE) || predicateType.startsWith(CYCLONEDX_PREDICATE)

/**
 * Parses an SBOM document: SPDX 2.2/2.3 JSON, CycloneDX JSON (1.2 to 1.6, nested components included), an in-toto
 * statement whose predicate is one of those (Docker buildkit and cosign attestations, a predicate given as an object or
 * as a JSON string), or a DSSE envelope around such a statement. [source] says where the document came from.
 * Fails with an [SbomFormatException] for anything else.
 */
internal fun parseSbom(bytes: ByteArray, source: String): SbomDocument {
    val root = try {
        sbomJson.parseToJsonElement(String(bytes, Charsets.UTF_8))
    } catch (e: SerializationException) {
        throw SbomFormatException("$source is not JSON: ${e.message}", e)
    }
    return parseSbom(root, source)
}

/** Parses an SBOM document already read as JSON, see the [ByteArray] overload. */
internal fun parseSbom(root: JsonElement, source: String): SbomDocument {
    val obj = root as? JsonObject ?: throw SbomFormatException("$source is not a JSON object")
    return when {
        obj.str("payloadType") != null && obj.str("payload") != null -> {
            val payload = try {
                Base64.getDecoder().decode(obj.str("payload"))
            } catch (e: IllegalArgumentException) {
                throw SbomFormatException("$source: DSSE payload is not base64: ${e.message}", e)
            }
            parseSbom(payload, source)
        }

        obj["predicate"] != null && (obj.str("predicateType") != null || obj.str("_type")?.contains("in-toto") == true) -> {
            val predicateType = obj.str("predicateType").orEmpty()
            if (predicateType.isNotEmpty() && !isSbomPredicateType(predicateType)) {
                throw SbomFormatException("$source is an in-toto statement with the predicate type $predicateType, not an SBOM")
            }
            val predicate = obj["predicate"]
            // some producers put the document in as a JSON string
            val document = if (predicate is JsonPrimitive &&
                predicate.isString
            ) {
                sbomJson.parseToJsonElement(predicate.content)
            } else {
                predicate!!
            }
            parseSbom(document, source)
        }

        obj.str("spdxVersion") != null -> parseSpdx(obj, source).withoutDuplicates()

        obj.str("bomFormat").equals("CycloneDX", ignoreCase = true) || (obj["components"] is JsonArray && obj.str("specVersion") != null) ->
            parseCycloneDx(obj, source).withoutDuplicates()

        else -> throw SbomFormatException("$source is neither SPDX, CycloneDX nor an in-toto statement of either")
    }
}

/** Whether [a] and [b] are at the same location, or one of them names none. */
private fun sameOrUnknownLocation(a: SbomPackage, b: SbomPackage): Boolean =
    a.location == null || b.location == null || a.location == b.location

/**
 * This document with each package listed once: entries of the same type, namespace, name and version whose locations
 * do not differ (one of them may have none, as the apk packages of Chainguard's SBOMs, listed once without and once
 * with `/.PKGINFO`) are merged, keeping the location, purl, CPEs and licenses either names. The same package at two
 * locations stays two packages.
 */
internal fun SbomDocument.withoutDuplicates(): SbomDocument {
    val firstIndex = HashMap<List<String?>, Int>()
    val distinct = ArrayList<SbomPackage>()
    for (pkg in packages) {
        val key = listOf(pkg.type, pkg.namespace, pkg.name, pkg.version)
        val index = firstIndex[key]
        val known = index?.let(distinct::get)
        if (index != null && known != null && sameOrUnknownLocation(known, pkg)) {
            distinct[index] = known.copy(
                location = known.location ?: pkg.location,
                purl = known.purl ?: pkg.purl,
                cpes = (known.cpes + pkg.cpes).distinct(),
                licenses = (known.licenses + pkg.licenses).distinct(),
                supplier = known.supplier ?: pkg.supplier,
                sourceName = known.sourceName ?: pkg.sourceName,
                arch = known.arch ?: pkg.arch,
            )
        } else {
            if (index == null) firstIndex[key] = distinct.size
            distinct += pkg
        }
    }
    return if (distinct.size == packages.size) this else copy(packages = distinct)
}

private fun parseSpdx(doc: JsonObject, source: String): SbomDocument {
    val version = doc.str("spdxVersion").orEmpty().removePrefix("SPDX-")
    val packages = ArrayList<SbomPackage>()
    var os: OsRelease? = null
    for (element in doc.array("packages")) {
        val pkg = element as? JsonObject ?: continue
        val name = pkg.str("name")?.takeIf { it.isNotEmpty() } ?: continue
        val purpose = pkg.str("primaryPackagePurpose")?.uppercase()
        val version = pkg.str("versionInfo")?.takeIf { it.isNotEmpty() && it != "NOASSERTION" }
        if (purpose == "OPERATING-SYSTEM" || purpose == "OPERATING_SYSTEM") {
            os = os ?: OsRelease(name.lowercase(), version)
            continue
        }
        // the document root (the image itself) and files are no packages
        if (pkg.str("SPDXID")?.startsWith("SPDXRef-DocumentRoot") == true || purpose == "FILE" || purpose == "CONTAINER") continue
        val purl = pkg.array("externalRefs").mapNotNull { it as? JsonObject }.firstOrNull {
            it.str("referenceType").equals("purl", ignoreCase = true)
        }?.str("referenceLocator")
        val licenses = listOfNotNull(pkg.str("licenseConcluded"), pkg.str("licenseDeclared"))
            .filter { it.isNotEmpty() && it != "NOASSERTION" && it != "NONE" }.distinct()
        val cpes = pkg.array("externalRefs").mapNotNull { it as? JsonObject }
            .filter { it.str("referenceType").equals("cpe23Type", ignoreCase = true) }
            .mapNotNull { it.str("referenceLocator") }
        packages += packageFrom(name, version, purl, licenses, location = spdxLocation(pkg.str("sourceInfo")), cpes = cpes)
    }
    return SbomDocument("spdx-$version", source, packages, os ?: osFromPurls(packages))
}

/** syft's `sourceInfo`, e.g. "acquired package info from installed node module manifest file: /app/node_modules/x/package.json". */
private fun spdxLocation(sourceInfo: String?): String? =
    sourceInfo?.substringAfterLast(": ", "")?.substringBefore(',')?.trim()?.takeIf { it.startsWith("/") }

private fun parseCycloneDx(doc: JsonObject, source: String): SbomDocument {
    val packages = ArrayList<SbomPackage>()
    var os: OsRelease? = null
    fun visit(components: JsonArray, depth: Int) {
        for (element in components) {
            val component = element as? JsonObject ?: continue
            val type = component.str("type")?.lowercase()
            val name = component.str("name")?.takeIf { it.isNotEmpty() }
            when {
                name == null -> Unit

                type == "operating-system" -> os = os ?: OsRelease(name.lowercase(), component.str("version"))

                type == "file" || type == "container" -> Unit

                else -> packages += packageFrom(
                    name = name,
                    version = component.str("version")?.takeIf { it.isNotEmpty() },
                    purl = component.str("purl"),
                    licenses = cycloneDxLicenses(component),
                    location = cycloneDxLocation(component),
                    group = component.str("group")?.takeIf { it.isNotEmpty() },
                    cpes = listOfNotNull(component.str("cpe")) + cycloneDxProperties(component, "kirc:cpe"),
                )
            }
            if (depth < MAX_COMPONENT_DEPTH) visit(component.array("components"), depth + 1)
        }
    }
    visit(doc.array("components"), 0)
    return SbomDocument("cyclonedx-${doc.str("specVersion").orEmpty()}", source, packages, os ?: osFromPurls(packages))
}

private const val MAX_COMPONENT_DEPTH = 32

private fun cycloneDxLicenses(component: JsonObject): List<String> {
    val choices =
        component.array("licenses").ifEmpty { (component["evidence"] as? JsonObject)?.array("licenses") ?: JsonArray(emptyList()) }
    return choices.mapNotNull { choice ->
        val obj = choice as? JsonObject ?: return@mapNotNull null
        obj.str("expression") ?: (obj["license"] as? JsonObject)?.let { it.str("id") ?: it.str("name") }
    }.filter { it.isNotEmpty() }.distinct()
}

/** syft (`syft:location:0:path`) and Trivy (`aquasecurity:trivy:FilePath`) record where a component was found. */
private fun cycloneDxLocation(component: JsonObject): String? = component.array("properties").mapNotNull { it as? JsonObject }.firstOrNull {
    val name = it.str("name").orEmpty()
    (name.startsWith("syft:location:") && name.endsWith(":path")) || name == "aquasecurity:trivy:FilePath" || name == "kirc:location"
}?.str("value")?.let { if (it.startsWith("/")) it else "/$it" }

private fun cycloneDxProperties(component: JsonObject, name: String): List<String> =
    component.array("properties").mapNotNull { it as? JsonObject }.filter { it.str("name") == name }.mapNotNull { it.str("value") }

/** The package names of Java runtimes in SBOMs. */
private val JAVA_RUNTIME_NAMES = setOf("openjdk", "jdk", "jre")

/** The CPE products of Java runtimes (`vendor:product`), see [javaCpes]. */
private val JAVA_RUNTIME_CPE_PRODUCTS = setOf("oracle:openjdk", "oracle:jdk", "oracle:jre")

/**
 * A package from an SBOM entry: the type, namespace and distro details come from the purl when there is one. A
 * generic package with a Java runtime CPE (`oracle:openjdk`, `oracle:jdk`, `oracle:jre`, as syft names the runtimes it
 * finds) or named `openjdk`, `jdk` or `jre` (BuildKit's `pkg:generic/.../openjdk`) is a [PackageTypes.JDK] package with
 * the CPEs kirc gives runtimes added.
 */
@Suppress("LongParameterList") // the fields of an SBOM package entry
private fun packageFrom(
    name: String,
    version: String?,
    purl: String?,
    licenses: List<String>,
    location: String?,
    group: String? = null,
    cpes: List<String> = emptyList(),
): SbomPackage {
    val parsed = purl?.let(Purl::parse)
    val cpeProducts = cpes.map { it.split(':').drop(3).take(2).joinToString(":").lowercase() }
    val javaRuntime = (parsed == null || parsed.type == PackageTypes.GENERIC) &&
        (cpeProducts.any { it in JAVA_RUNTIME_CPE_PRODUCTS } || name.lowercase() in JAVA_RUNTIME_NAMES)
    val type = if (javaRuntime) PackageTypes.JDK else parsed?.type ?: PackageTypes.GENERIC
    val runtimeVersion = version ?: parsed?.version
    val allCpes = if (javaRuntime && runtimeVersion != null) {
        val jre = name.equals("jre", ignoreCase = true) || ("oracle:jre" in cpeProducts && "oracle:jdk" !in cpeProducts)
        (cpes + javaCpes(runtimeVersion, jre)).distinct()
    } else {
        cpes
    }
    val upstream = parsed?.qualifiers?.get("upstream")
    // a Maven package is split into group (namespace) and artifact; an npm name keeps its scope
    val namespace = if (type == PackageTypes.MAVEN) group ?: parsed?.namespace else null
    val pkgName = when {
        type == PackageTypes.MAVEN && parsed != null -> parsed.name
        type == PackageTypes.NPM && parsed?.namespace != null && !name.startsWith("@") -> "${parsed.namespace}/${parsed.name}"
        else -> name
    }
    return SbomPackage(
        name = pkgName,
        version = version ?: parsed?.version,
        type = type,
        purl = purl,
        licenses = licenses,
        location = location,
        namespace = namespace,
        arch = parsed?.qualifiers?.get("arch"),
        sourceName = upstream?.substringBefore('@')?.takeIf { it.isNotEmpty() && it != pkgName },
        sourceVersion = upstream?.substringAfter('@', "")?.takeIf { it.isNotEmpty() && it != version },
        cpes = allCpes,
    )
}

/**
 * The OS from the distro qualifiers of the packages' purls: `distro=debian-12` (syft), `distro=bookworm`, or `os_name`
 * and `os_version` (Docker Scout), with the purl namespace as the id when the qualifier has none.
 */
internal fun osFromPurls(packages: List<SbomPackage>): OsRelease? {
    for (pkg in packages) {
        if (pkg.type !in PackageTypes.OS) continue
        val purl = pkg.purl?.let(Purl::parse) ?: continue
        val osName = purl.qualifiers["os_name"]
        if (osName != null) return OsRelease(osName.lowercase(), purl.qualifiers["os_version"])
        val distro = purl.qualifiers["distro"] ?: continue
        val id = purl.namespace?.lowercase()
        val versionId = when {
            id != null && distro.startsWith("$id-") -> distro.removePrefix("$id-")
            distro.substringAfterLast('-').firstOrNull()?.isDigit() == true -> distro.substringAfterLast('-')
            else -> null
        }
        return OsRelease(id ?: distro.substringBeforeLast('-'), versionId)
    }
    return null
}

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun JsonObject.array(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())
