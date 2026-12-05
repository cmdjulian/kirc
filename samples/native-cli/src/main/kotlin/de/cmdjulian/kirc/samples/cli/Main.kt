package de.cmdjulian.kirc.samples.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.KircException
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.system.exitProcess

/**
 * `kirc`, a Skopeo/crane-style registry CLI built on `kirc`, `kirc-kotlin`, `kirc-coroutines`, and Clikt.
 */
fun main(args: Array<String>) {
    configureLogging()
    val cli = KircCli()
    val code = try {
        runBlocking { cli.parse(args) }
        0
    } catch (e: CliktError) {
        cli.echoFormattedHelp(e)
        if (e is UsageError) 2 else e.statusCode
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
