package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ImageReference

/**
 * Mirrors `kirc delete`: deletes an image from a registry (by OCI 1.1 tag delete when supported,
 * falling back to digest delete) or removes an image from the local Docker daemon (`docker-daemon:`).
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=DeleteExample --args="localhost:5000/team/app:old"
 * ./gradlew run -Pexample=DeleteExample --args="docker-daemon:myapp:dev"
 * ```
 */
fun main(args: Array<String>) {
    require(args.isNotEmpty()) { "Usage: DeleteExample <image-ref | docker-daemon:image-ref>" }
    val target = args[0]

    if (target.startsWith("docker-daemon:")) {
        val ref = ImageReference.parse(target.removePrefix("docker-daemon:"))
        DockerDaemon.connect().use { daemon ->
            daemon.remove(ref)
            println("Deleted docker-daemon:$ref")
        }
        return
    }

    val ref = ImageReference.parse(target)
    RegistryClient {
        credentials { dockerConfig() }
        hosts { insecure("localhost:5000") }
    }.use { client ->
        val tag = ref.tag?.takeIf { ref.digest == null }
        if (tag != null) {
            try {
                // OCI Distribution 1.1: delete the tag without affecting other tags sharing the digest
                client.deleteTag(ref.repositoryRef, tag)
                println("Deleted tag $ref")
                return
            } catch (e: UnexpectedStatusException) {
                val unsupported = e.statusCode == 400 || e.statusCode == 404 || e.statusCode == 405
                if (!unsupported) throw e
            }
        }
        client.images().deleteManifest(ref)
        println("Deleted manifest $ref")
    }
}
