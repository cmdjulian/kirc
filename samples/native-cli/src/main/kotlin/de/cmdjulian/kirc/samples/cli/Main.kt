package de.cmdjulian.kirc.samples.cli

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

private suspend fun runCli(args: Array<String>): Int {
    val cli = KircCli()
    try {
        cli.parse(args)
        return 0
    } catch (e: CliktError) {
        cli.echoFormattedHelp(e)
        return if (e is UsageError) 2 else e.statusCode
    } catch (e: UnauthorizedException) {
        val hint = if (e.message?.contains("registry-1.docker.io") == true) {
            "authentication required or repository does not exist on docker.io " +
                "(run 'kirc login', or include the registry host e.g. registry.example.com/repo:tag)"
        } else {
            "authentication required or credentials rejected (run 'kirc login <registry>')"
        }
        val err = CliExecutionError("${e.message}\nhint: $hint")
        cli.echoFormattedHelp(err)
        return err.statusCode
    } catch (e: DeniedException) {
        val err = CliExecutionError("${e.message}\nhint: access denied (check repository permissions or run 'kirc login <registry>')")
        cli.echoFormattedHelp(err)
        return err.statusCode
    } catch (e: NotFoundException) {
        val err = CliExecutionError("${e.message}\nhint: image, tag, or manifest does not exist (verify the repository and tag name)")
        cli.echoFormattedHelp(err)
        return err.statusCode
    } catch (e: KircException) {
        val err = CliExecutionError(e.message ?: "registry error")
        cli.echoFormattedHelp(err)
        return err.statusCode
    } catch (e: NoSuchFileException) {
        val target = e.file ?: e.message ?: "unknown path"
        val err = CliExecutionError("file or directory not found: $target")
        cli.echoFormattedHelp(err)
        return err.statusCode
    } catch (e: AccessDeniedException) {
        val target = e.file ?: e.message ?: "unknown path"
        val err = CliExecutionError("permission denied: $target")
        cli.echoFormattedHelp(err)
        return err.statusCode
    } catch (e: IOException) {
        val err = CliExecutionError("I/O error: ${e.message}")
        cli.echoFormattedHelp(err)
        return err.statusCode
    } catch (e: IllegalArgumentException) {
        val err = CliExecutionError(e.message ?: "invalid argument", statusCode = 2)
        cli.echoFormattedHelp(err)
        return err.statusCode
    } catch (_: InterruptedException) {
        val err = CliExecutionError("interrupted", statusCode = 130)
        cli.echoFormattedHelp(err)
        return err.statusCode
    }
}

private fun configureLogging() {
    mapOf(
        "org.slf4j.simpleLogger.defaultLogLevel" to "warn",
        "org.slf4j.simpleLogger.showThreadName" to "false",
    ).forEach { [key, value] -> if (System.getProperty(key) == null) System.setProperty(key, value) }
}
