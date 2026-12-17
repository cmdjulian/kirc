package de.cmdjulian.kirc.cli.supplychain.sbom

import de.cmdjulian.kirc.cli.supplychain.imagefs.EntryKind
import de.cmdjulian.kirc.cli.supplychain.imagefs.FsEntry
import de.cmdjulian.kirc.cli.supplychain.imagefs.LayerSource
import de.cmdjulian.kirc.cli.supplychain.imagefs.parentOf
import de.cmdjulian.kirc.cli.supplychain.imagefs.walkFinalFileSystem
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

private enum class Source { OS_RELEASE, APK, DPKG, RPM_SQLITE, JAVA, JAVA_RELEASE, NPM, PYTHON, GO }

private val APK_DATABASES = setOf("lib/apk/db/installed", "usr/lib/apk/db/installed")
private val OS_RELEASE_FILES = listOf("etc/os-release", "usr/lib/os-release")
private val RPM_SQLITE = setOf("var/lib/rpm/rpmdb.sqlite", "usr/lib/sysimage/rpm/rpmdb.sqlite")
private val RPM_BERKELEY = setOf("var/lib/rpm/Packages", "usr/lib/sysimage/rpm/Packages")
private val RPM_NDB = setOf("var/lib/rpm/Packages.db", "usr/lib/sysimage/rpm/Packages.db")
private val NPM_PACKAGE_JSON = Regex("(?:^|.*/)node_modules/(?:@[^/]+/)?[^/]+/package\\.json")
private val BIN_DIRS = listOf("bin/", "sbin/", "usr/bin/", "usr/sbin/", "usr/local/bin/", "usr/local/sbin/", "opt/", "app/", "ko-app/")

/**
 * Generates an SBOM from the final filesystem of [layers] (whiteouts applied) in one top-down pass, reading only the
 * files of interest, each within the caps of [limits]: the OS (`/etc/os-release`, `/usr/lib/os-release`), apk, dpkg
 * (`status` and distroless' `status.d`) and rpm (`rpmdb.sqlite`) databases, Java archives (nested ones included), npm
 * `package.json` files below `node_modules`, Python `dist-info`/`egg-info` metadata and the build information of Go
 * binaries, and Java runtimes by their `release` files (see [JavaRuntimeCollector]; runtimes an OS package installed are
 * left to that package). Databases it finds but cannot read (BerkeleyDB or ndb rpm databases, pre-1.18 Go binaries) and caps that
 * were hit are listed in [SbomDocument.notes]. Purls are built once the OS is known.
 */
internal fun generateSbom(layers: List<LayerSource>, source: String, limits: SbomGenerationLimits = SbomGenerationLimits()): SbomDocument {
    val collector = SbomCollector(limits, layers.map { it.digest })
    walkFinalFileSystem(layers, wants = collector::wants, consume = collector::consume)
    return collector.document(source)
}

/** Caps of [generateSbom]. */
@Suppress("LongParameterList") // one cap per property
internal class SbomGenerationLimits(
    /** The largest text database or metadata file read (apk, dpkg, os-release, package.json, METADATA). */
    val maxTextFileBytes: Int = 64 shl 20,
    /** The largest `rpmdb.sqlite` read; it is spooled to a temporary file, not held in memory. */
    val maxRpmDatabaseBytes: Long = 1L shl 30,
    /** The largest file scanned for Go build information. */
    val maxGoBinaryBytes: Long = 512L shl 20,
    /** The smallest file scanned for Go build information. */
    val minGoBinaryBytes: Long = 4096,
    /** The most npm `package.json` files read. */
    val maxNpmPackages: Int = 20_000,
    /** The most packages kept in all. */
    val maxPackages: Int = 200_000,
    val javaArchives: JavaArchiveLimits = JavaArchiveLimits(),
)

private class SbomCollector(private val limits: SbomGenerationLimits, private val layerDigests: List<String>) {
    private val packages = ArrayList<SbomPackage>()
    private val notes = LinkedHashSet<String>()
    private val osReleases = HashMap<String, OsRelease>()
    private var npmFiles = 0
    private var npmCapped = false
    private var packagesCapped = false
    private var goUnsupported = 0
    private val javaNotes = ArrayList<String>()
    private val javaRuntimes = JavaRuntimeCollector()

