package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.VerifyRequest
import de.cmdjulian.kirc.cli.service.trustedRoot
import de.cmdjulian.kirc.cli.service.verificationPolicy
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.CHAINGUARD_IDENTITY
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.GITHUB_ISSUER
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

@Timeout(120)
class VerifyCommandTest {
    @TempDir
    lateinit var dir: Path

    private fun <T> served(fixture: SigstoreFixture, block: (String) -> T): T = MiniRegistry().use { registry ->
        SigstoreFixture.client().use { client -> block("${fixture.serve(registry, client)}@${fixture.digest}") }
    }

    @Test
    fun `discovery verifies the signature, exits 0 and warns that the signer is not pinned`() {
        served(SigstoreFixture.CHAINGUARD) { image ->
            val run = runKirc("verify", "--insecure", "--plain", image)

            run.status shouldBe 0
            run.out shouldStartWith "verified: signed by $CHAINGUARD_IDENTITY via $GITHUB_ISSUER"
            run.out shouldContain "  signature   verified by $CHAINGUARD_IDENTITY"
            run.out shouldContain "  attestation verified https://slsa.dev/provenance/v1"
            run.stderr shouldContain "warning: the signer identity was not pinned"

            // the rich view shows the verdict, the signer's GitHub workflow and how to pin it, without the warning
            val rich = runKirc("verify", "--insecure", image)
            rich.status shouldBe 0
            rich.out shouldContain "✔ Signature valid"
            rich.out shouldContain "signer not pinned"
            rich.out shouldContain "GitHub Actions"
            rich.out shouldContain "Attestations ("
            rich.out shouldContain "SLSA provenance v1"
            rich.out shouldContain "⚠ Anyone with a valid Sigstore certificate passes this check"
            rich.out shouldContain "--certificate-identity-regexp '^https://github\\.com/chainguard-images/images/'"
            rich.stderr shouldNotContain "warning"
            runKirc("verify", "--plain", "--json", image).status shouldBe 2
        }
    }

    @Test
    fun `a pinned identity verifies quietly and a wrong one exits 1`() {
        served(SigstoreFixture.CHAINGUARD) { image ->
            val pinned = runKirc(
                "verify",
                "--insecure",
                "--plain",
                "--certificate-identity",
                CHAINGUARD_IDENTITY,
                "--certificate-oidc-issuer",
                GITHUB_ISSUER,
                image,
            )
            pinned.status shouldBe 0
            pinned.out shouldStartWith "verified-identity: "
            pinned.stderr shouldNotContain "warning"

            val regex = runKirc(
                "verify",
                "--insecure",
                "--certificate-identity-regexp",
                "^https://github.com/chainguard-images/",
                "--certificate-oidc-issuer-regexp",
                "githubusercontent",
                image,
            )
            regex.status shouldBe 0

            val wrong = runKirc(
                "verify",
                "--insecure",
                "--plain",
                "--certificate-identity",
                "someone@example.com",
                "--certificate-oidc-issuer",
                GITHUB_ISSUER,
                image,
            )
            wrong.status shouldBe 1
            wrong.out shouldStartWith "signed-unverified: "
            val wrongRich = runKirc(
                "verify",
                "--insecure",
                "--certificate-identity",
                "someone@example.com",
                "--certificate-oidc-issuer",
                GITHUB_ISSUER,
                image,
            )
            wrongRich.status shouldBe 1
            wrongRich.out shouldContain "✘ Not verified"
            wrongRich.out shouldContain "Problem"
        }
    }

    @Test
    fun `a key verifies a key-based signature without a transparency log entry`(@TempDir dir: Path) {
        val key = cosignPublicKey(dir)
        served(SigstoreFixture.COSIGN_KEY) { image ->
            val run = runKirc("verify", "--insecure", "--key", key.toString(), "--insecure-ignore-tlog", "--json", image)

            run.status shouldBe 0
            val json = Json.parseToJsonElement(run.out).jsonObject
            json.getValue("status").jsonPrimitive.content shouldBe "verified-identity"
            json.getValue("identityPinned").jsonPrimitive.content shouldBe "true"

            runKirc("verify", "--insecure", "--key", key.toString(), image).status shouldBe 1
        }
    }

