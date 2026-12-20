package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.reactor.reactive

/**
 * Demonstrates `kirc-reactor`: lazy Project Reactor `Mono` and `Flux` wrappers running on
 * a virtual-thread `Scheduler`. Disposing a subscription aborts the underlying HTTP transfer.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=ReactorExample --args="alpine:3.21"
 * ```
 */
fun main(args: Array<String>) {
    val ref = ImageReference.parse(args.getOrElse(0) { "alpine:3.21" })

    RegistryClient.builder().dockerCredentials().build().reactive().use { client ->
        val digest = client.images().resolve(ref)
            .map { it.digest }
            .block()
        println("Resolved $ref -> $digest")

        println("First 10 tags:")
        client.tagPages(ref.repositoryRef, pageSize = 10)
            .take(1)
            .flatMapIterable { it.items }
            .doOnNext { tag -> println("  - $tag") }
            .blockLast()
    }
}
