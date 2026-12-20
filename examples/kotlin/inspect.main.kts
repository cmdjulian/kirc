#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform

// Usage: kotlinr inspect.main.kts [image] [platform]
val ref = ImageReference.parse(args.getOrElse(0) { "alpine:3.21" })
val platform = args.getOrNull(1)?.let(Platform::parse) ?: Platform.LINUX_AMD64

RegistryClient { credentials { dockerConfig() } }.use { client ->
    val image = client.images().resolve(ref, platform)
    val config = image.config.parsed
    println("Image:    $ref")
    println("Digest:   ${image.digest}")
    println("Platform: ${image.platform}")
    println("Created:  ${config.created ?: "n/a"}")
    println("Cmd:      ${config.config?.cmd}")
    println("Labels:   ${config.config?.labels.orEmpty()}")
    println("Layers:   ${image.imageManifest.layers.size}")
}
