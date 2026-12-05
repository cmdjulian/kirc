package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.InvalidManifestException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.inspectors.forAll
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeSingleton
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBePositive
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContain
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldContainKeys
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.Arguments.arguments
import org.junit.jupiter.params.provider.MethodSource

class ManifestTest {
    @ParameterizedTest(name = "{0}")
    @MethodSource("fixtures")
    fun `fixture digest, byte identity and kind`(file: String, digest: String, mediaType: String, index: Boolean) {
        val bytes = Fixtures.bytes(file)

        val response = ManifestResponse(bytes, null)

        response.digest shouldBe Digest.parse(digest)
        response.bytes() shouldBe bytes
        Digest.of(response.bytes()) shouldBe Digest.parse(digest)
        response.mediaType shouldBe mediaType
        response.isIndex shouldBe index
        response.parsed.schemaVersion shouldBe 2
        // parsing must not touch the bytes
        response.bytes() shouldBe bytes
        response.size shouldBe bytes.size
    }

    @Test
    fun `docker manifest list`() {
        val index = ManifestResponse(Fixtures.bytes("docker-manifest-list.json"), MediaTypes.DOCKER_MANIFEST_LIST).parsed

        index.shouldBeInstanceOf<ImageIndex>()
        index.mediaType shouldBe MediaTypes.DOCKER_MANIFEST_LIST
        index.manifests shouldHaveSize 7
        index.manifests.map { it.platform!!.format() }.shouldContainExactly(
            "linux/amd64",
            "linux/arm/v6",
            "linux/arm/v7",
            "linux/arm64/v8",
            "linux/386",
            "linux/ppc64le",
            "linux/s390x",
        )
        index.manifests[2] shouldBe Descriptor(
            mediaType = MediaTypes.DOCKER_MANIFEST,
            digest = Digest.parse("sha256:b59695fbd1b1a31fe1a39a771b38f2637fa19090bb97e9eb8e80d53292ea55d1"),
            size = 528,
            platform = Platform("linux", "arm", "v7"),
        )
        val selected = PlatformMatcher.only(Platform.parse("linux/arm64")).select(index.manifests.map { it.platform!! })
        selected shouldBe Platform("linux", "arm64", "v8")
    }

    @Test
    fun `docker v2 manifest`() {
        (val mediaType, val config, val layers, val subject, val annotations) =
            ImageManifest.parse(Fixtures.bytes("docker-manifest-v2-arm-v7.json"))

        mediaType shouldBe MediaTypes.DOCKER_MANIFEST
        config.mediaType shouldBe MediaTypes.DOCKER_CONFIG
        config.size shouldBe 1470
        layers.shouldBeSingleton { (val layerMediaType = mediaType, val size, val digest) ->
            layerMediaType shouldBe MediaTypes.DOCKER_LAYER_GZIP
            size shouldBe 2380640
            digest.hex shouldBe "d4d55e6ae67585b13795ba30b1b1c82afca9cc792b88def51e9e36c1da542443"
        }
        subject.shouldBeNull()
        annotations.shouldBeEmpty()
    }

    @Test
    fun `oci index with buildkit attestations`() {
        val index = ImageIndex.parse(Fixtures.bytes("oci-index-attestations.json"))

        index.manifests shouldHaveSize 16
        val attestations = index.manifests.filter { it.isAttestation }
        attestations.shouldHaveSize(8).forAll { (val platform, val annotations) ->
            platform shouldBe Platform("unknown", "unknown")
            annotations shouldContainKey Annotations.DOCKER_REFERENCE_DIGEST
        }
        attestations.first().annotations[Annotations.DOCKER_REFERENCE_DIGEST] shouldBe
            "sha256:c64c687cbea9300178b30c95835354e34c4e4febc4badfe27102879de0483b5e"
        val images = index.manifests.filterNot { it.isAttestation }
        images.first().annotations["org.opencontainers.image.source"] shouldBe
            "https://github.com/alpinelinux/docker-alpine.git#0db70ae354ee747109ce0b9a0cfbcd3c907bc822:x86_64"
        val selected = PlatformMatcher.only(Platform.parse("linux/amd64")).select(index.manifests.map { it.platform!! })
        selected shouldBe Platform("linux", "amd64")
        PlatformMatcher.only(Platform.parse("linux/arm/v7")).select(index.manifests.map { it.platform!! }) shouldBe
            Platform("linux", "arm", "v7")
    }

