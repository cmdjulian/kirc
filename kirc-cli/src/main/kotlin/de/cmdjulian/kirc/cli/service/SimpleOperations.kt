package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.KircVersion
import de.cmdjulian.kirc.cli.CliVersion
import de.cmdjulian.kirc.cli.DeleteOutput
import de.cmdjulian.kirc.cli.ImageLocation
import de.cmdjulian.kirc.cli.TagOutput
import de.cmdjulian.kirc.cli.VersionOutput
import de.cmdjulian.kirc.cli.parseImageLocation
import de.cmdjulian.kirc.cli.parseRef
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon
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
    if (request.dryRun) return TagOutput(src.toString(), dest.toString(), dryRun = true)
    progress.step("Tagging $src as ${newTag.value}")
    return createClient(request.access, listOf(src.registry)).use { client ->
        val pushed = client.putManifest(dest, client.manifest(src))
        TagOutput(src.toString(), dest.toString(), pushed.digest.toString(), dryRun = false)
    }
}

/** Deletes [target] (a registry image or a `docker-daemon:` image); [dryRun] only names what would be deleted. */
internal data class DeleteRequest(val target: String, val access: RegistryAccess = RegistryAccess(), val dryRun: Boolean = false)

/**
 * Deletes the image of [request]. [connectDaemon] opens the Docker daemon connection (`DOCKER_HOST`), a fake daemon in
 * tests.
 */
internal suspend fun deleteImage(
    request: DeleteRequest,
    connectDaemon: () -> SuspendingDockerDaemon = { SuspendingDockerDaemon.connect() },
    progress: OperationProgress = OperationProgress.None,
): DeleteOutput {
    val target = parseImageLocation(request.target)
    val (transport, targetName) = when (target) {
        is ImageLocation.RegistryRefLoc -> "docker" to target.reference.toString()
        is ImageLocation.DockerDaemonLoc -> "docker-daemon" to target.reference.toString()
        else -> throw InvalidRequestException("delete only supports registry or docker-daemon: targets")
    }
    if (request.dryRun) return DeleteOutput(target = targetName, transport = transport, deleted = false, dryRun = true)
    progress.step("Deleting $targetName")
    when (target) {
        is ImageLocation.RegistryRefLoc -> createClient(request.access, listOf(target.reference.registry)).use { client ->
            client.images().deleteManifest(target.reference)
        }

        is ImageLocation.DockerDaemonLoc -> connectDaemon().use { daemon -> daemon.remove(target.reference) }
    }
    return DeleteOutput(target = targetName, transport = transport, deleted = true, dryRun = false)
}
