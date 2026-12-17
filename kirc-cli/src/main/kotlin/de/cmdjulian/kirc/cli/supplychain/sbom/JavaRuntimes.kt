package de.cmdjulian.kirc.cli.supplychain.sbom

import de.cmdjulian.kirc.cli.supplychain.imagefs.EntryKind
import de.cmdjulian.kirc.cli.supplychain.imagefs.FsEntry

/** The fields kirc reads from a Java runtime's `release` file (`KEY="value"` lines in the runtime's home directory). */
internal data class JavaRelease(
    /** `JAVA_VERSION`, e.g. `21.0.4` or `1.8.0_412`. */
    val javaVersion: String?,
    /** `JAVA_RUNTIME_VERSION`, e.g. `21.0.4+7-LTS` or `1.8.0_412-b08`. */
    val runtimeVersion: String? = null,
    /** `IMPLEMENTOR`, e.g. `Eclipse Adoptium`. */
    val implementor: String? = null,
    /** `IMPLEMENTOR_VERSION`, e.g. `Temurin-21.0.4+7`. */
    val implementorVersion: String? = null,
    /** `IMAGE_TYPE`: `JDK` or `JRE`. */
    val imageType: String? = null,
    /** `GRAALVM_VERSION`, set by GraalVM distributions. */
    val graalvmVersion: String? = null,
    /** `BUILD_TYPE`: `commercial` for Oracle's own Java 8 builds. */
    val buildType: String? = null,
)

/** Parses a Java runtime's `release` file, or returns null when it names neither `JAVA_VERSION` nor `JAVA_RUNTIME_VERSION`. */
internal fun parseJavaRelease(text: String): JavaRelease? {
    val values = HashMap<String, String>()
    for (raw in text.lineSequence()) {
        val line = raw.trim()
        if (line.isEmpty() || line.startsWith("#") || '=' !in line) continue
        val value = line.substringAfter('=').trim().removeSurrounding("\"").trim()
        if (value.isNotEmpty()) values[line.substringBefore('=').trim()] = value
    }
    val release = JavaRelease(
        javaVersion = values["JAVA_VERSION"],
        runtimeVersion = values["JAVA_RUNTIME_VERSION"],
        implementor = values["IMPLEMENTOR"],
        implementorVersion = values["IMPLEMENTOR_VERSION"],
        imageType = values["IMAGE_TYPE"]?.uppercase(),
        graalvmVersion = values["GRAALVM_VERSION"],
        buildType = values["BUILD_TYPE"],
    )
    return release.takeIf { it.javaVersion != null || it.runtimeVersion != null }
}

/** The leading version of a Java version string: `21.0.4+7` of `21.0.4+7-LTS`, `1.8.0_412-b08` of itself, `17` of `17+35`. */
private val JAVA_VERSION_PREFIX = Regex("""^\d+(?:\.\d+)*(?:_\d+)?(?:\+\d+|-b\d+)?""")

/**
 * The version a Java runtime is reported with: `JAVA_RUNTIME_VERSION` without its suffixes (`21.0.4+7` of
 * `21.0.4+7-LTS`, `1.8.0_412-b08`), else `JAVA_VERSION`. Null when neither starts with a version number.
 */
internal fun javaRuntimeVersion(release: JavaRelease): String? = listOfNotNull(release.runtimeVersion, release.javaVersion)
    .firstNotNullOfOrNull { JAVA_VERSION_PREFIX.find(it)?.value }

/**
 * The feature release of a Java version (`21` of `21.0.4+7`, `8` of `1.8.0_412`), or null when it does not start with
 * a number.
 */
internal fun javaFeatureVersion(version: String): Int? {
    val parts = version.split('.', '_', '+', '-')
    val first = parts.firstOrNull()?.toIntOrNull() ?: return null
    return if (first == 1) parts.getOrNull(1)?.toIntOrNull() else first
}

/**
 * The numeric components of a Java version for comparisons, the build number left out: `[21, 0, 4]` of `21.0.4+7`,
 * `[8, 0, 412]` of `1.8.0_412-b08` (Java 8 and older as `feature.0.update`), `[21, 0, 12, 1]` of `21.0.12.1`. [update] is
 * a CPE update field (`update412`, `update_412`, `update511_b32`) that adds the update of a Java 8-style version
 * (`1.8.0`, `8`); `*`, `-` and empty add nothing. Null when [version] does not start with a number.
 */
