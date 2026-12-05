package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon

internal class DeleteCommand : CoreSuspendingCliktCommand(name = "delete") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val targetRaw: String by argument("IMAGE", help = "Image to delete")

    override fun help(context: Context): String = "Delete an image from a registry or the Docker daemon."

    override fun helpEpilog(context: Context): String = """
        |**Transports** (unprefixed defaults to registry):
        |
        || Prefix | Target | Example |
        ||---|---|---|
        || (none) / docker:// | Remote OCI/Docker registry | alpine:3.21 |
        || docker-daemon: | Local Docker daemon via socket | docker-daemon:alpine:3.21 |
    """.trimMargin()

    override suspend fun run() {
        when (val target = parseImageLocation(targetRaw)) {
            is ImageLocation.RegistryRefLoc -> createClient(auth, tls.verifyTls).use { client ->
                client.images().deleteManifest(target.reference)
            }

            is ImageLocation.DockerDaemonLoc -> SuspendingDockerDaemon.connect().use { daemon ->
                daemon.remove(target.reference)
            }

            else -> throw UsageError("delete only supports registry or docker-daemon: targets")
        }
    }
}
