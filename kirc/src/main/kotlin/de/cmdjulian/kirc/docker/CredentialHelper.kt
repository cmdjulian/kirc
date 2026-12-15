package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CredentialsException
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.transport.saturatedNanos
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.time.Duration

/**
 * A Docker credential helper: the program `docker-credential-<name>` (e.g. `docker-credential-desktop`,
 * `docker-credential-ecr-login`) spoken to with the protocol of `docker/docker-credential-helpers`:
 *
 * - `get`: the server URL on stdin, `{"ServerURL","Username","Secret"}` on stdout
 * - `store`: `{"ServerURL","Username","Secret"}` on stdin
 * - `erase`: the server URL on stdin
 * - `list`: a JSON object of server URL → user name on stdout
 *
 * A `Username` of `<token>` marks the secret as an identity token, like Docker. The program is looked up on the search
 * path on every call (on Windows with the extensions of `PATHEXT`) and started directly, without a shell, with the
 * environment of this process. It runs on the calling thread: its output is read by polling, so no reader threads are
 * started and the helper cannot block on a full pipe; a helper that does not finish within the timeout, or whose
 * output exceeds 4 MiB, is killed. Interrupting the calling thread kills the helper and throws `InterruptedException`.
 *
 * Errors are [CredentialsException]s; their messages contain the helper's error output, but never secrets.
 *
 * Thread-safe. Create it with [of] or [builder].
 */
public class CredentialHelper private constructor(builder: Builder) {
    /** The name of the helper, e.g. `desktop`. */
    public val name: String = builder.name

    /** The program name, `docker-credential-<name>`. */
    public val program: String = "docker-credential-$name"

    private val searchPath: String? = builder.searchPath
    private val timeout: Duration = builder.timeout
    private val windows: Boolean = builder.windows
    private val pathExt: String? = builder.pathExt

    /** The program on the search path, `null` if it is not installed. */
    public fun executable(): Path? {
        val names = if (windows) {
            val path = pathExt?.takeIf(String::isNotBlank) ?: ".COM;.EXE;.BAT;.CMD"
            path.split(';')
                .filter(String::isNotBlank)
                .map { program + it.lowercase() }
        } else {
            listOf(program)
        }
        val separator = if (windows) ";" else File.pathSeparator
        for (dir in searchPath.orEmpty().split(separator)) {
            if (dir.isEmpty()) continue
            for (candidate in names) {
                val path = try {
                    Path.of(dir, candidate)
                } catch (_: InvalidPathException) {
                    continue
                }
                if (Files.isRegularFile(path) && (windows || Files.isExecutable(path))) return path
            }
        }
        return null
    }

    /** Whether the program is on the search path. */
    public fun isInstalled(): Boolean = executable() != null

    /**
     * The credentials the helper stores for [serverUrl] (a `config.json` key, e.g. `https://index.docker.io/v1/` or
     * `ghcr.io`): [Credentials.IdentityToken] if the user name is `<token>`, [Credentials.Basic] otherwise (with an
     * empty user name if the helper returns only a secret, like Docker), [Credentials.Anonymous] if the helper has none
     * ("credentials not found in native keychain") or answers empty.
     *
     * @throws CredentialsException if the helper is not installed, fails, times out or answers garbage
     */
    @Throws(InterruptedException::class)
    public fun get(serverUrl: String): Credentials {
        val result = run("get", serverUrl.encodeToByteArray(), secret = null)
        if (result.exitCode != 0) {
            if (result.notFound) return Credentials.Anonymous
            throw result.failure("get")
        }
        val json = parseObject(result.stdout, "get")
        val username = json.stringField("Username", "get").orEmpty()
        val secret = json.stringField("Secret", "get").orEmpty()
        return when {
            username == TOKEN_USERNAME -> if (secret.isEmpty()) Credentials.Anonymous else Credentials.IdentityToken(secret)
            username.isEmpty() && secret.isEmpty() -> Credentials.Anonymous
            else -> Credentials.Basic(username, secret)
        }
    }

