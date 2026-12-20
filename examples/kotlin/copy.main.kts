#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.kotlin.copy
import de.cmdjulian.kirc.kotlin.export
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.kotlin.pull
import de.cmdjulian.kirc.model.ImageReference
import java.nio.file.Path

// Usage: kotlinr copy.main.kts <src> <dest>
// dest: ./layout | oci:./layout | ./app.tar.zst | docker-daemon:app:dev | registry/repo:tag
val src = ImageReference.parse(args.getOrElse(0) { "alpine:3.21" })
val dest = args.getOrElse(1) { "./alpine-layout" }

RegistryClient {
    credentials { dockerConfig() }
    hosts { insecure("localhost:5000") }
}.use { client ->
    val result = when {
        dest.endsWith(".tar.zst") || dest.endsWith(".tar.gz") || dest.endsWith(".tar") -> {
            val compression = if (dest.endsWith(".zst")) Compression.ZSTD else if (dest.endsWith(".gz")) Compression.GZIP else Compression.NONE
            client.images().export(src, Path.of(dest), ArchiveFormat.DOCKER_25, compression, PlatformFilter.all())
        }
        dest.startsWith("docker-daemon:") -> DockerDaemon.connect().use { it.load(client, src) }
        dest.startsWith("./") || dest.startsWith("/") || dest.startsWith("oci:") ->
            client.images().pull(src, Path.of(dest.removePrefix("oci:")), PlatformFilter.all())
        else -> client.images().copy(src, ImageReference.parse(dest), PlatformFilter.all(), referrers = true)
    }
    println("Copied $src -> $dest (${result.root.digest}, ${result.transferredBytes} bytes)")
}