    fun wants(entry: FsEntry): Boolean {
        val path = entry.path
        javaRuntimes.observe(entry)
        when {
            path in RPM_BERKELEY ->
                notes +=
                    "/$path: BerkeleyDB rpm database (RHEL/CentOS 8 and older) is not supported, its packages are missing"

            path in RPM_NDB -> notes += "/$path: ndb rpm database (SUSE) is not supported, its packages are missing"

            path.endsWith("rpmdb.sqlite-wal") && entry.size > 0 ->
                notes += "/$path: the rpm database has a non-empty write-ahead log, packages installed last may be missing"
        }
        val source = classify(entry) ?: return false
        if (entry.kind == EntryKind.HARDLINK) return true
        return when (source) {
            Source.RPM_SQLITE -> fits(entry, limits.maxRpmDatabaseBytes)

            Source.JAVA -> true

            Source.GO -> entry.size in limits.minGoBinaryBytes..limits.maxGoBinaryBytes

            Source.NPM -> if (npmFiles >= limits.maxNpmPackages) {
                npmCapped = true
                false
            } else {
                npmFiles++
                fits(entry, limits.maxTextFileBytes.toLong())
            }

            else -> fits(entry, limits.maxTextFileBytes.toLong())
        }
    }

    private fun fits(entry: FsEntry, max: Long): Boolean {
        if (entry.size <= max) return true
        notes += "/${entry.path}: ${entry.size} bytes exceed the cap of $max bytes, not read"
        return false
    }

    private fun classify(entry: FsEntry): Source? {
        if (entry.kind != EntryKind.FILE && entry.kind != EntryKind.HARDLINK) return null
        val path = entry.path
        val name = path.substringAfterLast('/')
        return when {
            path in OS_RELEASE_FILES -> Source.OS_RELEASE
            path in APK_DATABASES -> Source.APK
            path == "var/lib/dpkg/status" -> Source.DPKG
            parentOf(path) == "var/lib/dpkg/status.d" && !name.endsWith(".md5sums") -> Source.DPKG
            path in RPM_SQLITE -> Source.RPM_SQLITE
            isJavaArchive(name) -> Source.JAVA
            name == "release" && javaRuntimes.wants(entry) -> Source.JAVA_RELEASE
            name == "package.json" && NPM_PACKAGE_JSON.matches(path) -> Source.NPM
            path.endsWith(".dist-info/METADATA") || path.endsWith(".egg-info/PKG-INFO") || name.endsWith(".egg-info") -> Source.PYTHON
            entry.mode and 0b001_001_001 != 0 || BIN_DIRS.any { path.startsWith(it) } -> Source.GO
            else -> null
        }
    }

    fun consume(entry: FsEntry, content: InputStream) {
        val source = classify(entry) ?: return
        val location = "/" + entry.path
        fun add(found: List<SbomPackage>) {
            addAll(found.map { it.copy(layerIndex = entry.layerIndex, layerDigest = layerDigests[entry.layerIndex]) })
        }
        try {
            when (source) {
                Source.OS_RELEASE -> parseOsRelease(text(content))?.let { osReleases[entry.path] = it }

                Source.APK -> add(parseApkInstalled(text(content), location))

                Source.DPKG -> add(parseDpkgStatus(text(content), location))

                Source.RPM_SQLITE -> add(readRpmDatabase(content, location))

                Source.JAVA -> add(scanJavaArchive(content, location, javaNotes, limits.javaArchives))

                Source.JAVA_RELEASE -> javaRuntimes.consume(entry, text(content))

                Source.NPM -> parseNpmPackageJson(text(content), location)?.let { add(listOf(it)) }

                Source.PYTHON -> parsePythonMetadata(text(content), location)?.let { add(listOf(it)) }

                Source.GO -> when (val scan = scanGoBinary(content, limits.maxGoBinaryBytes)) {
                    is GoBinaryScan.Found -> add(goPackages(scan.info, location))
                    GoBinaryScan.Unsupported -> goUnsupported++
                    GoBinaryScan.NotGo -> Unit
                }
            }
        } catch (e: IOException) {
            notes += "$location could not be read: ${e.message}"
        } catch (e: IllegalArgumentException) {
            notes += "$location could not be parsed: ${e.message}"
        }
    }

