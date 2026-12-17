package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.ArchiveException
import de.cmdjulian.kirc.DeniedException
import de.cmdjulian.kirc.KircException
import de.cmdjulian.kirc.NotFoundException
import de.cmdjulian.kirc.RateLimitedException
import de.cmdjulian.kirc.UnauthorizedException
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException

/**
 * A request the caller got wrong: an invalid reference, options that contradict each other, a path that does not
 * exist. The CLI reports it as a usage error (exit code 2), the MCP server as a `usage_error` tool result.
 */
internal class InvalidRequestException(message: String) : IllegalArgumentException(message)

/**
 * An operation that cannot be carried out for this input, for example an artifact given to `dive` or a nested index
 * given to `mutate`. The CLI reports it as `kirc: <message>` with [exitCode], the MCP server as an `execution_error`.
 */
internal open class OperationFailedException(message: String, val exitCode: Int = 1) : RuntimeException(message)

/**
 * A path that does not exist in an image (or one of its layers): reported as `not_found` with a hint to list the
 * directory, so a caller can tell it from a failed operation.
 */
internal class ImagePathNotFoundException(message: String) : OperationFailedException(message)

/** The hint for a path that does not exist in an image. */
internal const val IMAGE_PATH_HINT = "list the directory with 'kirc analyze files IMAGE DIR' (MCP: analyze_files) to see what is there"

/** A failure of an operation as the `--json` error receipt and the MCP error result show it. */
internal data class OperationFailure(val error: String, val message: String, val hint: String?, val exitCode: Int)

/** The exit status reported for an interruption: 128 + SIGINT. */
internal const val INTERRUPTED_STATUS = 130

/**
 * The structured failure for [e], or `null` if [e] is not an expected failure of an operation (a bug). The CLI's error
 * output and the MCP server's error results both come from here, so they name failures the same way.
 */
internal fun describeFailure(e: Throwable): OperationFailure? = when (e) {
    is UnauthorizedException -> {
        val hint = if (e.message?.contains("registry-1.docker.io") == true) {
            "authentication required or repository does not exist on docker.io " +
                "(run 'kirc login', or include the registry host e.g. registry.example.com/repo:tag)"
        } else {
            "authentication required or credentials rejected (run 'kirc login <registry>')"
        }
        OperationFailure("unauthorized", e.message ?: "unauthorized", hint, 1)
    }

    is DeniedException -> OperationFailure(
        "denied",
        e.message ?: "access denied",
        "access denied (check repository permissions or run 'kirc login <registry>')",
        1,
    )

    is NotFoundException -> OperationFailure(
        "not_found",
        e.message ?: "not found",
        "image, tag, or manifest does not exist (verify the repository and tag name)",
        1,
    )

    is RateLimitedException -> rateLimited(e)

    is KircException -> OperationFailure("registry_error", e.message ?: "registry error", archiveHint(e), 1)

    is NoSuchFileException -> OperationFailure(
        "file_not_found",
        "file or directory not found: ${e.file ?: e.message ?: "unknown path"}",
        null,
        1,
    )

    is AccessDeniedException -> OperationFailure(
        "permission_denied",
        "permission denied: ${e.file ?: e.message ?: "unknown path"}",
        null,
        1,
    )

    is IOException -> OperationFailure("io_error", "I/O error: ${e.message}", null, 1)

    is ImagePathNotFoundException -> OperationFailure("not_found", e.message.orEmpty(), IMAGE_PATH_HINT, e.exitCode)

    is OperationFailedException -> {
        val (message, hint) = splitMessageAndHint(e.message.orEmpty())
        OperationFailure("execution_error", message, hint, e.exitCode)
    }

    is IllegalArgumentException -> OperationFailure("usage_error", e.message ?: "invalid argument", null, 2)

    is InterruptedException -> OperationFailure("interrupted", "interrupted", null, INTERRUPTED_STATUS)

    else -> null
}

/**
 * How to pick one image of an archive of several (docker save of more than one): the library names them, the CLI says
 * how to choose; `null` for any other failure.
 */
private fun archiveHint(e: KircException): String? = if (e is ArchiveException && e.message?.contains("name the one to use") == true) {
    "pick one with archive:<path>:<name> (a name or tag from the list)"
} else {
    null
}

/** Splits `message\nhint: hint` into its message and hint. */
internal fun splitMessageAndHint(raw: String): Pair<String, String?> {
    val marker = "\nhint: "
    val idx = raw.indexOf(marker)
    return if (idx >= 0) raw.substring(0, idx) to raw.substring(idx + marker.length) else raw to null
}

/** The failure of a request the registry rate limited (HTTP 429): Docker Hub limits anonymous pulls per IP address. */
private fun rateLimited(e: RateLimitedException): OperationFailure {
    val wait = e.retryAfter?.let { " (the registry asks to wait ${it.toSeconds()} s)" }.orEmpty()
    val dockerHub = e.message?.let { "docker.io" in it || "registry-1.docker.io" in it } == true
    val hint = if (dockerHub) {
        "Docker Hub limits anonymous pulls: log in (kirc login docker.io) or retry later$wait"
    } else {
        "the registry rate limited the requests: retry later$wait, or log in for a higher limit"
    }
    return OperationFailure("rate_limited", e.message ?: "rate limited (HTTP 429)", hint, 1)
}
