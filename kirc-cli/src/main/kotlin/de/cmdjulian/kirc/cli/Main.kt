package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.cli.service.INTERRUPTED_STATUS
import de.cmdjulian.kirc.cli.service.OperationFailure
import de.cmdjulian.kirc.cli.service.describeFailure
import de.cmdjulian.kirc.cli.service.splitMessageAndHint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.util.Properties
import kotlin.system.exitProcess

/**
 * `kirc`, a Skopeo/crane-style registry CLI built on `kirc`, `kirc-kotlin`, `kirc-coroutines`, and Clikt.
 */
// runBlocking binds the CLI's ContinuationInterceptor to the main platform thread so Mordant's
// GraalVM TerminalDetection (StackValue) never runs on a virtual thread after coroutine suspension.
//
// The command runs as a child job that a shutdown hook cancels on Ctrl+C / SIGTERM (see cancelOnShutdown), so the
// library's finally blocks delete their temp files before the JVM halts, and in --json mode writes the `interrupted`
// error. Exit codes are applied outside runBlocking; on a signal the JVM exits with 128 + signal (130 for SIGINT, 143 for
// SIGTERM) while it runs the hook, so the 130 below only applies to a cancellation without a signal.
fun main(args: Array<String>) {
    applySystemPropertyDefaults(System.getProperties())
    val status = runBlocking {
        val command = async { runCli(args) }
        val hook = cancelOnShutdown(command) { reportInterrupted(args, System.err) }
        try {
            command.await()
        } catch (_: CancellationException) {
            INTERRUPTED_STATUS
        } finally {
            // throws IllegalStateException while the JVM is already shutting down; the hook then runs anyway
            val _ = runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        }
    }
    if (status != 0) exitProcess(status)
}

internal suspend fun runCli(args: Array<String>, errOut: PrintStream = System.err, cli: KircCli = KircCli()): Int {
    val globalConfig = cli.globalConfig
    val jsonMode = { isJsonRequested(args, globalConfig) }
    return try {
        cli.parse(args)
        0
    } catch (e: CliktError) {
        handleCliktError(cli, errOut, jsonMode(), e)
    } catch (e: Exception) {
        val failure = describeFailure(e) ?: throw e
        reportExecutionError(cli, errOut, jsonMode(), failure)
    }
}

/** Writes the `interrupted` JSON error for a command stopped by SIGINT/SIGTERM; plain output stays quiet like Ctrl+C. */
internal fun reportInterrupted(args: Array<String>, errOut: PrintStream) {
    if (isJsonRequested(args, GlobalCliConfig())) {
        emitJsonError(errOut, CliErrorOutput("interrupted", "interrupted by a shutdown signal", null, INTERRUPTED_STATUS))
    }
}

private fun handleCliktError(cli: KircCli, errOut: PrintStream, jsonMode: Boolean, e: CliktError): Int {
    val code = if (e is UsageError) 2 else e.statusCode
    // a verdict (scan --fail-on, verify, dive --ci): the command already printed why, only the exit code is left
    if (e is ProgramResult) return code
    // a usage error a command raises while it runs knows no command: show the usage of the one that ran, not kirc's
    if (e is UsageError && e.context == null) e.context = invokedContext(cli)
    if ((e is UsageError || e.printError) && jsonMode) {
        val (type, rawMsg) = when (e) {
            is CliExecutionError -> "execution_error" to e.message.orEmpty().removePrefix("kirc: ")
            is UsageError -> "usage_error" to formatUsageError(cli, e)
            else -> "cli_error" to e.message.orEmpty()
        }
        val (msg, hint) = splitMessageAndHint(rawMsg)
        emitJsonError(errOut, CliErrorOutput(type, msg, hint, code))
        return code
    }
    cli.echoFormattedHelp(e)
    return code
}

/** The context of the innermost subcommand [cli] ran (`kirc artifact cat`), `null` before parsing got that far. */
private fun invokedContext(cli: KircCli): Context? {
    var context = runCatching { cli.currentContext }.getOrNull() ?: return null
    while (true) {
        val sub = context.invokedSubcommand ?: return context
        context = runCatching { sub.currentContext }.getOrNull() ?: return context
    }
}

/** Reports [failure] as the `--json` error receipt or, without `--json`, as `kirc: <message>` (and its hint). */
private fun reportExecutionError(cli: KircCli, errOut: PrintStream, jsonMode: Boolean, failure: OperationFailure): Int {
    if (jsonMode) {
        emitJsonError(errOut, CliErrorOutput(failure.error, failure.message, failure.hint, failure.exitCode))
    } else {
        val (message, hint) = failure.message to failure.hint
        // messages carry registry, archive and layout text: escape control characters before they reach the terminal
        val text = sanitizeForTerminal(if (hint != null) "$message\nhint: $hint" else message, keepTabs = true, keepNewlines = true)
        cli.echoFormattedHelp(CliExecutionError(text, statusCode = failure.exitCode))
    }
    return failure.exitCode
}

private fun emitJsonError(errOut: PrintStream, output: CliErrorOutput) {
    errOut.println(CliJson.encodeToString(CliErrorOutput.serializer(), output))
}

private fun formatUsageError(cli: KircCli, e: UsageError): String {
    e.message?.takeIf { it.isNotBlank() }?.let { return it }
    val formatted = cli.getFormattedHelp(e).orEmpty()
    val errorMarker = "\nError: "
    val idx = formatted.indexOf(errorMarker)
    return if (idx >= 0) formatted.substring(idx + errorMarker.length).trim() else formatted.trim()
}

/** The options of [KircCli] itself; none takes a value, so the first other argument is the subcommand. */
private val GLOBAL_FLAGS = setOf("--debug", "-q", "--quiet", "--no-input", "--json")

internal fun isJsonRequested(args: Array<String>, globalConfig: GlobalCliConfig): Boolean {
    if (globalConfig.json) return true
    // `list-tags` expands to `ls --json` wherever the subcommand stands, also after global options
    if (args.firstOrNull { it !in GLOBAL_FLAGS } == "list-tags") return true
    for (i in args.indices) {
        val arg = args[i]
        if (arg == "--json" || arg == "--output-format=json") return true
        if (arg == "--output-format" && i + 1 < args.size && args[i + 1] == "json") return true
    }
    return false
}

/**
 * Sets the CLI's defaults in [properties] (the system properties), keeping any the user set with `-D`: a quiet simple
 * logger, and a 64 KiB I/O buffer for the JDK `HttpClient` instead of 16 KiB. The buffer is read once, when the
 * `HttpClient` classes load, so this must run before the first request. With 64 KiB a registry-to-registry copy of a
 * 512 MiB layer takes ~30% less time (native 1.88 s -> 1.31 s, JVM 3.65 s -> 2.93 s); larger buffers are slower in
 * the native binary. The library leaves this JVM-wide setting to the application.
 */
internal fun applySystemPropertyDefaults(properties: Properties) {
    mapOf(
        "org.slf4j.simpleLogger.defaultLogLevel" to "warn",
        // kotlin-logging prints "kotlin-logging: initializing..." to stdout on first use; stdout is for results only
        "kotlin-logging.logStartupMessage" to "false",
        "org.slf4j.simpleLogger.showThreadName" to "false",
        "jdk.httpclient.bufsize" to "65536",
    ).forEach { [key, value] -> if (properties.getProperty(key) == null) properties.setProperty(key, value) }
}