    @Test
    fun `oci manifest and attestation manifest`() {
        (val mediaType, val config, val layers, val annotations) = ImageManifest.parse(Fixtures.bytes("oci-manifest.json"))
        mediaType shouldBe MediaTypes.OCI_MANIFEST
        config.mediaType shouldBe MediaTypes.OCI_CONFIG
        layers.single().mediaType shouldBe MediaTypes.OCI_LAYER_TAR_GZIP
        annotations.shouldContain("org.opencontainers.image.version", "3.20.10")

        val attestation = ImageManifest.parse(Fixtures.bytes("oci-attestation-manifest.json"))
        attestation.layers.shouldHaveSize(2).forAll { it.mediaType shouldBe MediaTypes.IN_TOTO }
        attestation.layers[0].annotations.shouldContain("in-toto.io/predicate-type", "https://spdx.dev/Document")
    }

    @Test
    fun `windows foreign layers`() {
        val list = ImageIndex.parse(Fixtures.bytes("windows-manifest-list.json"))
        list.manifests.map { it.platform }.shouldContainExactly(
            Platform("windows", "amd64", osVersion = "10.0.17763.1040"),
            Platform("windows", "arm", osVersion = "10.0.17763.1040"),
        )
        val host = Platform("windows", "amd64", osVersion = "10.0.17763.5000")
        PlatformMatcher.host(host).select(list.manifests.map { it.platform!! }) shouldBe
            Platform("windows", "amd64", osVersion = "10.0.17763.1040")
        val newer = Platform("windows", "amd64", osVersion = "10.0.20348.1")
        PlatformMatcher.only(newer).select(list.manifests.map { it.platform!! }).shouldBeNull()

        val manifest = ImageManifest.parse(Fixtures.bytes("windows-manifest-foreign-layers.json"))
        (val mediaType, val size, val urls) = manifest.layers.single()
        mediaType shouldBe MediaTypes.DOCKER_FOREIGN_LAYER_GZIP
        MediaTypes.isNonDistributable(mediaType).shouldBeTrue()
        size shouldBe 101145811
        urls.shouldContainExactly(
            "https://mcr.microsoft.com/v2/windows/nanoserver/blobs/sha256:a35da61c356213336e646756218539950461ff2bf096badf307a23add6e70053",
        )
    }

    @Test
    fun `cosign signature manifest`() {
        (val layers, val artifactType) = ImageManifest.parse(Fixtures.bytes("cosign-signature-manifest.json"))

        (val mediaType, val annotations) = layers.single()
        mediaType shouldBe "application/vnd.dev.cosign.simplesigning.v1+json"
        annotations.shouldContainKeys("dev.cosignproject.cosign/signature", "dev.sigstore.cosign/bundle")
        artifactType.shouldBeNull()
    }

    @Test
    fun `referrer artifacts with subject, artifact type and empty config`() {
        (val bundleType = artifactType, val config, val bundleSubject = subject) =
            ImageManifest.parse(Fixtures.bytes("cosign-bundle-referrer.json"))
        bundleType shouldBe "application/vnd.dev.sigstore.bundle.v0.3+json"
        config shouldBe Descriptor.EMPTY
        config.decodeData() shouldBe "{}".encodeToByteArray()
        Digest.of(config.decodeData()!!) shouldBe Descriptor.EMPTY.digest
        bundleSubject shouldBe Descriptor(
            MediaTypes.OCI_MANIFEST,
            Digest.parse("sha256:c64c687cbea9300178b30c95835354e34c4e4febc4badfe27102879de0483b5e"),
            1023,
        )

        (val sbomType = artifactType, val sbomSubject = subject) = ImageManifest.parse(Fixtures.bytes("sbom-referrer.json"))
        sbomType shouldBe "application/spdx+json"
        sbomSubject!!.digest shouldBe bundleSubject!!.digest

        val referrers = ImageIndex.parse(Fixtures.bytes("oci-referrers-index.json"))
        referrers.manifests.map { it.artifactType }.shouldContainExactly(
            "application/vnd.dev.sigstore.bundle.v0.3+json",
            "application/spdx+json",
        )
        referrers.manifests[0].digest shouldBe Digest.of(Fixtures.bytes("cosign-bundle-referrer.json"))
        referrers.manifests[1].size shouldBe Fixtures.bytes("sbom-referrer.json").size.toLong()
    }

