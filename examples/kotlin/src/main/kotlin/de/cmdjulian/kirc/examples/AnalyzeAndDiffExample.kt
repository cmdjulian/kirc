package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.util.zip.GZIPInputStream

/**
 * Mirrors `kirc analyze files`, `kirc analyze file`, and `kirc diff`:
 * streams image layers directly from a registry through verifying `InputStream`s (bounded memory)
 * to inspect files without pulling the whole image, and compares two images' sizes, layers, and labels.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=AnalyzeAndDiffExample --args="alpine:3.21 /etc/os-release"
 * ./gradlew run -Pexample=AnalyzeAndDiffExample --args="diff alpine:3.20 alpine:3.21"
 * ```
 */
fun main(args: Array<String>) {
    RegistryClient {
        credentials { dockerConfig() }
    }.use { client ->
        if (args.firstOrNull() == "diff" && args.size >= 3) {
            diffImages(client, ImageReference.parse(args[1]), ImageReference.parse(args[2]))
            return
        }

        val ref = ImageReference.parse(args.getOrElse(0) { "alpine:3.21" })
        val targetPath = args.getOrElse(1) { "etc/os-release" }.removePrefix("/")
        val resolved = client.images().resolve(ref, Platform.LINUX_AMD64)

        // Read layers from top to bottom and stop as soon as the requested file is found
        val layers = resolved.imageManifest.layers
        for (i in layers.indices.reversed()) {
            val layer = layers[i]
            val found = client.blob(ref.repositoryRef, layer.digest).use { raw ->
                val tarStream = if (layer.mediaType.endsWith("+gzip")) {
                    TarArchiveInputStream(GZIPInputStream(BufferedInputStream(raw)))
                } else {
                    TarArchiveInputStream(BufferedInputStream(raw))
                }
                tarStream.use { tar ->
                    generateSequence { tar.nextEntry }
                        .firstOrNull { it.name.removePrefix("./") == targetPath }
                        ?.let { tar.readBytes().decodeToString() }
                }
            }
            if (found != null) {
                println("Found /$targetPath in layer [$i] (${layer.digest}):")
                println(found)
                return
            }
        }
        println("File /$targetPath not found in $ref")
    }
}

private fun diffImages(client: RegistryClient, first: ImageReference, second: ImageReference) {
    val a = client.images().resolve(first, Platform.LINUX_AMD64)
    val b = client.images().resolve(second, Platform.LINUX_AMD64)

    val sizeA = a.imageManifest.layers.sumOf { it.size }
    val sizeB = b.imageManifest.layers.sumOf { it.size }
    val layersA = a.imageManifest.layers.map { it.digest }.toSet()
    val layersB = b.imageManifest.layers.map { it.digest }.toSet()

    println("Diff $first -> $second")
    println("  Compressed size: $sizeA -> $sizeB bytes (delta: ${sizeB - sizeA})")
    println("  Shared layers:   ${(layersA intersect layersB).size}")
    println("  Added layers:    ${(layersB - layersA).size}")
    println("  Removed layers:  ${(layersA - layersB).size}")

    val labelsA = a.config.parsed.config?.labels.orEmpty()
    val labelsB = b.config.parsed.config?.labels.orEmpty()
    val changedKeys = (labelsA.keys + labelsB.keys).filter { labelsA[it] != labelsB[it] }.sorted()
    if (changedKeys.isNotEmpty()) {
        println("  Changed labels:")
        changedKeys.forEach { key ->
            println("    $key: ${labelsA[key]} -> ${labelsB[key]}")
        }
    }
}