    /**
     * Stores [credentials] for [serverUrl]: [Credentials.Basic] as user name and password,
     * [Credentials.IdentityToken] with the user name `<token>`.
     *
     * @throws IllegalArgumentException for other credentials
     * @throws CredentialsException if the helper is not installed or fails
     */
    @Throws(InterruptedException::class)
    public fun store(serverUrl: String, credentials: Credentials) {
        val (username, secret) = when (credentials) {
            is Credentials.Basic -> credentials.username to credentials.password
            is Credentials.IdentityToken -> TOKEN_USERNAME to credentials.token
            else -> throw IllegalArgumentException("credential helpers store only Basic credentials and identity tokens, not $credentials")
        }
        val payload = JsonObject(
            mapOf("ServerURL" to JsonPrimitive(serverUrl), "Username" to JsonPrimitive(username), "Secret" to JsonPrimitive(secret)),
        )
        val result = run("store", Json.encodeToString(JsonObject.serializer(), payload).encodeToByteArray(), secret)
        if (result.exitCode != 0) throw result.failure("store")
    }

    /**
     * Removes the credentials of [serverUrl]. Credentials that do not exist are not an error.
     *
     * @throws CredentialsException if the helper is not installed or fails
     */
    @Throws(InterruptedException::class)
    public fun erase(serverUrl: String) {
        val result = run("erase", serverUrl.encodeToByteArray(), secret = null)
        if (result.exitCode != 0 && !result.notFound) throw result.failure("erase")
    }

    /**
     * The server URLs the helper has credentials for, with their user names.
     *
     * @throws CredentialsException if the helper is not installed, fails or answers garbage
     */
    @Throws(InterruptedException::class)
    public fun list(): Map<String, String> {
        val result = run("list", "unused".encodeToByteArray(), secret = null)
        if (result.exitCode != 0) throw result.failure("list")
        return parseObject(result.stdout, "list").mapValues { (_, value) ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw CredentialsException("$program list returned an invalid answer: not an object of strings")
        }
    }

    override fun toString(): String = "CredentialHelper($program)"

