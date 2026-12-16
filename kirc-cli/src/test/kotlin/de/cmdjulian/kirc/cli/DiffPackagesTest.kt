package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.supplychain.sbom.OsRelease
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomDocument
import de.cmdjulian.kirc.cli.supplychain.sbom.SbomPackage
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class DiffPackagesTest {
    private fun order(a: String, b: String): Int? = compareVersionsNaturally(a, b)?.coerceIn(-1, 1)

    @Test
    fun `versions compare numerically per part, not as text`() {
        val upgrades = listOf(
            "1.2.3" to "1.10.0",
            "v0.11.3" to "v0.14.1",
            "0.9" to "0.10",
            "2022f-r1" to "2023c-r0",
            "1.2.3-r1" to "1.2.3-r2",
            "1.2.3" to "1.2.3-r0",
            "1.1.1k" to "1.1.1l",
            "1:1.0" to "2:0.1",
            "9.9" to "1:0.1",
            "1.0-rc1" to "1.0",
            "1.0~rc1" to "1.0",
            "1.0.0-alpha" to "1.0.0-beta",
            "1.0.0-beta.2" to "1.0.0-rc.1",
            "2.0.0-SNAPSHOT" to "2.0.0",
            "1.0-rc1" to "1.0.1",
            "5.15.0" to "5.15.0.Final-sp1",
            "v0.0.0-20230101120000-abcdef123456" to "v0.0.0-20240101120000-0123456789ab",
            "00012" to "13",
            "12345678901234567890" to "12345678901234567891",
        )
        for ((older, newer) in upgrades) {
            withClue("$older < $newer") {
                order(older, newer) shouldBe -1
                order(newer, older) shouldBe 1
            }
        }
        order("1.0", "1.0") shouldBe 0
        order("1.0", "1.0.0") shouldBe 0
        order("v1.2", "1.2") shouldBe 0
    }

    @Test
    fun `versions that first differ in unknown words cannot be ordered`() {
        order("abcdef", "fedcba").shouldBeNull()
        order("1.0-focal", "1.0-jammy").shouldBeNull()
        order("2.0-ubuntu", "2.0-debian").shouldBeNull()
    }

    @Test
    fun `packages are matched by type, namespace and name, several versions of one package sensibly`() {
        val a = document(
            pkg("musl", "1.2.3-r0", "apk"),
            pkg("tzdata", "2022f-r1", "apk"),
            pkg("buildkit", "v0.14.1", "golang", namespace = "github.com/moby"),
            pkg("jackson-core", "2.15.0", "maven", namespace = "com.fasterxml.jackson.core"),
            pkg("jackson-core", "2.17.0", "maven", namespace = "com.fasterxml.jackson.core"),
            pkg("guava", "33.0", "maven", namespace = "com.google.guava"),
            pkg("guava", "32.0", "maven", namespace = "com.google.guava"),
            pkg("left-pad", "1.3.0", "npm"),
            pkg("codename", "focal", "deb"),
            os = OsRelease("alpine", "3.20", "Alpine Linux v3.20"),
            notes = listOf("capped"),
        )
        val b = document(
            pkg("musl", "1.2.5-r0", "apk"),
            pkg("buildkit", "v0.11.3", "golang", namespace = "github.com/moby"),
            pkg("jackson-core", "2.17.0", "maven", namespace = "com.fasterxml.jackson.core"),
            pkg("guava", "33.0", "maven", namespace = "com.google.guava"),
            pkg("guava", "33.1", "maven", namespace = "com.google.guava"),
            pkg("errdefs", "v0.1.0", "golang", namespace = "github.com/containerd"),
            pkg("musl", "1.2.5-r0", "npm"),
            pkg("codename", "jammy", "deb"),
            os = OsRelease("alpine", "3.21", null),
        )
        val diff = diffPackages(a, b)
        diff.packagesA shouldBe 9
        diff.packagesB shouldBe 8
        diff.osA shouldBe "Alpine Linux v3.20"
        diff.osB shouldBe "alpine 3.21"
        diff.changed shouldContainExactly listOf(
            PackageChange("deb", "codename", "focal", "jammy", VersionChange.CHANGED),
            // the version both have is no change; the other one changed from 32.0 to 33.1
            PackageChange("maven", "com.google.guava:guava", "32.0", "33.1", VersionChange.UPGRADED),
            PackageChange("golang", "github.com/moby/buildkit", "v0.14.1", "v0.11.3", VersionChange.DOWNGRADED),
            PackageChange("apk", "musl", "1.2.3-r0", "1.2.5-r0", VersionChange.UPGRADED),
        )
        diff.added shouldContainExactly listOf(
            PackageVersion("golang", "github.com/containerd/errdefs", "v0.1.0"),
            PackageVersion("npm", "musl", "1.2.5-r0"),
        )
        // one of two jars removed
        diff.removed shouldContainExactly listOf(
            PackageVersion("maven", "com.fasterxml.jackson.core:jackson-core", "2.15.0"),
            PackageVersion("npm", "left-pad", "1.3.0"),
            PackageVersion("apk", "tzdata", "2022f-r1"),
        )
        diff.notes shouldContainExactly listOf("A: capped")
    }

    @Test
    fun `several versions on both sides change in one direction only when all of them do`() {
        fun change(a: List<String>, b: List<String>) = diffPackages(
            document(*a.map { pkg("lib", it, "npm") }.toTypedArray()),
            document(*b.map { pkg("lib", it, "npm") }.toTypedArray()),
        )
            .changed.single()
        change(listOf("1.0", "2.0"), listOf("3.0", "4.0")).let {
            it.a shouldBe "1.0, 2.0"
            it.b shouldBe "3.0, 4.0"
            it.direction shouldBe VersionChange.UPGRADED
        }
        change(listOf("1.0", "5.0"), listOf("3.0")).direction shouldBe VersionChange.CHANGED
        change(listOf("5.0"), listOf("3.0", "4.0")).direction shouldBe VersionChange.DOWNGRADED
    }

    @Test
    fun `a package without a version and equal documents`() {
        val diff = diffPackages(document(pkg("tool", null, "generic")), document(pkg("tool", "1.0", "generic")))
        diff.changed.single().a shouldBe "?"
        val same = diffPackages(document(pkg("a", "1", "npm")), document(pkg("a", "1", "npm")))
        same.changed.shouldBeEmpty()
        same.added.shouldBeEmpty()
        same.removed.shouldBeEmpty()
        same.osA.shouldBeNull()
        isOsPackageType("deb") shouldBe true
        isOsPackageType("npm") shouldBe false
    }

    private fun pkg(name: String, version: String?, type: String, namespace: String? = null) =
        SbomPackage(name = name, version = version, type = type, namespace = namespace)

    private fun document(vararg packages: SbomPackage, os: OsRelease? = null, notes: List<String> = emptyList()) =
        SbomDocument(format = "kirc", source = "test", packages = packages.toList(), os = os, notes = notes)
}
