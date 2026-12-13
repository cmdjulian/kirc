package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidReferenceException
import de.cmdjulian.kirc.chance
import de.cmdjulian.kirc.mutate
import de.cmdjulian.kirc.pick
import de.cmdjulian.kirc.propertyConfig
import de.cmdjulian.kirc.propertyTest
import de.cmdjulian.kirc.stringOf
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.codepoints
import io.kotest.property.arbitrary.filter
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import org.junit.jupiter.api.Test

/**
 * Property-based tests of [ImageReference] parsing: references generated from the grammar of
 * `github.com/distribution/reference`, near-valid mutations of them and arbitrary strings.
 */
class ImageReferencePropertyTest {
    @Test
    fun `generated references parse to their normalized parts`(): Unit = propertyTest {
        checkAll(propertyConfig(), references) { generated ->
            val reference = ImageReference.parse(generated.text)

            reference.registry.value shouldBe generated.expectedRegistry
            reference.repository.path shouldBe generated.expectedRepository
            reference.tag?.value shouldBe generated.expectedTag
            reference.digest?.toString() shouldBe generated.digest
        }
    }

    @Test
    fun `toString parses back to an equal reference`(): Unit = propertyTest {
        checkAll(propertyConfig(), references) { generated ->
            val reference = ImageReference.parse(generated.text)
            val reparsed = ImageReference.parse(reference.toString())

            reparsed shouldBe reference
            reparsed.toString() shouldBe reference.toString()
            RepositoryRef.parse(reference.name) shouldBe reference.repositoryRef
        }
    }

    @Test
    fun `familiar strings parse back to an equal reference`(): Unit = propertyTest {
        checkAll(propertyConfig(), references) { generated ->
            val reference = ImageReference.parse(generated.text)
            // Like Docker's FamiliarString, a Docker Hub path whose first component looks like a registry
            // (docker.io/foo.bar/baz -> foo.bar/baz) does not parse back to Docker Hub.
            val first = reference.familiarName.substringBefore('/', missingDelimiterValue = "")
            if (reference.registry.isDockerHub && ('.' in first || first == "localhost")) return@checkAll

            ImageReference.parse(reference.familiarString) shouldBe reference
        }
    }

    @Test
    fun `familiar names get docker io and the library prefix`(): Unit = propertyTest {
        checkAll(propertyConfig(), familiarPaths) { path ->
            val reference = ImageReference.parse(path)

            reference shouldBe ImageReference.parse("docker.io/$path")
            reference shouldBe ImageReference.parse("index.docker.io/$path")
            reference.repository.path shouldBe if ('/' in path) path else "library/$path"
            reference.tag shouldBe Tag.LATEST
            reference.familiarName shouldBe path
        }
    }

    @Test
    fun `arbitrary strings parse or throw InvalidReferenceException`(): Unit = propertyTest {
        val inputs = Arb.choice(
            Arb.string(0..80),
            Arb.string(0..40, Arb.codepoints()),
            stringOf(REFERENCE_CHARS, 0..60),
            stringOf(REFERENCE_CHARS, 900..1100),
            repeatedUnits,
            arbitrary { random -> random.mutate(references.bind().text, REFERENCE_CHARS) },
        )
        checkAll(propertyConfig(iterations = 3000), inputs) { input ->
            val result = runCatching { ImageReference.parse(input) }
            result.exceptionOrNull()?.shouldBeInstanceOf<InvalidReferenceException>()
            ImageReference.parseOrNull(input) shouldBe result.getOrNull()
            ImageReference.isValid(input) shouldBe result.isSuccess
            // whatever parses, parses back from its toString
            result.getOrNull()?.let { ImageReference.parse(it.toString()) shouldBe it }
        }
    }

    @Test
    fun `the possessive grammar matches like the literal translation of regexp go`(): Unit = propertyTest {
        val inputs = Arb.choice(
            references.map { it.text },
            arbitrary { random -> random.mutate(references.bind().text, REFERENCE_CHARS) },
            stringOf(REFERENCE_CHARS, 0..40),
        )
        checkAll(propertyConfig(iterations = 3000), inputs) { input ->
            val literal = LiteralGrammar.reference.matchEntire(input)
            val match = ReferenceGrammar.reference.matchEntire(input)

            (match != null) shouldBe (literal != null)
            if (match != null && literal != null) {
                listOf("name", "tag", "digest").map { match.groups[it]?.value.orEmpty() } shouldBe literal.groupValues.drop(1)
            }
        }
    }

