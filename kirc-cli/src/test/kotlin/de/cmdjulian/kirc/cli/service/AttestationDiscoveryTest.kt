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
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

    private fun <T> withChainguard(platform: Digest? = null, block: (OpenedImage) -> T): T {
        val fixture = SigstoreFixture.CHAINGUARD
        return MiniRegistry().use { registry ->
            SigstoreFixture.client().use { client ->
                val repository = fixture.serve(registry, client)
                block(registryImage(client, repository.withDigest(fixture.digest), fixture.digest, platform))
            }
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
    fun `cosign attestations that do not verify are ignored and noted`() {
        val fixture = SigstoreFixture.CHAINGUARD
        val tag = fixture.cosignTag(".att")
        val layer = fixture.manifest(tag).layers.indices.first { i -> "spdx.dev" in payloadOf(fixture.layerBlob(tag, i)) }
        // another statement under the original signature: the DSSE signature no longer matches
        val envelope = Json.parseToJsonElement(fixture.layerBlob(tag, layer).decodeToString()).jsonObject
        val forgedPayload = payloadOf(fixture.layerBlob(tag, layer)).replace("spdx.dev/Document", "spdx.dev/Document ").encodeToByteArray()
        val forged = JsonObject(envelope + ("payload" to JsonPrimitive(Base64.getEncoder().encodeToString(forgedPayload))))
        fixture.replaceLayerBlob(tag, layer, Json.encodeToString(JsonObject.serializer(), forged).encodeToByteArray())

        MiniRegistry().use { registry ->
            SigstoreFixture.client().use { client ->
                val repository = fixture.serve(registry, client)
                val notes = ArrayList<String>()
                val image = registryImage(client, repository.withDigest(fixture.digest), fixture.digest)

                findAttestations(image, AttestationKind.SBOM, notes).toList().shouldBeEmpty()
                notes.single() shouldContain "SBOM cosign attestations of ${fixture.digest} do not verify and were ignored"
            }
        }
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
