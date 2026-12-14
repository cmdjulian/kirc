package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidReferenceException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

class RelativeReferenceTest {
    @Test
    fun `parses registry-less references without adding library prefix`() {
        val digest = "sha256:" + "a".repeat(64)

        val simple = RelativeReference.parse("foo")
        simple.path shouldBe "foo"
        simple.tag.shouldBeNull()
        simple.digest.shouldBeNull()
        simple.toString() shouldBe "foo"

        val tagged = RelativeReference.parse("foo:1")
        tagged.path shouldBe "foo"
        tagged.tag shouldBe Tag("1")
        tagged.digest.shouldBeNull()
        tagged.toString() shouldBe "foo:1"

        val nested = RelativeReference.parse("foo/bar:v2")
        nested.path shouldBe "foo/bar"
        nested.tag shouldBe Tag("v2")
        nested.toString() shouldBe "foo/bar:v2"

        val lib = RelativeReference.parse("library/foo")
        lib.path shouldBe "library/foo"
        lib.toString() shouldBe "library/foo"

        val digestOnly = RelativeReference.parse("team/app@$digest")
        digestOnly.path shouldBe "team/app"
        digestOnly.tag.shouldBeNull()
        digestOnly.digest shouldBe Digest.parse(digest)
        digestOnly.toString() shouldBe "team/app@$digest"

        val both = RelativeReference.parse("team/app:1.0@$digest")
        both.tag shouldBe Tag("1.0")
        both.digest shouldBe Digest.parse(digest)
        both.toString() shouldBe "team/app:1.0@$digest"
    }

    @Test
    fun `rejects references with a registry domain under Docker rules`() {
        for (input in listOf("localhost/foo", "host:5000/foo", "a.b/foo", "a_b.c/foo", "docker.io/library/alpine:3.21")) {
            val err = shouldThrow<InvalidReferenceException> { RelativeReference.parse(input) }
            err.message shouldContain "must not include a registry"
            RelativeReference.parseOrNull(input).shouldBeNull()
            RelativeReference.isValid(input).shouldBeFalse()
        }
    }

    @Test
    fun `rejects uppercase, 64-hex identifiers, empty, and over-length inputs`() {
        shouldThrow<InvalidReferenceException> { RelativeReference.parse("") }
        shouldThrow<InvalidReferenceException> { RelativeReference.parse("Foo/bar") }
        shouldThrow<InvalidReferenceException> { RelativeReference.parse("foo/Bar:1") }
        shouldThrow<InvalidReferenceException> { RelativeReference.parse("foo/bar:bad!") }
        shouldThrow<InvalidReferenceException> { RelativeReference.parse("foo@md5:${"a".repeat(32)}") }
        shouldThrow<InvalidReferenceException> { RelativeReference.parse("a".repeat(64)) }
        shouldThrow<InvalidReferenceException> { RelativeReference.parse("a".repeat(ReferenceGrammar.NAME_TOTAL_LENGTH_MAX + 1)) }
        shouldThrow<InvalidReferenceException> { RelativeReference.parse("foo/" + "a".repeat(ReferenceGrammar.REFERENCE_TOTAL_LENGTH_MAX)) }
    }

    @Test
    fun `withRegistry and ImageReference relative round-trip`() {
        val rel = RelativeReference.parse("foo:1")
        rel.withRegistry(Registry("host:5000")) shouldBe ImageReference.parse("host:5000/foo:1")
        rel.withRegistry(Registry.DOCKER_HUB) shouldBe ImageReference.parse("docker.io/library/foo:1")

        val normalized = ImageReference.parse("foo:1")
        normalized.relative shouldBe RelativeReference.parse("library/foo:1")
        normalized.relative.withRegistry(Registry.DOCKER_HUB) shouldBe normalized

        val custom = ImageReference.parse("ghcr.io/team/app:2.0")
        custom.relative shouldBe RelativeReference.parse("team/app:2.0")
        custom.relative.withRegistry(Registry("ghcr.io")) shouldBe custom
    }

    @Test
    fun `canonical toString round-trips through parse and equals`() {
        for (raw in listOf("foo", "foo:1", "team/app:1.0", "team/app@sha256:${"b".repeat(64)}")) {
            val parsed = RelativeReference.parse(raw)
            RelativeReference.parse(parsed.toString()) shouldBe parsed
            RelativeReference(raw) shouldBe parsed
            RelativeReference.isValid(raw).shouldBeTrue()
        }

        val digest = Digest.parse("sha256:" + "c".repeat(64))
        val base = RelativeReference.of(Repository("team/app"))
        val tagged = base.withTag(Tag("v1"))
        val withBoth = tagged.withDigest(digest)
        tagged shouldBe RelativeReference.parse("team/app:v1")
        withBoth shouldBe RelativeReference.parse("team/app:v1@$digest")
        withBoth.hashCode() shouldBe RelativeReference.parse("team/app:v1@$digest").hashCode()
        (withBoth == base).shouldBeFalse()
        (withBoth == tagged).shouldBeFalse()
        (withBoth.equals("not-a-ref")).shouldBeFalse()
    }

    @Test
    fun `a repository whose first component names a registry is rejected, as it would not parse back`() {
        // V19: `localhost/app:1` and `foo.com/bar` parse as references with a registry, not as relative ones
        for (path in listOf("foo.com/bar", "localhost/app", "a.b/c/d")) {
            shouldThrow<IllegalArgumentException> { RelativeReference.of(Repository(path)) }.message shouldContain path
            shouldThrow<IllegalArgumentException> { RelativeReference(Repository(path), Tag("1")) }
        }
        shouldThrow<IllegalArgumentException> { ImageReference.parse("ghcr.io/localhost/app:1").relative }
        shouldThrow<IllegalArgumentException> { ImageReference.parse("docker.io/foo.com/bar").relative }
        // a single component or a later component with a dot is fine and round-trips
        for (path in listOf("foo.com", "team/foo.com")) {
            val relative = RelativeReference.of(Repository(path), Tag("1"))
            RelativeReference.parse(relative.toString()) shouldBe relative
        }
    }
}
