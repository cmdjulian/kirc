package de.cmdjulian.kirc.transport

/**
 * Immutable HTTP headers: names are case-insensitive, every name can have several values.
 *
 * Names keep the case they were first added with. [toString] masks the values of credential headers
 * (`Authorization`, `Proxy-Authorization`, `Cookie`, `Set-Cookie`), so headers can be logged safely.
 */
public class Headers private constructor(private val entries: Map<String, Entry>) {
    private class Entry(val name: String, val values: List<String>)

    /** The first value of [name], or `null` if the header is absent. */
    public operator fun get(name: String): String? = entries[name.lowercase()]?.values?.first()

    /** All values of [name] in the order they were added, empty if the header is absent. */
    public fun values(name: String): List<String> = entries[name.lowercase()]?.values.orEmpty()

    /** Whether a header named [name] is present. */
    public operator fun contains(name: String): Boolean = name.lowercase() in entries

    /** The header names, in the case they were first added with. */
    public val names: Set<String> get() = entries.values.mapTo(LinkedHashSet()) { it.name }

    /** Whether there are no headers. */
    public val isEmpty: Boolean get() = entries.isEmpty()

    /** The headers as a map from name (as first added) to all its values. */
    public fun toMap(): Map<String, List<String>> = entries.values.associate { it.name to it.values }

    /** Returns a copy with [name] set to the single [value], replacing existing values. */
    public fun with(name: String, value: String): Headers = toBuilder().set(name, value).build()

    /** Returns a copy without the header [name]. */
    public fun without(name: String): Headers = if (name in this) toBuilder().remove(name).build() else this

    /** Returns a builder initialized with these headers. */
    public fun toBuilder(): Builder = Builder().also { builder ->
        entries.values.forEach { entry -> entry.values.forEach { builder.add(entry.name, it) } }
    }

    override fun equals(other: Any?): Boolean =
        other is Headers && other.entries.mapValues { it.value.values } == entries.mapValues { it.value.values }

    override fun hashCode(): Int = entries.mapValues { it.value.values }.hashCode()

    override fun toString(): String = entries.values.joinToString(prefix = "{", postfix = "}") { entry ->
        val values = if (entry.name.lowercase() in SENSITIVE) listOf("****") else entry.values
        "${entry.name}=${values.joinToString(prefix = "[", postfix = "]")}"
    }

    /** Builds [Headers]. Not thread-safe. */
    public class Builder internal constructor() {
        /** The values of a header and its name as first added. */
        private class MutableEntry(val name: String) {
            val values = ArrayList<String>(1)
        }

        private val entries = LinkedHashMap<String, MutableEntry>()

        /**
         * Adds [value] to the values of [name].
         *
         * @throws IllegalArgumentException if [name] is no valid header name (an RFC 9110 token, as the JDK checks) or
         *   [value] has a character no header value can carry (a control character other than tab, or a character above
         *   `0xFF`)
         */
        public fun add(name: String, value: String): Builder = apply {
            require(isHeaderName(name)) { "invalid header name: \"$name\"" }
            require(isHeaderValue(value)) { "invalid value for header $name" }
            entries.getOrPut(name.lowercase()) { MutableEntry(name) }.values.add(value)
        }

        /** Sets [name] to the single [value], replacing existing values. */
        public fun set(name: String, value: String): Builder = remove(name).add(name, value)

        /** Removes all values of [name]. */
        public fun remove(name: String): Builder = apply { entries.remove(name.lowercase()) }

        /** Adds all values of [headers]. */
        public fun addAll(headers: Headers): Builder = apply {
            headers.entries.values.forEach { entry -> entry.values.forEach { add(entry.name, it) } }
        }

        /** Builds the headers. */
        public fun build(): Headers =
            Headers(entries.mapValuesTo(LinkedHashMap()) { (_, entry) -> Entry(entry.name, entry.values.toList()) })
    }

    public companion object {
        private val SENSITIVE = setOf("authorization", "proxy-authorization", "cookie", "set-cookie")

        /** No headers. */
        @JvmField
        public val EMPTY: Headers = Headers(emptyMap())

        /** Returns a new, empty builder. */
        @JvmStatic
        public fun builder(): Builder = Builder()

        /**
         * Creates headers from alternating names and values, e.g. `Headers.of("Accept", "a", "Accept", "b")`.
         *
         * @throws IllegalArgumentException if an odd number of strings is given
         */
        @JvmStatic
        public fun of(vararg namesAndValues: String): Headers {
            require(namesAndValues.size % 2 == 0) { "expected name/value pairs, got ${namesAndValues.size} strings" }
            val builder = Builder()
            for (i in namesAndValues.indices step 2) builder.add(namesAndValues[i], namesAndValues[i + 1])
            return builder.build()
        }

        /** Creates headers from a map of names to their values. */
        @JvmStatic
        public fun of(map: Map<String, List<String>>): Headers {
            val builder = Builder()
            map.forEach { (name, values) -> values.forEach { builder.add(name, it) } }
            return builder.build()
        }
    }
}

/**
 * Whether [name] is an RFC 9110 token, the header names the JDK accepts: letters, digits, the backtick and
 * `!#$%&'*+-.^_|~`.
 */
internal fun isHeaderName(name: String): Boolean =
    name.isNotEmpty() && name.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in HEADER_NAME_SYMBOLS }

private const val HEADER_NAME_SYMBOLS = "!#$%&'*+-.^_`|~"

/** Whether an HTTP header can carry [value]: tab, space, visible ASCII and obs-text (`0x80`-`0xFF`), as the JDK checks. */
internal fun isHeaderValue(value: String): Boolean = value.all { it == '\t' || it in ' '..'~' || it.code in 0x80..0xFF }
