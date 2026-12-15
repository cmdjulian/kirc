package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidReferenceException

/**
 * A registry-less image reference like `foo:1`, `library/ubuntu:22.04`, or `team/app@sha256:…`.
 *
 * Unlike [ImageReference], parsing does not add a default registry (`docker.io`) or `library/` prefix, and any input
 * whose first path component names a registry under Docker's domain rule (contains `.` or `:`, or is `localhost`) is
 * rejected. Attach a registry later with [withRegistry]. The constructors reject such a [repository] too (with an
 * [IllegalArgumentException]), as its string form would not parse back.
 *
 * @property repository the repository path, e.g. `foo` or `team/app`
 * @property tag the optional tag, `null` if none was given
 * @property digest the optional digest, `null` if none was given
 */
public class RelativeReference @JvmOverloads public constructor(
    public val repository: Repository,
    public val tag: Tag? = null,
    public val digest: Digest? = null,
) {
    init {
        val first = repository.path.substringBefore('/', missingDelimiterValue = "")
        require(!Parser.namesRegistry(first)) {
            "repository ${repository.path} of a relative reference must not start with a registry ($first)"
        }
    }

    /**
     * Parses [reference] like [parse].
     *
     * @throws InvalidReferenceException if [reference] is not a valid relative reference or includes a registry
     */
    public constructor(reference: String) : this(Parser.parse(reference))

    private constructor(parts: Parsed) : this(parts.repository, parts.tag, parts.digest)

    /** The repository path without tag or digest, e.g. `team/app`. Alias of [repository]. */
    public val path: String get() = repository.path

    /** Returns a copy with [tag]; the digest is kept. */
    public fun withTag(tag: Tag): RelativeReference = RelativeReference(repository, tag, digest)

    /** Returns a copy with [digest]; the tag is kept. */
    public fun withDigest(digest: Digest): RelativeReference = RelativeReference(repository, tag, digest)

    /**
     * Attaches [registry] to produce an [ImageReference]. On Docker Hub, a single-component repository gets the
     * `library/` prefix; when both [tag] and [digest] are `null`, the tag defaults to `latest`.
     *
     * @throws InvalidReferenceException if the repository with that prefix is longer than 255 characters
     */
    public fun withRegistry(registry: Registry): ImageReference = ImageReference(registry, repository, tag, digest)

    override fun equals(other: Any?): Boolean = other is RelativeReference &&
        other.repository == repository &&
        other.tag == tag &&
        other.digest == digest

    override fun hashCode(): Int = listOf(repository, tag, digest).hashCode()

    /** Canonical `path[:tag][@digest]` form; parses back to an equal [RelativeReference]. */
    override fun toString(): String = repository.path + suffix()

    private fun suffix(): String = (if (tag != null) ":$tag" else "") + (if (digest != null) "@$digest" else "")

    private class Parsed(val repository: Repository, val tag: Tag?, val digest: Digest?)

    private object Parser {
        private const val LOCALHOST = "localhost"

        fun parse(input: String): Parsed {
            if (input.isEmpty()) fail(input, "repository name must have at least one component")
            if (input.length > ReferenceGrammar.REFERENCE_TOTAL_LENGTH_MAX) {
                throw InvalidReferenceException(
                    input.take(64) + "…",
                    "reference too long: ${input.length} > ${ReferenceGrammar.REFERENCE_TOTAL_LENGTH_MAX} characters",
                )
            }
            if (ReferenceGrammar.anchoredIdentifier.matches(input)) {
                fail(input, "invalid repository name ($input), cannot specify 64-byte hexadecimal strings")
            }
            val first = input.substringBefore('/', missingDelimiterValue = "")
            if (namesRegistry(first)) {
                fail(input, "relative reference must not include a registry ($first)")
            }
            val remote = input.substringBefore(':')
            if (remote.lowercase() != remote) {
                fail(input, "repository name ($remote) must be lowercase")
            }
            val match = ReferenceGrammar.reference.matchEntire(input) ?: failFormat(input)
            val name = match.groups["name"]!!.value
            if (!ReferenceGrammar.anchoredPath.matches(name)) {
                fail(input, "invalid reference format")
            }
            if (name.length > ReferenceGrammar.NAME_TOTAL_LENGTH_MAX) {
                fail(input, "repository name must not be more than ${ReferenceGrammar.NAME_TOTAL_LENGTH_MAX} characters")
            }
            val tag = match.groups["tag"]?.value?.let(::Tag)
            val digest = match.groups["digest"]?.value?.let { raw ->
                try {
                    Digest.parse(raw)
                } catch (e: IllegalArgumentException) {
                    fail(input, e.message ?: "invalid digest", e)
                }
            }
            return Parsed(Repository(name), tag, digest)
        }

        /** Whether the first path component [first] names a registry under Docker's domain rule. */
        fun namesRegistry(first: String): Boolean = first == LOCALHOST || first.any { it == '.' || it == ':' }

        private fun failFormat(input: String): Nothing {
            val lower = input.lowercase()
            if (lower != input && ReferenceGrammar.reference.matches(lower)) {
                fail(input, "repository name must be lowercase")
            }
            fail(input, "invalid reference format")
        }

        private fun fail(input: String, reason: String, cause: Throwable? = null): Nothing =
            throw InvalidReferenceException(input, reason, cause)
    }

    public companion object {
        /**
         * Creates a [RelativeReference] from its parts without adding a registry or `library/` prefix.
         */
        @JvmStatic
        @JvmOverloads
        public fun of(repository: Repository, tag: Tag? = null, digest: Digest? = null): RelativeReference =
            RelativeReference(repository, tag, digest)

        /**
         * Parses [reference] as a registry-less reference, keeping the repository path as written.
         *
         * @throws InvalidReferenceException if [reference] is invalid or includes a registry
         */
        @JvmStatic
        public fun parse(reference: String): RelativeReference = RelativeReference(Parser.parse(reference))

        /** Parses [reference] like [parse], or returns `null` if it is not a valid relative reference. */
        @JvmStatic
        public fun parseOrNull(reference: String): RelativeReference? = try {
            parse(reference)
        } catch (_: InvalidReferenceException) {
            null
        }

        /** Returns whether [reference] is a valid relative reference. */
        @JvmStatic
        public fun isValid(reference: String): Boolean = parseOrNull(reference) != null
    }
}
