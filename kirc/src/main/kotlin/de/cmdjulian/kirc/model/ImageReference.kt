package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidReferenceException

/**
 * A normalized image reference like `docker.io/library/ubuntu:22.04` or
 * `ghcr.io/cmdjulian/kirc@sha256:…`.
 *
 * Parsing follows the Docker CLI exactly (`ParseNormalizedNamed` of `github.com/distribution/reference`):
 * - the first path component is the registry if it contains `.` or `:`, is `localhost`, or contains uppercase
 *   letters; otherwise the registry is [Registry.DOCKER_HUB],
 * - `index.docker.io` is normalized to `docker.io`, single component Docker Hub repositories get the `library/`
 *   prefix,
 * - the repository must be lowercase and at most 255 characters, tags at most 128 characters,
 * - a reference may have a tag, a digest or both. Without either, the tag is `latest`.
 *
 * The defaulted `latest` tag is remembered: [withDigest] drops it, so `ubuntu` with a digest becomes
 * `docker.io/library/ubuntu@sha256:…` like Docker's `WithDigest`, not `…:latest@sha256:…`.
 *
 * [toString] returns the fully qualified form, which parses back to an equal reference. [familiarName] and
 * [familiarString] return the short forms the Docker CLI prints. The one exception is a registry that is a single
 * lowercase label other than `localhost` (e.g. an in-cluster `registry`): no string form names it, so
 * `registry/team/app:1` parses as `docker.io/registry/team/app:1`. kirc therefore refuses to save such a reference by
 * name (into an OCI layout or archive, or for the Docker daemon) with an [IllegalArgumentException]; give the registry
 * a `.` or a port instead (`registry.local`, `registry:443`). A Docker Hub repository whose first component reads as a
 * registry (`docker.io/localhost/app`) has no short form either: it is saved into an OCI layout, which stores only the
 * full name, but not into an archive or for the Docker daemon.
 *
 * The `(String)` constructor and the static [parse] make the class bindable by Spring and Jackson.
 *
 * @property registry the registry, [Registry.DOCKER_HUB] if the input had none
 * @property repository the repository path, e.g. `library/ubuntu`
 * @property tag the tag; `null` only if the reference has a [digest] and no explicit tag
 * @property digest the digest, `null` if the reference has none
 */
public class ImageReference private constructor(parts: Parts) {
    public val registry: Registry = parts.registry
    public val repository: Repository = parts.repository
    public val tag: Tag? = parts.tag
    public val digest: Digest? = parts.digest
    internal val tagDefaulted: Boolean = parts.tagDefaulted

    /**
     * Parses [reference] like [parse].
     *
     * @throws InvalidReferenceException if [reference] is not a valid reference
     */
    public constructor(reference: String) : this(Parser(reference).parse())

    /**
     * Creates a reference from its parts. Without [tag] and [digest] the tag is `latest`. On Docker Hub, a single
     * component repository gets the `library/` prefix.
     *
     * @throws InvalidReferenceException if the repository with that prefix is longer than 255 characters
     */
    @JvmOverloads
    public constructor(registry: Registry, repository: Repository, tag: Tag? = null, digest: Digest? = null) :
        this(Parts.of(registry, repository, tag, digest))

    /** The repository name without the registry and the tag or digest, e.g. `library/ubuntu`. Alias of [repository]. */
    public val path: String get() = repository.path

    /** The repository name including the registry, e.g. `docker.io/library/ubuntu`. */
    public val name: String get() = "$registry/${repository.path}"

    /** The repository this reference points into, without tag and digest; its `toString` is [name]. */
    public val repositoryRef: RepositoryRef get() = RepositoryRef(registry, repository)

    /**
     * Everything except the registry, with [repository] kept as stored (so [RelativeReference.withRegistry] round-trips).
     *
     * @throws IllegalArgumentException if the repository's first component looks like a registry (`foo.com/bar` of
     *   `docker.io/foo.com/bar`, `localhost/app`), which no relative reference can express
     */
    public val relative: RelativeReference get() = RelativeReference(repository, tag, digest)

    /**
     * The name the Docker CLI shows, without tag and digest: `ubuntu` for `docker.io/library/ubuntu`,
     * `cmdjulian/kirc` for `docker.io/cmdjulian/kirc`, `ghcr.io/cmdjulian/kirc` for other registries.
     */
    public val familiarName: String
        get() {
            if (!registry.isDockerHub) return name
            val remainder = repository.path.removePrefix(OFFICIAL_REPO_PREFIX)
            return if (remainder != repository.path && '/' !in remainder) remainder else repository.path
        }

