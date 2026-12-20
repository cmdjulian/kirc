package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform

/**
 * Mirrors `kirc inspect`: resolves an image (or multi-platform index), prints its manifest digest,
 * platform, labels, environment variables, layers, and any attached OCI 1.1 referrers.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=InspectExample --args="alpine:3.21 linux/amd64"
 * ```
 */
fun main(args: Array<String>) {
    val ref = ImageReference.parse(args.getOrElse(0) { "alpine:3.21" })
    val platform = args.getOrNull(1)?.let(Platform::parse) ?: Platform.LINUX_AMD64

    RegistryClient {
        credentials { dockerConfig() }
    }.use { client ->
        val images = client.images()

        // Inspect all platforms when the image is a multi-platform index
        println("Available platforms for $ref:")
        images.resolveAll(ref).forEach { entry ->
            println("  - ${entry.platform}  ${entry.digest}")
        }

        // Resolve one specific platform
        val resolved = images.resolve(ref, platform)
        val imageConfig = resolved.config.parsed
        val containerConfig = imageConfig.config

        println()
        println("Image:    $ref")
        println("Digest:   ${resolved.digest}")
        println("Platform: ${resolved.platform}")
        println("Created:  ${imageConfig.created ?: "n/a"}")
        println("Cmd:      ${containerConfig?.cmd}")
        println("Entry:    ${containerConfig?.entrypoint}")
        println("User:     ${containerConfig?.user ?: "root"}")

        println("Labels:")
        containerConfig?.labels.orEmpty().forEach { (k, v) ->
            println("  $k=$v")
        }

        println("Env:")
        containerConfig?.env.orEmpty().forEach { entry ->
            println("  $entry")
        }

        println("Layers (${resolved.imageManifest.layers.size}):")
        resolved.imageManifest.layers.forEachIndexed { index, layer ->
            println("  [$index] ${layer.digest}  ${layer.size} bytes  ${layer.mediaType}")
        }

        val referrers = client.referrers(ref.repositoryRef, resolved.manifestDigest)
        println("Referrers (${referrers.size}):")
        referrers.forEach { referrer ->
            println("  - ${referrer.digest}  ${referrer.artifactType ?: referrer.mediaType}")
        }
    }
}
