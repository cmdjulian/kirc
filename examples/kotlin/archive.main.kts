#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.archive.ArchiveOption
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.kotlin.push
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import java.nio.file.Path

// Usage: kotlinr archive.main.kts <archive.tar[.gz|.zst]> [push-dest]
require(args.isNotEmpty()) { "Usage: archive.main.kts <archive.tar[.gz|.zst]> [push-dest]" }
val archivePath = Path.of(args[0])
val pushDest = args.getOrNull(1)?.let(ImageReference::parse)

ImageArchive.open(archivePath, ArchiveOption.VERIFY_DIFF_IDS).use { archive ->
    println("Format: ${archive.format} (${archive.compression})  Tags: ${archive.repoTags()}")
    val meta = archive.metadata(Platform.LINUX_AMD64)
    println("Layers: ${meta.imageManifest.layers.size}  Labels: ${meta.config.parsed.config?.labels}")
    archive.verify()

    if (pushDest != null) {
        RegistryClient {
            credentials { dockerConfig() }
            hosts { insecure("localhost:5000") }
        }.use { client ->
            val result = client.images().push(pushDest, archive.image().source())
            println("Pushed -> $pushDest (${result.root.digest})")
        }
    }
}