internal fun javaVersionKey(version: String, update: String? = null): List<Int>? {
    val core = JAVA_VERSION_PREFIX.find(version.trim())?.value ?: return null
    val withoutBuild = core.substringBefore('+').substringBefore("-b")
    val numbers = withoutBuild.substringBefore('_').split('.').map { it.toIntOrNull() ?: return null }.toMutableList()
    if (numbers.size >= 2 && numbers[0] == 1) numbers.removeAt(0) // 1.8.0 is Java 8
    val legacyUpdate = withoutBuild.substringAfter('_', "").toIntOrNull()
    val cpeUpdate = update?.let { UPDATE_NUMBER.find(it.lowercase())?.groupValues?.get(1)?.toIntOrNull() }
    val javaUpdate = legacyUpdate ?: cpeUpdate
    if (javaUpdate != null && numbers[0] <= LAST_LEGACY_FEATURE) {
        while (numbers.size < 2) numbers += 0
        return numbers.take(2) + javaUpdate
    }
    return numbers
}

/** The update number of a CPE update field: `update412`, `update_412`, `update511_b32`, `u412`. */
private val UPDATE_NUMBER = Regex("""^(?:update_?|u)(\d+)""")

/** Java 8 is the last feature release that numbers its updates `1.8.0_<update>`. */
private const val LAST_LEGACY_FEATURE = 8

/** Compares two Java version keys (see [javaVersionKey]) component by component, missing components as 0. */
internal fun compareJavaVersionKeys(a: List<Int>, b: List<Int>): Int {
    for (i in 0 until maxOf(a.size, b.size)) {
        val c = (a.getOrNull(i) ?: 0).compareTo(b.getOrNull(i) ?: 0)
        if (c != 0) return c
    }
    return 0
}

/** The vendor of a Java runtime: the label shown, and whether the build is Oracle's commercial Java SE (named `jdk`/`jre`). */
internal data class JavaVendor(val label: String, val commercial: Boolean = false)

/**
 * The vendor of a runtime from its `IMPLEMENTOR` (and `IMPLEMENTOR_VERSION`, `GRAALVM_VERSION`, `BUILD_TYPE`): Eclipse
 * Adoptium Temurin, Amazon Corretto, Azul Zulu, BellSoft Liberica, Microsoft, SAP SapMachine, Red Hat, GraalVM, Oracle
 * (an Oracle JDK when `BUILD_TYPE` is `commercial`), the implementor as is for others, `OpenJDK` without one.
 */
internal fun javaVendor(release: JavaRelease): JavaVendor {
    val implementor = release.implementor.orEmpty()
    val version = release.implementorVersion.orEmpty()
    fun has(text: String) = implementor.contains(text, ignoreCase = true) || version.contains(text, ignoreCase = true)
    return when {
        release.graalvmVersion != null || has("GraalVM") -> JavaVendor("GraalVM")

        has("Adoptium") || has("Temurin") -> JavaVendor("Eclipse Adoptium Temurin")

        has("AdoptOpenJDK") -> JavaVendor("AdoptOpenJDK")

        has("Amazon") || has("Corretto") -> JavaVendor("Amazon Corretto")

        has("Azul") || has("Zulu") -> JavaVendor("Azul Zulu")

        has("BellSoft") || has("Liberica") -> JavaVendor("BellSoft Liberica")

        has("Microsoft") -> JavaVendor("Microsoft Build of OpenJDK")

        has("SAP SE") || has("SapMachine") -> JavaVendor("SAP SapMachine")

        has("Red Hat") -> JavaVendor("Red Hat build of OpenJDK")

        has("Oracle") -> JavaVendor(
            if (release.buildType == "commercial") "Oracle Java SE" else "Oracle OpenJDK",
            release.buildType == "commercial",
        )

        implementor.isNotEmpty() -> JavaVendor(implementor)

        else -> JavaVendor("OpenJDK")
    }
}

