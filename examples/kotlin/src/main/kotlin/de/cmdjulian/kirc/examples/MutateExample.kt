package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.History
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import java.time.Instant

/**
 * Mirrors `kirc mutate`: updates labels, environment variables, and manifest annotations on an image
 * without touching its layers, uploads only the new config blob + manifest, and pushes to a target tag.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=MutateExample --args="localhost:5000/team/app:1.0 localhost:5000/team/app:1.0-mutated"
 * ```
 */
fun main(args: Array<String>) {
    require(args.size >= 2) { "Usage: MutateExample <source-image> <dest-image>" }
    val source = ImageReference.parse(args[0])
    val destination = ImageReference.parse(args[1])

    RegistryClient {
        credentials { dockerConfig() }
        hosts { insecure("localhost:5000") }
    }.use { client ->
        val resolved = client.images().resolve(source, Platform.LINUX_AMD64)
        val oldConfig = resolved.config.parsed
        val oldContainer = oldConfig.config ?: ContainerConfig()

        // Merge labels and env vars while keeping all other config fields intact
        val newLabels = oldContainer.labels.orEmpty() + mapOf("org.example.team" to "platform")
        val newEnv = (oldContainer.env.orEmpty().filterNot { it.startsWith("APP_ENV=") }) + "APP_ENV=production"
        val newContainer = oldContainer.copy(labels = newLabels, env = newEnv)

        val newHistory = oldConfig.history.orEmpty() + History(
            created = Instant.now().toString(),
            createdBy = "kirc mutate example",
            emptyLayer = true,
        )
        val newConfigBytes = oldConfig.copy(config = newContainer, history = newHistory).encode()

        // Upload the updated config blob (layers are already in the registry)
        val pushedConfig = client.pushBlob(
            repository = destination.repositoryRef,
            source = BlobSource.of(newConfigBytes),
        )

        val oldManifest = resolved.imageManifest
        val newManifest = oldManifest.copy(
            config = Descriptor(
                mediaType = oldManifest.config.mediaType.ifEmpty { MediaTypes.OCI_CONFIG },
                digest = pushedConfig.digest,
                size = newConfigBytes.size.toLong(),
            ),
            annotations = oldManifest.annotations.orEmpty() + mapOf(
                "org.opencontainers.image.title" to "mutated-example",
            ),
        )

        val manifestMediaType = newManifest.mediaType ?: MediaTypes.OCI_MANIFEST
        val pushedManifest = client.putManifest(destination, newManifest.encode(), manifestMediaType)
        println("Mutated $source -> $destination (${pushedManifest.digest})")
    }
}
