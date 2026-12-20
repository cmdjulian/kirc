#!/usr/bin/env kotlinr
@file:DependsOn("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import java.nio.file.Files
import java.nio.file.Path

// Usage: kotlinr artifact.main.kts <subject-image> [file] [media-type]
require(args.isNotEmpty()) { "Usage: artifact.main.kts <subject-image> [file] [media-type]" }
val subjectRef = ImageReference.parse(args[0])
val file = args.getOrNull(1)?.let(Path::of)
val mediaType = args.getOrElse(2) { "application/spdx+json" }

RegistryClient {
    credentials { dockerConfig() }
    hosts { insecure("localhost:5000") }
}.use { client ->
    val subject = client.headManifest(subjectRef) ?: error("Not found: $subjectRef")

    if (file != null) {
        val bytes = Files.readAllBytes(file)
        val blob = client.pushBlob(subjectRef.repositoryRef, BlobSource.of(bytes))
        val empty = client.pushBlob(subjectRef.repositoryRef, BlobSource.of("{}".toByteArray()))
        val title = mapOf("org.opencontainers.image.title" to file.fileName.toString())
        val manifest = ImageManifest(
            mediaType = MediaTypes.OCI_MANIFEST,
            artifactType = mediaType,
            config = Descriptor(MediaTypes.OCI_EMPTY, empty.digest, 2),
            layers = listOf(Descriptor(mediaType, blob.digest, bytes.size.toLong(), annotations = title)),
            subject = subject,
            annotations = title,
        ).encode()
        val pushed = client.putManifest(subjectRef.repositoryRef.withDigest(Digest.of(manifest)), manifest, MediaTypes.OCI_MANIFEST)
        println("Attached ${pushed.digest} -> ${subject.digest}")
    }

    client.referrers(subjectRef.repositoryRef, subject.digest).forEach {
        println("Referrer: ${it.digest}  ${it.artifactType ?: it.mediaType}  (${it.size} bytes)")
    }
}
