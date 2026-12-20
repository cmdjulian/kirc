package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.archive.ArchiveOption
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.kotlin.push
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import java.nio.file.Path

/**
 * Works with `docker save` / OCI tar archives (`.tar`, `.tar.gz`, `.tar.zst`) without extracting them to disk:
 * inspects metadata offline, verifies layer digests and `diff_ids`, and optionally pushes to a registry.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=ArchiveExample --args="./alpine.tar.zst"
 * ./gradlew run -Pexample=ArchiveExample --args="./alpine.tar.zst localhost:5000/mirror/alpine:3.21"
 * ```
 */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "Usage: ArchiveExample <archive-path> [push-dest-image]" }
    val archivePath = Path.of(args[0])
    val pushDest = args.getOrNull(1)?.let(ImageReference::parse)

    ImageArchive.open(archivePath, ArchiveOption.VERIFY_DIFF_IDS).use { archive ->
        println("Format:      ${archive.format}")
        println("Compression: ${archive.compression}")
        println("Repo tags:   ${archive.repoTags()}")
        println("Images:      ${archive.images().size}")

        val metadata = archive.metadata(Platform.LINUX_AMD64)
        println("Labels:      ${metadata.config.parsed.config?.labels}")
        println("Layers:      ${metadata.imageManifest.layers.size}")

        archive.verify()
        println("Verified all layers and diff_ids.")

        if (pushDest != null) {
            RegistryClient {
                credentials { dockerConfig() }
                hosts { insecure("localhost:5000") }
            }.use { client ->
                val result = client.images().push(pushDest, archive.image().source())
                println("Pushed $archivePath -> $pushDest (${result.digest})")
            }
        }
    }
}
