package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.InvalidManifestException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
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

        assertThat(response.digest).isEqualTo(Digest.parse(digest))
        assertThat(response.bytes()).isEqualTo(bytes)
        assertThat(Digest.of(response.bytes())).isEqualTo(Digest.parse(digest))
        assertThat(response.mediaType).isEqualTo(mediaType)
        assertThat(response.isIndex).isEqualTo(index)
        assertThat(response.parsed.schemaVersion).isEqualTo(2)
        // parsing must not touch the bytes
        assertThat(response.bytes()).isEqualTo(bytes)
        assertThat(response.size).isEqualTo(bytes.size)
    }

    @Test
    fun `docker manifest list`() {
        val index = ManifestResponse(Fixtures.bytes("docker-manifest-list.json"), MediaTypes.DOCKER_MANIFEST_LIST).parsed

        assertThat(index).isInstanceOf(ImageIndex::class.java)
        index as ImageIndex
        assertThat(index.mediaType).isEqualTo(MediaTypes.DOCKER_MANIFEST_LIST)
        assertThat(index.manifests).hasSize(7)
        assertThat(index.manifests.map { it.platform!!.format() }).containsExactly(
            "linux/amd64", "linux/arm/v6", "linux/arm/v7", "linux/arm64/v8", "linux/386", "linux/ppc64le", "linux/s390x",
        )
        assertThat(index.manifests[2]).isEqualTo(
            Descriptor(
                mediaType = MediaTypes.DOCKER_MANIFEST,
                digest = Digest.parse("sha256:b59695fbd1b1a31fe1a39a771b38f2637fa19090bb97e9eb8e80d53292ea55d1"),
                size = 528,
                platform = Platform("linux", "arm", "v7"),
            ),
        )
        val selected = PlatformMatcher.only(Platform.parse("linux/arm64")).select(index.manifests.map { it.platform!! })
        assertThat(selected).isEqualTo(Platform("linux", "arm64", "v8"))
    }

    @Test
    fun `docker v2 manifest`() {
        val manifest = ImageManifest.parse(Fixtures.bytes("docker-manifest-v2-arm-v7.json"))

        assertThat(manifest.mediaType).isEqualTo(MediaTypes.DOCKER_MANIFEST)
        assertThat(manifest.config.mediaType).isEqualTo(MediaTypes.DOCKER_CONFIG)
        assertThat(manifest.config.size).isEqualTo(1470)
        assertThat(manifest.layers).singleElement().satisfies({
            assertThat(it.mediaType).isEqualTo(MediaTypes.DOCKER_LAYER_GZIP)
            assertThat(it.size).isEqualTo(2380640)
            assertThat(it.digest.hex).isEqualTo("d4d55e6ae67585b13795ba30b1b1c82afca9cc792b88def51e9e36c1da542443")
        })
        assertThat(manifest.subject).isNull()
        assertThat(manifest.annotations).isEmpty()
    }

    @Test
    fun `oci index with buildkit attestations`() {
        val index = ImageIndex.parse(Fixtures.bytes("oci-index-attestations.json"))

        assertThat(index.manifests).hasSize(16)
        val attestations = index.manifests.filter { it.isAttestation }
        assertThat(attestations).hasSize(8).allSatisfy {
            assertThat(it.platform).isEqualTo(Platform("unknown", "unknown"))
            assertThat(it.annotations).containsKey(Annotations.DOCKER_REFERENCE_DIGEST)
        }
        assertThat(attestations.first().annotations[Annotations.DOCKER_REFERENCE_DIGEST])
            .isEqualTo("sha256:c64c687cbea9300178b30c95835354e34c4e4febc4badfe27102879de0483b5e")
        val images = index.manifests.filterNot { it.isAttestation }
        assertThat(images.first().annotations["org.opencontainers.image.source"])
            .isEqualTo("https://github.com/alpinelinux/docker-alpine.git#0db70ae354ee747109ce0b9a0cfbcd3c907bc822:x86_64")
        val selected = PlatformMatcher.only(Platform.parse("linux/amd64")).select(index.manifests.map { it.platform!! })
        assertThat(selected).isEqualTo(Platform("linux", "amd64"))
        assertThat(PlatformMatcher.only(Platform.parse("linux/arm/v7")).select(index.manifests.map { it.platform!! }))
            .isEqualTo(Platform("linux", "arm", "v7"))
    }

    @Test
    fun `oci manifest and attestation manifest`() {
        val manifest = ImageManifest.parse(Fixtures.bytes("oci-manifest.json"))
        assertThat(manifest.mediaType).isEqualTo(MediaTypes.OCI_MANIFEST)
        assertThat(manifest.config.mediaType).isEqualTo(MediaTypes.OCI_CONFIG)
        assertThat(manifest.layers.single().mediaType).isEqualTo(MediaTypes.OCI_LAYER_TAR_GZIP)
        assertThat(manifest.annotations).containsEntry("org.opencontainers.image.version", "3.20.10")

        val attestation = ImageManifest.parse(Fixtures.bytes("oci-attestation-manifest.json"))
        assertThat(attestation.layers).hasSize(2).allSatisfy { assertThat(it.mediaType).isEqualTo(MediaTypes.IN_TOTO) }
        assertThat(attestation.layers[0].annotations).containsEntry("in-toto.io/predicate-type", "https://spdx.dev/Document")
    }

    @Test
    fun `windows foreign layers`() {
        val list = ImageIndex.parse(Fixtures.bytes("windows-manifest-list.json"))
        assertThat(list.manifests.map { it.platform }).containsExactly(
            Platform("windows", "amd64", osVersion = "10.0.17763.1040"),
            Platform("windows", "arm", osVersion = "10.0.17763.1040"),
        )
        val host = Platform("windows", "amd64", osVersion = "10.0.17763.5000")
        assertThat(PlatformMatcher.host(host).select(list.manifests.map { it.platform!! }))
            .isEqualTo(Platform("windows", "amd64", osVersion = "10.0.17763.1040"))
        assertThat(PlatformMatcher.only(Platform("windows", "amd64", osVersion = "10.0.20348.1")).select(list.manifests.map { it.platform!! }))
            .isNull()

        val manifest = ImageManifest.parse(Fixtures.bytes("windows-manifest-foreign-layers.json"))
        val layer = manifest.layers.single()
        assertThat(layer.mediaType).isEqualTo(MediaTypes.DOCKER_FOREIGN_LAYER_GZIP)
        assertThat(MediaTypes.isNonDistributable(layer.mediaType)).isTrue()
        assertThat(layer.size).isEqualTo(101145811)
        assertThat(layer.urls).containsExactly(
            "https://mcr.microsoft.com/v2/windows/nanoserver/blobs/sha256:a35da61c356213336e646756218539950461ff2bf096badf307a23add6e70053",
        )
    }

    @Test
    fun `cosign signature manifest`() {
        val manifest = ImageManifest.parse(Fixtures.bytes("cosign-signature-manifest.json"))

        val layer = manifest.layers.single()
        assertThat(layer.mediaType).isEqualTo("application/vnd.dev.cosign.simplesigning.v1+json")
        assertThat(layer.annotations).containsKeys("dev.cosignproject.cosign/signature", "dev.sigstore.cosign/bundle")
        assertThat(manifest.artifactType).isNull()
    }

    @Test
    fun `referrer artifacts with subject, artifact type and empty config`() {
        val bundle = ImageManifest.parse(Fixtures.bytes("cosign-bundle-referrer.json"))
        assertThat(bundle.artifactType).isEqualTo("application/vnd.dev.sigstore.bundle.v0.3+json")
        assertThat(bundle.config).isEqualTo(Descriptor.EMPTY)
        assertThat(bundle.config.decodeData()).isEqualTo("{}".encodeToByteArray())
        assertThat(Digest.of(bundle.config.decodeData()!!)).isEqualTo(Descriptor.EMPTY.digest)
        assertThat(bundle.subject).isEqualTo(
            Descriptor(
                MediaTypes.OCI_MANIFEST,
                Digest.parse("sha256:c64c687cbea9300178b30c95835354e34c4e4febc4badfe27102879de0483b5e"),
                1023,
            ),
        )

        val sbom = ImageManifest.parse(Fixtures.bytes("sbom-referrer.json"))
        assertThat(sbom.artifactType).isEqualTo("application/spdx+json")
        assertThat(sbom.subject!!.digest).isEqualTo(bundle.subject!!.digest)

        val referrers = ImageIndex.parse(Fixtures.bytes("oci-referrers-index.json"))
        assertThat(referrers.manifests.map { it.artifactType })
            .containsExactly("application/vnd.dev.sigstore.bundle.v0.3+json", "application/spdx+json")
        assertThat(referrers.manifests[0].digest).isEqualTo(Digest.of(Fixtures.bytes("cosign-bundle-referrer.json")))
        assertThat(referrers.manifests[1].size).isEqualTo(Fixtures.bytes("sbom-referrer.json").size.toLong())
    }

    @Test
    fun `content type wins over body and structure`() {
        val bytes = Fixtures.bytes("oci-manifest.json")

        assertThat(ManifestResponse(bytes, "${MediaTypes.OCI_MANIFEST}; charset=utf-8").mediaType).isEqualTo(MediaTypes.OCI_MANIFEST)
        assertThat(ManifestResponse(bytes, "application/json").mediaType).isEqualTo(MediaTypes.OCI_MANIFEST)
        assertThat(ManifestResponse(bytes, MediaTypes.DOCKER_MANIFEST).mediaType).isEqualTo(MediaTypes.DOCKER_MANIFEST)
        assertThat(ManifestResponse(bytes, MediaTypes.DOCKER_MANIFEST).parsed).isInstanceOf(ImageManifest::class.java)
    }

    @Test
    fun `sniffs the structure without media type`() {
        val index = """{"schemaVersion":2,"manifests":[{"mediaType":"${MediaTypes.OCI_MANIFEST}","digest":"$D","size":1}]}"""
        val manifest = """{"schemaVersion":2,"config":{"mediaType":"${MediaTypes.OCI_CONFIG}","digest":"$D","size":1},"layers":[]}"""

        val indexResponse = ManifestResponse(index.encodeToByteArray(), null)
        assertThat(indexResponse.mediaType).isEqualTo(MediaTypes.OCI_INDEX)
        assertThat(indexResponse.parsed).isInstanceOf(ImageIndex::class.java)
        assertThat(indexResponse.parsed.mediaType).isNull()

        val manifestResponse = ManifestResponse(manifest.encodeToByteArray(), "application/octet-stream")
        assertThat(manifestResponse.mediaType).isEqualTo(MediaTypes.OCI_MANIFEST)
        assertThat(manifestResponse.parsed).isInstanceOf(ImageManifest::class.java)
    }

    @Test
    fun `unknown body media type falls back to the structure`() {
        val body = """{"schemaVersion":2,"mediaType":"application/vnd.example+json","manifests":[]}"""

        val response = ManifestResponse(body.encodeToByteArray(), null)

        assertThat(response.mediaType).isEqualTo("application/vnd.example+json")
        assertThat(response.parsed).isInstanceOf(ImageIndex::class.java)
    }

    @Test
    fun `ignores unknown fields`() {
        val body = """
            {"schemaVersion":2,"mediaType":"${MediaTypes.OCI_MANIFEST}","futureField":{"nested":[1,2,3]},
             "config":{"mediaType":"${MediaTypes.OCI_CONFIG}","digest":"$D","size":7,"unknown":true},
             "layers":[{"mediaType":"${MediaTypes.OCI_LAYER_TAR_ZSTD}","digest":"$D","size":3,"x-extension":"y"}]}
        """.trimIndent().encodeToByteArray()

        val response = ManifestResponse(body, MediaTypes.OCI_MANIFEST)
        val manifest = response.parsed as ImageManifest

        assertThat(manifest.config.size).isEqualTo(7)
        assertThat(manifest.layers.single().mediaType).isEqualTo(MediaTypes.OCI_LAYER_TAR_ZSTD)
        assertThat(response.bytes()).isEqualTo(body)
        assertThat(response.digest).isEqualTo(Digest.of(body))
    }

    @Test
    fun `given digest is kept`() {
        val bytes = Fixtures.bytes("docker-manifest-v2.json")
        val digest = Digest.of(bytes, Digest.Algorithm.SHA512)

        val response = ManifestResponse(bytes, MediaTypes.DOCKER_MANIFEST, digest)

        assertThat(response.digest).isEqualTo(digest)
        assertThat(response.contentType).isEqualTo(MediaTypes.DOCKER_MANIFEST)
        assertThat(response.text()).startsWith("{")
    }

    @Test
    fun `given digest is verified`() {
        val bytes = Fixtures.bytes("docker-manifest-v2.json")
        val wrong = Digest.of("other".encodeToByteArray())

        assertThatThrownBy { ManifestResponse(bytes, MediaTypes.DOCKER_MANIFEST, wrong) }
            .isInstanceOfSatisfying(DigestMismatchException::class.java) { assertThat(it.actual).isEqualTo(Digest.of(bytes)) }
        assertThatThrownBy { ConfigResponse(Fixtures.bytes("oci-config.json"), wrong) }
            .isInstanceOf(DigestMismatchException::class.java)
        assertThat(ConfigResponse(Fixtures.bytes("oci-config.json"), Digest.of(Fixtures.bytes("oci-config.json"))).size)
            .isPositive()
    }

    @Test
    fun `manifests and configs above the size limit are rejected`() {
        val tooLarge = ByteArray(ManifestResponse.MAX_SIZE + 1) { ' '.code.toByte() }
        val atLimit = ByteArray(ManifestResponse.MAX_SIZE) { ' '.code.toByte() }

        assertThatThrownBy { ManifestResponse(tooLarge, null) }
            .isInstanceOf(InvalidManifestException::class.java)
            .hasMessageContaining("too large")
        assertThatThrownBy { ManifestResponse(tooLarge, null, Digest.of(tooLarge)) }.isInstanceOf(InvalidManifestException::class.java)
        assertThatThrownBy { ConfigResponse(tooLarge) }.isInstanceOf(InvalidManifestException::class.java)
        assertThat(ManifestResponse(atLimit, null).size).isEqualTo(ManifestResponse.MAX_SIZE)
    }

    @Test
    fun `image manifest is never taken for an empty index`() {
        val manifest = Fixtures.bytes("oci-manifest.json")

        assertThatThrownBy { ImageIndex.parse(manifest) }
            .isInstanceOf(InvalidManifestException::class.java)
            .hasMessageContaining("it is an image manifest")
        assertThatThrownBy { ManifestResponse(manifest, MediaTypes.OCI_INDEX).parsed }
            .isInstanceOf(InvalidManifestException::class.java)
        assertThatThrownBy { Manifest.parse(manifest, MediaTypes.DOCKER_MANIFEST_LIST) }
            .isInstanceOf(InvalidManifestException::class.java)
        // body mediaType contradicting the structure
        val lying = """{"schemaVersion":2,"mediaType":"${MediaTypes.OCI_INDEX}","config":{"mediaType":"x","digest":"$D","size":1}}"""
        assertThatThrownBy { ManifestResponse(lying.encodeToByteArray(), null).parsed }
            .isInstanceOf(InvalidManifestException::class.java)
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
        val withoutMediaType = JsonObject(Json.parseToJsonElement(index.decodeToString()).jsonObject - "mediaType").toString().encodeToByteArray()

        assertThatThrownBy { ImageManifest.parse(index) }
            .isInstanceOf(InvalidManifestException::class.java)
            .hasMessage("invalid image manifest: it is an image index (${MediaTypes.OCI_INDEX}), not an image manifest")
        assertThatThrownBy { ImageManifest.parse(withoutMediaType) }
            .isInstanceOf(InvalidManifestException::class.java)
            .hasMessage("invalid image manifest: it is an image index (no mediaType), not an image manifest")
        assertThatThrownBy { ImageManifest.parse(Fixtures.bytes("docker-manifest-list.json")) }
            .isInstanceOf(InvalidManifestException::class.java)
            .hasMessageContaining("it is an image index (${MediaTypes.DOCKER_MANIFEST_LIST})")
        assertThat(ImageIndex.parse(withoutMediaType).manifests).hasSize(16)
        assertThat(Manifest.parse(withoutMediaType, null)).isInstanceOf(ImageIndex::class.java)

        assertThatThrownBy { ImageIndex.parse(Fixtures.bytes("oci-attestation-manifest.json")) }
            .isInstanceOf(InvalidManifestException::class.java)
            .hasMessageContaining("it is an image manifest")
        // neither kind: the missing field is reported as before
        assertThatThrownBy { ImageManifest.parse("{\"schemaVersion\":2}".encodeToByteArray()) }
            .isInstanceOf(InvalidManifestException::class.java)
            .hasMessageContaining("config")
    }

    @Test
    fun `is index is answered from the media type`() {
        val index = Fixtures.bytes("oci-index-attestations.json")

        // header says index; the body is not decoded, so a broken entry does not matter
        assertThat(ManifestResponse("""{"manifests":[{"broken":true}]}""".encodeToByteArray(), MediaTypes.OCI_INDEX).isIndex)
            .isTrue()
        assertThat(ManifestResponse(index, "application/octet-stream").isIndex).isTrue()
        assertThat(ManifestResponse(Fixtures.bytes("oci-manifest.json"), null).isIndex).isFalse()
        assertThat(Manifest.parse(index, null)).isInstanceOf(ImageIndex::class.java)
    }

    @Test
    fun `embedded data is decoded and verified`() {
        val empty = Descriptor.EMPTY

        assertThat(empty.decodeData()).isEqualTo("{}".encodeToByteArray())
        assertThat(empty.copy(data = null).decodeData()).isNull()
        assertThatThrownBy { empty.copy(data = "!!notbase64").decodeData() }.isInstanceOf(InvalidManifestException::class.java)
        assertThatThrownBy { empty.copy(data = "e30K").decodeData() } // "{}\n": wrong size
            .isInstanceOf(DigestMismatchException::class.java)
            .hasMessageContaining("size mismatch")
        assertThatThrownBy { empty.copy(data = "W10=").decodeData() } // "[]": right size, wrong digest
            .isInstanceOf(DigestMismatchException::class.java)
    }

    @Test
    fun `foreign and non-distributable layers`() {
        assertThat(MediaTypes.isNonDistributable(MediaTypes.DOCKER_FOREIGN_LAYER_TAR)).isTrue()
        assertThat(MediaTypes.isNonDistributable(MediaTypes.DOCKER_FOREIGN_LAYER_GZIP)).isTrue()
        assertThat(MediaTypes.isNonDistributable(MediaTypes.OCI_LAYER_TAR_GZIP)).isFalse()
    }

    @Test
    fun `bytes are defensively copied`() {
        val bytes = Fixtures.bytes("docker-manifest-v2.json")
        val response = ManifestResponse(bytes, null)

        bytes[0] = 'X'.code.toByte()
        response.bytes()[1] = 'Y'.code.toByte()

        assertThat(Digest.of(response.bytes())).isEqualTo(response.digest)
    }

    @Test
    fun `invalid and unsupported manifests`() {
        assertThatThrownBy { ManifestResponse("not json".encodeToByteArray(), null).parsed }
            .isInstanceOf(InvalidManifestException::class.java)
        assertThatThrownBy { ManifestResponse("[]".encodeToByteArray(), null).mediaType }
            .isInstanceOf(InvalidManifestException::class.java)
        assertThatThrownBy { ManifestResponse("""{"schemaVersion":2}""".encodeToByteArray(), null).parsed }
            .isInstanceOf(InvalidManifestException::class.java)
            .hasMessageContaining("cannot determine")
        assertThatThrownBy {
            ManifestResponse("""{"schemaVersion":1,"name":"x","fsLayers":[]}""".encodeToByteArray(), null).parsed
        }.isInstanceOf(InvalidManifestException::class.java).hasMessageContaining("unsupported")
        assertThatThrownBy {
            ManifestResponse("{}".encodeToByteArray(), MediaTypes.DOCKER_MANIFEST_V1_SIGNED).parsed
        }.isInstanceOf(InvalidManifestException::class.java)
        // config without digest
        assertThatThrownBy {
            ImageManifest.parse("""{"schemaVersion":2,"config":{"mediaType":"x","size":1}}""".encodeToByteArray())
        }.isInstanceOf(InvalidManifestException::class.java)
        // invalid digest
        assertThatThrownBy {
            ImageManifest.parse("""{"config":{"mediaType":"x","digest":"md5:abc","size":1}}""".encodeToByteArray())
        }.isInstanceOf(InvalidManifestException::class.java)
    }

    @Test
    fun `manifests built by kirc encode canonically`() {
        val manifest = ImageManifest(
            MediaTypes.OCI_MANIFEST,
            Descriptor.EMPTY,
            listOf(Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.parse(D), 3)),
        )

        val json = manifest.encode().decodeToString()

        assertThat(json).isEqualTo(
            """{"schemaVersion":2,"mediaType":"${MediaTypes.OCI_MANIFEST}",""" +
                """"config":{"mediaType":"${MediaTypes.OCI_EMPTY}","digest":"${Descriptor.EMPTY.digest}","size":2,"data":"e30="},""" +
                """"layers":[{"mediaType":"${MediaTypes.OCI_LAYER_TAR_GZIP}","digest":"$D","size":3}]}""",
        )
        assertThat(ImageManifest.parse(manifest.encode())).isEqualTo(manifest)

        val index = ImageIndex(
            MediaTypes.OCI_INDEX,
            listOf(Descriptor(MediaTypes.OCI_MANIFEST, Digest.parse(D), 3, platform = Platform("linux", "arm64", "v8"))),
        )
        assertThat(index.encode().decodeToString()).isEqualTo(
            """{"schemaVersion":2,"mediaType":"${MediaTypes.OCI_INDEX}","manifests":[{"mediaType":"${MediaTypes.OCI_MANIFEST}",""" +
                """"digest":"$D","size":3,"platform":{"architecture":"arm64","os":"linux","variant":"v8"}}]}""",
        )
        assertThat(Manifest.parse(index.encode(), null)).isEqualTo(index)
    }

    @Test
    fun `platform json`() {
        val json = """{"manifests":[{"mediaType":"m","digest":"$D","size":1,"platform":
            {"architecture":"amd64","os":"windows","os.version":"10.0.17763.1040","os.features":["win32k"],"variant":"","features":["sse4"]}}]}"""

        val platform = ImageIndex.parse(json.encodeToByteArray()).manifests.single().platform

        assertThat(platform).isEqualTo(Platform("windows", "amd64", null, "10.0.17763.1040", listOf("win32k")))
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
