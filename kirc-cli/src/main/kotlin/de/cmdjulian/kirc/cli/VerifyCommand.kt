package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.path
import de.cmdjulian.kirc.cli.service.VerifyRequest
import de.cmdjulian.kirc.cli.service.passes
import de.cmdjulian.kirc.cli.service.verifyImageSignatures
import de.cmdjulian.kirc.cli.supplychain.sigstore.SignatureReport
import de.cmdjulian.kirc.cli.supplychain.sigstore.VerificationStatus
import de.cmdjulian.kirc.cli.supplychain.sigstore.VerifyReport
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.nio.file.Path

/** `kirc verify`: are an image's cosign / Sigstore signatures valid, and who signed it. */
internal class VerifyCommand : CoreSuspendingCliktCommand(name = "verify") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions("verify", default = "the digest the reference names")
    private val key: Path? by option("--key", help = "PEM public key the signatures must verify with (cosign.pub)").path()
    private val identity: String? by option("--certificate-identity", help = "Exact signer identity of a keyless signature")
    private val identityRegexp: String? by option(
        "--certificate-identity-regexp",
        help = "Regular expression the signer identity must match (anywhere; anchor with ^...$)",
    )
    private val issuer: String? by option("--certificate-oidc-issuer", help = "Exact OIDC issuer of a keyless signature")
    private val issuerRegexp: String? by option(
        "--certificate-oidc-issuer-regexp",
        help = "Regular expression the OIDC issuer must match",
    )
    private val trustedRoot: Path? by option(
        "--trusted-root",
        help = "Sigstore trusted_root.json to verify against (default: the embedded public-good root)",
    ).path()
    private val ignoreTlog: Boolean by option(
        "--insecure-ignore-tlog",
        help = "Accept signatures without a Rekor transparency log entry (keyless ones then need a signed timestamp)",
    ).flag()
    private val jsonOutput: Boolean by option("--json", help = "Output the verification report as JSON").flag()
    private val plain: Boolean by option(
        "--plain",
        help = "Output plain lines: the verdict, then one line per signature and attestation",
    ).flag()
    private val image: String by argument("IMAGE", help = "Registry image to verify")

    override fun help(context: Context): String = "Verify an image's cosign signatures and show who signed it."

    override suspend fun run() {
        val config = loadConfig()
        val _ = platform.selectedPlatform()
        val request = VerifyRequest(
            image = image,
            platform = platform.platforms.singleOrNull(),
            access = registryAccess(auth, tls, cache, config),
            keyFile = key,
            identity = identity,
            identityRegexp = identityRegexp,
            issuer = issuer,
            issuerRegexp = issuerRegexp,
            trustedRootFile = trustedRoot,
            ignoreTransparencyLog = ignoreTlog,
        )
        val json = jsonOutput || globalConfig().json
        if (json && plain) throw UsageError("--json and --plain exclude each other")
        val report = progressView(silent = json || plain).track { usageErrors { verifyImageSignatures(request, it) } }
        when {
            json -> println(CliJson.encodeToString(JsonObject.serializer(), CliJson.parseToJsonElement(report.toJson()).jsonObject))
            plain -> verifyLines(report).forEach { println(sanitizeForTerminal(it)) }
            else -> print(renderVerify(report, image))
        }
        // the rich view shows how to pin the signer itself
        if (report.status == VerificationStatus.VERIFIED && (json || plain)) {
            System.err.println(
                "warning: the signer identity was not pinned; pass --certificate-identity and --certificate-oidc-issuer (or --key)",
            )
        }
        if (!report.passes()) throw ProgramResult(1)
    }
}

/** The plain-text view of [report]: the summary line, then one line per signature and attestation. */
internal fun verifyLines(report: VerifyReport): List<String> = buildList {
    add(report.summary)
    report.signatures.forEach { add("  signature   " + entryLine(it)) }
    report.attestations.forEach { add("  attestation " + entryLine(it)) }
}

private fun entryLine(entry: SignatureReport): String = buildString {
    append(if (entry.verified) "verified" else "NOT verified")
    entry.predicateType?.let { append(" ").append(it) }
    entry.identity?.let { append(" by ").append(it) }
    entry.issuer?.let { append(" via ").append(it) }
    entry.keyFingerprint?.let { append(" key ").append(it) }
    entry.tlogIndex?.let { append(" rekor #").append(it) }
    entry.reason?.let { append(": ").append(it) }
}
