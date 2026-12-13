package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.core.PrintMessage

internal class CliExecutionError(message: String, statusCode: Int = 1) :
    PrintMessage("kirc: $message", statusCode = statusCode, printError = true)
