package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.model.RepositoryRef

/**
 * Mirrors `kirc ls`: lists tags in a repository (with pagination) or repositories in a registry catalog.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=ListExample --args="docker.io/library/alpine"
 * ./gradlew run -Pexample=ListExample --args="catalog localhost:5000"
 * ```
 */
fun main(args: Array<String>) {
    val mode = args.getOrElse(0) { "docker.io/library/alpine" }

    RegistryClient {
        credentials { dockerConfig() }
        hosts { insecure("localhost:5000") }
    }.use { client ->
        if (mode == "catalog") {
            val registry = Registry(args.getOrElse(1) { "localhost:5000" })
            println("Repositories in $registry:")
            client.catalog(registry).forEach { repo ->
                println("  - $repo")
            }
            return
        }

        val repository = RepositoryRef.parse(mode)
        println("First page of tags in $repository:")
        var last: String? = null
        var shown = 0
        do {
            val page = client.tagPage(repository, pageSize = 25, last = last)
            page.items.forEach { tag ->
                println("  - $tag")
                shown++
            }
            last = page.last
        } while (page.hasMore && shown < 50)
    }
}