    private fun text(content: InputStream): String = String(readCapped(content, limits.maxTextFileBytes), Charsets.UTF_8)

    private fun readRpmDatabase(content: InputStream, location: String): List<SbomPackage> {
        val spool: Path = Files.createTempFile("kirc-rpmdb", ".sqlite")
        try {
            Files.newOutputStream(spool).use { out -> content.copyTo(out) }
            return readRpmSqliteDatabase(spool, location)
        } finally {
            Files.deleteIfExists(spool)
        }
    }

    private fun addAll(found: List<SbomPackage>) {
        val room = limits.maxPackages - packages.size
        if (found.size > room) packagesCapped = true
        packages += found.take(room.coerceAtLeast(0))
    }

    fun document(source: String): SbomDocument {
        val os = OS_RELEASE_FILES.firstNotNullOfOrNull { osReleases[it] }
        notes += javaNotes
        addAll(javaRuntimes.packages(packages, notes).map { it.copy(layerDigest = it.layerIndex?.let(layerDigests::get)) })
        // the jars of a Java runtime (lib/jrt-fs.jar, Java 8's rt.jar) are the runtime itself, reported as its jdk package
        packages.removeAll { it.type == PackageTypes.MAVEN && javaRuntimes.ownsArchive(it.location) }
        if (npmCapped) notes += "more than ${limits.maxNpmPackages} npm package.json files, the rest was not read"
        if (packagesCapped) notes += "more than ${limits.maxPackages} packages, the rest was left out"
        if (goUnsupported > 0) notes += "$goUnsupported Go binaries built before Go 1.18 were found, their modules are not read"
        val withPurls = packages.map { it.copy(purl = purlOf(it, os)?.toString()) }.distinct()
        return SbomDocument(format = "generated", source = source, packages = withPurls, os = os, notes = notes.toList())
    }
}

/**
 * The purl of a generated [pkg], with the distribution of [os] for OS packages:
 * `pkg:apk/<id>/<name>@<version>?arch=..&distro=<id>-<versionId>`, `pkg:deb/<id>/..`, `pkg:rpm/<id>/<name>@<[epoch:]version-release>`,
 * `pkg:maven/<group>/<artifact>@<version>`, `pkg:npm/%40scope/name@<version>`, `pkg:pypi/<normalized>@<version>`,
 * `pkg:golang/<module>@<version>`, `pkg:generic/openjdk@<version>` for a Java runtime.
 */
internal fun purlOf(pkg: SbomPackage, os: OsRelease?): Purl? {
    val version = pkg.version
    return when (pkg.type) {
        PackageTypes.APK, PackageTypes.DEB, PackageTypes.RPM -> {
            val namespace = os?.id ?: when (pkg.type) {
                PackageTypes.APK -> "alpine"
                PackageTypes.DEB -> "debian"
                else -> null
            }
            val qualifiers = buildMap {
                pkg.arch?.let { put("arch", it) }
                os?.let { put("distro", listOfNotNull(it.id, it.versionId).joinToString("-")) }
                pkg.sourceName?.takeIf { it != pkg.name }?.let { put("upstream", it) }
            }
            Purl(pkg.type, namespace, pkg.name, version, qualifiers)
        }

        PackageTypes.NPM -> {
            val scope = pkg.name.takeIf { it.startsWith("@") && '/' in it }?.substringBefore('/')
            Purl(pkg.type, scope, pkg.name.substringAfter('/').takeIf { scope != null } ?: pkg.name, version)
        }

        PackageTypes.PYPI -> Purl(pkg.type, null, normalizePythonName(pkg.name), version)

        PackageTypes.MAVEN -> Purl(pkg.type, pkg.namespace, pkg.name, version)

        // no purl type for Java runtimes: generic, as syft and the purl spec's examples name them
        PackageTypes.JDK -> Purl(PackageTypes.GENERIC, null, pkg.name, version)

        PackageTypes.GOLANG -> Purl(
            pkg.type,
            pkg.name.substringBeforeLast('/', "").ifEmpty { null },
            pkg.name.substringAfterLast('/'),
            version,
        )

        else -> null
    }
}
