package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.core.PrintMessage
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.cli.service.InvalidRequestException
import de.cmdjulian.kirc.cli.service.OperationFailedException

internal class CliExecutionError(message: String, statusCode: Int = 1) :
    PrintMessage("kirc: $message", statusCode = statusCode, printError = true)

/**
 * Runs [block] (a command calling the service layer) and reports the service layer's Clikt-free failures as Clikt does:
 * an [InvalidRequestException] as a [UsageError] (usage help, exit code 2), an [OperationFailedException] as a
 * [CliExecutionError].
 */
@Suppress("SwallowedException") // the Clikt errors carry no cause; the message is all the service failure says
internal inline fun <T> usageErrors(block: () -> T): T = try {
    block()
} catch (e: InvalidRequestException) {
    throw UsageError(e.message.orEmpty())
} catch (e: OperationFailedException) {
    throw CliExecutionError(e.message.orEmpty(), e.exitCode)
}