    private inner class Result(val exitCode: Int, val stdout: ByteArray, val stderr: String, val secret: String?) {
        /** The helper's "credentials not found" answer (on stdout like the reference helpers, or on stderr). */
        val notFound: Boolean
            get() = stdout.decodeToString().trim() == NOT_FOUND || stderr.trim() == NOT_FOUND

        fun failure(action: String): CredentialsException {
            val output = listOf(stderr, stdout.decodeToString()).map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" / ")
            val safe = redact(output, secret)
            return CredentialsException("$program $action failed with exit status $exitCode" + if (safe.isEmpty()) "" else ": $safe")
        }
    }

    private fun parseObject(bytes: ByteArray, action: String): JsonObject {
        val element = try {
            Json.parseToJsonElement(bytes.decodeToString())
        } catch (_: SerializationException) {
            null
        }
        // Never quote the output: it may contain the secret.
        return element as? JsonObject ?: throw CredentialsException("$program $action returned an invalid answer: not a JSON object")
    }

    private fun JsonObject.stringField(name: String, action: String): String? {
        val value = fieldKey(name)?.let { this[it] }
        return when (value) {
            null, JsonNull -> null
            is JsonPrimitive if value.isString -> value.content
            else -> throw CredentialsException("$program $action returned an invalid answer: $name is not a string")
        }
    }

    /** Runs `<program> <action>` with [input] on stdin and collects its output, see the class documentation. */
    private fun run(action: String, input: ByteArray, secret: String?): Result {
        val executable = executable()
            ?: throw CredentialsException("credential helper $program not found in the search path")
        val process = try {
            ProcessBuilder(executable.toString(), action).start()
        } catch (e: IOException) {
            throw CredentialsException("cannot start credential helper $executable: ${e.message}", e)
        }
        try {
            // saturated: a timeout too large for nanoseconds is practically none (the deadline check below wraps safely)
            val deadline = System.nanoTime() + timeout.saturatedNanos()
            Thread.ofVirtual().start {
                try {
                    process.outputStream.use { it.write(input) }
                } catch (_: IOException) {
                    // The helper exited, closed stdin, or was destroyed on timeout/interrupt.
                }
            }
            val stdout = Collector(MAX_OUTPUT, truncate = false)
            val stderr = Collector(MAX_ERROR_OUTPUT, truncate = true)
            var pause = 1L
            while (true) {
                val alive = process.isAlive
                // After the helper exited everything it wrote is available, so this never blocks.
                val progressed = stdout.drain(process.inputStream, action) or stderr.drain(process.errorStream, action)
                if (!alive && !progressed) break
                if (System.nanoTime() - deadline >= 0) {
                    throw CredentialsException("$program $action timed out after ${timeout.toMillis()} ms")
                }
                if (progressed) {
                    pause = 1
                } else {
                    Thread.sleep(pause)
                    pause = (pause * 2).coerceAtMost(MAX_POLL_INTERVAL_MILLIS)
                }
            }
            return Result(process.exitValue(), stdout.bytes(), redact(stderr.bytes().decodeToString(), secret), secret)
        } finally {
            if (process.isAlive) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly()
            }
            closeQuietly(process.inputStream)
            closeQuietly(process.errorStream)
        }
    }

    /** Collects up to [limit] bytes of an output stream; beyond that fails, or with [truncate] drops the rest. */
    private inner class Collector(private val limit: Int, private val truncate: Boolean) {
        private val buffer = ByteArrayOutputStream()
        private val chunk = ByteArray(8192)

        /** Reads what is available without blocking; whether anything was read. */
        fun drain(input: InputStream, action: String): Boolean {
            var progressed = false
            while (true) {
                val available = try {
                    input.available()
                } catch (_: IOException) {
                    0
                }
                if (available <= 0) return progressed
                val n = try {
                    input.read(chunk, 0, minOf(available, chunk.size))
                } catch (_: IOException) {
                    -1
                }
                if (n <= 0) return progressed
                progressed = true
                val room = limit - buffer.size()
                if (n > room && !truncate) throw CredentialsException("$program $action returned more than $limit bytes")
                buffer.write(chunk, 0, minOf(n, room))
            }
        }

        fun bytes(): ByteArray = buffer.toByteArray()
    }

    /** Configures a [CredentialHelper]. Not thread-safe. */
    public class Builder internal constructor(internal val name: String) {
        internal var searchPath: String? = System.getenv("PATH")
        internal var timeout: Duration = DEFAULT_TIMEOUT
        internal var windows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows")
        internal var pathExt: String? = System.getenv("PATHEXT")

        init {
            require(NAME.matches(name)) { "invalid credential helper name: \"$name\"" }
        }

        /** The directories to look for the program in, separated like `PATH`; `PATH` of this process by default. */
        public fun searchPath(path: String?): Builder = apply { searchPath = path }

        /** How long the helper may run before it is killed; 30 seconds by default. */
        public fun timeout(timeout: Duration): Builder = apply {
            require(!timeout.isNegative && !timeout.isZero) { "timeout must be positive: $timeout" }
            this.timeout = timeout
        }

        /** For tests: look the program up like on Windows (`;`-separated path, [pathExt] extensions). */
        internal fun windows(windows: Boolean, pathExt: String?): Builder = apply {
            this.windows = windows
            this.pathExt = pathExt
        }

        /** Creates the [CredentialHelper]. */
        public fun build(): CredentialHelper = CredentialHelper(this)
    }

    public companion object {
        /** How long a helper may run by default. */
        @JvmField
        public val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(30)

        /** The user name marking the secret as an identity token. */
        public const val TOKEN_USERNAME: String = "<token>"

        /** The answer of a helper without credentials for the server URL. */
        public const val NOT_FOUND: String = "credentials not found in native keychain"

        private const val MAX_OUTPUT = 4 * 1024 * 1024
        private const val MAX_ERROR_OUTPUT = 4 * 1024
        private const val MAX_POLL_INTERVAL_MILLIS = 20L

        // A name, not a path: config.json must not be able to run arbitrary programs.
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

        /** The helper `docker-credential-<name>` on `PATH` with the default timeout. */
        @JvmStatic
        public fun of(name: String): CredentialHelper = Builder(name).build()

        /**
         * A builder for the helper `docker-credential-<name>`.
         *
         * @throws IllegalArgumentException if [name] is not a plain name (letters, digits, `.`, `_`, `-`)
         */
        @JvmStatic
        public fun builder(name: String): Builder = Builder(name)

        private fun redact(text: String, secret: String?): String {
            if (text.contains("\"Secret\"", ignoreCase = true)) return "<output omitted, it may contain credentials>"
            val redacted = if (secret.isNullOrEmpty()) text else text.replace(secret, "****")
            return if (redacted.length > 1024) redacted.take(1024) + "…" else redacted
        }

        private fun closeQuietly(input: InputStream) {
            try {
                input.close()
            } catch (_: IOException) {
                // ignored
            }
        }
    }
}
