package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.service.BUILDKIT_CACHE_CONFIG
import de.cmdjulian.kirc.cli.service.TITLE_ANNOTATION
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes

private const val INLINE_CACHE = "moby.buildkit.cache.v0"
private const val HELM_CONFIG = "application/vnd.cncf.helm.config.v1+json"
private const val HELM_CHART = "application/vnd.cncf.helm.chart.content.v1.tar+gzip"
private const val SPDX = """{"spdxVersion":"SPDX-2.3","SPDXID":"SPDXRef-DOCUMENT","name":"x","packages":[]}"""

/** The content of the Helm chart layer of [artifactRegistry]. */
internal const val CHART = "chart-bytes"

/**
 * A registry with an image (inline cache, an SBOM referrer, a cosign signature tag), a Helm chart and a two-file artifact
 * (`charts:1.0.0`, `files:v1`, `app:buildcache`); [block] gets the image `app:1`.
 */
internal fun <T> artifactRegistry(block: (MiniRegistry, Descriptor) -> T): T = MiniRegistry().use { registry ->
    val config = """{"architecture":"amd64","os":"linux","rootfs":{"type":"layers","diff_ids":[]},"$INLINE_CACHE":"eyJsYXllcnMiOltdfQ=="}"""
    val configBlob = registry.putBlob("app", MediaTypes.OCI_CONFIG, config.encodeToByteArray())
    val layer = registry.putBlob("app", MediaTypes.OCI_LAYER_TAR_GZIP, "layer".encodeToByteArray())
    val imageBytes = ImageManifest(MediaTypes.OCI_MANIFEST, configBlob, listOf(layer)).encode()
    registry.putManifest("app", "1", MediaTypes.OCI_MANIFEST, imageBytes)
    val image = Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(imageBytes), imageBytes.size.toLong())

    // an SBOM referrer, listed through the referrers tag scheme (the registry has no referrers API)
    val sbom = registry.putBlob("app", "application/spdx+json", SPDX.encodeToByteArray(), mapOf(TITLE_ANNOTATION to "sbom.spdx.json"))
    val referrer = ImageManifest(
        mediaType = MediaTypes.OCI_MANIFEST,
        artifactType = "application/spdx+json",
        config = registry.putBlob("app", MediaTypes.OCI_EMPTY, "{}".encodeToByteArray()),
        layers = listOf(sbom),
        subject = image,
    ).encode()
    registry.putManifest("app", Digest.of(referrer).toString(), MediaTypes.OCI_MANIFEST, referrer)
    val referrerDescriptor =
        Descriptor(MediaTypes.OCI_MANIFEST, Digest.of(referrer), referrer.size.toLong(), artifactType = "application/spdx+json")
    val fallback = ImageIndex(MediaTypes.OCI_INDEX, listOf(referrerDescriptor)).encode()
    registry.putManifest("app", "sha256-${image.digest.hex}", MediaTypes.OCI_INDEX, fallback)

    // a cosign signature tag
    val signature = registry.putBlob("app", "application/vnd.dev.cosign.simplesigning.v1+json", "{}".encodeToByteArray())
    val sig = ImageManifest(MediaTypes.OCI_MANIFEST, configBlob, listOf(signature)).encode()
    registry.putManifest("app", "sha256-${image.digest.hex}.sig", MediaTypes.OCI_MANIFEST, sig)

    // a Helm chart and a generic artifact of two files
    val chartConfig = registry.putBlob(
        "charts",
        HELM_CONFIG,
        """{"name":"demo","version":"1.0.0","maintainers":[{"name":"Ada","email":"ada@example.com"}],"keywords":["web","demo"]}"""
            .encodeToByteArray(),
    )
    val chart = registry.putBlob("charts", HELM_CHART, CHART.encodeToByteArray(), mapOf(TITLE_ANNOTATION to "demo-1.0.0.tgz"))
    registry.putManifest(
        "charts",
        "1.0.0",
        MediaTypes.OCI_MANIFEST,
        ImageManifest(
            mediaType = MediaTypes.OCI_MANIFEST,
            config = chartConfig,
            layers = listOf(chart),
            annotations = mapOf("org.opencontainers.image.created" to "2026-12-01T10:00:00Z"),
        ).encode(),
    )
    // a real chart: a tgz with the files of a chart and one of its dependencies
    val realConfig = registry.putBlob("charts", HELM_CONFIG, """{"name":"demo","version":"2.0.0"}""".encodeToByteArray())
    val tgz = gzip(
        tarOf(
            file("demo/Chart.yaml", "name: demo\n"),
            file("demo/values.yaml", "replicas: 1\n"),
            file("demo/charts/sub/values.yaml", "sub: true\n"),
            file("demo/templates/deployment.yaml", "kind: Deployment\n"),
        ),
    )
    val realChart = registry.putBlob("charts", HELM_CHART, tgz, mapOf(TITLE_ANNOTATION to "demo-2.0.0.tgz"))
    registry.putManifest(
        "charts",
        "2.0.0",
        MediaTypes.OCI_MANIFEST,
        ImageManifest(MediaTypes.OCI_MANIFEST, realConfig, listOf(realChart)).encode(),
    )
    val files = listOf("a.txt" to "first\n", "b.txt" to "second\n").map { (title, text) ->
        registry.putBlob("files", "text/plain", text.encodeToByteArray(), mapOf(TITLE_ANNOTATION to title))
    }
    val bundle = ImageManifest(
        mediaType = MediaTypes.OCI_MANIFEST,
        artifactType = "application/vnd.example.files",
        config = registry.putBlob("files", MediaTypes.OCI_EMPTY, "{}".encodeToByteArray()),
        layers = files,
        annotations = mapOf("org.opencontainers.image.created" to "2026-12-16T00:00:00Z"),
    ).encode()
    registry.putManifest("files", "v1", MediaTypes.OCI_MANIFEST, bundle)

    // a BuildKit registry cache
    val cacheConfig = registry.putBlob("app", BUILDKIT_CACHE_CONFIG, """{"layers":[],"records":[]}""".encodeToByteArray())
    registry.putManifest(
        "app",
        "buildcache",
        MediaTypes.OCI_MANIFEST,
        ImageManifest(MediaTypes.OCI_MANIFEST, cacheConfig, listOf(layer)).encode(),
    )
    block(registry, image)
}