    @Test
    fun `an unsigned image exits 1, a tag verifies the index digest and a platform its manifest`() {
        MiniRegistry().use { registry ->
            val amd64 = registry.image(Platform("linux", "amd64"), "app")
            val arm64 = registry.image(Platform("linux", "arm64"), "app")
            val index = ImageIndex(MediaTypes.OCI_INDEX, listOf(amd64, arm64)).encode()
            registry.putManifest("app", "1", MediaTypes.OCI_INDEX, index)
            val image = "${registry.authority}/app:1"

            val tag = runKirc("verify", "--insecure", "--json", image)
            tag.status shouldBe 1
            // the JSON report says it: pretty-printed like the other commands, and no empty error object on stderr
            tag.out shouldContain "\n    \"status\": \"unsigned\""
            tag.stderr shouldNotContain "cli_error"
            val report = Json.parseToJsonElement(tag.out).jsonObject
            report.getValue("status").jsonPrimitive.content shouldBe "unsigned"
            report.getValue("image").jsonPrimitive.content shouldBe "${registry.authority}/app@${Digest.of(index)}"
            report.getValue("reference").jsonPrimitive.content shouldBe "${registry.authority}/app:1"

            val platform = runKirc("verify", "--insecure", "--plain", "--platform", "linux/arm64", image)
            platform.status shouldBe 1
            platform.out shouldContain "unsigned: no signatures found for ${registry.authority}/app@${arm64.digest}"
            val rich = runKirc("verify", "--insecure", image).out
            rich shouldContain "○ Not signed"
            rich shouldContain "Image         ${registry.authority}/app:1"
            rich shouldContain "Digest        ${Digest.of(index).toString().take(40)}"
        }
    }

    @Test
    fun `only registry images can be verified`() {
        val run = runKirc("verify", "oci:${writeAlpineLayout(dir.resolve("layout"))}")

        run.status shouldBe 2
        run.stderr shouldContain "verify needs a registry image"
    }

    @Test
    fun `contradicting or unreadable criteria are usage errors`() {
        val key = dir.resolve("key.pem").also { Files.writeString(it, "not a key") }
        val root = dir.resolve("root.json").also { Files.writeString(it, "{}") }

        runKirc("verify", "--certificate-identity", "x", "localhost:1/app:1").stderr shouldContain "needs both an identity and an issuer"
        runKirc("verify", "--key", key.toString(), "localhost:1/app:1").stderr shouldContain "cannot read the public key"
        runKirc("verify", "--key", dir.resolve("missing.pem").toString(), "localhost:1/app:1").stderr shouldContain "key file not found"
        runKirc("verify", "--trusted-root", root.toString(), "localhost:1/app:1").stderr shouldContain "cannot read the trusted root"
        runKirc("verify", "--trusted-root", dir.resolve("none.json").toString(), "localhost:1/app:1").stderr shouldContain
            "trusted root file not found"
        val regex = runKirc("verify", "--certificate-identity-regexp", "(", "--certificate-oidc-issuer", "i", "localhost:1/app:1")
        regex.status shouldBe 2
        regex.stderr shouldContain "invalid regular expression"
    }

    @Test
    fun `the policy follows the options`(@TempDir dir: Path) {
        val key = cosignPublicKey(dir)

        verificationPolicy(VerifyRequest("x")).isPinned.shouldBeFalse()
        verificationPolicy(VerifyRequest("x", keyFile = key)).isPinned.shouldBeTrue()
        verificationPolicy(VerifyRequest("x", ignoreTransparencyLog = true)).requireTransparencyLog.shouldBeFalse()
        shouldThrow<InvalidRequestException> {
            verificationPolicy(VerifyRequest("x", keyFile = key, identity = "a", issuer = "b"))
        }.message shouldContain "cannot be combined"
        trustedRoot(null) shouldBe trustedRoot(null)
        // an empty regex would match every signer: it pins nothing, so an issuer alone is incomplete
        shouldThrow<InvalidRequestException> {
            verificationPolicy(VerifyRequest("x", identityRegexp = "", issuer = "https://token.actions.githubusercontent.com"))
        }.message shouldContain "both"
        verificationPolicy(VerifyRequest("x", identityRegexp = "", issuerRegexp = "")).isPinned.shouldBeFalse()
    }

    /** The fixture's cosign public key as a file (a native image has resources, but no resource files). */
    private fun cosignPublicKey(dir: Path): Path =
        Files.write(dir.resolve("cosign.pub"), SigstoreFixture.COSIGN_KEY.text("cosign.pub").encodeToByteArray())
}