/**
 * The CPE 2.3 names NVD files Java runtime vulnerabilities under, for a runtime at [version] (see [javaRuntimeVersion]):
 * `cpe:2.3:a:oracle:openjdk:<version>:<update>:*:*:*:*:*:*`, which NVD used for OpenJDK until early 2024, and
 * `oracle:jdk` (or `oracle:jre` for a JRE), under which NVD files the Java SE Critical Patch Update vulnerabilities
 * since then. Those concern the OpenJDK code all vendors build from, so every vendor gets both; vendor CPEs such as
 * `azul:zulu` are left out as NVD numbers them by the vendor's own release. The version is `feature.interim.update`
 * without the build (`21.0.4`); Java 8 and older are `1.8.0` with the update as `update412`, as NVD writes them.
 */
internal fun javaCpes(version: String, jre: Boolean): List<String> {
    val key = javaVersionKey(version) ?: return emptyList()
    val core = version.substringBefore('+').substringBefore("-b")
    val legacy = key[0] <= LAST_LEGACY_FEATURE
    val cpeVersion = if (legacy) "1.${key[0]}.0" else core
    val update = if (legacy) key.getOrNull(2)?.let { "update$it" } ?: "-" else "*"
    return listOf("openjdk", if (jre) "jre" else "jdk").map { product -> "cpe:2.3:a:oracle:$product:$cpeVersion:$update:*:*:*:*:*:*" }
}

/** The SBOM package of the Java runtime at [home] (an image path without the leading slash) described by [release]. */
internal fun javaRuntimePackage(home: String, release: JavaRelease, variant: String?): SbomPackage? {
    val version = javaRuntimeVersion(release) ?: return null
    val vendor = javaVendor(release)
    val name = when {
        vendor.commercial -> if (variant == JRE) "jre" else "jdk"
        vendor.label == "GraalVM" -> "graalvm"
        else -> "openjdk"
    }
    return SbomPackage(
        name = name,
        version = version,
        type = PackageTypes.JDK,
        location = "/$home",
        supplier = vendor.label,
        variant = variant,
        cpes = javaCpes(version, variant == JRE) + vendorCpes(release, vendor, version),
    )
}

/** Corretto's own version in `IMPLEMENTOR_VERSION`, e.g. `21.0.4.7.1` of `Corretto-21.0.4.7.1`. */
private val CORRETTO_VERSION = Regex("""Corretto-(\d+(?:\.\d+)+)""")

/**
 * The CPEs NVD files vendor builds under besides Oracle's, where it numbers them in a way kirc can tell:
 * `redhat:build_of_openjdk` with the Java version, `amazon:corretto` with Corretto's version (`21.0.4.7.1`).
 */
private fun vendorCpes(release: JavaRelease, vendor: JavaVendor, version: String): List<String> = when (vendor.label) {
    "Red Hat build of OpenJDK" -> listOf(
        "cpe:2.3:a:redhat:build_of_openjdk:${version.substringBefore('+').substringBefore("-b")}:*:*:*:*:*:*:*",
    )

    "Amazon Corretto" -> CORRETTO_VERSION.find(release.implementorVersion.orEmpty())?.groupValues?.get(1)
        ?.let { listOf("cpe:2.3:a:amazon:corretto:$it:*:*:*:*:*:*:*") }.orEmpty()

    else -> emptyList()
}

private const val JDK = "JDK"
private const val JRE = "JRE"

/**
 * The OS package names that install a Java runtime, with the feature release in group 1 (`openjdk21-jre-headless`,
 * `openjdk-17-jre-headless`, `java-21-openjdk-headless`, `java-1.8.0-openjdk`, `temurin-21-jdk`, `zulu17-ca-jdk`,
 * `java-17-amazon-corretto-devel`, `msopenjdk-21`).
 */
private val OS_JAVA_PACKAGE = Regex(
    """(?:^|[-_.])(?:openjdk|java|jdk|jre|temurin|zulu|corretto|liberica|sapmachine|msopenjdk)[-_]?(1\.\d+\.\d+|\d+)(?:$|[-_.])""",
)