    /** The short form the Docker CLI shows, with tag and digest, e.g. `ubuntu:22.04` or `cmdjulian/kirc:latest`. */
    public val familiarString: String get() = familiarName + suffix()

    /**
     * The reference to use in `/v2/<name>/manifests/<reference>`: the digest if present (like `docker pull`, which
     * ignores the tag of a reference with both), the tag otherwise.
     */
    public val manifestReference: String get() = digest?.toString() ?: tag.toString()

    /** Returns a copy with [tag]; the digest is kept. */
    public fun withTag(tag: Tag): ImageReference = ImageReference(Parts(registry, repository, tag, digest, false))

    /** Returns a copy with [digest]; an explicit tag is kept, the defaulted `latest` tag is dropped. */
    public fun withDigest(digest: Digest): ImageReference =
        ImageReference(Parts(registry, repository, if (tagDefaulted) null else tag, digest, false))

    /**
     * Returns a copy on [registry]. Moving a single component repository to Docker Hub adds the `library/` prefix.
     *
     * @throws InvalidReferenceException if the repository with that prefix is longer than 255 characters
     */
    public fun withRegistry(registry: Registry): ImageReference =
        ImageReference(Parts.of(registry, repository, tag, digest).copy(tagDefaulted))

    override fun equals(other: Any?): Boolean = other is ImageReference &&
        other.registry == registry &&
        other.repository == repository &&
        other.tag == tag &&
        other.digest == digest

    override fun hashCode(): Int = listOf(registry, repository, tag, digest).hashCode()

    /** The fully qualified reference, e.g. `docker.io/library/ubuntu:22.04`. */
    override fun toString(): String = name + suffix()

    /**
     * Throws [IllegalArgumentException] unless [toString] and [familiarString] parse back to this reference, so it can
     * be saved by name (archive, Docker daemon) and read back as the same image.
     */
    internal fun requireSavableName() = requireReadsBack(toString(), familiarString)

    /**
     * Throws [IllegalArgumentException] unless [toString] parses back to this reference: an OCI layout stores only
     * that full name (and the tag), never [familiarString].
     */
    internal fun requireSavableFullName() = requireReadsBack(toString())

    private fun requireReadsBack(vararg forms: String) {
        for (form in forms) {
            val back = parseOrNull(form)
            require(back == this) {
                val parts = back?.let { "$it (registry ${it.registry}, repository ${it.repository})" } ?: "an invalid reference"
                val hint = if (registry.isDockerHub) {
                    "the first component of the Docker Hub repository $repository reads as a registry, so no short " +
                        "form names it; save it under another repository"
                } else {
                    "name the registry with a '.' or a port (e.g. registry.local or registry:443)"
                }
                "$this cannot be saved by name: $form reads back as $parts; $hint"
            }
        }
    }

    private fun suffix(): String = (if (tag != null) ":$tag" else "") + (if (digest != null) "@$digest" else "")

    private class Parts(
        val registry: Registry,
        val repository: Repository,
        val tag: Tag?,
        val digest: Digest?,
        val tagDefaulted: Boolean,
    ) {
        fun copy(tagDefaulted: Boolean): Parts = Parts(registry, repository, tag, digest, tagDefaulted)

        companion object {
            fun of(registry: Registry, repository: Repository, tag: Tag?, digest: Digest?): Parts {
                val normalized = normalizedRepository(registry, repository)
                val defaulted = tag == null && digest == null
                return Parts(registry, normalized, if (defaulted) Tag.LATEST else tag, digest, defaulted)
            }
        }
    }

    /**
     * `ParseNormalizedNamed` of `github.com/distribution/reference` (normalize.go) and the `Parse` it calls
     * (reference.go), as a pipeline of small steps. Every step throws [InvalidReferenceException] with Docker's reason.
     */
    private class Parser(private val input: String) {
        /** The parts of a reference matched by [ReferenceGrammar.reference]; absent groups are `null`. */
        private data class ReferenceMatch(val name: String, val tag: String?, val digest: String?)

        /** A domain and the rest of a reference after it, as split by [splitDockerDomain]. */
        private data class DomainSplit(val domain: String, val remainder: String)

        /** The domain and the path of a name matched by [ReferenceGrammar.anchoredName]. */
        private data class NameMatch(val domain: String, val path: String)

        fun parse(): Parts {
            requireNotEmpty()
            requireNotTooLong()
            requireNotIdentifier()
            val (name, tag, digest) = matchReference(qualifiedName())
            val (domain, path) = matchName(name)
            return Parts.of(Registry(domain), Repository(path), tag?.let(::Tag), digest?.let(::parseDigest))
        }