    @Test
    fun `uppercase repository names are rejected`(): Unit = propertyTest {
        checkAll(propertyConfig(), references) { generated ->
            // the last component: an uppercase first component of several would be a registry
            val path = generated.path.substringBeforeLast('/', "") + (if ('/' in generated.path) "/" else "") +
                generated.path.substringAfterLast('/').uppercase()
            if (path == path.lowercase()) return@checkAll
            val input = generated.copy(path = path).text

            shouldThrow<InvalidReferenceException> { ImageReference.parse(input) }.message shouldContain "must be lowercase"
        }
    }

    @Test
    fun `repository paths of at most 255 characters are accepted, longer ones rejected`(): Unit = propertyTest {
        checkAll(propertyConfig(iterations = 300), Arb.int(1..400)) { length ->
            val path = longPath(length)
            val input = "ghcr.io/$path:v1"

            if (length <= ReferenceGrammar.NAME_TOTAL_LENGTH_MAX) {
                ImageReference.parse(input).repository.path shouldBe path
            } else {
                shouldThrow<InvalidReferenceException> { ImageReference.parse(input) }
                    .message shouldContain "repository name must not be more than 255 characters"
            }
        }
    }

    @Test
    fun `references longer than 1024 characters are rejected`(): Unit = propertyTest {
        checkAll(propertyConfig(iterations = 100), stringOf(REFERENCE_CHARS, 1025..5000)) { input ->
            shouldThrow<InvalidReferenceException> { ImageReference.parse(input) }.message shouldContain "reference too long"
        }
    }

    @Test
    fun `64 character hex identifiers are rejected`(): Unit = propertyTest {
        checkAll(propertyConfig(), stringOf(HEX, 64..64)) { identifier ->
            shouldThrow<InvalidReferenceException> { ImageReference.parse(identifier) }
                .message shouldContain "cannot specify 64-byte hexadecimal strings"
            // with a registry it is an ordinary repository name
            ImageReference.parse("docker.io/$identifier").repository.path shouldBe "library/$identifier"
        }
    }

    @Test
    fun `references with invalid digests are rejected`(): Unit = propertyTest {
        val badDigests = Arb.choice(
            // the grammar accepts 32 or more hex characters of any case; the digest then needs the algorithm's length
            arbitrary { "sha256:" + stringOf(HEX, 32..200).bind() }.filter { it.length != "sha256:".length + 64 },
            arbitrary { "sha512:" + stringOf(HEX, 32..63).bind() },
            arbitrary { "sha256:" + stringOf("0123456789ABCDEF", 64..64).bind() }.filter { it.any { c -> c in 'A'..'F' } },
            arbitrary { random -> random.pick(listOf("md5", "sha1", "blake3", "sha256+b64u")) + ":" + stringOf(HEX, 64..64).bind() },
        )
        checkAll(propertyConfig(), references, badDigests) { generated, digest ->
            val input = generated.copy(digest = digest).text

            val error = shouldThrow<InvalidReferenceException> { ImageReference.parse(input) }
            error.cause.shouldBeInstanceOf<IllegalArgumentException>()
            error.message shouldContain digest
        }
    }

    @Test
    fun `registries split into host and port`(): Unit = propertyTest {
        checkAll(propertyConfig(), hosts.filter { it != "index.docker.io" }, Arb.int(0..65535)) { host, port ->
            Registry(host).host shouldBe host
            Registry(host).port.shouldBeNull()
            Registry("$host:$port").host shouldBe host
            Registry("$host:$port").port.shouldNotBeNull() shouldBe port
        }
    }

    /** A reference generated from the grammar, and the parts it must parse to. */
    data class GeneratedReference(val domain: String?, val path: String, val tag: String?, val digest: String?) {
        val text: String
            get() = buildString {
                if (domain != null) append(domain).append('/')
                append(path)
                if (tag != null) append(':').append(tag)
                if (digest != null) append('@').append(digest)
            }

        val expectedRegistry: String get() = if (domain == null || domain == "index.docker.io") "docker.io" else domain

        val expectedRepository: String get() = if (expectedRegistry == "docker.io" && '/' !in path) "library/$path" else path

        val expectedTag: String? get() = tag ?: if (digest == null) "latest" else null

        override fun toString(): String = text
    }

    /** distribution/reference's regexp.go v0.6.0 translated literally: plain quantifiers, alternation. */
    private object LiteralGrammar {
        const val ALPHANUMERIC = "[a-z0-9]+"
        const val SEPARATOR = "(?:[._]|__|[-]+)"
        const val DOMAIN_NAME_COMPONENT = "(?:[a-zA-Z0-9]|[a-zA-Z0-9][a-zA-Z0-9-]*[a-zA-Z0-9])"
        const val OPTIONAL_PORT = "(?::[0-9]+)?"
        const val TAG = "\\w[\\w.-]{0,127}"
        const val DIGEST = "[A-Za-z][A-Za-z0-9]*(?:[-_+.][A-Za-z][A-Za-z0-9]*)*[:][0-9A-Fa-f]{32,}"
        const val IPV6_ADDRESS = "\\[(?:[a-fA-F0-9:]+)\\]"
        const val DOMAIN_NAME = "$DOMAIN_NAME_COMPONENT(?:\\.$DOMAIN_NAME_COMPONENT)*"
        const val HOST = "(?:$DOMAIN_NAME|$IPV6_ADDRESS)"
        const val DOMAIN_AND_PORT = "$HOST$OPTIONAL_PORT"
        const val PATH_COMPONENT = "$ALPHANUMERIC(?:$SEPARATOR$ALPHANUMERIC)*"
        const val REMOTE_NAME = "$PATH_COMPONENT(?:/$PATH_COMPONENT)*"
        const val NAME = "(?:$DOMAIN_AND_PORT/)?$REMOTE_NAME"

