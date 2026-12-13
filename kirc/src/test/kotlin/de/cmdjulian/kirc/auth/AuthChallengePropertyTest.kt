package de.cmdjulian.kirc.auth

import de.cmdjulian.kirc.chance
import de.cmdjulian.kirc.mutate
import de.cmdjulian.kirc.pick
import de.cmdjulian.kirc.propertyConfig
import de.cmdjulian.kirc.propertyTest
import de.cmdjulian.kirc.stringOf
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.matchers.shouldBe
import io.kotest.property.Arb
import io.kotest.property.RandomSource
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.codepoints
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import org.junit.jupiter.api.Test

/** Property-based tests of the `WWW-Authenticate` parser: generated RFC 7235 headers and arbitrary strings. */
class AuthChallengePropertyTest {
    @Test
    fun `generated headers parse to their challenges`(): Unit = propertyTest {
        checkAll(propertyConfig(), headers) { [challenges, header] ->
            AuthChallenge.parse(header) shouldBe challenges.map { it.expected }
        }
    }

    @Test
    fun `several header values parse like one header with all challenges`(): Unit = propertyTest {
        checkAll(propertyConfig(iterations = 300), Arb.list(headers, 0..3)) { values ->
            AuthChallenge.parse(values.map { it.header }) shouldBe values.flatMap { [challenges, _] -> challenges.map { it.expected } }
        }
    }

    @Test
    fun `arbitrary strings never throw`(): Unit = propertyTest {
        val inputs = Arb.choice(
            Arb.string(0..80),
            Arb.string(0..40, Arb.codepoints()),
            stringOf("Bearer realm=\"\\, \t()=x", 0..60),
            arbitrary { random -> random.mutate(headers.bind().header, "\"\\=, \t(a") },
        )
        checkAll(propertyConfig(iterations = 3000), inputs) { input ->
            shouldNotThrowAny { AuthChallenge.parse(input) }
        }
    }

    /** A generated auth parameter and how to write it. */
    internal data class Parameter(val name: String, val value: String, val quoted: Boolean)

    /** A generated challenge: parameters or a token68. */
    internal data class Challenge(val scheme: String, val parameters: List<Parameter>, val token68: String?) {
        val expected: AuthChallenge
            get() = AuthChallenge(
                scheme.lowercase(),
                LinkedHashMap<String, String>().apply {
                    parameters.forEach { (val name, val value) -> putIfAbsent(name.lowercase(), value) }
                },
                token68,
            )
    }

    /** Generated challenges and a header with all of them. */
    internal data class Header(val challenges: List<Challenge>, val header: String) {
        override fun toString(): String = header
    }

    private companion object {
        const val ALPHANUMERIC = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        const val TOKEN = "$ALPHANUMERIC!#$%&'*+-.^_`|~"
        const val TOKEN68 = "$ALPHANUMERIC-._~+/"
        val KNOWN_SCHEMES = listOf("Bearer", "Basic", "bearer", "BASIC")

        /** Optional whitespace. */
        fun RandomSource.ows(): String = pick(listOf("", "", " ", "\t", "  "))

        /** A quoted string; `"` and `\` escaped, other characters escaped at random (a quoted pair is the character). */
        fun RandomSource.quote(value: String): String = buildString {
            append('"')
            for (c in value) {
                if (c == '"' || c == '\\' || chance(0.1)) append('\\')
                append(c)
            }
            append('"')
        }

        val values: Arb<String> = Arb.choice(Arb.string(0..20), Arb.string(0..8, Arb.codepoints()), stringOf(TOKEN, 1..12))

        val parameters: Arb<Parameter> = arbitrary { random ->
            val value = values.bind()
            // unquoted only where the grammar allows it: a non-empty token (an empty one could be a token68 `name=`)
            val quoted = value.isEmpty() || value.any { it !in TOKEN } || random.chance(0.5)
            Parameter(stringOf(TOKEN, 1..10).bind(), value, quoted)
        }

        val challenges: Arb<Challenge> = arbitrary { random ->
            val scheme = if (random.chance(0.5)) random.pick(KNOWN_SCHEMES) else stringOf(TOKEN, 1..10).bind()
            if (scheme.lowercase() !in setOf("basic", "bearer") && random.chance(0.2)) {
                Challenge(scheme, emptyList(), stringOf(TOKEN68, 1..20).bind() + "=".repeat(random.random.nextInt(3)))
            } else {
                Challenge(scheme, Arb.list(parameters, 0..4).bind(), null)
            }
        }

        fun RandomSource.render(challenge: Challenge): String = buildString {
            append(challenge.scheme)
            challenge.token68?.let { append(' ').append(it) }
            challenge.parameters.forEachIndexed { index, (val name, val value, val quoted) ->
                append(if (index == 0) " " + ows() else ows() + "," + ows())
                append(name).append(ows()).append('=').append(ows())
                append(if (quoted) quote(value) else value)
            }
        }

        val headers: Arb<Header> = arbitrary { random ->
            val challenges = Arb.list(challenges, 1..3).bind()
            val separator = { random.ows() + random.pick(listOf(",", ",", ", ,")) + random.ows() }
            Header(challenges, random.ows() + challenges.joinToString("") { random.render(it) + separator() } + random.ows())
        }
    }
}

/** Property-based tests of [Scope] parsing. */
class ScopePropertyTest {
    @Test
    fun `scopes parse back from their string`(): Unit = propertyTest {
        checkAll(propertyConfig(), Arb.list(scopes, 0..4)) { scopes ->
            Scope.parseAll(scopes.joinToString(" ")) shouldBe scopes
            scopes.forEach { Scope.parseAll(it.toString()) shouldBe listOf(it) }
        }
    }

    @Test
    fun `arbitrary strings never throw`(): Unit = propertyTest {
        checkAll(propertyConfig(), Arb.choice(Arb.string(0..60), stringOf("repository:ab/:,* ", 0..40))) { input ->
            shouldNotThrowAny { Scope.parseAll(input) }
        }
    }

    private companion object {
        val scopes: Arb<Scope> = arbitrary { random ->
            Scope(
                random.pick(listOf("repository", "registry", "repository(plugin)")),
                stringOf("abc019/:._-", 0..20).bind(),
                Arb.list(stringOf("abcpulshdeto*", 1..6), 1..3).bind(),
            )
        }
    }
}