        private fun fail(reason: String, cause: Throwable? = null): Nothing = throw InvalidReferenceException(input, reason, cause)

        private fun requireNotEmpty() {
            if (input.isEmpty()) fail("repository name must have at least one component")
        }

        private fun requireNotTooLong() {
            if (input.length <= ReferenceGrammar.REFERENCE_TOTAL_LENGTH_MAX) return
            throw InvalidReferenceException(
                input.take(64) + "…",
                "reference too long: ${input.length} > ${ReferenceGrammar.REFERENCE_TOTAL_LENGTH_MAX} characters",
            )
        }

        private fun requireNotIdentifier() {
            if (ReferenceGrammar.anchoredIdentifier.matches(input)) {
                fail("invalid repository name ($input), cannot specify 64-byte hexadecimal strings")
            }
        }

        /** The input with the default domain and `library/` prefix added; its repository name must be lowercase. */
        private fun qualifiedName(): String {
            val (domain, remainder) = splitDockerDomain(input)
            val remote = remainder.substringBefore(':')
            if (remote.lowercase() != remote) fail("repository name ($remote) must be lowercase")
            return "$domain/$remainder"
        }

        private fun matchReference(reference: String): ReferenceMatch {
            val match = ReferenceGrammar.reference.matchEntire(reference) ?: failFormat(reference)
            return ReferenceMatch(match.group("name")!!, match.group("tag"), match.group("digest"))
        }

        /** `Parse` tells a reference that would match if it were lowercase apart from other malformed ones. */
        private fun failFormat(reference: String): Nothing {
            val lower = reference.lowercase()
            if (lower != reference && ReferenceGrammar.reference.matches(lower)) fail("repository name must be lowercase")
            fail("invalid reference format")
        }

        private fun matchName(name: String): NameMatch {
            val match = checkNotNull(ReferenceGrammar.anchoredName.matchEntire(name))
            val path = match.group("path")!!
            if (path.length > ReferenceGrammar.NAME_TOTAL_LENGTH_MAX) {
                fail("repository name must not be more than ${ReferenceGrammar.NAME_TOTAL_LENGTH_MAX} characters")
            }
            // A first component like `a_b.c` is a domain to splitDockerDomain but not to the grammar, which then
            // matches the whole name as path. Docker gets a reference without domain that it cannot pull from.
            val domain = match.group("domain") ?: fail("invalid reference format")
            return NameMatch(domain, path)
        }

        private fun parseDigest(digest: String): Digest = try {
            Digest.parse(digest)
        } catch (e: IllegalArgumentException) {
            fail(e.message ?: "invalid digest", e)
        }

        private fun MatchResult.group(name: String): String? = groups[name]?.value

        /** `splitDockerDomain` of normalize.go. */
        private fun splitDockerDomain(name: String): DomainSplit {
            val first = name.substringBefore('/', missingDelimiterValue = "")
            val (splitDomain, remainder) = if (isDomain(first)) {
                DomainSplit(first, name.substringAfter('/'))
            } else {
                DomainSplit(Registry.DOCKER_HUB_NAME, name)
            }
            val domain = if (splitDomain == Registry.LEGACY_DOCKER_HUB) Registry.DOCKER_HUB_NAME else splitDomain
            val isOfficial = domain == Registry.DOCKER_HUB_NAME && '/' !in remainder
            return DomainSplit(domain, if (isOfficial) OFFICIAL_REPO_PREFIX + remainder else remainder)
        }

        /** Whether the first path component [component] is a registry: it has a `.` or `:`, is `localhost` or has uppercase letters. */
        private fun isDomain(component: String): Boolean =
            component == LOCALHOST || component.any { it == '.' || it == ':' } || component.lowercase() != component
    }

    public companion object {
        private const val LOCALHOST = "localhost"
        private const val OFFICIAL_REPO_PREFIX = "library/"

        /**
         * Parses and normalizes [reference] like `docker pull` does.
         *
         * @throws InvalidReferenceException if [reference] is not a valid reference
         */
        @JvmStatic
        public fun parse(reference: String): ImageReference = ImageReference(Parser(reference).parse())

        /** Parses [reference] like [parse], or returns `null` if it is not a valid reference. */
        @JvmStatic
        public fun parseOrNull(reference: String): ImageReference? = try {
            parse(reference)
        } catch (_: InvalidReferenceException) {
            null
        }

        /** Returns whether [reference] is a valid reference. */
        @JvmStatic
        public fun isValid(reference: String): Boolean = parseOrNull(reference) != null
    }
}
