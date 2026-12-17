package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.cli.MiniRegistry
import de.cmdjulian.kirc.cli.supplychain.sbom.parseSbom
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.io.InputStream
import java.util.Base64

/** Attestations attached with cosign (`.att` tags) are found and only used when they verify. */
@Timeout(120)
class AttestationDiscoveryTest {
    /**
     * The image [digest] of a registry, without reading its manifest (the fixtures hold the signatures only). With
     * [platform], [digest] is an (empty) index and [platform] the manifest selected from it.
     */
    private fun registryImage(client: RegistryClient, reference: ImageReference, digest: Digest, platform: Digest? = null): OpenedImage {
        val config = ImageConfig(architecture = "amd64", os = "linux")
        val root = Descriptor(if (platform == null) MediaTypes.OCI_MANIFEST else MediaTypes.OCI_INDEX, digest, 1)
        val descriptor = if (platform == null) root else Descriptor(MediaTypes.OCI_MANIFEST, platform, 1)
        val content = object : ImageContent {
            override val source: ImageSource = object : ImageSource {
                override fun root(): Descriptor = root

                override fun manifest(descriptor: Descriptor): ByteArray = if (platform != null && descriptor == root) {
                    ImageIndex(MediaTypes.OCI_INDEX, emptyList()).encode()
                } else {
                    throw IOException("no manifest")
                }

                override fun blob(descriptor: Descriptor): BlobSource = throw IOException("no blob")
            }

            override fun openBlob(descriptor: Descriptor): InputStream = throw IOException("no blob")

            override fun close() = Unit
        }
        val manifest = ImageManifest(MediaTypes.OCI_MANIFEST, Descriptor(MediaTypes.OCI_CONFIG, digest, 2), emptyList())
        return OpenedImage(reference.toString(), root, descriptor, manifest, config, RegistryImage(client, reference), content)
    }

    private fun <T> withChainguard(
        platform: Digest? = null,
        fixture: SigstoreFixture = SigstoreFixture.CHAINGUARD,
        block: (OpenedImage) -> T,
    ): T = MiniRegistry().use { registry ->
        SigstoreFixture.client().use { client ->
            val repository = fixture.serve(registry, client)
            block(registryImage(client, repository.withDigest(fixture.digest), fixture.digest, platform))
        }
    }

    @Test
    fun `a verified cosign SPDX attestation is found as the image's SBOM`() {
        val found = withChainguard { image -> findAttestations(image, AttestationKind.SBOM, ArrayList()).toList() }

        val sbom = found.single()
        sbom.origin shouldBe AttestationOrigin.COSIGN
        sbom.predicateType shouldBe "https://spdx.dev/Document"
        sbom.description shouldStartWith "cosign attestation sha256:"
        sbom.description shouldContain "(https://spdx.dev/Document) signed by https://github.com/chainguard-images/images"
        // the index's SBOM: it lists the platform images, no packages
        parseSbom(unwrapBundle(sbom.document), sbom.description).format shouldBe "spdx-2.3"
    }

    @Test
    fun `an index's SBOM is not taken for one of its platforms, its provenance is`() {
        val platform = Digest.parse("sha256:" + "ab".repeat(32))

        withChainguard(platform) { image ->
            image.index.shouldNotBeNull()
            findAttestations(image, AttestationKind.SBOM, ArrayList()).toList().shouldBeEmpty()
            findAttestations(image, AttestationKind.PROVENANCE, ArrayList()).toList() shouldHaveSize 1
        }
    }

    @Test
    fun `the SLSA provenance of a verified cosign attestation is summarized`() {
        val summary = withChainguard { provenanceOf(it) }

        summary.origin shouldBe "cosign-attestation"
        summary.predicateType shouldBe "https://slsa.dev/provenance/v1"
        summary.builderId shouldBe "https://github.com/chainguard-dev/terraform-provider-apko"
        summary.buildType shouldBe "https://apko.dev/slsa-build-type@v1"
        summary.invocationId shouldBe "cgr.dev/chainguard/static@sha256:${SigstoreFixture.CHAINGUARD.digest.hex}"
        summary.materials.shouldBeEmpty()
    }

