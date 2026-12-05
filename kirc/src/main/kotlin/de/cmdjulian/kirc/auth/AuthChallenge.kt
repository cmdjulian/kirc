package de.cmdjulian.kirc.auth

/**
 * One challenge of a `WWW-Authenticate` header (RFC 7235), e.g. `Bearer realm="https://auth.docker.io/token",
 * service="registry.docker.io"`.
 *
 * @property scheme the auth scheme in lower case, e.g. `bearer` or `basic`
 * @property parameters the auth parameters with lower case names; the first occurrence of a name wins
 * @property token68 the token68 form of the credentials (`Negotiate abc==`), if used instead of parameters
 */
internal class AuthChallenge(val scheme: String, val parameters: Map<String, String> = emptyMap(), val token68: String? = null) {
    val realm: String? get() = parameters["realm"]
    val service: String? get() = parameters["service"]
    val scope: String? get() = parameters["scope"]
    val error: String? get() = parameters["error"]

    override fun equals(other: Any?): Boolean =
        other is AuthChallenge && other.scheme == scheme && other.parameters == parameters && other.token68 == token68

    override fun hashCode(): Int = 31 * scheme.hashCode() + parameters.hashCode()

    override fun toString(): String = "AuthChallenge($scheme, $parameters${token68?.let { ", token68" } ?: ""})"

    companion object {
        /** Parses all challenges of all `WWW-Authenticate` header [values]. Malformed parts are skipped. */
        fun parse(values: List<String>): List<AuthChallenge> = values.flatMap(::parse)

        /**
         * Parses the challenges of one `WWW-Authenticate` header [value]. Lenient like Docker's parser: case of
         * scheme and parameter names is ignored, unquoted values may contain any character but `, ` and whitespace,
         * malformed parts are skipped.
         */
        fun parse(value: String): List<AuthChallenge> = Parser(value).challenges()
    }

    /**
     * A small tokenizer for RFC 7235 challenges: `scheme [token68 | name=value, ...]`, challenges separated by commas.
     * A token followed by `=` is a parameter of the current challenge, any other token starts the next challenge.
     */
    private class Parser(private val s: String) {
        private var i = 0

        /** A challenge being parsed; its scheme ended at [schemeEnd]. */
        private inner class Challenge(val scheme: String, val schemeEnd: Int) {
            val parameters = LinkedHashMap<String, String>()
            var token68: String? = null

            /** Whether a token68 may start at [start]: only for schemes with token68 and as the first credentials. */
            fun acceptsToken68(start: Int): Boolean =
                scheme !in PARAMETER_SCHEMES && parameters.isEmpty() && token68 == null && isToken68(schemeEnd, start)

            fun build(): AuthChallenge = AuthChallenge(scheme, parameters, token68)
        }

        fun challenges(): List<AuthChallenge> {
            val result = ArrayList<AuthChallenge>()
            var current: Challenge? = null
            while (skipSeparators()) {
                // before reading a token: a token68 may start with `/`, which is no token character
                if (current?.acceptsToken68(i) == true) {
                    current.token68 = unquoted(from = i)
                    continue
                }
                val token = token()
                if (token.isEmpty()) {
                    i++ // not a token character: skip it
                    continue
                }
                val value = parameterValue()
                if (value != null) {
                    current?.parameters?.putIfAbsent(token.lowercase(), value)
                } else {
                    current?.let { result += it.build() }
                    current = Challenge(token.lowercase(), i)
                }
            }
            current?.let { result += it.build() }
            return result
        }

        /** Skips whitespace and commas; returns whether input is left. */
        private fun skipSeparators(): Boolean {
            skip { it == ' ' || it == '\t' || it == ',' }
            return i < s.length
        }

        /**
         * The value of an auth parameter if `=` follows the token just read (whitespace around it allowed), quoted or
         * not. Otherwise `null`, and the position stays right after the token.
         */
        private fun parameterValue(): String? {
            val afterToken = i
            skipWhitespace()
            if (peek() != '=') {
                i = afterToken
                return null
            }
            i++
            skipWhitespace()
            return if (peek() == '"') quoted() else unquoted(from = i)
        }

        /**
         * Whether a token68 (`[A-Za-z0-9-._~+/]+=*`) starts at [start] directly after the scheme ending at
         * [schemeEnd]: only whitespace may separate them (a token after a comma is the next scheme), and it must be
         * followed by the end or a comma, otherwise it is the name of an auth parameter.
         */
        private fun isToken68(schemeEnd: Int, start: Int): Boolean =
            schemeEnd < start && s.substring(schemeEnd, start).all(::isWhitespace) && TOKEN68.matchesAt(s, start)

        private fun token(): String {
            val start = i
            while (i < s.length && isTokenChar(s[i])) i++
            return s.substring(start, i)
        }

        /** An unquoted value (or token68) starting at [from]: everything up to a comma or whitespace. */
        private fun unquoted(from: Int): String {
            i = from
            while (i < s.length && s[i] != ',' && !isWhitespace(s[i])) i++
            return s.substring(from, i)
        }

        /** A quoted string starting at the opening quote, unescaped; unterminated strings take the rest. */
        private fun quoted(): String {
            val out = StringBuilder()
            i++ // opening quote
            while (i < s.length) {
                val c = s[i++]
                when {
                    c == '\\' && i < s.length -> out.append(s[i++])
                    c == '"' -> return out.toString()
                    else -> out.append(c)
                }
            }
            return out.toString()
        }

        private fun peek(): Char? = s.getOrNull(i)

        private fun skipWhitespace() = skip(::isWhitespace)

        private inline fun skip(predicate: (Char) -> Boolean) {
            while (i < s.length && predicate(s[i])) i++
        }

        private fun isWhitespace(c: Char): Boolean = c == ' ' || c == '\t'

        private fun isTokenChar(c: Char): Boolean = c.code in 33..126 && c !in "\"(),/:;<=>?@[\\]{}"

        private companion object {
            /**
             * Schemes whose challenges only have parameters, so `realm=` is an empty parameter and never a token68
             * (like Docker's parser, which knows no token68 at all).
             */
            val PARAMETER_SCHEMES = setOf("basic", "bearer")

            /** A token68 followed by optional whitespace and the end or a comma. */
            val TOKEN68 = Regex("[A-Za-z0-9._~+/-]++=*+[ \t]*+(?:,|\\z)")
        }
    }
}
