#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform

// Usage: kotlinr diff.main.kts [image-a] [image-b]
val first = ImageReference.parse(args.getOrElse(0) { "alpine:3.20" })
val second = ImageReference.parse(args.getOrElse(1) { "alpine:3.21" })

RegistryClient { credentials { dockerConfig() } }.use { client ->
    val a = client.images().resolve(first, Platform.LINUX_AMD64)
    val b = client.images().resolve(second, Platform.LINUX_AMD64)
    val sizeA = a.imageManifest.layers.sumOf { it.size }
    val sizeB = b.imageManifest.layers.sumOf { it.size }
    val layersA = a.imageManifest.layers.map { it.digest }.toSet()
    val layersB = b.imageManifest.layers.map { it.digest }.toSet()

    println("Diff $first -> $second")
    println("  Size:    $sizeA -> $sizeB bytes (delta: ${sizeB - sizeA})")
    println("  Shared:  ${(layersA intersect layersB).size}")
    println("  Added:   ${(layersB - layersA).size}")
    println("  Removed: ${(layersA - layersB).size}")
}