    @Test
    fun `content type wins over body and structure`() {
        val bytes = Fixtures.bytes("oci-manifest.json")

        ManifestResponse(bytes, "${MediaTypes.OCI_MANIFEST}; charset=utf-8").mediaType shouldBe MediaTypes.OCI_MANIFEST
        ManifestResponse(bytes, "application/json").mediaType shouldBe MediaTypes.OCI_MANIFEST
        ManifestResponse(bytes, MediaTypes.DOCKER_MANIFEST).mediaType shouldBe MediaTypes.DOCKER_MANIFEST
        ManifestResponse(bytes, MediaTypes.DOCKER_MANIFEST).parsed.shouldBeInstanceOf<ImageManifest>()
    }

    @Test
    fun `sniffs the structure without media type`() {
        val index = """{"schemaVersion":2,"manifests":[{"mediaType":"${MediaTypes.OCI_MANIFEST}","digest":"$D","size":1}]}"""
        val manifest = """{"schemaVersion":2,"config":{"mediaType":"${MediaTypes.OCI_CONFIG}","digest":"$D","size":1},"layers":[]}"""

        val indexResponse = ManifestResponse(index.encodeToByteArray(), null)
        indexResponse.mediaType shouldBe MediaTypes.OCI_INDEX
        indexResponse.parsed.shouldBeInstanceOf<ImageIndex>()
        indexResponse.parsed.mediaType.shouldBeNull()

        val manifestResponse = ManifestResponse(manifest.encodeToByteArray(), "application/octet-stream")
        manifestResponse.mediaType shouldBe MediaTypes.OCI_MANIFEST
        manifestResponse.parsed.shouldBeInstanceOf<ImageManifest>()
    }

    @Test
    fun `unknown body media type falls back to the structure`() {
        val body = """{"schemaVersion":2,"mediaType":"application/vnd.example+json","manifests":[]}"""

        val response = ManifestResponse(body.encodeToByteArray(), null)

        response.mediaType shouldBe "application/vnd.example+json"
        response.parsed.shouldBeInstanceOf<ImageIndex>()
    }

    @Test
    fun `ignores unknown fields`() {
        val body = """
            {"schemaVersion":2,"mediaType":"${MediaTypes.OCI_MANIFEST}","futureField":{"nested":[1,2,3]},
             "config":{"mediaType":"${MediaTypes.OCI_CONFIG}","digest":"$D","size":7,"unknown":true},
             "layers":[{"mediaType":"${MediaTypes.OCI_LAYER_TAR_ZSTD}","digest":"$D","size":3,"x-extension":"y"}]}
        """.trimIndent().encodeToByteArray()

        val response = ManifestResponse(body, MediaTypes.OCI_MANIFEST)
        (val config, val layers) = response.parsed as ImageManifest

        config.size shouldBe 7
        layers.single().mediaType shouldBe MediaTypes.OCI_LAYER_TAR_ZSTD
        response.bytes() shouldBe body
        response.digest shouldBe Digest.of(body)
    }

    @Test
    fun `given digest is kept`() {
        val bytes = Fixtures.bytes("docker-manifest-v2.json")
        val digest = Digest.of(bytes, Digest.Algorithm.SHA512)

        val response = ManifestResponse(bytes, MediaTypes.DOCKER_MANIFEST, digest)

        response.digest shouldBe digest
        response.contentType shouldBe MediaTypes.DOCKER_MANIFEST
        response.text() shouldStartWith "{"
    }

