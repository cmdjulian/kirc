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

    companion object {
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
        fun parseAll(value: String): List<Scope> = value.split(' ').filter { it.isNotBlank() }.mapNotNull { scope ->
            val typeEnd = scope.indexOf(':')
            val nameEnd = scope.lastIndexOf(':')
            if (typeEnd !in 1..<nameEnd) {
                null
            } else {
                Scope(
                    scope.substring(0, typeEnd),
                    scope.substring(typeEnd + 1, nameEnd),
                    scope.substring(nameEnd + 1).split(',').filter { it.isNotEmpty() },
                )
            }
        }

        /** Merges scopes for the same resource into one with the union of their actions, sorted by text. */
        fun merge(scopes: Collection<Scope>): Set<Scope> = scopes
            .groupBy { it.type to it.name }
            .map { [resource, group] -> Scope(resource.first, resource.second, group.flatMap { it.actions }) }
            .sortedBy { it.toString() }
            .toCollection(LinkedHashSet())
    }
}
