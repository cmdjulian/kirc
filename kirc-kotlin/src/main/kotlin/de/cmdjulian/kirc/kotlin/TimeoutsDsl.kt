package de.cmdjulian.kirc.kotlin

import de.cmdjulian.kirc.client.RegistryClient
import kotlin.time.Duration
import kotlin.time.toJavaDuration
import java.time.Duration as JavaDuration

/**
 * The timeouts of HTTP exchanges. `null` keeps the default, [Duration.INFINITE] disables a timeout (waits forever).
 */
@KircDsl
public class TimeoutsDsl internal constructor() {
    /** The connect timeout of the default transport (default 30 s), see [RegistryClient.Builder.connectTimeout]. */
    public var connect: Duration? = null

    /**
     * How long a response body read may block before the connection is closed (default 60 s), see
     * [RegistryClient.Builder.idleTimeout].
     */
    public var idle: Duration? = null

    /**
     * How long to wait for response headers after the request body made progress (default 5 min), see
     * [RegistryClient.Builder.responseTimeout].
     */
    public var response: Duration? = null

    internal fun applyTo(builder: RegistryClient.Builder) {
        connect?.let { builder.connectTimeout(it.toJava()) }
        idle?.let { builder.idleTimeout(it.toJava()) }
        response?.let { builder.responseTimeout(it.toJava()) }
    }

    private fun Duration.toJava(): JavaDuration? = if (this == Duration.INFINITE) null else toJavaDuration()
}
