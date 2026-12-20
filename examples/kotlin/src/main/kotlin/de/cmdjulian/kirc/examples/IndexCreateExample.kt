package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.copy
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes

/**
 * Mirrors `kirc index create`: combines single-platform images (or entries of multi-platform indexes)
 * into a new multi-platform OCI image index and pushes it to the destination tag.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=IndexCreateExample \
 *   --args="localhost:5000/team/app:multi localhost:5000/team/app:amd64 localhost:5000/team/app:arm64"
 * ```
 */
fun main(args: Array<String>) {
    require(args.size >= 2) { "Usage: IndexCreateExample <dest-image> <source-image>..." }
    val destination = ImageReference.parse(args[0])
    val sources = args.drop(1).map(ImageReference::parse)

    RegistryClient {
        credentials { dockerConfig() }
        hosts { insecure("localhost:5000") }
    }.use { client ->
        val descriptors = mutableListOf<Descriptor>()

        sources.forEach { source ->
            client.images().resolveAll(source).forEach { resolved ->
                if (source.repositoryRef != destination.repositoryRef) {
                    client.images().copy(
                        source = source.withDigest(resolved.manifestDigest),
                        destination = destination.repositoryRef.withDigest(resolved.manifestDigest),
                    )
                }
                descriptors += resolved.descriptor
            }
        }

        val indexBytes = ImageIndex(MediaTypes.OCI_INDEX, descriptors).encode()
        val pushed = client.putManifest(destination, indexBytes, MediaTypes.OCI_INDEX)
        println("Created index $destination with ${descriptors.size} manifest(s) (${pushed.digest})")
    }
}
