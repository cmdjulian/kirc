package de.cmdjulian.kirc.cli.supplychain.osv

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong

/** The severity of a vulnerability, from most to least severe. */
@Serializable
internal enum class Severity {
    @SerialName("critical")
    CRITICAL,

    @SerialName("high")
    HIGH,

    @SerialName("medium")
    MEDIUM,

    @SerialName("low")
    LOW,

    @SerialName("unknown")
    UNKNOWN,
    ;

    /** Whether this severity is at least as severe as [minimum] (everything is at least [UNKNOWN]). */
    fun atLeast(minimum: Severity): Boolean = ordinal <= minimum.ordinal

    /** The lower-case name used in reports. */
    val label: String get() = name.lowercase()

    companion object {
        /** Parses a severity name (`critical`, `high`, `medium`/`moderate`, `low`, `unknown`), ignoring case. */
        fun parse(value: String): Severity = fromLabel(value) ?: throw IllegalArgumentException(
            "unknown severity '$value' (one of critical, high, medium, low, unknown)",
        )

        /** The severity of a textual rating (GitHub, Ubuntu, Red Hat, Debian urgency), or null when it names none. */
        fun fromLabel(value: String): Severity? = when (value.trim().lowercase()) {
            "critical" -> CRITICAL
            "high", "important" -> HIGH
            "medium", "moderate" -> MEDIUM
            "low", "negligible", "unimportant" -> LOW
            "unknown" -> UNKNOWN
            else -> null
        }

        /** The CVSS v3/v4 qualitative rating of [score] (v2 scores use the same bands, without critical). */
        fun fromScore(score: Double): Severity = when {
            score >= 9.0 -> CRITICAL
            score >= 7.0 -> HIGH
            score >= 4.0 -> MEDIUM
            else -> LOW
        }
    }
}

/** The severity of a vulnerability record, with the CVSS score and vector it came from when it came from one. */
internal data class SeverityRating(val severity: Severity, val score: Double? = null, val vector: String? = null)

/**
 * Rates [vuln]: the highest CVSS v3 (or else v2) base score computed from its `severity` vectors, else a textual rating
 * (an `Ubuntu` severity, `database_specific.severity` as GitHub advisories have it, or the same in its affected
 * entries), else [Severity.UNKNOWN]. CVSS v4 vectors are not scored (their scoring needs the full lookup tables); a record
 * with only a v4 vector is rated by its textual rating.
 */
internal fun rateSeverity(vuln: OsvVulnerability): SeverityRating {
    val vectors = vuln.severity + vuln.affected.flatMap { it.severity }
    val scored = vectors.mapNotNull { s ->
        when (s.type.uppercase()) {
            "CVSS_V3" -> cvss3BaseScore(s.score)?.let { Triple(it, s.score, 3) }
            "CVSS_V2" -> cvss2BaseScore(s.score)?.let { Triple(it, s.score, 2) }
            else -> null
        }
    }
    val best = scored.filter { it.third == 3 }.maxByOrNull { it.first } ?: scored.maxByOrNull { it.first }
    if (best != null) {
        // CVSS v2 has no critical band
        val severity = Severity.fromScore(best.first).let { if (best.third == 2 && it == Severity.CRITICAL) Severity.HIGH else it }
        return SeverityRating(severity, best.first, best.second)
    }
    val labels = vectors.filter { !it.type.uppercase().startsWith("CVSS") }.map { it.score } +
        listOfNotNull(vuln.databaseSpecific.severityLabel()) +
        vuln.affected.mapNotNull { it.databaseSpecific.severityLabel() ?: it.ecosystemSpecific.severityLabel() }
    val label = labels.mapNotNull(Severity::fromLabel).filter { it != Severity.UNKNOWN }.minByOrNull { it.ordinal }
    return SeverityRating(label ?: Severity.UNKNOWN)
}

private fun JsonObject?.severityLabel(): String? = (this?.get("severity") as? JsonPrimitive)?.takeIf { it.isString }?.content

