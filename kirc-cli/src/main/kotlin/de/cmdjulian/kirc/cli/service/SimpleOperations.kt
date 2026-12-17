package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.KircVersion
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.cli.CliVersion
import de.cmdjulian.kirc.cli.DEFAULT_PARALLELISM
import de.cmdjulian.kirc.cli.DeleteOutput
import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.TagOutput
import de.cmdjulian.kirc.cli.VersionOutput
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.parseRef
import de.cmdjulian.kirc.cli.sortTagsNewestFirst
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ErrorCode
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Tag

/** The versions of the kirc CLI and the kirc library it is built on. */
internal fun versionInfo(): VersionOutput = VersionOutput(CliVersion.VERSION, KircVersion.VERSION)

/** Adds [newTag] to the remote [image] without re-uploading blobs; [dryRun] only names what would be tagged. */
internal data class TagRequest(
    val image: String,
    val newTag: String,
    val access: RegistryAccess = RegistryAccess(),
    val dryRun: Boolean = false,
)

/** Tags the image of [request]: the destination names the new tag, the receipt carries the pushed digest. */
internal suspend fun tagImage(request: TagRequest, progress: OperationProgress = OperationProgress.None): TagOutput {
    val src = parseRef(request.image.removePrefix("docker://"))

    @Suppress("SwallowedException")
    val newTag = try {
        Tag(request.newTag)
    } catch (e: IllegalArgumentException) {
        throw InvalidRequestException("invalid tag ${request.newTag}: ${e.message}")
    }
    // without the source digest: the destination names the new tag, its digest is reported once after the push
    val dest = ImageReference(src.registry, src.repository, newTag)
    return createClient(request.access, listOf(src.registry)).use { client ->
        if (request.dryRun) {
            // resolved like the real run, so a missing image fails the dry run too; the digest is what the tag would get
            progress.step("Resolving $src")
            return@use TagOutput(src.toString(), dest.toString(), client.images().manifestDigest(src).toString(), dryRun = true)
        }
        progress.step("Tagging $src as ${newTag.value}")
        val pushed = client.putManifest(dest, client.manifest(src))
        TagOutput(src.toString(), dest.toString(), pushed.digest.toString(), dryRun = false)
    }
}

/**
 * Deletes [target] (a registry image or a `docker-daemon:` image); [dryRun] resolves it and names what would be deleted.
 * A registry tag is deleted as a tag; when the registry deletes manifests by digest only, the manifest is deleted only
 * if no other tag points to it, or with [allTags].
 */
internal data class DeleteRequest(
    val target: String,
    val access: RegistryAccess = RegistryAccess(),
    val dryRun: Boolean = false,
    val allTags: Boolean = false,
)

/**
 * Deletes the image of [request]. [connectDaemon] opens the Docker daemon connection (`DOCKER_HOST`), a fake daemon in
 * tests.
 */
internal suspend fun deleteImage(
    request: DeleteRequest,
    connectDaemon: () -> SuspendingDockerDaemon = { SuspendingDockerDaemon.connect() },
    progress: OperationProgress = OperationProgress.None,
): DeleteOutput = when (val target = parseImageLocation(request.target)) {
    is ImageLocation.RegistryRefLoc -> createClient(request.access, listOf(target.reference.registry)).use { client ->
        RegistryDelete(client, target.reference, request, progress).run()
    }

    is ImageLocation.DockerDaemonLoc -> {
        val name = target.reference.toString()
        if (!request.dryRun) {
            progress.step("Deleting $name")
            connectDaemon().use { daemon -> daemon.remove(target.reference) }
        }
        DeleteOutput(target = name, transport = "docker-daemon", deleted = !request.dryRun, dryRun = request.dryRun)
    }

    else -> throw InvalidRequestException("delete only supports registry or docker-daemon: targets")
}

/** The delete of one registry [reference]: by tag where the registry can, by digest only when nothing else goes along. */
private class RegistryDelete(
    private val client: SuspendingRegistryClient,
    private val reference: ImageReference,
    private val request: DeleteRequest,
    private val progress: OperationProgress,
) {
    private val repo = reference.repositoryRef
    private val tag = reference.tag?.takeIf { reference.digest == null }

    suspend fun run(): DeleteOutput {
        progress.step("Resolving $reference")
        // like the delete itself: a missing tag or manifest fails here, also for a dry run
        val digest = reference.digest ?: client.images().manifestDigest(reference)
        if (request.dryRun) return dryRun(digest)
        if (tag != null) {
            progress.step("Deleting the tag $reference")
            try {
                client.deleteTag(repo, tag)
                return output(digest, "tag", listOf(tag.value), emptyList())
            } catch (e: UnexpectedStatusException) {
                if (!isUnsupported(e)) throw e
            }
        }
        val others = otherTags(digest)
        if (tag != null && others.isNotEmpty() && !request.allTags) throw sharedDigest(digest, others)
        progress.step("Deleting $repo@$digest")
        client.deleteManifest(repo.withDigest(digest))
        return output(digest, "digest", listOfNotNull(tag?.value) + others, emptyList())
    }

    private suspend fun dryRun(digest: Digest): DeleteOutput {
        val others = otherTags(digest)
        return if (tag != null) {
            // whether the registry can delete just the tag shows only when trying: name the tags a digest delete would take
            DeleteOutput(
                reference.toString(),
                "docker",
                deleted = false,
                dryRun = true,
                digest.toString(),
                "tag",
                listOf(tag.value),
                others,
            )
        } else {
            DeleteOutput(reference.toString(), "docker", deleted = false, dryRun = true, digest.toString(), "digest", others, emptyList())
        }
    }

    /** The tags other than [tag] that point to [digest]. */
    private suspend fun otherTags(digest: Digest): List<String> {
        progress.step("Listing the tags of $repo")
        val tags = sortTagsNewestFirst(client.tags(repo)).filter { it != tag?.value && !isAttachedTag(it) }
        return tagsPointingTo(client, repo, tags, digest, DEFAULT_PARALLELISM, maxChecks = 0, progress).first
    }

    private fun output(digest: Digest, method: String, deleted: List<String>, others: List<String>) =
        DeleteOutput(reference.toString(), "docker", deleted = true, dryRun = false, digest.toString(), method, deleted, others)

    private fun sharedDigest(digest: Digest, others: List<String>) = OperationFailedException(
        "$repo deletes manifests by digest only, and $digest is also tagged ${others.joinToString()}: deleting it would " +
            "delete those tags too\nhint: pass --all-tags (MCP: allTags) to delete them all, or delete $repo@$digest",
    )
}

/** Whether [e] is a registry refusing to delete a tag as such (it deletes manifests by digest only). */
private fun isUnsupported(e: UnexpectedStatusException): Boolean =
    e.statusCode == HTTP_BAD_REQUEST || e.statusCode == HTTP_METHOD_NOT_ALLOWED || ErrorCode.UNSUPPORTED in e.errorCodes

private const val HTTP_BAD_REQUEST = 400
private const val HTTP_METHOD_NOT_ALLOWED = 405
