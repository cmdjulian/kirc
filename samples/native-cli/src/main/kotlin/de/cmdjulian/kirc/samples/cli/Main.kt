package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.UnauthorizedException
import java.io.IOException
import kotlin.system.exitProcess

/**
 * `kirc`, a Skopeo/crane-style registry CLI built on `kirc`, `kirc-kotlin`, `kirc-coroutines`, and Clikt.
 */
suspend fun main(args: Array<String>) {
    configureLogging()
    val cli = KircCli()
    val code = try {
        cli.parse(args)
        0
    } catch (e: CliktError) {
        cli.echoFormattedHelp(e)
        if (e is UsageError) 2 else e.statusCode
    } catch (e: UnauthorizedException) {
        System.err.println("kirc: ${e.message}")
        val hint = if (e.message?.contains("registry-1.docker.io") == true) {
            "authentication required or repository does not exist on docker.io " +
                "(run 'kirc login', or include the registry host e.g. registry.example.com/repo:tag)"
        } else {
            "authentication required or credentials rejected (run 'kirc login <registry>')"
        }
        System.err.println("hint: $hint")
        1
    } catch (e: DeniedException) {
        System.err.println("kirc: ${e.message}")
        System.err.println("hint: access denied (check repository permissions or run 'kirc login <registry>')")
        1
    } catch (e: NotFoundException) {
        System.err.println("kirc: ${e.message}")
        System.err.println("hint: image, tag, or manifest does not exist (verify the repository and tag name)")
        1
    } catch (e: KircException) {
        System.err.println("kirc: ${e.message}")
        1
    } catch (e: IOException) {
        System.err.println("kirc: I/O error: ${e.message}")
        1
    } catch (e: IllegalArgumentException) {
        System.err.println("kirc: ${e.message}")
        2
    } catch (_: InterruptedException) {
        System.err.println("kirc: interrupted")
        130
    }
    exitProcess(code)
}

private fun configureLogging() {
    mapOf(
        "org.slf4j.simpleLogger.defaultLogLevel" to "warn",
        "org.slf4j.simpleLogger.showThreadName" to "false",
    ).forEach { [key, value] -> if (System.getProperty(key) == null) System.setProperty(key, value) }
}
