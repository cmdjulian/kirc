package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Tag

/**
 * Mirrors `kirc tag`: adds a new tag to an existing image by copying only its manifest
 * (no layers are pulled or re-uploaded).
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=TagExample --args="localhost:5000/team/app:1.0 latest"
 * ```
 */
fun main(args: Array<String>) {
    require(args.size >= 2) { "Usage: TagExample <image-ref> <new-tag>" }
    val source = ImageReference.parse(args[0])
    val newTag = Tag(args[1])
    val destination = ImageReference(source.registry, source.repository, newTag)

    RegistryClient {
        credentials { dockerConfig() }
        hosts { insecure("localhost:5000") }
    }.use { client ->
        val manifest = client.manifest(source)
        val pushed = client.putManifest(destination, manifest)
        println("Tagged $source as $destination (${pushed.digest})")
    }
}
