#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.copy
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes

// Usage: kotlinr index-create.main.kts <dest-image> <src-image>...
require(args.size >= 2) { "Usage: index-create.main.kts <dest-image> <src-image>..." }
val dest = ImageReference.parse(args[0])
val sources = args.drop(1).map(ImageReference::parse)

RegistryClient {
    credentials { dockerConfig() }
    hosts { insecure("localhost:5000") }
}.use { client ->
    val descriptors = sources.flatMap { src ->
        client.images().resolveAll(src).map { resolved ->
            if (src.repositoryRef != dest.repositoryRef) {
                client.images().copy(src.withDigest(resolved.manifestDigest), dest.repositoryRef.withDigest(resolved.manifestDigest))
            }
            resolved.descriptor
        }
    }
    val pushed = client.putManifest(dest, ImageIndex(MediaTypes.OCI_INDEX, descriptors).encode(), MediaTypes.OCI_INDEX)
    println("Created index $dest with ${descriptors.size} manifest(s) (${pushed.digest})")
}
