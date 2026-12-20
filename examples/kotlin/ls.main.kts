#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.RepositoryRef

// Usage: kotlinr ls.main.kts [repository]
//        kotlin ls.main.kts catalog [registry]
val first = args.getOrElse(0) { "docker.io/library/alpine" }

RegistryClient {
    credentials { dockerConfig() }
    hosts { insecure("localhost:5000") }
}.use { client ->
    if (first == "catalog") {
        val registry = Registry(args.getOrElse(1) { "localhost:5000" })
        client.catalog(registry).forEach(::println)
    } else {
        val repo = RepositoryRef.parse(first)
        client.tagPage(repo, pageSize = 25).items.forEach(::println)
    }
}
