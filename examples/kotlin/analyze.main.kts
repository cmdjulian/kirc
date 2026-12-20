#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")
@file:DependsOn("org.apache.commons:commons-compress:1.28.0")

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import java.io.BufferedInputStream
import java.util.zip.GZIPInputStream

// Usage: kotlinr analyze.main.kts [image] [file-path]
val ref = ImageReference.parse(args.getOrElse(0) { "alpine:3.21" })
val target = args.getOrElse(1) { "etc/alpine-release" }.removePrefix("/")

RegistryClient { credentials { dockerConfig() } }.use { client ->
    val layers = client.images().resolve(ref, Platform.LINUX_AMD64).imageManifest.layers
    for (layer in layers.reversed()) {
        val text = client.blob(ref.repositoryRef, layer.digest).use { raw ->
            val stream = if (layer.mediaType.endsWith("+gzip")) GZIPInputStream(BufferedInputStream(raw)) else BufferedInputStream(raw)
            TarArchiveInputStream(stream).use { tar ->
                generateSequence { tar.nextEntry }
                    .firstOrNull { it.name.removePrefix("./") == target }
                    ?.let { entry ->
                        if (entry.isSymbolicLink) "/$target -> ${entry.linkName}\n"
                        else tar.readBytes().decodeToString()
                    }
            }
        }
        if (text != null) return@use print(text)
    }
    println("Not found: /$target")
}
