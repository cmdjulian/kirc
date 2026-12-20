#!/usr/bin/env kotlin
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Tag

// Usage: kotlin tag.main.kts <image-ref> <new-tag>
require(args.size >= 2) { "Usage: tag.main.kts <image-ref> <new-tag>" }
val src = ImageReference.parse(args[0])
val dest = ImageReference(src.registry, src.repository, Tag(args[1]))

RegistryClient {
    credentials { dockerConfig() }
    hosts { insecure("localhost:5000") }
}.use { client ->
    val pushed = client.putManifest(dest, client.manifest(src))
    println("Tagged $src as $dest (${pushed.digest})")
}
