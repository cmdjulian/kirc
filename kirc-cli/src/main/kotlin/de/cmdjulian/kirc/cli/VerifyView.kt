package de.cmdjulian.kirc.cli

import com.github.ajalt.mordant.rendering.TextColors.gray
import com.github.ajalt.mordant.rendering.TextColors.green
import com.github.ajalt.mordant.rendering.TextColors.red
import com.github.ajalt.mordant.rendering.TextColors.yellow
import com.github.ajalt.mordant.rendering.TextStyles.bold
import de.cmdjulian.kirc.cli.service.plural
import de.cmdjulian.kirc.cli.supplychain.sigstore.SignatureReport
import de.cmdjulian.kirc.cli.supplychain.sigstore.SignatureSource
import de.cmdjulian.kirc.cli.supplychain.sigstore.VerificationStatus
import de.cmdjulian.kirc.cli.supplychain.sigstore.VerifyReport
import java.time.Instant
import java.time.format.DateTimeParseException

/** OIDC issuers by the name people know them by. */
private val KNOWN_ISSUERS = mapOf(
    "https://token.actions.githubusercontent.com" to "GitHub Actions",
    "https://gitlab.com" to "GitLab CI",
    "https://accounts.google.com" to "Google",
    "https://oauth2.sigstore.dev/auth" to "Sigstore OAuth",
    "https://login.microsoftonline.com" to "Microsoft",
)

/** A keyless GitHub Actions signer: `https://github.com/<owner>/<repo>/.github/workflows/...`. */
private val GITHUB_WORKFLOW_IDENTITY = Regex("""^(https://github\.com/[^/]+/[^/]+/)\.github/workflows/.+""")

/**
 * The rich view of a `verify` [report]: the verdict with the signer, a hint how to pin an unpinned signer, then one
 * table row per signature and attestation. The signer column only appears when the entries were signed by others
 * than the one shown at the top. The pin hint names [image] as the user wrote it.
 */
internal fun renderVerify(report: VerifyReport, image: String = report.image, view: ReportView = ReportView()): String {
    val entries = report.signatures + report.attestations
    val lead = report.signatures.firstOrNull { it.verified } ?: report.signatures.firstOrNull() ?: report.attestations.firstOrNull()
    view.section("Signature verification")
    view.line(verdict(report))
    view.line()
    view.keyValues(summaryRows(report, lead))
    if (report.status == VerificationStatus.VERIFIED) pinHint(image, lead, view)
    val leadSigner = lead?.let(::signerText)
    val showSigner = entries.any { signerText(it) != leadSigner }
    if (report.signatures.isNotEmpty()) {
        view.section("Signatures (${report.signatures.size})")
        entryTable(report.signatures, showSigner, view, kindColumn = false)
    }
    if (report.attestations.isNotEmpty()) {
        view.section("Attestations (${report.attestations.size})")
        entryTable(report.attestations, showSigner, view, kindColumn = true)
    }
    return view.text()
}

private fun verdict(report: VerifyReport): String {
    val valid = report.signatures.count { it.verified }
    val counted = "$valid of ${plural(report.signatures.size, "signature")} valid"
    return when (report.status) {
        VerificationStatus.VERIFIED_IDENTITY -> "${bold(green("✔ Verified"))}  ${gray("$counted · signer pinned")}"
        VerificationStatus.VERIFIED -> "${bold(green("✔ Signature valid"))}  ${gray(counted)} · ${yellow("signer not pinned")}"
        VerificationStatus.SIGNED_UNVERIFIED -> "${bold(red("✘ Not verified"))}  ${clean(report.reason ?: counted)}"
        VerificationStatus.UNSIGNED -> "${bold(yellow("○ Not signed"))}  ${gray("no cosign signature or Sigstore bundle found")}"
    }
}

private fun summaryRows(report: VerifyReport, lead: SignatureReport?): List<Pair<String, String>> {
    val workflow = lead?.workflow
    return listOf(
        "Image" to clean(report.reference ?: report.image),
        "Digest" to report.reference?.let { gray(clean(report.image.substringAfter('@'))) }.orEmpty(),
        "Signer" to lead?.identity?.let { bold(clean(it)) }.orEmpty(),
        "Issuer" to lead?.issuer?.let(::issuerText).orEmpty(),
        "Key" to lead?.keyFingerprint?.let(::clean).orEmpty(),
        "Repository" to workflow?.repository?.let(::clean).orEmpty(),
        "Ref" to workflow?.ref?.let(::clean).orEmpty(),
        "Commit" to workflow?.sha?.let(::clean).orEmpty(),
        "Trigger" to workflow?.trigger?.let(::clean).orEmpty(),
        "Run" to workflow?.run?.let(::clean).orEmpty(),
        "Signed at" to lead?.let(::signedAt).orEmpty(),
        "Logged" to lead?.tlogIndex?.let { "Rekor #$it" }.orEmpty(),
    )
}

