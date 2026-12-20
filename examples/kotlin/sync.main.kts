#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.kotlin.copy
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag

// Usage: kotlinr sync.main.kts <src-repo> <dest-repo> [tag-regex]
require(args.size >= 2) { "Usage: sync.main.kts <src-repo> <dest-repo> [tag-regex]" }
val srcRepo = RepositoryRef.parse(args[0])
val destRepo = RepositoryRef.parse(args[1])
val regex = args.getOrNull(2)?.let(::Regex)

RegistryClient {
    credentials { dockerConfig() }
    hosts { insecure("localhost:5000") }
}.use { client ->
    client.tags(srcRepo)
        .filter { regex == null || regex.containsMatchIn(it) }
        .forEach { tag ->
            val result = client.images().copy(srcRepo.withTag(Tag(tag)), destRepo.withTag(Tag(tag)), PlatformFilter.all())
            println("Synced $tag (${result.root.digest})")
        }
}
