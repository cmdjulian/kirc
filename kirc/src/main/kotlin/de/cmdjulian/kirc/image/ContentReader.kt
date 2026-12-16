package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.ConfigResponse
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.RepositoryRef

/** Reads manifests and configs for a [Resolver]; implementations verify what they return. */
internal interface ContentReader {
    fun manifest(descriptor: Descriptor): ManifestResponse

    fun config(descriptor: Descriptor): ConfigResponse
}

/** Reads from [repository] through [client]. */
internal class RegistryReader(private val client: RegistryClient, private val repository: RepositoryRef) : ContentReader {
    override fun manifest(descriptor: Descriptor): ManifestResponse {
        val response = client.manifest(repository.withDigest(descriptor.digest))
        // the registry's Content-Type may be missing or generic; the descriptor knows the type
        return if (isKnownManifestType(response.contentType)) {
            response
        } else {
            ManifestResponse(
                response.rawBytes,
                descriptor.mediaType,
                descriptor.digest,
            )
        }
    }

    override fun config(descriptor: Descriptor): ConfigResponse {
        descriptor.decodeData()?.let { return ConfigResponse(it, descriptor.digest) }
        checkConfigSize(descriptor)
        // held in memory, so a corrupt cached config is downloaded again instead of failing the resolve
        val bytes = client.blobBytes(repository, descriptor, ManifestResponse.MAX_SIZE + 1)
        return ConfigResponse(bytes, descriptor.digest)
    }
}

/** Reads from an [ImageSource]. */
internal class SourceReader(private val source: ImageSource) : ContentReader {
    override fun manifest(descriptor: Descriptor): ManifestResponse =
        ManifestResponse(source.manifest(descriptor), descriptor.mediaType, descriptor.digest)

    override fun config(descriptor: Descriptor): ConfigResponse {
        descriptor.decodeData()?.let { return ConfigResponse(it, descriptor.digest) }
        checkConfigSize(descriptor)
        val bytes = source.blob(descriptor).open(0).use { it.readNBytes(ManifestResponse.MAX_SIZE + 1) }
        return ConfigResponse(bytes, descriptor.digest)
    }
}

private fun checkConfigSize(descriptor: Descriptor) {
    if (descriptor.size > ManifestResponse.MAX_SIZE) {
        throw InvalidManifestException(
            "config ${descriptor.digest} too large: ${descriptor.size} bytes, at most ${ManifestResponse.MAX_SIZE} are allowed",
        )
    }
}

private fun isKnownManifestType(contentType: String?): Boolean =
    contentType?.substringBefore(';')?.trim()?.lowercase() in MediaTypes.MANIFEST_TYPES
