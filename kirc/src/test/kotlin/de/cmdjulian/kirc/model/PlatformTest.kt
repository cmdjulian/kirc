package de.cmdjulian.kirc.model

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.Arguments.arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * Ports the tests of `github.com/containerd/platforms` v1.0.0-rc.5 (the version moby vendors): platforms_test.go,
 * compare_test.go, defaults_test.go, platform_windows_compat_test.go and the database normalization.
 */
class PlatformTest {
    // ---- platforms_test.go: TestParseSelector ----

    @ParameterizedTest(name = "{0}")
    @MethodSource("selectors")
    fun `parse selector`(input: String, expected: Platform, matches: List<Platform>, formatted: String, formatAll: Boolean) {
        val platform = Platform.parse(input)

        assertThat(platform).isEqualTo(expected)
        val matcher = PlatformMatcher.onlyStrict(platform)
        assertThat(matcher.matches(expected)).isTrue()
        for (candidate in matches) {
            assertThat(matcher.matches(candidate)).describedAs("%s matches %s", input, candidate).isTrue()
        }
        val actual = if (formatAll) platform.formatAll() else platform.format()
        assertThat(actual).isEqualTo(formatted)
        val reparsed = Platform.parse(actual)
        assertThat(if (formatAll) reparsed.formatAll() else reparsed.format()).isEqualTo(formatted)
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource("formatAllEncodings")
    fun `format all encoding`(platform: Platform, expected: String) {
        val formatted = platform.formatAll()

        assertThat(formatted).isEqualTo(expected)
        val reparsed = Platform.parse(formatted)
        assertThat(reparsed.osVersion).isEqualTo(platform.osVersion)
        assertThat(reparsed.osFeatures).isEqualTo(platform.osFeatures)
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "/linux/arm", "linux/arm/", "linux /arm", "linux/&arm", "linux/arm/foo/bar", "*", "linux/*"])
    fun `parse selector invalid`(input: String) {
        assertThatThrownBy { Platform.parse(input) }.isInstanceOf(IllegalArgumentException::class.java)
        assertThat(Platform.parseOrNull(input)).isNull()
    }