/** How to require the signer that was found, which discovery mode only showed. */
private fun pinHint(image: String, lead: SignatureReport?, view: ReportView) {
    val identity = lead?.identity
    val issuer = lead?.issuer
    val flags = when {
        identity != null && issuer != null -> {
            val prefix = GITHUB_WORKFLOW_IDENTITY.find(identity)?.groupValues?.get(1)
            val identityFlag = if (prefix != null) {
                "--certificate-identity-regexp '^${prefix.replace(".", "\\.")}'"
            } else {
                "--certificate-identity '$identity'"
            }
            "$identityFlag --certificate-oidc-issuer '$issuer'"
        }

        else -> "--key cosign.pub"
    }
    view.line()
    view.line(yellow("⚠ Anyone with a valid Sigstore certificate passes this check. To require this signer:"))
    view.line("    ${gray("kirc verify")} ${clean(image)} ${clean(flags)}")
}

private fun entryTable(entries: List<SignatureReport>, showSigner: Boolean, view: ReportView, kindColumn: Boolean) {
    val hasProblem = entries.any { it.reason != null }
    val columns = buildList {
        add(TableColumn("", whole = true))
        if (kindColumn) add(TableColumn("Type", whole = true))
        add(TableColumn("Signed at", whole = true))
        add(TableColumn("Logged", whole = true))
        add(TableColumn("Stored as", whole = true, style = { gray(it) }))
        if (showSigner) add(TableColumn("Signer"))
        if (hasProblem) add(TableColumn("Problem", secondary = true))
    }
    val cells = entries.map { entry ->
        buildList {
            add(if (entry.verified) "✔" else "✘")
            if (kindColumn) add(predicateName(entry.predicateType))
            add(signedAt(entry).ifEmpty { "-" })
            add(entry.tlogIndex?.let { "Rekor #$it" } ?: "-")
            add(if (entry.source == SignatureSource.COSIGN_TAG) "cosign tag" else "bundle")
            if (showSigner) add(signerText(entry) ?: "-")
            if (hasProblem) add(entry.reason?.let(::clean).orEmpty())
        }
    }
    view.table(columns, cells) { row, _, text -> if (entries[row].verified) text else red(text) }
}

private fun signerText(entry: SignatureReport): String? = entry.identity?.let(::clean) ?: entry.keyFingerprint?.let { "key ${clean(it)}" }

private fun issuerText(issuer: String): String {
    val known = KNOWN_ISSUERS[issuer.trimEnd('/')]
    return if (known != null) "$known ${gray("(${clean(issuer)})")}" else clean(issuer)
}

/** When the entry was signed: the Rekor integration time, else the signed timestamp; `2025-05-13 13:49:44 UTC`. */
private fun signedAt(entry: SignatureReport): String {
    val raw = entry.integratedTime ?: entry.timestamp ?: return ""
    return try {
        Instant.parse(raw).toString().replace('T', ' ').removeSuffix("Z") + " UTC"
    } catch (_: DateTimeParseException) {
        clean(raw)
    }
}

/** A predicate type by the name people know it by, e.g. `SLSA provenance v1`. */
internal fun predicateName(predicateType: String?): String {
    val type = predicateType ?: return "-"
    return when {
        type.startsWith("https://slsa.dev/provenance/") -> "SLSA provenance ${type.removePrefix("https://slsa.dev/provenance/")}"
        type.startsWith("https://spdx.dev/Document") -> "SPDX SBOM"
        type.startsWith("https://cyclonedx.org/bom") -> "CycloneDX SBOM"
        type == "https://cosign.sigstore.dev/attestation/vuln/v1" -> "Vulnerability scan"
        type == "https://cosign.sigstore.dev/attestation/v1" -> "Custom predicate"
        type.startsWith("https://in-toto.io/attestation/vulns") -> "Vulnerability scan"
        else -> clean(type)
    }
}

private fun clean(text: String): String = sanitizeForTerminal(text, whitespaceAsSpace = true)
