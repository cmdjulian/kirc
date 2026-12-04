package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidReferenceException

/**
 * A repository in a registry, e.g. `docker.io/library/ubuntu` or `ghcr.io/cmdjulian/kirc`: an [ImageReference]
 * without tag and digest. Blob, tag and upload operations of the low-level client address repositories with it.
 *
 * On Docker Hub, a single component repository gets the `library/` prefix, like in image references.
 *
 * Its parts mirror [ImageReference]: [registry] and [repository]; [ImageReference.repositoryRef] is the repository of
 * a reference, and [ImageReference.name] equals its [toString].
 *
 * @property registry the registry
 * @property repository the repository path, e.g. `library/ubuntu`
 */
public class RepositoryRef(registry: Registry, repository: Repository) {
    public val registry: Registry = registry
    public val repository: Repository =
        if (registry.isDockerHub && '/' !in repository.path) Repository("library/${repository.path}") else repository

    /**
     * Creates a repository reference from a registry (e.g. `localhost:5000`) and a repository path (e.g. `foo/bar`).
     *
     * @throws IllegalArgumentException if [registry] or [repository] is invalid
     */
    public constructor(registry: String, repository: String) : this(Registry(registry), Repository(repository))

    /** A reference to [tag] in this repository. */
    public fun withTag(tag: Tag): ImageReference = ImageReference(registry, repository, tag, null)

    /** A reference to [tag] in this repository. */
    public fun withTag(tag: String): ImageReference = withTag(Tag(tag))

    /** A reference to the manifest [digest] in this repository. */
    public fun withDigest(digest: Digest): ImageReference = ImageReference(registry, repository, null, digest)

    override fun equals(other: Any?): Boolean =
        other is RepositoryRef && other.registry == registry && other.repository == repository

    override fun hashCode(): Int = 31 * registry.hashCode() + repository.hashCode()

    /** The fully qualified name, e.g. `docker.io/library/ubuntu`. */
    override fun toString(): String = "$registry/${repository.path}"

    public companion object {
        /**
         * Parses and normalizes a repository name like `docker pull` does, e.g. `ubuntu` becomes
         * `docker.io/library/ubuntu`.
         *
         * @throws InvalidReferenceException if [name] is not a valid repository name or has a tag or digest
         */
        @JvmStatic
        public fun parse(name: String): RepositoryRef {
            val reference = ImageReference.parse(name)
            if (reference.digest != null || !reference.tagDefaulted) {
                throw InvalidReferenceException(name, "a repository name must not have a tag or digest")
            }
            return reference.repositoryRef
        }
    }
}
