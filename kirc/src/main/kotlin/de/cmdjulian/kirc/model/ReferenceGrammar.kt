package de.cmdjulian.kirc.model

/**
 * The reference grammar of `github.com/distribution/reference` v0.6.0 (regexp.go), translated to Java regex syntax.
 * The constants keep the names of regexp.go; the captures of `ReferenceRegexp` and `anchoredNameRegexp` are named
 * groups here (`name`, `tag`, `digest`, `domain`, `path`).
 *
 * Go uses RE2, which never backtracks. Java's backtracking engine recurses once per repetition of a group with
 * alternatives, so long inputs would overflow the stack. The repeated groups are therefore possessive (`*+`) and the
 * domain component is written without alternation. This accepts the same language: a repeated group always starts with
 * a character (`.`, `/`, a separator) that nothing after it may start with, so giving back an iteration never helps.
 * Callers additionally reject inputs longer than [REFERENCE_TOTAL_LENGTH_MAX] before matching.
 */
internal object ReferenceGrammar {
    private const val ALPHANUMERIC = "[a-z0-9]+"
    private const val SEPARATOR = "(?:[._]|__|[-]+)"
    private const val DOMAIN_NAME_COMPONENT = "[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?"
    private const val OPTIONAL_PORT = "(?::[0-9]+)?"
    private const val TAG = "\\w[\\w.-]{0,127}"
    private const val DIGEST = "[A-Za-z][A-Za-z0-9]*(?:[-_+.][A-Za-z][A-Za-z0-9]*)*+[:][0-9A-Fa-f]{32,}"
    private const val IDENTIFIER = "([a-f0-9]{64})"
    private const val IPV6_ADDRESS = "\\[(?:[a-fA-F0-9:]+)\\]"
    private const val DOMAIN_NAME = "$DOMAIN_NAME_COMPONENT(?:\\.$DOMAIN_NAME_COMPONENT)*+"
    private const val HOST = "(?:$DOMAIN_NAME|$IPV6_ADDRESS)"
    private const val DOMAIN_AND_PORT = "$HOST$OPTIONAL_PORT"
    private const val PATH_COMPONENT = "$ALPHANUMERIC(?:$SEPARATOR$ALPHANUMERIC)*+"
    private const val REMOTE_NAME = "$PATH_COMPONENT(?:/$PATH_COMPONENT)*+"
    private const val NAME = "(?:$DOMAIN_AND_PORT/)?$REMOTE_NAME"

    /** Maximum length of the repository path, without the domain. */
    const val NAME_TOTAL_LENGTH_MAX: Int = 255

    /**
     * Maximum length of a whole reference or registry. Not part of the upstream grammar (which bounds only the path),
     * but no valid reference comes close: 255 path + a 253 character DNS name with port + 129 tag + 136 sha512 digest.
     */
    const val REFERENCE_TOTAL_LENGTH_MAX: Int = 1024

    /** `ReferenceRegexp`: `name[:tag][@digest]` with the groups `name`, `tag` and `digest`. */
    val reference: Regex = Regex("^(?<name>$NAME)(?::(?<tag>$TAG))?(?:@(?<digest>$DIGEST))?$")

    /** `anchoredNameRegexp`: `[domain/]path` with the groups `domain` and `path`. */
    val anchoredName: Regex = Regex("^(?:(?<domain>$DOMAIN_AND_PORT)/)?(?<path>$REMOTE_NAME)$")
    val anchoredDomain: Regex = Regex("^$DOMAIN_AND_PORT$")
    val anchoredPath: Regex = Regex("^$REMOTE_NAME$")
    val anchoredTag: Regex = Regex("^$TAG$")
    val anchoredIdentifier: Regex = Regex("^$IDENTIFIER$")
}
