package de.cmdjulian.kirc.cli.supplychain.osv

import de.cmdjulian.kirc.cli.supplychain.sbom.SbomPackage
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** A package in OSV's terms: name and ecosystem (e.g. `Alpine:v3.20`, `Go`, `Maven`). */
@Serializable
internal data class OsvPackage(val name: String, val ecosystem: String, val purl: String? = null)

/** The body of `POST /v1/query` and one query of `POST /v1/querybatch`. */
@Serializable
internal data class OsvQuery(
    @SerialName("package") val pkg: OsvPackage,
    val version: String? = null,
    @SerialName("page_token") val pageToken: String? = null,
)

/** The body of `POST /v1/querybatch`. */
@Serializable
internal data class OsvBatchRequest(val queries: List<OsvQuery>)

/** The response of `POST /v1/querybatch`: one result per query, in order. */
@Serializable
internal data class OsvBatchResponse(val results: List<OsvBatchResult> = emptyList())

/** The vulnerabilities (ids only) of one batch query, with a token when there are more. */
@Serializable
internal data class OsvBatchResult(
    val vulns: List<OsvVulnRef> = emptyList(),
    @SerialName("next_page_token") val nextPageToken: String? = null,
)

/** A vulnerability id as `querybatch` returns it. */
@Serializable
internal data class OsvVulnRef(val id: String, val modified: String? = null)

/** The response of `POST /v1/query`: full vulnerability records. */
@Serializable
internal data class OsvQueryResponse(
    val vulns: List<OsvVulnerability> = emptyList(),
    @SerialName("next_page_token") val nextPageToken: String? = null,
)

/** An OSV vulnerability record (the fields kirc uses). */
@Serializable
internal data class OsvVulnerability(
    val id: String,
    val summary: String? = null,
    val details: String? = null,
    val published: String? = null,
    val modified: String? = null,
    val severity: List<OsvSeverity> = emptyList(),
    /** Database-specific data; GitHub advisories carry `severity` (`LOW`, `MODERATE`, `HIGH`, `CRITICAL`) here. */
    @SerialName("database_specific") val databaseSpecific: JsonObject? = null,
    val aliases: List<String> = emptyList(),
    /** The ids this record was derived from, e.g. `CVE-2024-6119` for `ALPINE-CVE-2024-6119`. */
    val upstream: List<String> = emptyList(),
    val related: List<String> = emptyList(),
    val affected: List<OsvAffected> = emptyList(),
)

/** A severity of an [OsvVulnerability]: a CVSS vector (`CVSS_V2`, `CVSS_V3`, `CVSS_V4`) or a distribution's rating (`Ubuntu`). */
@Serializable
internal data class OsvSeverity(val type: String, val score: String)

/** One affected package of an [OsvVulnerability]. */
@Serializable
internal data class OsvAffected(
    @SerialName("package") val pkg: OsvPackage? = null,
    val ranges: List<OsvRange> = emptyList(),
    val versions: List<String> = emptyList(),
    val severity: List<OsvSeverity> = emptyList(),
    @SerialName("ecosystem_specific") val ecosystemSpecific: JsonObject? = null,
    @SerialName("database_specific") val databaseSpecific: JsonObject? = null,
)

/** A version range of an [OsvAffected]. */
@Serializable
internal data class OsvRange(val type: String? = null, val events: List<OsvEvent> = emptyList())

/** A range event: exactly one of the fields is set. */
@Serializable
internal data class OsvEvent(
    val introduced: String? = null,
    val fixed: String? = null,
    @SerialName("last_affected") val lastAffected: String? = null,
    val limit: String? = null,
)

/** A package of the SBOM that cannot be checked against OSV, and why. */
@Serializable
internal data class SkippedPackage(@SerialName("package") val pkg: SbomPackage, val reason: String)

/** The known vulnerabilities of one package of the SBOM. */
@Serializable
internal data class PackageVulnerabilities(
    @SerialName("package") val pkg: SbomPackage,
    /** The name and ecosystem queried (the source package for Debian, Ubuntu and Alpine). */
    val queried: OsvPackage,
    val queriedVersion: String,
    val vulnerabilityIds: List<String>,
)

/** The result of [OsvClient.queryPackages]. */
@Serializable
internal data class PackageVulnerabilityReport(
    /** The packages with at least one vulnerability. */
    val vulnerable: List<PackageVulnerabilities>,
    /** How many packages were checked. */
    val checked: Int,
    val skipped: List<SkippedPackage>,
)

/** The verdict of [OsvClient.checkCve] (or the NVD check) for one package of the SBOM. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class CveCandidate(
    @SerialName("package") val pkg: SbomPackage,
    val queried: OsvPackage,
    val version: String,
    val affected: Boolean,
    /** The OSV ids that matched the vulnerability for this package (the id itself, an alias or a derived record). */
    val matchedIds: List<String> = emptyList(),
    /** The versions OSV lists as fixed for this package's ecosystem, when it lists any. */
    val fixedVersions: List<String> = emptyList(),
    /** The database that decided, see [VulnerabilitySources]. */
    @EncodeDefault val source: String = VulnerabilitySources.OSV,
)

/** The result of [OsvClient.checkCve]. */
@Serializable
internal data class CveCheckReport(
    val id: String,
    val summary: String? = null,
    /** The aliases and upstream ids of the vulnerability. */
    val aliases: List<String> = emptyList(),
    /** The packages (name and ecosystem) OSV lists as affected, over the records read. */
    val affectedPackages: List<OsvPackage> = emptyList(),
    /** The packages of the SBOM that OSV's affected packages name, each with its verdict. */
    val candidates: List<CveCandidate> = emptyList(),
    /** Whether no package of the SBOM is one OSV lists as affected. */
    val notPresent: Boolean,
    /** A one-line verdict for humans and agents. */
    val message: String,
    /** Packages of the SBOM named like an affected package but in an ecosystem OSV cannot be asked about. */
    val unchecked: List<SkippedPackage> = emptyList(),
    /** Problems that did not stop the check. */
    val notes: List<String> = emptyList(),
)
