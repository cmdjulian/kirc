package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.coroutines.SuspendingDockerDaemon

internal class DeleteCommand : CoreSuspendingCliktCommand(name = "delete") {
    private val auth by AuthOptions()
    private val tls by TlsOptions()
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be deleted without deleting").flag()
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
        val isJson = json || globalConfig().json
        val target = parseImageLocation(targetRaw)
        val (transport, targetName) = when (target) {
            is ImageLocation.RegistryRefLoc -> "docker" to target.reference.toString()
            is ImageLocation.DockerDaemonLoc -> "docker-daemon" to target.reference.toString()
            else -> throw UsageError("delete only supports registry or docker-daemon: targets")
        }
        if (dryRun) {
            if (isJson) {
                println(
                    CliJson.encodeToString(
                        DeleteOutput.serializer(),
                        DeleteOutput(target = targetName, transport = transport, deleted = false, dryRun = true),
                    ),
                )
            } else {
                println("DRY-RUN: would delete $targetName ($transport)")
            }
            return
        }
        when (target) {
            is ImageLocation.RegistryRefLoc -> createClient(auth, tls, listOf(target.reference.registry)).use { client ->
                client.images().deleteManifest(target.reference)
            }

            is ImageLocation.DockerDaemonLoc -> SuspendingDockerDaemon.connect().use { daemon ->
                daemon.remove(target.reference)
            }
        }
        if (isJson) {
            println(
                CliJson.encodeToString(
                    DeleteOutput.serializer(),
                    DeleteOutput(target = targetName, transport = transport, deleted = true, dryRun = false),
                ),
            )
        }
    }
}