    @Test
    fun `given digest is verified`() {
        val bytes = Fixtures.bytes("docker-manifest-v2.json")
        val wrong = Digest.of("other".encodeToByteArray())

        shouldThrow<DigestMismatchException> {
            ManifestResponse(bytes, MediaTypes.DOCKER_MANIFEST, wrong)
        }.actual shouldBe Digest.of(bytes)
        shouldThrow<DigestMismatchException> { ConfigResponse(Fixtures.bytes("oci-config.json"), wrong) }
        ConfigResponse(Fixtures.bytes("oci-config.json"), Digest.of(Fixtures.bytes("oci-config.json"))).size.shouldBePositive()
    }

    @Test
    fun `manifests and configs above the size limit are rejected`() {
        val tooLarge = ByteArray(ManifestResponse.MAX_SIZE + 1) { ' '.code.toByte() }
        val atLimit = ByteArray(ManifestResponse.MAX_SIZE) { ' '.code.toByte() }

        shouldThrow<InvalidManifestException> { ManifestResponse(tooLarge, null) }.message shouldContain "too large"
        shouldThrow<InvalidManifestException> { ManifestResponse(tooLarge, null, Digest.of(tooLarge)) }
        shouldThrow<InvalidManifestException> { ConfigResponse(tooLarge) }
        ManifestResponse(atLimit, null).size shouldBe ManifestResponse.MAX_SIZE
    }

    @Test
    fun `image manifest is never taken for an empty index`() {
        val manifest = Fixtures.bytes("oci-manifest.json")

        shouldThrow<InvalidManifestException> {
            ImageIndex.parse(manifest)
        }.message shouldContain "it is an image manifest"
        shouldThrow<InvalidManifestException> { ManifestResponse(manifest, MediaTypes.OCI_INDEX).parsed }
        shouldThrow<InvalidManifestException> { Manifest.parse(manifest, MediaTypes.DOCKER_MANIFEST_LIST) }
        // body mediaType contradicting the structure
        val lying = """{"schemaVersion":2,"mediaType":"${MediaTypes.OCI_INDEX}","config":{"mediaType":"x","digest":"$D","size":1}}"""
        shouldThrow<InvalidManifestException> { ManifestResponse(lying.encodeToByteArray(), null).parsed }
    }

    /**
     * What `docker push` of an image built with the containerd image store (the default of Docker 29) gives: an index
     * of the image and its attestation. Parsing it as an image manifest says what it is instead of "Field 'config' is
     * required", with or without a `mediaType` in the body.
     */
    @Test
    fun `an index is not parsed as an image manifest and the other way round`() {
        val index = Fixtures.bytes("oci-index-attestations.json")
        // as OCI allows it: no mediaType in the body (the manifests keep theirs)
        val withoutMediaType =
            JsonObject(Json.parseToJsonElement(index.decodeToString()).jsonObject - "mediaType").toString().encodeToByteArray()

        shouldThrow<InvalidManifestException> {
            ImageManifest.parse(index)
        }.message shouldBe "invalid image manifest: it is an image index (${MediaTypes.OCI_INDEX}), not an image manifest"
        shouldThrow<InvalidManifestException> {
            ImageManifest.parse(withoutMediaType)
        }.message shouldBe "invalid image manifest: it is an image index (no mediaType), not an image manifest"
        shouldThrow<InvalidManifestException> {
            ImageManifest.parse(Fixtures.bytes("docker-manifest-list.json"))
        }.message shouldContain "it is an image index (${MediaTypes.DOCKER_MANIFEST_LIST})"
        ImageIndex.parse(withoutMediaType).manifests shouldHaveSize 16
        Manifest.parse(withoutMediaType, null).shouldBeInstanceOf<ImageIndex>()

        shouldThrow<InvalidManifestException> {
            ImageIndex.parse(Fixtures.bytes("oci-attestation-manifest.json"))
        }.message shouldContain "it is an image manifest"
        // neither kind: the missing field is reported as before
        shouldThrow<InvalidManifestException> {
            ImageManifest.parse("{\"schemaVersion\":2}".encodeToByteArray())
        }.message shouldContain "config"
    }