        val reference = Regex("^($NAME)(?::($TAG))?(?:@($DIGEST))?$")
    }

    private companion object {
        const val ALPHANUMERIC = "abcdefghijklmnopqrstuvwxyz0123456789"
        const val LABEL = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        const val WORD = LABEL + "_"
        const val HEX = "0123456789abcdef"
        const val REFERENCE_CHARS = "abcxyzAZ0189._-:/@[]"
        val SEPARATORS = listOf(".", "_", "__", "-", "--", "---")

        /** `[a-z0-9]+(?:separator[a-z0-9]+)*`; a first component of a reference without registry has no `.`. */
        fun pathComponent(dots: Boolean): Arb<String> = arbitrary { random ->
            val separators = if (dots) SEPARATORS else SEPARATORS - "."
            buildString {
                append(stringOf(ALPHANUMERIC, 1..8).bind())
                repeat(random.random.nextInt(3)) { append(random.pick(separators)).append(stringOf(ALPHANUMERIC, 1..8).bind()) }
            }
        }

        fun path(withRegistry: Boolean): Arb<String> = arbitrary { random ->
            List(random.random.nextInt(1, 5)) { pathComponent(dots = withRegistry || it > 0).bind() }.joinToString("/")
        }

        /** A DNS label `[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?`. */
        val label: Arb<String> = arbitrary { random ->
            val first = stringOf(LABEL, 1..1).bind()
            if (random.chance(0.5)) first else first + stringOf("$LABEL-", 0..6).bind() + stringOf(LABEL, 1..1).bind()
        }

        /** Hosts that are a registry as first path component: with a `.` or `:`, `localhost` or uppercase. */
        val hosts: Arb<String> = arbitrary { random ->
            when (random.random.nextInt(4)) {
                0 -> random.pick(listOf("localhost", "docker.io", "index.docker.io", "registry-1.docker.io", "LOCALDOMAIN", "127.0.0.1"))
                1 -> "[" + random.pick(listOf("::1", "fc00::1", "fc00:1:2:3:4:5:6:7", "2001:DB8::abcd")) + "]"
                else -> List(random.random.nextInt(2, 5)) { label.bind() }.joinToString(".")
            }
        }

        val domains: Arb<String> = arbitrary { random ->
            val host = hosts.bind()
            if (random.chance(0.3)) "$host:${random.random.nextInt(1, 65536)}" else host
        }

        /** `\w[\w.-]{0,127}`, mostly short. */
        val tags: Arb<String> = arbitrary { random ->
            stringOf(WORD, 1..1).bind() + stringOf("$WORD.-", if (random.chance(0.1)) 100..127 else 0..12).bind()
        }

        val digests: Arb<String> = arbitrary { random ->
            val algorithm = random.pick(Digest.Algorithm.entries)
            "$algorithm:" + stringOf(HEX, algorithm.hexLength..algorithm.hexLength).bind()
        }

        val references: Arb<GeneratedReference> = arbitrary { random ->
            val domain = if (random.chance(0.6)) domains.bind() else null
            GeneratedReference(
                domain,
                path(withRegistry = domain != null).bind(),
                if (random.chance(0.6)) tags.bind() else null,
                if (random.chance(0.4)) digests.bind() else null,
            )
        }

        val familiarPaths: Arb<String> = path(withRegistry = false)

        /** Long runs of separators and components, where a backtracking regex would overflow the stack. */
        val repeatedUnits: Arb<String> = arbitrary { random ->
            val unit = random.pick(listOf("a-", "a.", "a/", "a__", "1:", "a-b.", "[::1]", "a.b/"))
            val prefix = random.pick(listOf("", "ghcr.io/", "localhost:5000/"))
            (prefix + unit.repeat(1100 / unit.length)).take(random.random.nextInt(200, 1025))
        }

        /** A repository path of exactly [length] characters. */
        fun longPath(length: Int): String = (0 until length).joinToString("") { if (it % 10 == 9 && it < length - 1) "/" else "a" }
    }
}
