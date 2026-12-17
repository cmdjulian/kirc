package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import de.cmdjulian.kirc.cli.service.IndexCreateRequest
import de.cmdjulian.kirc.cli.service.createIndex

internal class IndexCommand : CoreSuspendingCliktCommand(name = "index") {
    init {
        registerQuietOption()
    }

    init {
        subcommands(IndexCreateCommand())
    }

    override fun help(context: Context): String = "Create multi-platform image indexes."

    override suspend fun run() = Unit
}

private class IndexCreateCommand : CoreSuspendingCliktCommand(name = "create") {
    init {
        registerQuietOption()
    }

    private val auth by AuthOptions()
    private val srcAuth by AuthOptions("src-")
    private val destAuth by AuthOptions("dest-")
    private val tls by TlsOptions()
    private val cache by CacheOptions()
    private val platform by PlatformOptions(default = "all platforms")
    private val json: Boolean by option("--json", help = "Output structured JSON receipt").flag()
    private val dryRun: Boolean by option("--dry-run", help = "Print what would be created without modifying the registry").flag()
    private val destinationRaw: String by argument("DESTINATION", help = "Destination index reference")
    private val sourcesRaw: List<String> by argument("SOURCE", help = "Source image references").multiple(required = true)

    override fun help(context: Context): String =
        "Merge platform manifests into one OCI image index. Multi-platform sources contribute all their manifests " +
            "(or those of --platform); a platform may come from one source only."

    override suspend fun run() {
        val config = loadConfig()
        val isJson = json || globalConfig().json
        val request = IndexCreateRequest(
            destination = destinationRaw,
            sources = sourcesRaw,
            platforms = platform.platforms,
            auth = auth.settings(config),
            srcAuth = srcAuth.settings(config),
            destAuth = destAuth.settings(config),
            insecure = tls.insecure,
            dryRun = dryRun,
            cache = cache.cache(config),
        )
        val receipt = progressView(silent = isJson).track { usageErrors { createIndex(request, it) } }
        when {
            isJson -> println(CliJson.encodeToString(IndexCreateOutput.serializer(), receipt))
            receipt.dryRun -> println("DRY-RUN: would create index ${receipt.destination} from ${receipt.sources.joinToString(", ")}")
            else -> println("${receipt.destination}@${receipt.digest}")
        }
    }
}