    @Test
    fun `is index is answered from the media type`() {
        val index = Fixtures.bytes("oci-index-attestations.json")

        // header says index; the body is not decoded, so a broken entry does not matter
        ManifestResponse("""{"manifests":[{"broken":true}]}""".encodeToByteArray(), MediaTypes.OCI_INDEX).isIndex.shouldBeTrue()
        ManifestResponse(index, "application/octet-stream").isIndex.shouldBeTrue()
        ManifestResponse(Fixtures.bytes("oci-manifest.json"), null).isIndex.shouldBeFalse()
        Manifest.parse(index, null).shouldBeInstanceOf<ImageIndex>()
    }

    @Test
    fun `embedded data is decoded and verified`() {
        val empty = Descriptor.EMPTY

        empty.decodeData() shouldBe "{}".encodeToByteArray()
        empty.copy(data = null).decodeData().shouldBeNull()
        shouldThrow<InvalidManifestException> { empty.copy(data = "!!notbase64").decodeData() }
        // "{}\n": wrong size
        shouldThrow<DigestMismatchException> {
            empty.copy(data = "e30K").decodeData()
        }.message shouldContain "size mismatch"
        // "[]": right size, wrong digest
        shouldThrow<DigestMismatchException> { empty.copy(data = "W10=").decodeData() }
    }

    @Test
    fun `foreign and non-distributable layers`() {
        MediaTypes.isNonDistributable(MediaTypes.DOCKER_FOREIGN_LAYER_TAR).shouldBeTrue()
        MediaTypes.isNonDistributable(MediaTypes.DOCKER_FOREIGN_LAYER_GZIP).shouldBeTrue()
        MediaTypes.isNonDistributable(MediaTypes.OCI_LAYER_TAR_GZIP).shouldBeFalse()
    }

    @Test
    fun `bytes are defensively copied`() {
        val bytes = Fixtures.bytes("docker-manifest-v2.json")
        val response = ManifestResponse(bytes, null)

        bytes[0] = 'X'.code.toByte()
        response.bytes()[1] = 'Y'.code.toByte()

        Digest.of(response.bytes()) shouldBe response.digest
    }

    @Test
    fun `invalid and unsupported manifests`() {
        shouldThrow<InvalidManifestException> { ManifestResponse("not json".encodeToByteArray(), null).parsed }
        shouldThrow<InvalidManifestException> { ManifestResponse("[]".encodeToByteArray(), null).mediaType }
        shouldThrow<InvalidManifestException> {
            ManifestResponse("""{"schemaVersion":2}""".encodeToByteArray(), null).parsed
        }.message shouldContain "cannot determine"
        shouldThrow<InvalidManifestException> {
            ManifestResponse("""{"schemaVersion":1,"name":"x","fsLayers":[]}""".encodeToByteArray(), null).parsed
        }.message shouldContain "unsupported"
        shouldThrow<InvalidManifestException> {
            ManifestResponse("{}".encodeToByteArray(), MediaTypes.DOCKER_MANIFEST_V1_SIGNED).parsed
        }
        // config without digest
        shouldThrow<InvalidManifestException> {
            ImageManifest.parse("""{"schemaVersion":2,"config":{"mediaType":"x","size":1}}""".encodeToByteArray())
        }
        // invalid digest
        shouldThrow<InvalidManifestException> {
            ImageManifest.parse("""{"config":{"mediaType":"x","digest":"md5:abc","size":1}}""".encodeToByteArray())
        }
    }

