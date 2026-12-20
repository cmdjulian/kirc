#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-reactor:2.3.0")

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.reactor.reactive

// Usage: kotlinr reactor.main.kts [image] [platform]
val ref = ImageReference.parse(args.getOrElse(0) { "alpine:3.21" })
val platform = args.getOrNull(1)?.let(Platform::parse) ?: Platform.LINUX_AMD64

RegistryClient.builder().dockerCredentials().build().reactive().use { client ->
    val digest = client.images().resolve(ref, platform).map { it.digest }.block()
    println("Resolved $ref -> $digest")
    client.tagPages(ref.repositoryRef, 10)
        .take(1)
        .flatMapIterable { it.items }
        .doOnNext(::println)
        .then()
        .block()
    Unit
}
