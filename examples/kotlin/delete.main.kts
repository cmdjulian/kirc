#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ImageReference

// Usage: kotlinr delete.main.kts <image-ref | docker-daemon:image-ref>
require(args.isNotEmpty()) { "Usage: delete.main.kts <image-ref | docker-daemon:image-ref>" }
val target = args[0]

if (target.startsWith("docker-daemon:")) {
    val ref = ImageReference.parse(target.removePrefix("docker-daemon:"))
    DockerDaemon.connect().use { it.remove(ref) }
    println("Deleted docker-daemon:$ref")
} else {
    val ref = ImageReference.parse(target)
    RegistryClient {
        credentials { dockerConfig() }
        hosts { insecure("localhost:5000") }
    }.use { client ->
        val tag = ref.tag?.takeIf { ref.digest == null }
        if (tag != null) client.deleteTag(ref.repositoryRef, tag) else client.images().deleteManifest(ref)
        println("Deleted $ref")
    }
}
