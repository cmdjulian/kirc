package de.cmdjulian.kirc

import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration

/**
 * The kotlin-logging (over SLF4J) logger [name]. kotlin-logging prints a startup line ("kotlin-logging:
 * initializing...") to `System.out` when it is first used, unless told otherwise: a library must not write to the
 * application's standard output, so kirc turns it off, unless the application set `kotlin-logging.logStartupMessage`
 * or `KOTLIN_LOGGING_STARTUP_MESSAGE` itself (or used kotlin-logging before, then the line was printed already).
 */
internal fun kircLogger(name: String): KLogger {
    if (System.getProperty("kotlin-logging.logStartupMessage") == null && System.getenv("KOTLIN_LOGGING_STARTUP_MESSAGE") == null) {
        KotlinLoggingConfiguration.logStartupMessage = false
    }
    return KotlinLogging.logger(name)
}
