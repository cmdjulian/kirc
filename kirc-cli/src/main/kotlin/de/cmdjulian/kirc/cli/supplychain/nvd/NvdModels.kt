package de.cmdjulian.kirc.cli.supplychain.nvd

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A page of the NVD CVE API 2.0 (`/rest/json/cves/2.0`), with the fields kirc reads. */
@Serializable
internal data class NvdResponse(
    val resultsPerPage: Int = 0,
    val startIndex: Int = 0,
    val totalResults: Int = 0,
    val vulnerabilities: List<NvdItem> = emptyList(),
)

/** One entry of [NvdResponse.vulnerabilities]. */
@Serializable
internal data class NvdItem(val cve: NvdCve)

/** A CVE record of NVD. */
@Serializable
internal data class NvdCve(
    val id: String,
    val published: String? = null,
    val lastModified: String? = null,
    /** `Analyzed`, `Modified`, `Rejected`, ... */
    val vulnStatus: String? = null,
    val descriptions: List<NvdDescription> = emptyList(),
    val metrics: NvdMetrics = NvdMetrics(),
    val configurations: List<NvdConfiguration> = emptyList(),
) {
    /** The English description, else the first one. */
    val description: String? get() = (descriptions.firstOrNull { it.lang == "en" } ?: descriptions.firstOrNull())?.value

    /** Whether NVD rejected the CVE id. */
    val rejected: Boolean get() = vulnStatus.equals("Rejected", ignoreCase = true)
}

/** A description of a CVE in one language. */
@Serializable
internal data class NvdDescription(val lang: String = "", val value: String = "")

/** The CVSS ratings of a CVE, per CVSS version. */
@Serializable
internal data class NvdMetrics(
    val cvssMetricV40: List<NvdCvssMetric> = emptyList(),
    val cvssMetricV31: List<NvdCvssMetric> = emptyList(),
    val cvssMetricV30: List<NvdCvssMetric> = emptyList(),
    val cvssMetricV2: List<NvdCvssMetric> = emptyList(),
)

/** One CVSS rating: by NVD (`Primary`) or a CNA (`Secondary`). */
@Serializable
internal data class NvdCvssMetric(
    val source: String? = null,
    val type: String? = null,
    val cvssData: NvdCvssData,
    /** The v2 severity, which v2 ratings carry outside [cvssData]. */
    val baseSeverity: String? = null,
)

/** The CVSS vector and its base score. */
@Serializable
internal data class NvdCvssData(
    val version: String? = null,
    val vectorString: String? = null,
    val baseScore: Double? = null,
    val baseSeverity: String? = null,
)

/** A configuration: nodes of CPE match criteria (several nodes combine with [operator], e.g. an app on an OS). */
@Serializable
internal data class NvdConfiguration(val operator: String? = null, val negate: Boolean = false, val nodes: List<NvdNode> = emptyList())

/** A node of CPE match criteria combined with [operator]. */
@Serializable
internal data class NvdNode(val operator: String? = null, val negate: Boolean = false, val cpeMatch: List<NvdCpeMatch> = emptyList())

/** A CPE match criterion: a CPE with an optional version range. */
@Serializable
internal data class NvdCpeMatch(
    val vulnerable: Boolean = false,
    val criteria: String,
    val versionStartIncluding: String? = null,
    val versionStartExcluding: String? = null,
    val versionEndIncluding: String? = null,
    val versionEndExcluding: String? = null,
) {
    /** Whether the criterion has a version range. */
    val hasRange: Boolean get() =
        versionStartIncluding != null || versionStartExcluding != null || versionEndIncluding != null || versionEndExcluding != null
}

/** Reads NVD answers leniently: unknown fields ignored. */
internal val NvdJson: Json = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
}