/** The feature release of an OS package that installs a Java runtime, or null when [name] does not look like one. */
internal fun osJavaPackageFeature(name: String): Int? {
    val match = OS_JAVA_PACKAGE.find(name.lowercase()) ?: return null
    val number = match.groupValues[1]
    return if (number.startsWith("1.")) number.split('.')[1].toIntOrNull() else number.toIntOrNull()?.takeIf { it in 5..99 }
}

/**
 * Finds the Java runtimes of an image's final filesystem during an SBOM walk: every `release` file naming a
 * `JAVA_VERSION` (handed to [consume]), and the `lib/modules`, `bin/java` and `bin/javac` files that tell a runtime
 * home without one and a JDK from a JRE (seen by [observe]).
 */
internal class JavaRuntimeCollector {
    private val releases = HashMap<String, Pair<JavaRelease, Int>>()
    private val modules = HashSet<String>()
    private val javac = HashSet<String>()
    private val java = HashSet<String>()

    /** Whether the archive at [location] (an absolute image path) lies in the home of a Java runtime found. */
    fun ownsArchive(location: String?): Boolean {
        val path = location?.removePrefix("/")?.substringBefore('!') ?: return false
        return (releases.keys + modules).any { path.startsWith("$it/") }
    }

    /** Records the runtime markers among the walk's entries. */
    fun observe(entry: FsEntry) {
        if (entry.kind != EntryKind.FILE && entry.kind != EntryKind.HARDLINK && entry.kind != EntryKind.SYMLINK) return
        val path = entry.path
        when {
            path.endsWith("/lib/modules") && entry.kind != EntryKind.SYMLINK -> modules += path.removeSuffix("/lib/modules")
            path.endsWith("/bin/javac") -> javac += path.removeSuffix("/bin/javac")
            path.endsWith("/bin/java") -> java += path.removeSuffix("/bin/java")
        }
    }

    /** Whether [entry] may be a runtime's `release` file, to be read and handed to [consume]. */
    fun wants(entry: FsEntry): Boolean = entry.path.endsWith("/release") && entry.size <= MAX_RELEASE_BYTES &&
        (entry.kind == EntryKind.FILE || entry.kind == EntryKind.HARDLINK)

    /** Reads the `release` file [entry] of the layer [layerIndex]. */
    fun consume(entry: FsEntry, text: String) {
        val release = parseJavaRelease(text) ?: return
        releases[entry.path.removeSuffix("/release")] = release to entry.layerIndex
    }

    /**
     * The runtimes found, skipping those an OS package of [osPackages] installed (a home below `/usr/lib/jvm` while an
     * OS package of the same feature release, e.g. `openjdk21-jre-headless`, is installed: apk, dpkg and rpm report
     * those). A home with `lib/modules` but no `release` is named in [notes]: its version is unknown.
     */
    fun packages(osPackages: List<SbomPackage>, notes: MutableCollection<String>): List<SbomPackage> {
        val osFeatures = osPackages.filter { it.type in PackageTypes.OS }.mapNotNull { osJavaPackageFeature(it.name) }.toSet()
        fun ownedByOs(home: String, feature: Int?): Boolean =
            home.startsWith("usr/lib/jvm/") && osFeatures.isNotEmpty() && (feature == null || feature in osFeatures)
        val found = ArrayList<SbomPackage>()
        for ((home, entry) in releases.entries.sortedBy { it.key }) {
            val (release, layerIndex) = entry
            val version = javaRuntimeVersion(release) ?: continue
            if (ownedByOs(home, javaFeatureVersion(version))) continue
            val variant = when {
                release.imageType == JDK || release.imageType == JRE -> release.imageType
                home in javac -> JDK
                home in java -> JRE
                else -> null
            }
            javaRuntimePackage(home, release, variant)?.let { found += it.copy(layerIndex = layerIndex) }
        }
        for (home in modules.sorted()) {
            if (home in releases || ownedByOs(home, null)) continue
            notes += "/$home looks like a Java runtime (lib/modules) but has no release file: its version is unknown, not reported"
        }
        return found
    }

    private companion object {
        const val MAX_RELEASE_BYTES = 64L * 1024
    }
}
