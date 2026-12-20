#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.ContainerConfig
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform

// Usage: kotlinr mutate.main.kts <src-image> <dest-image>
require(args.size >= 2) { "Usage: mutate.main.kts <src-image> <dest-image>" }
val src = ImageReference.parse(args[0])
val dest = ImageReference.parse(args[1])

RegistryClient {
    credentials { dockerConfig() }
    hosts { insecure("localhost:5000") }
}.use { client ->
    val resolved = client.images().resolve(src, Platform.LINUX_AMD64)
    val oldConfig = resolved.config.parsed
    val container = (oldConfig.config ?: ContainerConfig()).let {
        it.copy(
            labels = it.labels.orEmpty() + ("org.example.team" to "platform"),
            env = it.env.orEmpty().filterNot { e -> e.startsWith("APP_ENV=") } + "APP_ENV=production",
        )
    }
    val configBytes = oldConfig.copy(config = container).encode()
    val configBlob = client.pushBlob(dest.repositoryRef, BlobSource.of(configBytes))

    val manifest = resolved.imageManifest.copy(
        config = Descriptor(MediaTypes.OCI_CONFIG, configBlob.digest, configBytes.size.toLong()),
    )
    val pushed = client.putManifest(dest, manifest.encode(), manifest.mediaType ?: MediaTypes.OCI_MANIFEST)
    println("Mutated $src -> $dest (${pushed.digest})")
}