    @Test
    fun `a cosign attestation that does not verify is only the last resort, flagged`() {
        val fixture = SigstoreFixture.CHAINGUARD
        forge(fixture, fixture.cosignTag(".att"), "spdx.dev/Document")

        withChainguard(fixture = fixture) { image ->
            val notes = ArrayList<String>()
            val sbom = findAttestations(image, AttestationKind.SBOM, notes).toList().single()

            sbom.verification shouldBe AttestationVerification.UNVERIFIED
            sbom.description shouldContain "NOT verified"
            sbom.problem shouldBe "signature does not verify with the certificate's key"
            sbom.warning shouldBe "the signature of this attestation does not verify " +
                "(signature does not verify with the certificate's key): its content is not vouched for"
            notes.single() shouldContain "of ${fixture.digest} does not verify: signature does not verify with the certificate's key"
        }
    }

    @Test
    fun `the provenance comes from the verified cosign attestation, not from a bundle referrer that does not verify`() {
        val fixture = SigstoreFixture.CHAINGUARD_WITH_BUNDLES
        val bundle = forgeBundle(fixture, "f1965f0a4cfdd58564bda8f36b4b6b9df5e8d6367d9c497c7d78397131213dbf")

        val summary = withChainguard(fixture = fixture) { provenanceOf(it) }

        summary.origin shouldBe "cosign-attestation"
        summary.verification shouldBe "verified"
        summary.warning.shouldBeNull()
        summary.source shouldContain fixture.manifest(fixture.cosignTag(".att")).layers.first().digest.toString().take(7)
        summary.source shouldNotContain "sha256:$bundle"
        // the verified attestation is taken first: the forged bundle is not even read
        summary.notes.shouldBeEmpty()
    }

    @Test
    fun `a forged bundle referrer is used only flagged as not verified`() {
        val fixture = SigstoreFixture.CHAINGUARD_BUNDLES
        val bundle = forgeBundle(fixture, "f1965f0a4cfdd58564bda8f36b4b6b9df5e8d6367d9c497c7d78397131213dbf")

        val summary = withChainguard(fixture = fixture) { provenanceOf(it) }

        summary.verification shouldBe "unverified"
        summary.source shouldContain "sha256:$bundle"
        summary.warning!! shouldContain "signature does not verify with the certificate's key"
        summary.notes.single() shouldContain "cosign attestation sha256:$bundle (https://slsa.dev/provenance/v1)"
    }

    @Test
    fun `the provenance of a verified Rekor v2 bundle referrer is used`() {
        val summary = withChainguard(fixture = SigstoreFixture.CHAINGUARD_BUNDLES) { provenanceOf(it) }

        summary.origin shouldBe "cosign-attestation"
        summary.verification shouldBe "verified"
        summary.source shouldContain "sha256:f1965f0a4cfdd58564bda8f36b4b6b9df5e8d6367d9c497c7d78397131213dbf"
        summary.builderId shouldBe "https://github.com/chainguard-dev/terraform-provider-apko"
        summary.notes.shouldBeEmpty()
    }

    @Test
    fun `a provenance whose signature does not verify is used only with a warning`() {
        val fixture = SigstoreFixture.CHAINGUARD
        forge(fixture, fixture.cosignTag(".att"), "slsa.dev/provenance/v1")

        val summary = withChainguard(fixture = fixture) { provenanceOf(it) }

        summary.verification shouldBe "unverified"
        summary.source shouldContain "NOT verified"
        summary.warning!! shouldStartWith "the signature of this attestation does not verify"
        summary.builderId shouldBe "https://github.com/chainguard-dev/terraform-provider-apko"
    }

    /** Replaces the statement of the [tag] layer of [predicate] by another one under the original signature. */
    private fun forge(fixture: SigstoreFixture, tag: String, predicate: String) {
        val layer =
            fixture.manifest(tag).layers.indices.first { i ->
                "\"predicateType\":\"https://$predicate" in payloadOf(fixture.layerBlob(tag, i))
            }
        val envelope = Json.parseToJsonElement(fixture.layerBlob(tag, layer).decodeToString()).jsonObject
        fixture.replaceLayerBlob(tag, layer, Json.encodeToString(JsonObject.serializer(), forgedEnvelope(envelope)).encodeToByteArray())
    }

