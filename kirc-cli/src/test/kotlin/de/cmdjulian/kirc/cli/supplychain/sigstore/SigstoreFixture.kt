package de.cmdjulian.kirc.cli.supplychain.sigstore

import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.cli.MiniRegistry
import de.cmdjulian.kirc.cli.service.registryClient
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.RepositoryRef
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * Real signatures and attestations, byte-exact as the registries serve them (`src/test/resources/sigstore/<name>`):
 * `manifests/<tag>.json` (cosign's `sha256-<hex>.sig`/`.att` tags, the referrers tag `sha256-<hex>`) or
 * `manifests/<hex>.json` (a manifest by digest), and `blobs/<hex>`. Fetched 2026-12-16 with crane:
 *
 * - [CHAINGUARD]: `cgr.dev/chainguard/static@sha256:9616…4b80`, keyless (GitHub Actions, chainguard-images/images
 *   release workflow), cosign tags: one signature (hashedrekord) and three attestations (dsse: SLSA provenance, apko
 *   configuration, SPDX), each with a Rekor v1 SET.
 * - [CHAINGUARD_BUNDLES]: the Sigstore bundle v0.3 referrers of the same `cgr.dev/chainguard/static` digest, fetched
 *   2026-12-17 (the referrers API response is stored as the referrers tag `sha256-<hex>`): a DSSE statement of predicate
 *   type `https://sigstore.dev/cosign/sign/v1` and three attestations (SLSA provenance, apko configuration, SPDX), each
 *   logged in Rekor v2 (`log2025-1.rekor.sigstore.dev`) as a `hashedrekord` 0.0.2 entry over the SHA-256 of the DSSE
 *   pre-authentication encoding, with an inclusion proof, a witnessed checkpoint and an RFC 3161 timestamp (no SET).
 *   [CHAINGUARD_WITH_BUNDLES] serves both.
 * - [GITHUB_MCP]: `ghcr.io/github/github-mcp-server@sha256:f8ee…8ca6`, keyless (GitHub Actions, docker-publish workflow
 *   at v2.3.0): a cosign `.sig` signature and a cosign 3 Sigstore bundle v0.3 referrer (DSSE statement of predicate type
 *   `https://sigstore.dev/cosign/sign/v1`, Rekor v1 entry with SET, inclusion proof and checkpoint, RFC 3161 timestamp
 *   of the Sigstore TSA), found through the referrers tag fallback.
 * - [COSIGN_KEY]: a copy of the chainguard/static linux/amd64 image in a throwaway local registry, signed and attested
 *   (`slsaprovenance1`) by cosign v2.4.1 with a generated ECDSA P-256 key (`cosign.pub`) and `--tlog-upload=false`.
 */
internal class SigstoreFixture(val name: String, val repository: String, val digest: Digest) {
    // a native image has no resource directories, so the files are named in index.txt and read one by one
    private val files: List<String> = text("index.txt").lines().filter { it.isNotBlank() }

    /** Manifests by tag or hex digest. */
    val manifests: MutableMap<String, ByteArray> = read("manifests/") { it.removeSuffix(".json") }

    /** Blobs by hex digest. */
    val blobs: MutableMap<String, ByteArray> = read("blobs/") { it }

    private fun read(prefix: String, key: (String) -> String): MutableMap<String, ByteArray> =
        files.filter { it.startsWith(prefix) }.associate { key(it.removePrefix(prefix)) to bytes(it) }.toMutableMap()

    private fun bytes(file: String): ByteArray =
        checkNotNull(SigstoreFixture::class.java.getResourceAsStream("/sigstore/$name/$file")) { "missing fixture $name/$file" }
            .use { it.readAllBytes() }

    /** The file [file] of the fixture directory as text. */
    fun text(file: String): String = bytes(file).decodeToString()

    /** The tag of cosign's signatures (`.sig`) or attestations (`.att`). */
    fun cosignTag(suffix: String): String = "sha256-${digest.hex}$suffix"

    /** The manifest of [reference] parsed. */
    fun manifest(reference: String): ImageManifest = ImageManifest.parse(manifests.getValue(reference))

    /** The JSON of manifest [reference]. */
    fun manifestJson(reference: String): JsonObject = Json.parseToJsonElement(manifests.getValue(reference).decodeToString()).jsonObject

    /** Replaces the annotation [key] of layer [layer] of manifest [reference] by [value]. */
    fun setLayerAnnotation(reference: String, layer: Int, key: String, value: String) {
        val manifest = manifest(reference)
        val layers = manifest.layers.toMutableList()
        layers[layer] = layers[layer].copy(annotations = layers[layer].annotations + (key to value))
        manifests[reference] = manifest.copy(layers = layers).encode()
    }

    /** Replaces the blob of layer [layer] of manifest [reference] by [content] (the manifest then points to it). */
    fun replaceLayerBlob(reference: String, layer: Int, content: ByteArray) {
        val manifest = manifest(reference)
        val layers = manifest.layers.toMutableList()
        val digest = Digest.of(content)
        layers[layer] = layers[layer].copy(digest = digest, size = content.size.toLong())
        blobs[digest.hex] = content
        manifests[reference] = manifest.copy(layers = layers).encode()
    }

    /** The blob of layer [layer] of manifest [reference]. */
    fun layerBlob(reference: String, layer: Int): ByteArray = blobs.getValue(manifest(reference).layers[layer].digest.hex)

    /** The layer descriptor [layer] of manifest [reference]. */
    fun layer(reference: String, layer: Int): Descriptor = manifest(reference).layers[layer]

    /** Stores the fixture in [registry] through [client] and returns its repository there. */
    fun serve(registry: MiniRegistry, client: RegistryClient): RepositoryRef {
        val repository = RepositoryRef.parse("${registry.authority}/$repository")
        blobs.values.forEach { client.pushBlob(repository, BlobSource.of(it)) }
        manifests.forEach { (reference, bytes) ->
            val mediaType = (Json.parseToJsonElement(bytes.decodeToString()).jsonObject["mediaType"] as JsonPrimitive).content
            val tag = if (reference.length == HEX_LENGTH &&
                reference.all { it in '0'..'9' || it in 'a'..'f' }
            ) {
                "sha256:$reference"
            } else {
                reference
            }
            registry.putManifest(this.repository, tag, mediaType, bytes)
        }
        return repository
    }

    companion object {
        private const val HEX_LENGTH = 64

        const val GITHUB_ISSUER: String = "https://token.actions.githubusercontent.com"

        val CHAINGUARD: SigstoreFixture get() = SigstoreFixture(
            "chainguard-static",
            "chainguard/static",
            Digest.parse("sha256:9616212efb30553fb3426d2ce6dc82ff0c0199b209052683a76401331b654b80"),
        )
        val CHAINGUARD_BUNDLES: SigstoreFixture get() = SigstoreFixture(
            "chainguard-static-bundles",
            "chainguard/static",
            Digest.parse("sha256:9616212efb30553fb3426d2ce6dc82ff0c0199b209052683a76401331b654b80"),
        )

        /** [CHAINGUARD]'s cosign tags and [CHAINGUARD_BUNDLES]' referrers together. */
        val CHAINGUARD_WITH_BUNDLES: SigstoreFixture get() = CHAINGUARD.also { fixture ->
            val bundles = CHAINGUARD_BUNDLES
            fixture.manifests += bundles.manifests
            fixture.blobs += bundles.blobs
        }

        const val CHAINGUARD_IDENTITY: String = "https://github.com/chainguard-images/images/.github/workflows/release.yaml@refs/heads/main"

        val GITHUB_MCP: SigstoreFixture get() = SigstoreFixture(
            "github-mcp-server",
            "github/github-mcp-server",
            Digest.parse("sha256:f8ee4dedc7d5c8cb32854ab91cc92a31c55a8a5510708cf8742e9f9427588ca6"),
        )
        const val GITHUB_MCP_IDENTITY: String =
            "https://github.com/github/github-mcp-server/.github/workflows/docker-publish.yml@refs/tags/v2.3.0"

        val COSIGN_KEY: SigstoreFixture get() = SigstoreFixture(
            "cosign-key",
            "demo",
            Digest.parse("sha256:61f512761cd07bf508307609981979bfa7888e3b767166a9f6f5e7f1e609b3e0"),
        )

        /** A client for [MiniRegistry] (loopback, plain HTTP, anonymous). */
        fun client(): RegistryClient = registryClient(CredentialProvider.anonymous(), false, emptyList()).blocking

        /** Runs [block] with [fixture] served by a fresh registry. */
        fun <T> withServed(fixture: SigstoreFixture, block: (RegistryClient, RepositoryRef) -> T): T = MiniRegistry().use { registry ->
            client().use { client -> block(client, fixture.serve(registry, client)) }
        }
    }
}

/** The signatures, then the attestations of the report. */
internal val VerifyReport.entries: List<SignatureReport> get() = signatures + attestations
