package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnauthorizedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.io.PrintStream
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import kotlin.system.exitProcess

internal class CliExecutionError(message: String, statusCode: Int = 1) :
    PrintMessage("kirc: $message", statusCode = statusCode, printError = true)

/**
 * `kirc`, a Skopeo/crane-style registry CLI built on `kirc`, `kirc-kotlin`, `kirc-coroutines`, and Clikt.
 */
// runBlocking binds the CLI's ContinuationInterceptor to the main platform thread so Mordant's
// GraalVM TerminalDetection (StackValue) never runs on a virtual thread after coroutine suspension.
//
// The command runs as a child job that a shutdown hook cancels on Ctrl+C / SIGTERM (see cancelOnShutdown), so the
// library's finally blocks delete their temp files before the JVM halts. Exit codes are applied outside runBlocking.
fun main(args: Array<String>) {
    configureLogging()
    val status = runBlocking {
        val command = async { runCli(args) }
        val hook = cancelOnShutdown(command)
        try {
            command.await()
        } catch (_: CancellationException) {
            130
        } finally {
            // throws IllegalStateException while the JVM is already shutting down; the hook then runs anyway
            runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
        }
    }
    if (status != 0) exitProcess(status)
}

internal suspend fun runCli(args: Array<String>, errOut: PrintStream = System.err): Int {
    val globalConfig = GlobalCliConfig()
    val cli = KircCli(globalConfig)
    val jsonMode = { isJsonRequested(args, globalConfig) }
    try {
        cli.parse(args)
        return 0
    } catch (e: CliktError) {
        if ((e is UsageError || e.printError) && jsonMode()) {
            val code = if (e is UsageError) 2 else e.statusCode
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
        return if (e is UsageError) 2 else e.statusCode
    } catch (e: UnauthorizedException) {
        val hint = if (e.message?.contains("registry-1.docker.io") == true) {
            "authentication required or repository does not exist on docker.io " +
                "(run 'kirc login', or include the registry host e.g. registry.example.com/repo:tag)"
        } else {
            "authentication required or credentials rejected (run 'kirc login <registry>')"
        }
        return reportExecutionError(cli, errOut, jsonMode(), "unauthorized", e.message ?: "unauthorized", hint, 1)
    } catch (e: DeniedException) {
        val hint = "access denied (check repository permissions or run 'kirc login <registry>')"
        return reportExecutionError(cli, errOut, jsonMode(), "denied", e.message ?: "access denied", hint, 1)
    } catch (e: NotFoundException) {
        val hint = "image, tag, or manifest does not exist (verify the repository and tag name)"
        return reportExecutionError(cli, errOut, jsonMode(), "not_found", e.message ?: "not found", hint, 1)
    } catch (e: KircException) {
        return reportExecutionError(cli, errOut, jsonMode(), "registry_error", e.message ?: "registry error", null, 1)
    } catch (e: NoSuchFileException) {
        val target = e.file ?: e.message ?: "unknown path"
        return reportExecutionError(cli, errOut, jsonMode(), "file_not_found", "file or directory not found: $target", null, 1)
    } catch (e: AccessDeniedException) {
        val target = e.file ?: e.message ?: "unknown path"
        return reportExecutionError(cli, errOut, jsonMode(), "permission_denied", "permission denied: $target", null, 1)
    } catch (e: IOException) {
        return reportExecutionError(cli, errOut, jsonMode(), "io_error", "I/O error: ${e.message}", null, 1)
    } catch (e: IllegalArgumentException) {
        return reportExecutionError(cli, errOut, jsonMode(), "usage_error", e.message ?: "invalid argument", null, 2)
    } catch (_: InterruptedException) {
        return reportExecutionError(cli, errOut, jsonMode(), "interrupted", "interrupted", null, 130)
    }
}

private fun reportExecutionError(
    cli: KircCli,
    errOut: PrintStream,
    jsonMode: Boolean,
    errorType: String,
    message: String,
    hint: String?,
    statusCode: Int,
): Int {
    if (jsonMode) {
        emitJsonError(errOut, CliErrorOutput(errorType, message, hint, statusCode))
    } else {
        val text = if (hint != null) "$message\nhint: $hint" else message
        cli.echoFormattedHelp(CliExecutionError(text, statusCode = statusCode))
    }
    return statusCode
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

private fun splitMessageAndHint(raw: String): Pair<String, String?> {
    val marker = "\nhint: "
    val idx = raw.indexOf(marker)
    return if (idx >= 0) {
        raw.substring(0, idx) to raw.substring(idx + marker.length)
    } else {
        raw to null
    }
}

internal fun isJsonRequested(args: Array<String>, globalConfig: GlobalCliConfig): Boolean {
    if (globalConfig.json) return true
    for (i in args.indices) {
        val arg = args[i]
        if (arg == "--json" || arg == "--output-format=json") return true
        if (arg == "--output-format" && i + 1 < args.size && args[i + 1] == "json") return true
        if (arg == "list-tags" && i == 0) return true
    }
    return false
}

private fun configureLogging() {
    mapOf(
        "org.slf4j.simpleLogger.defaultLogLevel" to "warn",
        "org.slf4j.simpleLogger.showThreadName" to "false",
    ).forEach { [key, value] -> if (System.getProperty(key) == null) System.setProperty(key, value) }
}
