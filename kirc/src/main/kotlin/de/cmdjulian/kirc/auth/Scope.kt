package de.cmdjulian.kirc.auth

/**
 * A token scope of the distribution token protocol, e.g. `repository:library/ubuntu:pull,push` or
 * `registry:catalog:*`. Actions are kept sorted, so equal scopes print equally.
 */
internal class Scope(val type: String, val name: String, actions: Collection<String>) {
    val actions: Set<String> = actions.toSortedSet()

    override fun equals(other: Any?): Boolean = other is Scope && other.type == type && other.name == name && other.actions == actions

    override fun hashCode(): Int = toString().hashCode()

    override fun toString(): String = "$type:$name:${actions.joinToString(",")}"

    /** A scope's resource, the key [merge] groups by. */
    private data class Resource(val type: String, val name: String)

    companion object {
        private val SCOPE_PATTERN = Regex("(?<type>[^:]+):(?<name>.*):(?<actions>[^:]*)", RegexOption.DOT_MATCHES_ALL)

        /** `registry:catalog:*`, needed to list repositories. */
        val CATALOG: Scope = Scope("registry", "catalog", listOf("*"))

        /** `repository:<name>:<actions>`. */
        fun repository(name: String, vararg actions: String): Scope = Scope("repository", name, actions.toList())

        /** `repository:<name>:pull`. */
        fun pull(name: String): Scope = repository(name, "pull")

        /** `repository:<name>:pull,push`. */
        fun push(name: String): Scope = repository(name, "pull", "push")

        /**
         * Parses a space separated list of scopes as sent in a `scope` challenge parameter. The resource name may
         * contain `:` and may be empty (zot asks for `repository::pull` to list its catalog); malformed entries are
         * skipped.
         */
        fun parseAll(value: String): List<Scope> = value.split(' ').filter { it.isNotBlank() }.mapNotNull(::parseOrNull)

        /** `type:name:actions`; the type ends at the first `:`, the actions start after the last one. */
        private fun parseOrNull(scope: String): Scope? {
            val match = SCOPE_PATTERN.matchEntire(scope) ?: return null
            val actions = checkNotNull(match.groups["actions"]).value.split(',').filter { it.isNotEmpty() }
            return Scope(checkNotNull(match.groups["type"]).value, checkNotNull(match.groups["name"]).value, actions)
        }

        /** Merges scopes for the same resource into one with the union of their actions, sorted by text. */
        fun merge(scopes: Collection<Scope>): Set<Scope> = scopes
            .groupBy { Resource(it.type, it.name) }
            .map { (resource, group) -> Scope(resource.type, resource.name, group.flatMap { it.actions }) }
            .sortedBy { it.toString() }
            .toCollection(LinkedHashSet())
    }
}