    /**
     * Replaces the statement of the bundle referrer [digest] by another one under the original signature, and the
     * referrer in the referrers tag by the new manifest; returns the new manifest's hex digest.
     */
    private fun forgeBundle(fixture: SigstoreFixture, digest: String): String {
        val bundle = Json.parseToJsonElement(fixture.layerBlob(digest, 0).decodeToString()).jsonObject
        val forged = JsonObject(bundle + ("dsseEnvelope" to forgedEnvelope(bundle.getValue("dsseEnvelope").jsonObject)))
        fixture.replaceLayerBlob(digest, 0, Json.encodeToString(JsonObject.serializer(), forged).encodeToByteArray())
        val manifest = fixture.manifests.remove(digest)!!
        val replaced = Digest.of(manifest)
        fixture.manifests[replaced.hex] = manifest
        val tag = "sha256-${fixture.digest.hex}"
        val index = fixture.manifestJson(tag)
        val referrers = index.getValue("manifests").jsonArray.map { entry ->
            val descriptor = entry.jsonObject
            if (descriptor.getValue("digest").jsonPrimitive.content != "sha256:$digest") {
                descriptor
            } else {
                JsonObject(
                    descriptor + ("digest" to JsonPrimitive(replaced.toString())) + ("size" to JsonPrimitive(manifest.size)),
                )
            }
        }
        fixture.manifests[tag] = JsonObject(index + ("manifests" to JsonArray(referrers))).toString().encodeToByteArray()
        return replaced.hex
    }

    /** [envelope] with another statement type: the signature no longer matches. */
    private fun forgedEnvelope(envelope: JsonObject): JsonObject {
        val payload = Base64.getDecoder().decode(envelope.getValue("payload").jsonPrimitive.content).decodeToString()
        val forged = payload.replaceFirst("\"https://", "\"https://x.")
        check(forged != payload)
        return JsonObject(envelope + ("payload" to JsonPrimitive(Base64.getEncoder().encodeToString(forged.encodeToByteArray()))))
    }

    private fun payloadOf(envelope: ByteArray): String {
        val payload = Json.parseToJsonElement(envelope.decodeToString()).jsonObject.getValue("payload").jsonPrimitive.content
        return Base64.getDecoder().decode(payload).decodeToString()
    }

    @Test
    fun `statements are unwrapped from DSSE envelopes and Sigstore bundles`() {
        val statement = """{"_type":"https://in-toto.io/Statement/v1","predicateType":"https://slsa.dev/provenance/v1","predicate":{}}"""
        val payload = Base64.getEncoder().encodeToString(statement.encodeToByteArray())
        val envelope =
            Json.parseToJsonElement("""{"payloadType":"application/vnd.in-toto+json","payload":"$payload","signatures":[]}""").jsonObject
        val bundle =
            Json.parseToJsonElement("""{"mediaType":"application/vnd.dev.sigstore.bundle.v0.3+json","dsseEnvelope":$envelope}""").jsonObject

        statementOf(envelope)?.string("predicateType") shouldBe "https://slsa.dev/provenance/v1"
        statementOf(bundle)?.string("predicateType") shouldBe "https://slsa.dev/provenance/v1"
        unwrapBundle(bundle) shouldBe envelope
        statementOf(Json.parseToJsonElement("""{"payloadType":"x","payload":"!!"}""").jsonObject).shouldBeNull()
        statementOf(Json.parseToJsonElement("""{"payloadType":"x","payload":"e30K"}""").jsonObject).shouldBeNull()
        statementOf(Json.parseToJsonElement("""{"spdxVersion":"SPDX-2.3"}""").jsonObject).shouldBeNull()
    }

    @Test
    fun `attestation kinds match predicate types, media types and artifact types`() {
        AttestationKind.SBOM.matches("https://spdx.dev/Document", null, null) shouldBe true
        AttestationKind.SBOM.matches(null, null, "application/vnd.cyclonedx+json") shouldBe true
        AttestationKind.SBOM.matches("https://slsa.dev/provenance/v1", null, null) shouldBe false
        AttestationKind.PROVENANCE.matches("https://slsa.dev/provenance/v0.2", null, null) shouldBe true
        AttestationKind.PROVENANCE.matches(null, "application/vnd.in-toto+json", "application/vnd.example.provenance") shouldBe true
        AttestationKind.PROVENANCE.matches(null, MediaTypes.IN_TOTO, null) shouldBe false
    }
}
