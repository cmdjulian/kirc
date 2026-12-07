package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnauthorizedException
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
fun main(args: Array<String>): Unit = runBlocking {
    configureLogging()
    val cli = KircCli()
    try {
        cli.parse(args)
    } catch (e: CliktError) {
        cli.echoFormattedHelp(e)
        exitProcess(if (e is UsageError) 2 else e.statusCode)
    } catch (e: UnauthorizedException) {
        val hint = if (e.message?.contains("registry-1.docker.io") == true) {
            "authentication required or repository does not exist on docker.io " +
                "(run 'kirc login', or include the registry host e.g. registry.example.com/repo:tag)"
        } else {
            "authentication required or credentials rejected (run 'kirc login <registry>')"
        }
        val err = CliExecutionError("${e.message}\nhint: $hint")
        cli.echoFormattedHelp(err)
        exitProcess(err.statusCode)
    } catch (e: DeniedException) {
        val err = CliExecutionError("${e.message}\nhint: access denied (check repository permissions or run 'kirc login <registry>')")
        cli.echoFormattedHelp(err)
        exitProcess(err.statusCode)
    } catch (e: NotFoundException) {
        val err = CliExecutionError("${e.message}\nhint: image, tag, or manifest does not exist (verify the repository and tag name)")
        cli.echoFormattedHelp(err)
        exitProcess(err.statusCode)
    } catch (e: KircException) {
        val err = CliExecutionError(e.message ?: "registry error")
        cli.echoFormattedHelp(err)
        exitProcess(err.statusCode)
    } catch (e: NoSuchFileException) {
        val target = e.file ?: e.message ?: "unknown path"
        val err = CliExecutionError("file or directory not found: $target")
        cli.echoFormattedHelp(err)
        exitProcess(err.statusCode)
    } catch (e: AccessDeniedException) {
        val target = e.file ?: e.message ?: "unknown path"
        val err = CliExecutionError("permission denied: $target")
        cli.echoFormattedHelp(err)
        exitProcess(err.statusCode)
    } catch (e: IOException) {
        val err = CliExecutionError("I/O error: ${e.message}")
        cli.echoFormattedHelp(err)
        exitProcess(err.statusCode)
    } catch (e: IllegalArgumentException) {
        val err = CliExecutionError(e.message ?: "invalid argument", statusCode = 2)
        cli.echoFormattedHelp(err)
        exitProcess(err.statusCode)
    } catch (_: InterruptedException) {
        val err = CliExecutionError("interrupted", statusCode = 130)
        cli.echoFormattedHelp(err)
        exitProcess(err.statusCode)
    }
}

private fun configureLogging() {
    mapOf(
        "org.slf4j.simpleLogger.defaultLogLevel" to "warn",
        "org.slf4j.simpleLogger.showThreadName" to "false",
    ).forEach { [key, value] -> if (System.getProperty(key) == null) System.setProperty(key, value) }
}