private val CVSS3_AV = mapOf("N" to 0.85, "A" to 0.62, "L" to 0.55, "P" to 0.2)
private val CVSS3_AC = mapOf("L" to 0.77, "H" to 0.44)
private val CVSS3_PR_UNCHANGED = mapOf("N" to 0.85, "L" to 0.62, "H" to 0.27)
private val CVSS3_PR_CHANGED = mapOf("N" to 0.85, "L" to 0.68, "H" to 0.5)
private val CVSS3_UI = mapOf("N" to 0.85, "R" to 0.62)
private val CVSS3_CIA = mapOf("H" to 0.56, "L" to 0.22, "N" to 0.0)

/** The CVSS v3.0/v3.1 base score of [vector] (`CVSS:3.1/AV:N/AC:L/...`), or null when it is no complete v3 vector. */
internal fun cvss3BaseScore(vector: String): Double? {
    if (!vector.startsWith("CVSS:3")) return null
    val metrics = vector.split('/').drop(1).associate { it.substringBefore(':') to it.substringAfter(':') }
    val scopeChanged = when (metrics["S"]) {
        "U" -> false
        "C" -> true
        else -> return null
    }
    val av = CVSS3_AV[metrics["AV"]] ?: return null
    val ac = CVSS3_AC[metrics["AC"]] ?: return null
    val pr = (if (scopeChanged) CVSS3_PR_CHANGED else CVSS3_PR_UNCHANGED)[metrics["PR"]] ?: return null
    val ui = CVSS3_UI[metrics["UI"]] ?: return null
    val c = CVSS3_CIA[metrics["C"]] ?: return null
    val i = CVSS3_CIA[metrics["I"]] ?: return null
    val a = CVSS3_CIA[metrics["A"]] ?: return null
    val iss = 1 - (1 - c) * (1 - i) * (1 - a)
    val impact = if (scopeChanged) 7.52 * (iss - 0.029) - 3.25 * (iss - 0.02).pow(15) else 6.42 * iss
    if (impact <= 0) return 0.0
    val exploitability = 8.22 * av * ac * pr * ui
    return roundUp(min((if (scopeChanged) 1.08 else 1.0) * (impact + exploitability), 10.0))
}

/** CVSS v3.1's Roundup: the smallest number with one decimal at least [value], robust against floating point noise. */
private fun roundUp(value: Double): Double {
    val scaled = (value * 100_000).roundToLong()
    return if (scaled % 10_000 == 0L) scaled / 100_000.0 else (floor(scaled / 10_000.0) + 1) / 10.0
}

private val CVSS2_AV = mapOf("L" to 0.395, "A" to 0.646, "N" to 1.0)
private val CVSS2_AC = mapOf("H" to 0.35, "M" to 0.61, "L" to 0.71)
private val CVSS2_AU = mapOf("M" to 0.45, "S" to 0.56, "N" to 0.704)
private val CVSS2_CIA = mapOf("N" to 0.0, "P" to 0.275, "C" to 0.660)

/** The CVSS v2 base score of [vector] (`AV:N/AC:L/Au:N/C:P/I:P/A:P`, optionally `(...)`-wrapped), or null. */
internal fun cvss2BaseScore(vector: String): Double? {
    val metrics = vector.trim('(', ')').split('/').associate { it.substringBefore(':') to it.substringAfter(':') }
    val av = CVSS2_AV[metrics["AV"]] ?: return null
    val ac = CVSS2_AC[metrics["AC"]] ?: return null
    val au = CVSS2_AU[metrics["Au"]] ?: return null
    val c = CVSS2_CIA[metrics["C"]] ?: return null
    val i = CVSS2_CIA[metrics["I"]] ?: return null
    val a = CVSS2_CIA[metrics["A"]] ?: return null
    val impact = 10.41 * (1 - (1 - c) * (1 - i) * (1 - a))
    val exploitability = 20 * av * ac * au
    val f = if (impact == 0.0) 0.0 else 1.176
    val score = ((0.6 * impact) + (0.4 * exploitability) - 1.5) * f
    return (score * 10).roundToLong().coerceAtLeast(0) / 10.0
}
