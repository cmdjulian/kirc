#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-coroutines:2.3.0")
@file:DependsOn("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.ImageReference
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking

// Usage: kotlinr coroutines.main.kts [image]
val ref = ImageReference.parse(args.getOrElse(0) { "alpine:3.21" })

runBlocking {
    SuspendingRegistryClient { credentials { dockerConfig() } }.use { client ->
        val image = client.images().resolve(ref)
        println("Resolved $ref -> ${image.digest} (${image.platform})")
        client.tagPages(ref.repositoryRef, pageSize = 10)
            .take(1)
            .collect { page -> println("Tags: ${page.items}") }
    }
}
