package de.cmdjulian.kirc.cli.supplychain.nvd

import de.cmdjulian.kirc.cli.supplychain.osv.Severity
import de.cmdjulian.kirc.cli.supplychain.osv.SeverityRating

/**
 * Whether [cve] affects the product [installed] at [version] (the package version, e.g. `21.0.4+7`, compared with the
 * [VersionScheme] of the product): the first vulnerable CPE match criterion of the same part, vendor and product whose
 * version or range contains it. Criteria for another software edition (`sw_edition`, e.g. Oracle's
 * `enterprise_performance_pack`) and negated nodes are skipped; the platform nodes a configuration may combine the
 * product with (`AND`, e.g. "on Windows") are not evaluated, the product's own criterion decides. The fixed version is
 * a range's `versionEndExcluding`; NVD does not say which release fixed an exact version.
 */
internal fun matchCve(cve: NvdCve, installed: Cpe, version: String): CpeMatchResult? {
    if (cve.rejected) return null
    val scheme = VersionScheme.of(installed.productKey)
    for (configuration in cve.configurations) {
        if (configuration.negate) continue
        for (node in configuration.nodes) {
            if (node.negate) continue
            for (match in node.cpeMatch) {
                if (!match.vulnerable) continue
                val criterion = Cpe.parse(match.criteria) ?: continue
                if (criterion.productKey != installed.productKey) continue
                if (criterion.swEdition != Cpe.ANY && criterion.swEdition != Cpe.NA &&
                    !criterion.swEdition.equals(installed.swEdition, true)
                ) {
                    continue
                }
                if (matchesVersion(match, criterion, installed, version, scheme)) {
                    return CpeMatchResult(match.criteria, match.versionEndExcluding)
                }
            }
        }
    }
    return null
}

private fun matchesVersion(match: NvdCpeMatch, criterion: Cpe, installed: Cpe, version: String, scheme: VersionScheme): Boolean {
    val update = installed.update.takeIf { it != Cpe.ANY && it != Cpe.NA }
    if (match.hasRange) {
        fun cmp(bound: String) = scheme.compare(version, update, bound, null)
        match.versionStartIncluding?.let { bound -> if ((cmp(bound) ?: return false) < 0) return false }
        match.versionStartExcluding?.let { bound -> if ((cmp(bound) ?: return false) <= 0) return false }
        match.versionEndIncluding?.let { bound -> if ((cmp(bound) ?: return false) > 0) return false }
        match.versionEndExcluding?.let { bound -> if ((cmp(bound) ?: return false) >= 0) return false }
        return true
    }
    return when (criterion.version) {
        Cpe.NA -> false
        Cpe.ANY -> true
        else -> scheme.matchesExact(version, update, criterion.version, criterion.update)
    }
}

/**
 * The severity of [cve]: the base severity and score of its CVSS v3.1 rating, else v4.0, else v3.0, else v2 (NVD's own
 * `Primary` rating before a CNA's), else [Severity.UNKNOWN].
 */
internal fun rateNvdSeverity(cve: NvdCve): SeverityRating {
    val metrics = cve.metrics
    for (ratings in listOf(metrics.cvssMetricV31, metrics.cvssMetricV40, metrics.cvssMetricV30, metrics.cvssMetricV2)) {
        val metric = ratings.sortedBy { if (it.type.equals("Primary", ignoreCase = true)) 0 else 1 }.firstOrNull() ?: continue
        val data = metric.cvssData
        val score = data.baseScore
        val label = (data.baseSeverity ?: metric.baseSeverity)?.let(Severity::fromLabel)?.takeIf { it != Severity.UNKNOWN }
        val severity = label ?: score?.let(Severity::fromScore) ?: continue
        return SeverityRating(severity, score, data.vectorString)
    }
    return SeverityRating(Severity.UNKNOWN)
}
