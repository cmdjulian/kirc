package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.model.ImageReference
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.runBlocking
import java.nio.file.Path

/**
 * Demonstrates `kirc-coroutines`: non-blocking `suspend` calls on facade-owned virtual threads,
 * cold `Flow<Page>` pagination, and sequential suspending progress callbacks.
 *
 * Cancelling the calling coroutine immediately aborts all in-flight HTTP exchanges.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=CoroutinesExample --args="alpine:3.21 ./alpine-coroutines"
 * ```
 */
fun main(args: Array<String>): Unit = runBlocking {
    val ref = ImageReference.parse(args.getOrElse(0) { "alpine:3.21" })
    val targetDir = Path.of(args.getOrElse(1) { "./alpine-coroutines" })

    SuspendingRegistryClient {
        credentials { dockerConfig() }
    }.use { client ->
        val image = client.images().resolve(ref)
        println("Resolved $ref -> ${image.digest} (${image.platform})")

        println("First tag page:")
        client.tagPages(ref.repositoryRef, pageSize = 10)
            .take(1)
            .collect { page -> println("  ${page.items}") }

        val pulled = client.images().pull(
            reference = ref,
            target = targetDir,
            platforms = PlatformFilter.current(),
            parallelism = 4,
        ) { event ->
            println("  progress: $event")
        }
        println("Pulled $ref -> $targetDir (${pulled.transferredBytes} bytes)")
    }
}
