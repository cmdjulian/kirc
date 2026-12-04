package de.cmdjulian.kirc.auth

/**
 * One challenge of a `WWW-Authenticate` header (RFC 7235), e.g. `Bearer realm="https://auth.docker.io/token",
 * service="registry.docker.io"`.
 *
 * @property scheme the auth scheme in lower case, e.g. `bearer` or `basic`
 * @property parameters the auth parameters with lower case names; the first occurrence of a name wins
 * @property token68 the token68 form of the credentials (`Negotiate abc==`), if used instead of parameters
 */
internal class AuthChallenge(
    val scheme: String,
    val parameters: Map<String, String> = emptyMap(),
    val token68: String? = null,
) {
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
         * scheme and parameter names is ignored, unquoted values may contain any character but `,` and whitespace,
         * malformed parts are skipped.
         */
        fun parse(value: String): List<AuthChallenge> = Parser(value).challenges()
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun challenges(): List<AuthChallenge> {
            val result = ArrayList<AuthChallenge>()
            var scheme: String? = null
            var params = LinkedHashMap<String, String>()
            var token68: String? = null
            var schemeEnd = -1

            fun finish() {
                scheme?.let { result += AuthChallenge(it, params, token68) }
                scheme = null
                params = LinkedHashMap()
                token68 = null
            }

            while (true) {
                skip { it == ' ' || it == '\t' || it == ',' }
                if (i >= s.length) break
                val tokenStart = i
                val token = token()
                if (token.isEmpty()) {
                    i++ // not a token character: skip it
                    continue
                }
                val afterToken = i
                if (scheme != null && scheme !in PARAMETER_SCHEMES && params.isEmpty() && token68 == null &&
                    isToken68(schemeEnd, tokenStart)
                ) {
                    i = tokenStart
                    token68 = token68Value()
                    continue
                }
                skip { it == ' ' || it == '\t' }
                if (peek() == '=') {
                    i++
                    skip { it == ' ' || it == '\t' }
                    val value = if (peek() == '"') quoted() else unquoted()
                    if (scheme != null) params.putIfAbsent(token.lowercase(), value)
                } else {
                    finish()
                    scheme = token.lowercase()
                    schemeEnd = afterToken
                    i = afterToken
                }
            }
            finish()
            return result
        }

        /**
         * Whether a token68 (`[A-Za-z0-9-._~+/]+=*`) starts at [start] directly after the scheme ending at
         * [schemeEnd]: only whitespace may separate them (a token after a comma is the next scheme), and it must be
         * followed by the end or a comma, otherwise it is the name of an auth parameter.
         */
        private fun isToken68(schemeEnd: Int, start: Int): Boolean {
            if (schemeEnd < 0 || start <= schemeEnd || (schemeEnd until start).any { s[it] != ' ' && s[it] != '\t' }) return false
            var j = start
            while (j < s.length && (s[j] in 'A'..'Z' || s[j] in 'a'..'z' || s[j] in '0'..'9' || s[j] in "-._~+/")) j++
            if (j == start) return false
            while (j < s.length && s[j] == '=') j++
            while (j < s.length && (s[j] == ' ' || s[j] == '\t')) j++
            return j == s.length || s[j] == ','
        }

        private fun token68Value(): String {
            val start = i
            while (i < s.length && s[i] != ',' && s[i] != ' ' && s[i] != '\t') i++
            return s.substring(start, i)
        }

        private fun token(): String {
            val start = i
            while (i < s.length && isTokenChar(s[i])) i++
            return s.substring(start, i)
        }

        private fun unquoted(): String {
            val start = i
            while (i < s.length && s[i] != ',' && s[i] != ' ' && s[i] != '\t') i++
            return s.substring(start, i)
        }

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
            return out.toString() // unterminated: take the rest
        }

        private fun peek(): Char? = s.getOrNull(i)

        private inline fun skip(predicate: (Char) -> Boolean) {
            while (i < s.length && predicate(s[i])) i++
        }

        private fun isTokenChar(c: Char): Boolean =
            c.code in 33..126 && c !in "\"(),/:;<=>?@[\\]{}"

        private companion object {
            /**
             * Schemes whose challenges only have parameters, so `realm=` is an empty parameter and never a token68
             * (like Docker's parser, which knows no token68 at all).
             */
            val PARAMETER_SCHEMES = setOf("basic", "bearer")
        }
    }
}
