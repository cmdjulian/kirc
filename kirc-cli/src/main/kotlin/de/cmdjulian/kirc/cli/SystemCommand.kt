package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands

/** `kirc system`: local cache and configuration management. */
internal class SystemCommand : CoreSuspendingCliktCommand(name = "system") {
    init {
        registerQuietOption()
        subcommands(CacheCommand(), ConfigCommand())
    }

    override fun help(context: Context): String = "Manage kirc's local blob cache and configuration."

    override suspend fun run() = Unit
}
