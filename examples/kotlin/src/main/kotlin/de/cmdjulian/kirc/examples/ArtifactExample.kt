package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import java.nio.file.Files
import java.nio.file.Path

/**
 * Mirrors `kirc artifact list`, `kirc artifact push --subject`, and `kirc artifact pull`:
 * attaches a file (for example an SPDX SBOM) as an OCI 1.1 referrer to an image, lists all referrers,
 * and downloads the first referrer's payload back to disk.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=ArtifactExample --args="localhost:5000/team/app:1.0 ./sbom.json application/spdx+json"
 * ```
 */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "Usage: ArtifactExample <subject-image> [file] [media-type]" }
    val subjectRef = ImageReference.parse(args[0])
    val file = args.getOrNull(1)?.let(Path::of)
    val fileMediaType = args.getOrElse(2) { "application/spdx+json" }

    RegistryClient {
        credentials { dockerConfig() }
        hosts { insecure("localhost:5000") }
    }.use { client ->
        val subjectDescriptor = client.headManifest(subjectRef)
            ?: error("Subject image not found: $subjectRef")

        if (file != null) {
            val fileBytes = Files.readAllBytes(file)
            val pushedBlob = client.pushBlob(subjectRef.repositoryRef, BlobSource.of(fileBytes))
            val emptyConfig = client.pushBlob(subjectRef.repositoryRef, BlobSource.of("{}".toByteArray()))

            val titleAnnotation = mapOf("org.opencontainers.image.title" to file.fileName.toString())
            val layer = Descriptor(
                mediaType = fileMediaType,
                digest = pushedBlob.digest,
                size = fileBytes.size.toLong(),
                annotations = titleAnnotation,
            )
            val artifactManifest = ImageManifest(
                schemaVersion = 2,
                mediaType = MediaTypes.OCI_MANIFEST,
                artifactType = fileMediaType,
                config = Descriptor(MediaTypes.OCI_EMPTY, emptyConfig.digest, 2),
                layers = listOf(layer),
                subject = subjectDescriptor,
                annotations = titleAnnotation,
            )

            val artifactBytes = artifactManifest.encode()
            val artifactDigest = Digest.of(artifactBytes)
            val pushed = client.putManifest(
                subjectRef.repositoryRef.withDigest(artifactDigest),
                artifactBytes,
                MediaTypes.OCI_MANIFEST,
            )
            println("Attached artifact ${pushed.digest} -> subject ${subjectDescriptor.digest}")
        }

        // List all OCI 1.1 referrers attached to the image (falls back to sha256-<hex> tag automatically)
        val referrers = client.referrers(subjectRef.repositoryRef, subjectDescriptor.digest)
        println("Referrers for $subjectRef (${referrers.size}):")
        referrers.forEach { ref ->
            println("  - ${ref.digest}  ${ref.artifactType ?: ref.mediaType}  (${ref.size} bytes)")
        }

        // Download the first layer of the first referrer
        val first = referrers.firstOrNull() ?: return
        val manifest = ImageManifest.parse(client.manifest(subjectRef.repositoryRef.withDigest(first.digest)).bytes())
        val payloadLayer = manifest.layers.firstOrNull() ?: return
        val outFile = Path.of(payloadLayer.annotations["org.opencontainers.image.title"] ?: "artifact.bin")
        val bytes = client.blob(subjectRef.repositoryRef, payloadLayer.digest, outFile)
        println("Pulled $outFile ($bytes bytes)")
    }
}
