package de.cmdjulian.kirc.cli.mcp

import io.modelcontextprotocol.kotlin.sdk.server.Server
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.Pipe
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * A minimal MCP client speaking JSON-RPC lines to a server through pipes: [serverInput] and [serverOutput] are the
 * server's stdin and stdout. Every line the server writes is kept in [lines], so tests can check the whole protocol
 * stream. [start] runs the server; without it the streams are wired to something else (e.g. `kirc mcp` itself).
 */
internal class McpTestClient : AutoCloseable {
    private val toServer = Pipe.open()
    private val fromServer = Pipe.open()

    /** What the server reads (its stdin). */
    val serverInput: InputStream = Channels.newInputStream(toServer.source())

    /** What the server writes (its stdout). */
    val serverOutput: OutputStream = Channels.newOutputStream(fromServer.sink())

    private val writer = Channels.newOutputStream(toServer.sink())
    private val incoming = LinkedBlockingQueue<JsonObject>()

    /** Every line the server wrote, in order, as it was written. */
    val lines: MutableList<String> = Collections.synchronizedList(ArrayList())
    private val ids = AtomicLong(100)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reader: Thread = Thread.ofVirtual().start {
        Channels.newInputStream(fromServer.source()).bufferedReader().useLines { all ->
            all.forEach { line ->
                lines += line
                runCatching { Json.parseToJsonElement(line).jsonObject }.onSuccess(incoming::add)
            }
        }
    }

    private val servers: MutableList<Job> = Collections.synchronizedList(ArrayList())

    /** Serves [server] on the pipes. */
    fun start(server: Server): Job = scope.launch {
        serveMcp(server, serverInput, serverOutput)
        serverOutput.close()
    }.also(servers::add)

    /** Sends [message] as one line. */
    fun send(message: JsonObject) {
        synchronized(writer) {
            writer.write((Json.encodeToString(JsonObject.serializer(), message) + "\n").encodeToByteArray())
            writer.flush()
        }
    }

    /** Sends a request and returns its id; see [awaitResponse]. */
    fun sendRequest(method: String, params: JsonObject? = null): Long {
        val id = ids.incrementAndGet()
        send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                if (params != null) put("params", params)
            },
        )
        return id
    }

    /** The notifications received so far while waiting for responses. */
    val notifications: MutableList<JsonObject> = Collections.synchronizedList(ArrayList())

    /** Waits for the response to request [id]; notifications seen meanwhile go to [notifications]. */
    fun awaitResponse(id: Long, timeoutSeconds: Long = 30): JsonObject {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
        while (true) {
            val remaining = deadline - System.nanoTime()
            check(remaining > 0) { "no response to request $id within $timeoutSeconds s; lines: $lines" }
            val message = incoming.poll(remaining, TimeUnit.NANOSECONDS) ?: continue
            if (message["id"]?.jsonPrimitive?.content == id.toString()) return message
            if (message["method"] != null) notifications += message
        }
    }

    /** Sends a request and waits for its response. */
    fun request(method: String, params: JsonObject? = null): JsonObject = awaitResponse(sendRequest(method, params))

    /** Runs the MCP handshake. */
    fun initialize(): JsonObject {
        val response = request(
            "initialize",
            buildJsonObject {
                put("protocolVersion", "2025-06-18")
                putJsonObject("capabilities") { }
                putJsonObject("clientInfo") {
                    put("name", "test")
                    put("version", "1")
                }
            },
        )
        send(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", "notifications/initialized")
            },
        )
        return response
    }

    /** Calls tool [name] with [arguments] (and a progress token if given) and returns the `result` object. */
    fun callTool(name: String, arguments: JsonObject = JsonObject(emptyMap()), progressToken: String? = null): JsonObject =
        callToolResponse(name, arguments, progressToken).getValue("result").jsonObject

    /**
     * Calls tool [name] and returns the whole response: `result` for a tool the server has, or an `error` object for
     * protocol errors, such as calling a tool the server does not have (SDK 0.17+ answers INVALID_PARAMS).
     */
    fun callToolResponse(name: String, arguments: JsonObject = JsonObject(emptyMap()), progressToken: String? = null): JsonObject =
        awaitResponse(sendToolCall(name, arguments, progressToken))

    /** Sends a tool call without waiting and returns its request id. */
    fun sendToolCall(name: String, arguments: JsonObject, progressToken: String? = null): Long = sendRequest(
        "tools/call",
        buildJsonObject {
            put("name", name)
            put("arguments", arguments)
            if (progressToken != null) putJsonObject("_meta") { put("progressToken", progressToken) }
        },
    )

    /** Sends `notifications/cancelled` for request [id]. */
    fun cancel(id: Long) = send(
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "notifications/cancelled")
            putJsonObject("params") {
                put("requestId", id)
                put("reason", "test")
            }
        },
    )

    /** Closes the server's stdin, which ends the session. */
    fun closeInput() = writer.close()

    override fun close() {
        val _ = runCatching { writer.close() }
        scope.cancel()
        // serveMcp releases the process-wide StdioPolicy when it ends: wait, so it cannot release the next test's server
        runBlocking { withTimeoutOrNull(TimeUnit.SECONDS.toMillis(10)) { servers.toList().joinAll() } }
        val _ = runCatching { serverOutput.close() }
        reader.join(TimeUnit.SECONDS.toMillis(10))
    }
}

/** The text of the first content block of a tool result. */
internal val JsonObject.text: String get() = getValue("content").jsonArray[0].jsonObject.getValue("text").jsonPrimitive.content

/** The structured content of a tool result. */
internal val JsonObject.structured: JsonObject get() = getValue("structuredContent").jsonObject

/** Whether a tool result is an error. */
internal val JsonObject.isError: Boolean get() = (get("isError") as? JsonPrimitive)?.content == "true"

/** The string [key] of this object. */
internal fun JsonObject.str(key: String): String = getValue(key).jsonPrimitive.content

/** [element] as an object. */
internal fun obj(element: JsonElement?): JsonObject = element!!.jsonObject
