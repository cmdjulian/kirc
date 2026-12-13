package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.chance
import de.cmdjulian.kirc.pick
import de.cmdjulian.kirc.propertyConfig
import de.cmdjulian.kirc.propertyTest
import de.cmdjulian.kirc.stringOf
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.codepoints
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import org.junit.jupiter.api.Test
import kotlin.math.sign

/**
 * Property-based tests of [Platform] parsing, formatting and normalization and of [PlatformMatcher], against the
 * behaviour of `github.com/containerd/platforms`.
 */
class PlatformPropertyTest {
    @Test
    fun `normalize is idempotent`(): Unit = propertyTest {
        checkAll(propertyConfig(), platforms) { platform ->
            platform.normalize().normalize() shouldBe platform.normalize()
        }
    }

    @Test
    fun `normalized platforms parse back from formatAll`(): Unit = propertyTest {
        checkAll(propertyConfig(), platforms) { platform ->
            val normalized = platform.normalize()

            Platform.parse(normalized.formatAll()) shouldBe normalized
        }
    }

    @Test
    fun `normalized platforms parse back from format without os version and features`(): Unit = propertyTest {
        checkAll(propertyConfig(), platforms) { platform ->
            val normalized = platform.normalize()

            Platform.parse(normalized.format()) shouldBe Platform(normalized.os, normalized.architecture, normalized.variant)
        }
    }

    @Test
    fun `arbitrary strings parse or throw IllegalArgumentException`(): Unit = propertyTest {
        val inputs = Arb.choice(Arb.string(0..60), Arb.string(0..30, Arb.codepoints()), stringOf("linuxarm64v8/()+%2F.-_*", 0..40))
        checkAll(propertyConfig(), inputs) { input ->
            val result = runCatching { Platform.parse(input) }
            result.exceptionOrNull()?.shouldBeInstanceOf<IllegalArgumentException>()
            Platform.parseOrNull(input) shouldBe result.getOrNull()
        }
    }

    @Test
    fun `a platform matches itself`(): Unit = propertyTest {
        checkAll(propertyConfig(), platforms) { platform ->
            val normalized = platform.normalize()
            PlatformMatcher.onlyStrict(normalized).matches(normalized).shouldBeTrue()
            // unknown arm64 variants (v7, v10, ...) match nothing, like containerd
            if (normalized.architecture == "arm64" && (normalized.variant ?: "v8") !in ARM64_VARIANTS) return@checkAll
            PlatformMatcher.only(normalized).matches(normalized).shouldBeTrue()
        }
    }

    @Test
    fun `matchers compare antisymmetrically`(): Unit = propertyTest {
        checkAll(propertyConfig(), platforms, platforms, platforms) { wanted, a, b ->
            val matcher = PlatformMatcher.only(wanted)

            matcher.compare(a, a) shouldBe 0
            matcher.compare(a, b).sign shouldBe -matcher.compare(b, a).sign
        }
    }

    @Test
    fun `only prefers the closest platform like containerd`(): Unit = propertyTest {
        val cases = arbitrary { random ->
            val wanted = random.pick(PREFERENCES.keys.toList())
            val preferences = PREFERENCES.getValue(wanted).map(Platform::parse)
            val candidates =
                (preferences.filter { random.chance(0.4) } + NOT_MATCHING.filter { random.chance(0.3) }).shuffled(random.random)
            Selection(Platform.parse(wanted), candidates, preferences)
        }
        checkAll(propertyConfig(), cases) { [wanted, candidates, preferences] ->
            val matcher = PlatformMatcher.only(wanted)
            val expected = preferences.filter { it in candidates }

            withClue("$wanted from $candidates") {
                matcher.select(candidates) shouldBe expected.firstOrNull()
                candidates.filter(matcher::matches).sortedWith(matcher) shouldBe expected
            }
        }
    }

    /** A wanted platform, the candidates to choose from and all platforms it runs, most preferred first. */
    data class Selection(val wanted: Platform, val candidates: List<Platform>, val preferences: List<Platform>)

    private companion object {
        const val COMPONENT = "abcdefghijklmnopqrstuvwxyz0123456789_-"
        const val OPTION = "abcXYZ019_.-%+()/"

        val ARM64_VARIANTS = buildSet {
            add("v8")
            (0..9).mapTo(this) { "v8.$it" }
            add("v9")
            (0..7).mapTo(this) { "v9.$it" }
        }

        fun arm(from: Int): List<String> = (from downTo 5).map { "linux/arm/v$it" }

        fun arm64v8(newestMinor: Int): List<String> = (newestMinor downTo 1).map { "linux/arm64/v8.$it" } + "linux/arm64"

        fun arm64v9(minor: Int): List<String> = buildList {
            (minor downTo 1).mapTo(this) { "linux/arm64/v9.$it" }
            add("linux/arm64/v9")
            addAll(arm64v8(minOf(minor + 5, 9)))
        }

        /**
         * containerd's platform vectors written out: the platforms a platform runs, most preferred first. arm64 runs the
         * older arm64 minor versions (v9.x also v8.(x+5)), then arm from v8 down to v5; amd64 runs older variants and 386.
         */
        val PREFERENCES: Map<String, List<String>> = buildMap {
            put("linux/arm64", arm64v8(0) + arm(8))
            for (minor in 1..9) put("linux/arm64/v8.$minor", arm64v8(minor) + arm(8))
            put("linux/arm64/v9", arm64v9(0) + arm(8))
            for (minor in 1..7) put("linux/arm64/v9.$minor", arm64v9(minor) + arm(8))
            for (version in 5..8) put("linux/arm/v$version", arm(version))
            put("linux/amd64", listOf("linux/amd64", "linux/386"))
            for (version in 2..4) {
                put(
                    "linux/amd64/v$version",
                    buildList {
                        (version downTo 2).mapTo(this) { "linux/amd64/v$it" }
                        add("linux/amd64")
                        add("linux/386")
                    },
                )
            }
        }

        val NOT_MATCHING = listOf("windows/arm64", "linux/arm64/v10", "linux/arm/v4", "linux/ppc64le", "darwin/amd64", "linux/riscv64")
            .map(Platform::parse)

        val oses: Arb<String> = Arb.choice(
            Arb.element("linux", "Linux", "windows", "darwin", "macos", "MacOS", "freebsd", ""),
            stringOf(COMPONENT, 1..8),
        )

        val architectures: Arb<String> = Arb.choice(
            Arb.element(
                "amd64", "x86_64", "x86-64", "AMD64", "i386", "386", "aarch64", "arm64", "ARM64", "arm", "armhf", "armel",
                "ppc64le", "s390x", "riscv64", "loong64",
            ),
            stringOf("$COMPONENT.", 1..8),
        )

        val variants: Arb<String?> = Arb.choice(
            Arb.element(
                null, "", "v1", "v2", "v3", "v5", "v6", "v7", "v8", "V8", "5", "6", "7", "8", "9", "9.0", "v8.0", "v8.2", "v9",
                "v9.0", "v9.3", "v10",
            ),
            stringOf("abcvV0189_.-", 1..6),
        )

        val platforms: Arb<Platform> = arbitrary { random ->
            Platform(
                oses.bind(),
                architectures.bind(),
                variants.bind(),
                if (random.chance(0.5)) stringOf(OPTION, 0..12).bind() else null,
                List(random.random.nextInt(4)) {
                    if (random.chance(0.3)) random.pick(listOf("win32k", "gpu")) else stringOf(OPTION, 1..6).bind()
                },
            )
        }
    }
}
