package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.kotlin.copy
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.RepositoryRef
import de.cmdjulian.kirc.model.Tag

/**
 * Mirrors `kirc sync`: mirrors all tags of a source repository matching a regex to a destination repository.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=SyncExample --args="docker.io/library/alpine localhost:5000/mirror/alpine ^3\.21"
 * ```
 */
fun main(args: Array<String>) {
    require(args.size >= 2) { "Usage: SyncExample <src-repo> <dest-repo> [tag-regex]" }
    val srcRepo = RepositoryRef.parse(args[0])
    val destRepo = RepositoryRef.parse(args[1])
    val tagRegex = args.getOrNull(2)?.let(::Regex)

    RegistryClient {
        credentials { dockerConfig() }
        hosts { insecure("localhost:5000") }
        transfers { maxParallel = 8 }
    }.use { client ->
        val tags = client.tags(srcRepo)
            .filter { tag -> tagRegex == null || tagRegex.containsMatchIn(tag) }
            .sorted()

        println("Syncing ${tags.size} tag(s) from $srcRepo -> $destRepo")
        tags.forEach { tagName ->
            val src = srcRepo.withTag(Tag(tagName))
            val dest = destRepo.withTag(Tag(tagName))
            val result = client.images().copy(
                source = src,
                destination = dest,
                platforms = PlatformFilter.all(),
                parallelism = 4,
            )
            println("  synced $tagName (${result.digest}, ${result.transferredBytes} bytes)")
        }
    }
}