    @Test
    fun `parse rejects invalid escapes`() {
        assertThatThrownBy { Platform.parse("windows(50%zz)/amd64") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `format all skips empty os features`() {
        val platform = Platform("linux", "amd64", osFeatures = listOf("", "gpu", "", "simd"))

        assertThat(platform.formatAll()).isEqualTo("linux(+gpu+simd)/amd64")
    }

    @Test
    fun `format without os`() {
        assertThat(Platform("", "amd64").format()).isEqualTo("unknown")
        assertThat(Platform("", "amd64").formatAll()).isEqualTo("unknown")
    }

    // ---- database.go: normalizeArch / normalizeOS ----

    @ParameterizedTest(name = "{0}/{1}")
    @MethodSource("normalizations")
    fun `normalize architecture`(arch: String, variant: String, expectedArch: String, expectedVariant: String?) {
        val normalized = Platform("linux", arch, variant).normalize()

        assertThat(normalized.architecture).isEqualTo(expectedArch)
        assertThat(normalized.variant).isEqualTo(expectedVariant)
    }

    @Test
    fun `normalize os`() {
        assertThat(Platform("macOS", "arm64").normalize().os).isEqualTo("darwin")
        assertThat(Platform("Linux", "amd64").normalize().os).isEqualTo("linux")
        assertThat(Platform("", "amd64").normalize().os).isEqualTo(Platform.current().os)
        assertThat(Platform("linux", "amd64", osFeatures = listOf("b", "a", "b")).normalize().osFeatures)
            .containsExactly("a", "b")
    }

    // ---- defaults_test.go / defaults_unix_test.go ----

    @Test
    fun `current platform is normalized`() {
        val current = Platform.current()

        assertThat(current.normalize()).isEqualTo(current)
        assertThat(current.os).isNotEmpty()
        assertThat(current.architecture).isNotEmpty()
        assertThat(PlatformMatcher.current().matches(current)).isTrue()
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("javaOsNames")
    fun `host os from os name`(osName: String, expected: String) {
        assertThat(HostPlatform.goOs(osName)).isEqualTo(expected)
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("javaOsArchs")
    fun `host architecture from os arch`(osArch: String, expected: String) {
        assertThat(HostPlatform.goArch(osArch)).isEqualTo(expected)
    }

    // cpuinfo_linux_test.go: TestCPUVariant / TestGetCPUVariantFromArch
    @ParameterizedTest(name = "{0} -> {1}")
    @MethodSource("cpuArchitectures")
    fun `arm variant from cpuinfo`(cpuArchitecture: String, expected: String) {
        val lines = listOf("processor\t: 0", "BogoMIPS\t: 38.40", "CPU architecture: $cpuArchitecture", "CPU variant\t: 0x0")

        assertThat(HostPlatform.armVariant(lines)).isEqualTo(expected)
    }

    @Test
    fun `arm variant edge cases`() {
        val raspberryPiZero = listOf("model name\t: ARMv6-compatible processor rev 7 (v6l)", "CPU architecture: 7")

        assertThat(HostPlatform.armVariant(raspberryPiZero)).isEqualTo("v6")
        assertThat(HostPlatform.armVariant(listOf("model name\t: ARMv7 Processor rev 4 (v7l)", "CPU architecture: 7")))
            .isEqualTo("v7")
        assertThat(HostPlatform.armVariant(null)).isEqualTo("v7")
        assertThat(HostPlatform.armVariant(listOf("processor\t: 0"))).isEqualTo("v7")
    }

    @Test
    fun `fallback on os version`() {
        val platform = Platform("windows", "amd64", osVersion = "99.99.99.99")

        assertThat(PlatformMatcher.onlyStrict(platform).matches(Platform("windows", "amd64"))).isTrue()
    }

    @ParameterizedTest(name = "host {0} runs {1}: {2}")
    @MethodSource("wcowAbi")
    fun `match comparer match ABI check WCOW`(host: Platform, candidate: Platform, match: Boolean) {
        assertThat(PlatformMatcher.onlyStrict(host).matches(candidate)).isEqualTo(match)
        assertThat(PlatformMatcher.host(host).matches(candidate)).isEqualTo(match)
    }

    @Test
    fun `windows match comparer less`() {
        val host = Platform("windows", "amd64", osVersion = "10.0.17763.1")
        val platforms = listOf("10.0.17764.1", "", "10.0.17763.1", "10.0.17763.2", "10.0.17762.1")
            .map { Platform("windows", "amd64", osVersion = it) }

        val sorted = platforms.sortedWith(PlatformMatcher.host(host)).map { it.osVersion.orEmpty() }

        assertThat(sorted).containsExactly("10.0.17763.2", "10.0.17763.1", "", "10.0.17764.1", "10.0.17762.1")
    }

    // ---- platform_windows_compat_test.go ----

    @ParameterizedTest(name = "host {0} runs {1}: {2}")
    @MethodSource("windowsCompat")
    fun `windows platform compat`(hostBuild: Int, containerBuild: Int, shouldRun: Boolean) {
        assertThat(windowsHostRunsContainer(hostBuild, containerBuild)).isEqualTo(shouldRun)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("windowsOrder")
    fun `windows platform order`(name: String, host: Platform, platforms: List<Platform>, expected: Platform) {
        val best = platforms.sortedWith(PlatformMatcher.host(host)).first()

        assertThat(best.os).isEqualTo(expected.os)
        assertThat(best.osVersion).isEqualTo(expected.osVersion)
        assertThat(PlatformMatcher.host(host).select(platforms)).isEqualTo(expected)
    }

    // ---- compare_test.go ----

    @ParameterizedTest(name = "{0}")
    @MethodSource("only")
    fun `only`(platform: String, matching: List<String>, notMatching: List<String>) {
        assertMatches(PlatformMatcher.only(Platform.parse(platform)), platform, matching, notMatching)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("onlyStrict")
    fun `only strict`(platform: String, matching: List<String>, notMatching: List<String>) {
        assertMatches(PlatformMatcher.onlyStrict(Platform.parse(platform)), platform, matching, notMatching)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("compareOsFeatures")
    fun `compare os features`(platform: String, platforms: List<String>, expected: List<String>) {
        val p = Platform.parse(platform)
        val matchers = mapOf(
            "only" to PlatformMatcher.only(p),
            "only strict" to PlatformMatcher.onlyStrict(p),
        )
        for ((name, matcher) in matchers) {
            val sorted = platforms.map(Platform::parse).sortedWith(matcher).map { it.formatAll() }

            assertThat(sorted).describedAs(name).containsExactlyElementsOf(expected)
        }
    }

    @Test
    fun `only prefers the closest platform`() {
        val candidates = listOf("linux/386", "linux/arm/v6", "linux/amd64", "linux/arm64", "linux/arm/v7", "windows/amd64")
            .map(Platform::parse)

        assertThat(PlatformMatcher.only(Platform.parse("linux/amd64")).select(candidates))
            .isEqualTo(Platform.parse("linux/amd64"))
        assertThat(PlatformMatcher.only(Platform.parse("linux/amd64/v3")).select(candidates.drop(2)))
            .isEqualTo(Platform.parse("linux/amd64"))
        assertThat(PlatformMatcher.only(Platform.parse("linux/arm64")).select(candidates.filter { it.architecture == "arm" }))
            .isEqualTo(Platform.parse("linux/arm/v7"))
        assertThat(PlatformMatcher.only(Platform.parse("linux/arm/v7")).select(candidates))
            .isEqualTo(Platform.parse("linux/arm/v7"))
        assertThat(PlatformMatcher.only(Platform.parse("linux/s390x")).select(candidates)).isNull()
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = ["linux/arm64/v7", "linux/arm64/v10", "linux/arm64/v9.9"])
    fun `unknown arm64 variants match nothing`(platform: String) {
        val matcher = PlatformMatcher.only(Platform.parse(platform))

        for (candidate in listOf("linux/arm/v7", "linux/arm/v6", "linux/arm/v5", "linux/arm/v8", "linux/arm64", "linux/arm64/v9")) {
            assertThat(matcher.matches(Platform.parse(candidate))).describedAs("%s matches %s", platform, candidate).isFalse()
        }
    }

    @Test
    fun `equality and empty values`() {
        assertThat(Platform("linux", "amd64", "", "")).isEqualTo(Platform("linux", "amd64"))
        assertThat(Platform("linux", "amd64").hashCode()).isEqualTo(Platform("linux", "amd64", null, null).hashCode())
        assertThat(Platform("linux", "arm", "v7").toString()).isEqualTo("linux/arm/v7")
    }

    private fun assertMatches(matcher: PlatformMatcher, platform: String, matching: List<String>, notMatching: List<String>) {
        for (candidate in matching) {
            assertThat(matcher.matches(Platform.parse(candidate))).describedAs("%s matches %s", platform, candidate).isTrue()
        }
        for (candidate in notMatching) {
            assertThat(matcher.matches(Platform.parse(candidate))).describedAs("%s matches %s", platform, candidate).isFalse()
        }
    }

    companion object {
        private val defaultOs = Platform.current().os
        private val defaultArch = HostPlatform.arch
        private val defaultVariant: String? =
            if (defaultArch == "arm" && HostPlatform.cpuVariant != "v7") HostPlatform.cpuVariant else null

        private fun p(os: String, arch: String, variant: String? = null, osVersion: String? = null, features: List<String> = emptyList()) =
            Platform(os, arch, variant, osVersion, features)

        private fun join(vararg parts: String?) = parts.filter { !it.isNullOrEmpty() }.joinToString("/")

        @JvmStatic
        fun selectors(): List<Arguments> = listOf(
            arguments(
                "linux/arm64",
                p("linux", "arm64"),
                listOf(p("linux", "aarch64"), p("linux", "aarch64", "v8"), p("linux", "arm64", "v8")),
                "linux/arm64",
                false,
            ),
            arguments(
                "linux/arm64/v8",
                p("linux", "arm64", "v8"),
                listOf(p("linux", "aarch64"), p("linux", "aarch64", "v8"), p("linux", "arm64")),
                "linux/arm64/v8",
                false,
            ),
            arguments(
                "linux/arm",
                p("linux", "arm"),
                listOf(p("linux", "arm", "v7"), p("linux", "armhf"), p("linux", "arm", "7")),
                "linux/arm",
                false,
            ),
            arguments("linux/arm/v6", p("linux", "arm", "v6"), listOf(p("linux", "armel")), "linux/arm/v6", false),
            arguments(
                "linux/arm/v7",
                p("linux", "arm", "v7"),
                listOf(p("linux", "arm"), p("linux", "armhf")),
                "linux/arm/v7",
                false,
            ),
            arguments("arm", p(defaultOs, "arm"), emptyList<Platform>(), join(defaultOs, "arm"), false),
            arguments("armel", p(defaultOs, "arm", "v6"), emptyList<Platform>(), join(defaultOs, "arm/v6"), false),
            arguments("armhf", p(defaultOs, "arm"), emptyList<Platform>(), join(defaultOs, "arm"), false),
            arguments("Aarch64", p(defaultOs, "arm64"), emptyList<Platform>(), join(defaultOs, "arm64"), false),
            arguments("x86_64", p(defaultOs, "amd64"), emptyList<Platform>(), join(defaultOs, "amd64"), false),
            arguments("Linux/x86_64", p("linux", "amd64"), emptyList<Platform>(), "linux/amd64", false),
            arguments("i386", p(defaultOs, "386"), emptyList<Platform>(), join(defaultOs, "386"), false),
            arguments(
                "linux",
                p("linux", defaultArch, defaultVariant),
                emptyList<Platform>(),
                join("linux", defaultArch, defaultVariant),
                false,
            ),
            arguments("s390x", p(defaultOs, "s390x"), emptyList<Platform>(), join(defaultOs, "s390x"), false),
            arguments("linux/s390x", p("linux", "s390x"), emptyList<Platform>(), "linux/s390x", false),
            arguments(
                "macOS",
                p("darwin", defaultArch, defaultVariant),
                emptyList<Platform>(),
                join("darwin", defaultArch, defaultVariant),
                false,
            ),
            arguments(
                "windows",
                p("windows", defaultArch, defaultVariant),
                emptyList<Platform>(),
                join("windows", defaultArch, defaultVariant),
                false,
            ),
            arguments(
                "windows()",
                p("windows", defaultArch, defaultVariant),
                emptyList<Platform>(),
                join("windows", defaultArch, defaultVariant),
                true,
            ),
            arguments(
                "windows(10.0.17763)",
                p("windows", defaultArch, defaultVariant, "10.0.17763"),
                emptyList<Platform>(),
                join("windows(10.0.17763)", defaultArch, defaultVariant),
                true,
            ),
            arguments(
                "windows(10.0.17763+win32k)",
                p("windows", defaultArch, defaultVariant, "10.0.17763", listOf("win32k")),
                emptyList<Platform>(),
                join("windows(10.0.17763+win32k)", defaultArch, defaultVariant),
                true,
            ),
            arguments(
                "linux(+gpu)",
                p("linux", defaultArch, defaultVariant, null, listOf("gpu")),
                emptyList<Platform>(),
                join("linux(+gpu)", defaultArch, defaultVariant),
                true,
            ),
            arguments(
                "linux(+gpu+simd)",
                p("linux", defaultArch, defaultVariant, null, listOf("gpu", "simd")),
                emptyList<Platform>(),
                join("linux(+gpu+simd)", defaultArch, defaultVariant),
                true,
            ),
            arguments(
                "linux(+unsorted+erofs)",
                p("linux", defaultArch, defaultVariant, null, listOf("unsorted", "erofs")),
                emptyList<Platform>(),
                join("linux(+erofs+unsorted)", defaultArch, defaultVariant),
                true,
            ),
            arguments(
                "windows(10.0.17763%2Bbuild.42)",
                p("windows", defaultArch, defaultVariant, "10.0.17763+build.42"),
                emptyList<Platform>(),
                join("windows(10.0.17763%2Bbuild.42)", defaultArch, defaultVariant),
                true,
            ),
            arguments(
                "windows(10.0.17763%2Bbuild.42+win32k)",
                p("windows", defaultArch, defaultVariant, "10.0.17763+build.42", listOf("win32k")),
                emptyList<Platform>(),
                join("windows(10.0.17763%2Bbuild.42+win32k)", defaultArch, defaultVariant),
                true,
            ),
            arguments(
                "windows(50%25done)",
                p("windows", defaultArch, defaultVariant, "50%done"),
                emptyList<Platform>(),
                join("windows(50%25done)", defaultArch, defaultVariant),
                true,
            ),
        )

        @JvmStatic
        fun formatAllEncodings(): List<Arguments> = listOf(
            arguments(p("windows", "amd64", osVersion = "10.0.17763+build.42"), "windows(10.0.17763%2Bbuild.42)/amd64"),
            arguments(
                p("windows", "amd64", osVersion = "10.0.17763+build.42", features = listOf("win32k")),
                "windows(10.0.17763%2Bbuild.42+win32k)/amd64",
            ),
            arguments(p("windows", "amd64", osVersion = "50%done"), "windows(50%25done)/amd64"),
            arguments(p("windows", "amd64", osVersion = "1.0(beta)"), "windows(1.0%28beta%29)/amd64"),
            arguments(p("windows", "amd64", osVersion = "a/b"), "windows(a%2Fb)/amd64"),
            arguments(p("windows", "amd64", osVersion = "10.0.17763"), "windows(10.0.17763)/amd64"),
            arguments(p("linux", "amd64", features = listOf("feat+v2")), "linux(+feat%2Bv2)/amd64"),
            arguments(p("linux", "amd64", features = listOf("100%gpu")), "linux(+100%25gpu)/amd64"),
            arguments(
                p("windows", "amd64", osVersion = "10.0+build", features = listOf("feat+1")),
                "windows(10.0%2Bbuild+feat%2B1)/amd64",
            ),
        )

        @JvmStatic
        fun normalizations(): List<Arguments> = listOf(
            arguments("i386", "", "386", null),
            arguments("i386", "v1", "386", null),
            arguments("x86_64", "", "amd64", null),
            arguments("x86-64", "v1", "amd64", null),
            arguments("AMD64", "V3", "amd64", "v3"),
            arguments("aarch64", "", "arm64", null),
            arguments("arm64", "8", "arm64", null),
            arguments("arm64", "v8", "arm64", null),
            arguments("arm64", "v8.0", "arm64", null),
            arguments("arm64", "v8.2", "arm64", "v8.2"),
            arguments("arm64", "9", "arm64", "v9"),
            arguments("arm64", "9.0", "arm64", "v9"),
            arguments("arm64", "v9.0", "arm64", "v9"),
            arguments("armhf", "", "arm", "v7"),
            arguments("armhf", "v6", "arm", "v7"),
            arguments("armel", "", "arm", "v6"),
            arguments("arm", "", "arm", "v7"),
            arguments("arm", "7", "arm", "v7"),
            arguments("arm", "5", "arm", "v5"),
            arguments("arm", "6", "arm", "v6"),
            arguments("arm", "8", "arm", "v8"),
            arguments("arm", "v6", "arm", "v6"),
            arguments("ppc64le", "", "ppc64le", null),
            arguments("riscv64", "rva22u64", "riscv64", "rva22u64"),
        )

        @JvmStatic
        fun wcowAbi(): List<Arguments> {
            val noVersion = p("windows", "amd64")
            val ws2019 = p("windows", "amd64", osVersion = "10.0.17763")
            val ws2022 = p("windows", "amd64", osVersion = "10.0.20348")
            val win11 = p("windows", "amd64", osVersion = "10.0.22621")
            return listOf(
                arguments(ws2019, p("windows", "amd64", osVersion = "10.0.17763"), true),
                arguments(ws2019, p("windows", "amd64", osVersion = "10.0.20348"), false),
                arguments(ws2022, p("windows", "amd64", osVersion = "10.0.17763"), false),
                arguments(ws2022, p("windows", "amd64", osVersion = "10.0.20348"), true),
                arguments(win11, p("windows", "amd64", osVersion = "10.0.17763"), false),
                arguments(win11, p("windows", "amd64", osVersion = "10.0.20348"), true),
                arguments(noVersion, ws2019, true),
                arguments(noVersion, noVersion, true),
                arguments(noVersion, win11, true),
                arguments(ws2019, p("windows", "amd64", osVersion = "10.0.17763", features = listOf("win32k")), true),
            )
        }

        @JvmStatic
        fun windowsCompat(): List<Arguments> {
            val ltsc2019 = 17763
            val ltsc2022 = 20348
            val win11 = 22621
            val v23h2 = 25398
            val ltsc2025 = 26100
            return listOf(
                arguments(ltsc2019, ltsc2019, true),
                arguments(ltsc2019, ltsc2022, false),
                arguments(ltsc2022, ltsc2019, false),
                arguments(ltsc2022, ltsc2022, true),
                arguments(win11, ltsc2019, false),
                arguments(win11, ltsc2022, true),
                arguments(v23h2, ltsc2019, false),
                arguments(v23h2, ltsc2022, true),
                arguments(ltsc2025, ltsc2022, true),
                arguments(ltsc2022, ltsc2025, false),
                arguments(ltsc2022, win11, false),
                arguments(ltsc2025, win11, true),
                arguments(26200, ltsc2022, true),
                arguments(26200, ltsc2025, true),
                arguments(26200, win11, true),
                arguments(26200, ltsc2019, false),
            )
        }

        @JvmStatic
        fun windowsOrder(): List<Arguments> {
            val linux = p("linux", "amd64")
            val ws2022 = p("windows", "amd64", osVersion = "10.0.20348.3091")
            val ws2025 = p("windows", "amd64", osVersion = "10.0.26100.2894")
            val ws2025Rev3000 = p("windows", "amd64", osVersion = "10.0.26100.3000")
            val ws2025Patched = p("windows", "amd64", osVersion = "10.0.26200.0")
            return listOf(
                arguments("Windows Server 2022 should select 2022", ws2022, listOf(linux, ws2022, ws2025), ws2022),
                arguments("Windows Server 2025 should select 2025", ws2025, listOf(linux, ws2022, ws2025), ws2025),
                arguments(
                    "Windows Server 2025 should select 2025 latest rev",
                    ws2025,
                    listOf(linux, ws2022, ws2025Rev3000),
                    ws2025Rev3000,
                ),
                arguments(
                    "Windows Server 2025 host past latest LTSC should still accept 2022",
                    ws2025Patched,
                    listOf(linux, ws2022),
                    ws2022,
                ),
            )
        }

        private fun case(platform: String, matching: List<String>, notMatching: List<String>) =
            arguments(platform, matching, notMatching)

        @JvmStatic
        fun only(): List<Arguments> = listOf(
            case(
                "linux/amd64",
                listOf("linux/amd64", "linux/386"),
                listOf("linux/amd64/v2", "linux/arm/v7", "linux/arm64", "windows/amd64", "windows/arm"),
            ),
            case(
                "linux/amd64/v2",
                listOf("linux/amd64", "linux/amd64/v1", "linux/amd64/v2", "linux/386"),
                listOf("linux/amd64/v3", "linux/amd64/v4", "linux/arm/v7", "linux/arm64", "windows/amd64", "windows/arm"),
            ),
            case(
                "linux/386",
                listOf("linux/386"),
                listOf("linux/amd64", "linux/arm/v7", "linux/arm64", "windows/amd64", "windows/arm"),
            ),
            case(
                "windows/amd64",
                listOf("windows/amd64", "windows(10.0.17763)/amd64"),
                listOf("linux/amd64", "linux/arm/v7", "linux/arm64", "windows/arm"),
            ),
            case(
                "linux/arm/v8",
                listOf("linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8"),
                listOf("linux/amd64", "linux/arm/v4", "linux/arm64", "windows/amd64", "windows/arm"),
            ),
            case(
                "linux/arm/v7",
                listOf("linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7"),
                listOf("linux/amd64", "linux/arm/v4", "linux/arm/v8", "linux/arm64", "windows/amd64", "windows/arm"),
            ),
            case(
                "linux/arm/v6",
                listOf("linux/arm/v5", "linux/arm/v6"),
                listOf(
                    "linux/amd64", "linux/arm", "linux/arm/v4", "linux/arm/v7", "linux/arm/v8", "linux/arm64",
                    "windows/amd64", "windows/arm",
                ),
            ),
            case(
                "linux/arm/v5",
                listOf("linux/arm/v5"),
                listOf(
                    "linux/amd64", "linux/arm", "linux/arm/v4", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8",
                    "linux/arm64", "windows/amd64", "windows/arm",
                ),
            ),
            case(
                "linux/arm/v4",
                listOf("linux/arm/v4"),
                listOf(
                    "linux/amd64", "linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8",
                    "linux/arm64", "windows/amd64", "windows/arm",
                ),
            ),
            case(
                "linux/arm64/v9.6",
                listOf(
                    "linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8", "linux/arm64",
                    "linux/arm64/v8", "linux/arm64/v8.1", "linux/arm64/v8.2", "linux/arm64/v8.3", "linux/arm64/v8.4",
                    "linux/arm64/v8.5", "linux/arm64/v8.6", "linux/arm64/v8.7", "linux/arm64/v8.8", "linux/arm64/v8.9",
                    "linux/arm64/v9", "linux/arm64/v9.0", "linux/arm64/v9.1", "linux/arm64/v9.2", "linux/arm64/v9.3",
                    "linux/arm64/v9.4", "linux/arm64/v9.5", "linux/arm64/v9.6",
                ),
                listOf("linux/amd64", "linux/arm/v4", "windows/amd64", "windows/arm", "linux/arm64/v8.10"),
            ),
            case(
                "linux/arm64/v9",
                listOf(
                    "linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8", "linux/arm64",
                    "linux/arm64/v8", "linux/arm64/v8.1", "linux/arm64/v8.2", "linux/arm64/v8.3", "linux/arm64/v8.4",
                    "linux/arm64/v8.5", "linux/arm64/v9", "linux/arm64/v9.0",
                ),
                listOf("linux/amd64", "linux/arm/v4", "windows/amd64", "windows/arm", "linux/arm64/v8.6"),
            ),
            case(
                "linux/arm64/v8.1",
                listOf(
                    "linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8", "linux/arm64",
                    "linux/arm64/v8", "linux/arm64/v8.1",
                ),
                listOf("linux/amd64", "linux/arm/v4", "linux/arm/v9", "linux/arm64/v9", "windows/amd64", "windows/arm"),
            ),
            case(
                "linux/arm64",
                listOf("linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8", "linux/arm64", "linux/arm64/v8"),
                listOf("linux/amd64", "linux/arm/v4", "linux/arm/v9", "linux/arm64/v9", "windows/amd64", "windows/arm"),
            ),
        )

        @JvmStatic
        fun onlyStrict(): List<Arguments> = listOf(
            case(
                "linux/amd64",
                listOf("linux/amd64"),
                listOf("linux/386", "linux/arm/v7", "linux/arm64", "windows/amd64", "windows/arm"),
            ),
            case(
                "linux/386",
                listOf("linux/386"),
                listOf("linux/amd64", "linux/arm/v7", "linux/arm64", "windows/amd64", "windows/arm"),
            ),
            case(
                "windows/amd64",
                listOf("windows/amd64", "windows(10.0.17763)/amd64"),
                listOf("linux/amd64", "linux/arm/v7", "linux/arm64", "windows/arm"),
            ),
            case(
                "windows(10.0.17763)/amd64",
                listOf("windows/amd64", "windows(10.0.17763)/amd64"),
                listOf("linux/amd64", "linux/arm/v7", "linux/arm64", "windows/arm"),
            ),
            case(
                "linux/arm/v8",
                listOf("linux/arm/v8"),
                listOf(
                    "linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/amd64", "linux/arm/v4",
                    "linux/arm64", "windows/amd64", "windows/arm",
                ),
            ),
            case(
                "linux/arm/v7",
                listOf("linux/arm", "linux/arm/v7"),
                listOf(
                    "linux/arm/v5", "linux/arm/v6", "linux/amd64", "linux/arm/v4", "linux/arm/v8", "linux/arm64",
                    "windows/amd64", "windows/arm",
                ),
            ),
            case(
                "linux/arm/v6",
                listOf("linux/arm/v6"),
                listOf(
                    "linux/arm/v5", "linux/amd64", "linux/arm", "linux/arm/v4", "linux/arm/v7", "linux/arm/v8",
                    "linux/arm64", "windows/amd64", "windows/arm",
                ),
            ),
            case(
                "linux/arm/v5",
                listOf("linux/arm/v5"),
                listOf(
                    "linux/amd64", "linux/arm", "linux/arm/v4", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8",
                    "linux/arm64", "windows/amd64", "windows/arm",
                ),
            ),
            case(
                "linux/arm/v4",
                listOf("linux/arm/v4"),
                listOf(
                    "linux/amd64", "linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8",
                    "linux/arm64", "windows/amd64", "windows/arm",
                ),
            ),
            case(
                "linux/arm64/v9.5",
                listOf("linux/arm64/v9.5"),
                listOf(
                    "linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8", "linux/amd64",
                    "linux/arm/v4", "linux/arm64/v8", "linux/arm64/v8.1", "linux/arm64/v9", "linux/arm64/v9.1",
                    "linux/arm64/v9.4", "windows/amd64", "windows/arm",
                ),
            ),
            case(
                "linux/arm64/v9",
                listOf("linux/arm64/v9", "linux/arm64/v9.0"),
                listOf(
                    "linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8", "linux/amd64",
                    "linux/arm/v4", "linux/arm/v9", "linux/arm64/v8", "linux/arm64/v8.1", "windows/amd64", "windows/arm",
                ),
            ),
            case(
                "linux/arm64/v8.1",
                listOf("linux/arm64/v8.1"),
                listOf(
                    "linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8", "linux/amd64",
                    "linux/arm/v4", "linux/arm/v9", "linux/arm64/v8", "linux/arm64/v9", "windows/amd64", "windows/arm",
                ),
            ),
            case(
                "linux/arm64",
                listOf("linux/arm64", "linux/arm64/v8"),
                listOf(
                    "linux/arm", "linux/arm/v5", "linux/arm/v6", "linux/arm/v7", "linux/arm/v8", "linux/amd64",
                    "linux/arm/v4", "linux/arm/v9", "linux/arm64/v9", "windows/amd64", "windows/arm",
                ),
            ),
        )

        @JvmStatic
        fun javaOsNames(): List<Arguments> = listOf(
            arguments("Linux", "linux"),
            arguments("Mac OS X", "darwin"),
            arguments("Darwin", "darwin"),
            arguments("Windows 11", "windows"),
            arguments("Windows Server 2022", "windows"),
            arguments("FreeBSD", "freebsd"),
            arguments("SunOS", "solaris"),
            arguments("AIX", "aix"),
        )

        @JvmStatic
        fun javaOsArchs(): List<Arguments> = listOf(
            arguments("amd64", "amd64"),
            arguments("x86_64", "amd64"),
            arguments("aarch64", "arm64"),
            arguments("x86", "386"),
            arguments("i386", "386"),
            arguments("i686", "386"),
            arguments("arm", "arm"),
            arguments("arm32", "arm"),
            arguments("ppc64le", "ppc64le"),
            arguments("ppc64el", "ppc64le"),
            arguments("s390x", "s390x"),
            arguments("riscv64", "riscv64"),
            arguments("loongarch64", "loong64"),
        )

        @JvmStatic
        fun cpuArchitectures(): List<Arguments> = listOf(
            "8" to "v8", "aarch64" to "v8", "7" to "v7", "7M" to "v7", "?(12)" to "v7", "?(13)" to "v7",
            "?(14)" to "v7", "?(15)" to "v7", "?(16)" to "v7", "?(17)" to "v7", "6" to "v6", "6TEJ" to "v6",
            "5" to "v5", "5T" to "v5", "5TE" to "v5", "5TEJ" to "v5", "4" to "v4", "4T" to "v4", "3" to "v3",
            "foo" to "unknown",
        ).map { (input, expected) -> arguments(input, expected) }

        @JvmStatic
        fun compareOsFeatures(): List<Arguments> = listOf(
            arguments(
                "linux/amd64",
                listOf("windows/amd64", "linux/amd64", "linux(+other)/amd64", "linux/arm64"),
                listOf("linux/amd64", "linux(+other)/amd64", "windows/amd64", "linux/arm64"),
            ),
            arguments(
                "linux(+none)/amd64",
                listOf("windows/amd64", "linux/amd64", "linux/arm64", "linux(+other)/amd64"),
                listOf("linux/amd64", "linux(+other)/amd64", "windows/amd64", "linux/arm64"),
            ),
            arguments(
                "linux(+other)/amd64",
                listOf("windows/amd64", "linux/amd64", "linux/arm64", "linux(+other)/amd64"),
                listOf("linux(+other)/amd64", "linux/amd64", "windows/amd64", "linux/arm64"),
            ),
            arguments(
                "linux(+af+other+zf)/amd64",
                listOf("windows/amd64", "linux/amd64", "linux/arm64", "linux(+other)/amd64"),
                listOf("linux(+other)/amd64", "linux/amd64", "windows/amd64", "linux/arm64"),
            ),
            arguments(
                "linux(+f1+f2)/amd64",
                listOf("linux/amd64", "linux(+f2)/amd64", "linux(+f1)/amd64", "linux(+f1+f2)/amd64"),
                listOf("linux(+f1+f2)/amd64", "linux(+f2)/amd64", "linux(+f1)/amd64", "linux/amd64"),
            ),
            arguments(
                "linux(7.2+other)/amd64",
                listOf("linux/amd64", "linux(+other)/amd64", "linux(7.1)/amd64", "linux(7.2+other)/amd64"),
                listOf("linux(+other)/amd64", "linux(7.2+other)/amd64", "linux/amd64", "linux(7.1)/amd64"),
            ),
        )
    }
}
