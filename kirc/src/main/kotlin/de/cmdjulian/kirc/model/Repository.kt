package de.cmdjulian.kirc.model

/**
 * The repository path of an image reference, without the registry, e.g. `library/ubuntu` or `cmdjulian/kirc`.
 *
 * Paths consist of lowercase components separated by `/` and are at most 255 characters long.
 *
 * @property path the path, e.g. `library/ubuntu`
 */
public class Repository(public val path: String) {
    init {
        require(path.length <= ReferenceGrammar.NAME_TOTAL_LENGTH_MAX) {
            "invalid repository: \"$path\" must not be more than ${ReferenceGrammar.NAME_TOTAL_LENGTH_MAX} characters"
        }
        require(ReferenceGrammar.anchoredPath.matches(path)) { "invalid repository: \"$path\"" }
    }

    /** The path components, e.g. `[library, ubuntu]`. */
    public val components: List<String> get() = path.split('/')

    override fun equals(other: Any?): Boolean = other is Repository && other.path == path

    override fun hashCode(): Int = path.hashCode()

    override fun toString(): String = path
}

/**
 * A tag of an image reference, e.g. `latest` or `22.04`: up to 128 word characters, dots and dashes, not starting with
 * a dot or dash.
 *
 * @property value the tag
 */
public class Tag(public val value: String) {
    init {
        require(ReferenceGrammar.anchoredTag.matches(value)) { "invalid tag: \"$value\"" }
    }

    override fun equals(other: Any?): Boolean = other is Tag && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = value

    public companion object {
        /** The default tag `latest`. */
        @JvmField
        public val LATEST: Tag = Tag("latest")
    }
}