    @Test
    fun `manifests built by kirc encode canonically`() {
        val manifest = ImageManifest(
            MediaTypes.OCI_MANIFEST,
            Descriptor.EMPTY,
            listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.parse(D), 3)),
        )

        val json = manifest.encode().decodeToString()

        json shouldBe """{"schemaVersion":2,"mediaType":"${MediaTypes.OCI_MANIFEST}",""" +
            """"config":{"mediaType":"${MediaTypes.OCI_EMPTY}","digest":"${Descriptor.EMPTY.digest}","size":2,"data":"e30="},""" +
            """"layers":[{"mediaType":"${MediaTypes.OCI_LAYER_TAR_GZIP}","digest":"$D","size":3}]}"""
        ImageManifest.parse(manifest.encode()) shouldBe manifest

        val index = ImageIndex(
            MediaTypes.OCI_INDEX,
            listOf(Descriptor(MediaTypes.OCI_MANIFEST, Digest.parse(D), 3, platform = Platform("linux", "arm64", "v8"))),
        )
        index.encode().decodeToString() shouldBe
            """{"schemaVersion":2,"mediaType":"${MediaTypes.OCI_INDEX}","manifests":[{"mediaType":"${MediaTypes.OCI_MANIFEST}",""" +
            """"digest":"$D","size":3,"platform":{"architecture":"arm64","os":"linux","variant":"v8"}}]}"""
        Manifest.parse(index.encode(), null) shouldBe index
    }

    @Test
    fun `platform json`() {
        val json = """{"manifests":[{"mediaType":"m","digest":"$D","size":1,"platform":
            {"architecture":"amd64","os":"windows","os.version":"10.0.17763.1040","os.features":["win32k"],"variant":"","features":["sse4"]}}]}"""

        val platform = ImageIndex.parse(json.encodeToByteArray()).manifests.single().platform

        platform shouldBe Platform("windows", "amd64", null, "10.0.17763.1040", listOf("win32k"))
    }

    companion object {
        private const val D = "sha256:44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a"

        @JvmStatic
        fun fixtures(): List<Arguments> = listOf(
            arguments(
                "docker-manifest-list.json",
                "sha256:451eee8bedcb2f029756dc3e9d73bab0e7943c1ac55cff3a4861c52a0fdd3e98",
                MediaTypes.DOCKER_MANIFEST_LIST,
                true,
            ),
            arguments(
                "docker-manifest-v2.json",
                "sha256:e515aad2ed234a5072c4d2ef86a1cb77d5bfe4b11aa865d9214875734c4eeb3c",
                MediaTypes.DOCKER_MANIFEST,
                false,
            ),
            arguments(
                "docker-manifest-v2-arm-v7.json",
                "sha256:b59695fbd1b1a31fe1a39a771b38f2637fa19090bb97e9eb8e80d53292ea55d1",
                MediaTypes.DOCKER_MANIFEST,
                false,
            ),
            arguments(
                "oci-index-attestations.json",
                "sha256:d9e853e87e55526f6b2917df91a2115c36dd7c696a35be12163d44e6e2a4b6bc",
                MediaTypes.OCI_INDEX,
                true,
            ),
            arguments(
                "oci-manifest.json",
                "sha256:c64c687cbea9300178b30c95835354e34c4e4febc4badfe27102879de0483b5e",
                MediaTypes.OCI_MANIFEST,
                false,
            ),
            arguments(
                "oci-attestation-manifest.json",
                "sha256:6243dec9286873e0392f0527f96c394684dc6fa12661f0bd19253dcd5561e70a",
                MediaTypes.OCI_MANIFEST,
                false,
            ),
            arguments(
                "windows-manifest-list.json",
                "sha256:e5c5f8101c02870adbd0fd0379ab953104acd4ccfd6bfe5cd97bffd990d0d4d9",
                MediaTypes.DOCKER_MANIFEST_LIST,
                true,
            ),
            arguments(
                "windows-manifest-foreign-layers.json",
                "sha256:f5b496ebb4b1940fe19847c8a80691985e954ad357536532610c4f43324dd695",
                MediaTypes.DOCKER_MANIFEST,
                false,
            ),
            arguments(
                "cosign-signature-manifest.json",
                "sha256:fc90042f47f22e3c7eb575a8275ec35e49b26d0ccb984a9441a530c324f9cf75",
                MediaTypes.OCI_MANIFEST,
                false,
            ),
            arguments(
                "cosign-bundle-referrer.json",
                "sha256:ff46817ad2aeead0a08ad3f6dc232b6a4bcb4228fcf9413cf2fac6bdca1baff0",
                MediaTypes.OCI_MANIFEST,
                false,
            ),
            arguments(
                "sbom-referrer.json",
                "sha256:e4c64895ab98a34d76cc531e274819318ec7ed2e5f1c86863895e56819edc559",
                MediaTypes.OCI_MANIFEST,
                false,
            ),
            arguments(
                "oci-referrers-index.json",
                "sha256:f8452277c8d31223412d3f536609f25516d9a4c6b9ed307ca2b17b83d2cb62c5",
                MediaTypes.OCI_INDEX,
                true,
            ),
        )
    }
}
