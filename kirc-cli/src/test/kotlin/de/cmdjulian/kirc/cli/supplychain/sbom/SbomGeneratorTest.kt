package de.cmdjulian.kirc.cli.supplychain.sbom

import de.cmdjulian.kirc.cli.supplychain.imagefs.TarLayerBuilder
import de.cmdjulian.kirc.cli.supplychain.imagefs.sources
import de.cmdjulian.kirc.cli.supplychain.imagefs.trackedLayers
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.jar.Attributes
import java.util.jar.Manifest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SbomGeneratorTest {
    private fun resource(name: String): ByteArray =
        checkNotNull(SbomGeneratorTest::class.java.getResourceAsStream("/supplychain/sbom/$name")) {
            "missing fixture $name"
        }.use { it.readAllBytes() }

    private val alpineOsRelease = """
        NAME="Alpine Linux"
        ID=alpine
        VERSION_ID=3.20.3
        PRETTY_NAME="Alpine Linux v3.20"
    """.trimIndent()

    private val apkInstalled = """
        C:Q1abc=
        P:musl
        V:1.2.5-r0
        A:x86_64
        S:411308
        L:MIT
        o:musl
        m:Timo Teräs <timo.teras@iki.fi>

        C:Q1def=
        P:libssl3
        V:3.3.1-r0
        A:x86_64
        L:Apache-2.0
        o:openssl
        F:usr/lib
        R:libssl.so.3

    """.trimIndent()

    @Test
    fun `reads the OS and apk packages with distro purls`() {
        val layers = trackedLayers(
            TarLayerBuilder()
                .file("usr/lib/os-release", alpineOsRelease)
                .symlink("etc/os-release", "../usr/lib/os-release")
                .file("lib/apk/db/installed", apkInstalled),
        )

        val sbom = generateSbom(layers.sources(), "alpine:3.20")

        sbom.os shouldBe OsRelease("alpine", "3.20.3", "Alpine Linux v3.20")
        sbom.format shouldBe "generated"
        sbom.packages shouldContainExactly listOf(
            SbomPackage(
                name = "musl",
                version = "1.2.5-r0",
                type = "apk",
                purl = "pkg:apk/alpine/musl@1.2.5-r0?arch=x86_64&distro=alpine-3.20.3",
                licenses = listOf("MIT"),
                location = "/lib/apk/db/installed",
                arch = "x86_64",
                sourceName = "musl",
                layerIndex = 0,
                layerDigest = layers[0].source.digest,
            ),
            SbomPackage(
                name = "libssl3",
                version = "3.3.1-r0",
                type = "apk",
                purl = "pkg:apk/alpine/libssl3@3.3.1-r0?arch=x86_64&distro=alpine-3.20.3&upstream=openssl",
                licenses = listOf("Apache-2.0"),
                location = "/lib/apk/db/installed",
                arch = "x86_64",
                sourceName = "openssl",
                layerIndex = 0,
                layerDigest = layers[0].source.digest,
            ),
        )
        sbom.notes.shouldBeEmpty()
    }

    @Test
    fun `reads installed dpkg packages only, and distroless status files`() {
        val status = """
            Package: libssl3
            Status: install ok installed
            Priority: optional
            Architecture: amd64
            Multi-Arch: same
            Source: openssl
            Version: 3.0.14-1~deb12u2
            Description: Secure Sockets Layer toolkit - shared libraries
             This package is part of the OpenSSL project's implementation.

            Package: removed-thing
            Status: deinstall ok config-files
            Architecture: amd64
            Version: 1.0

            Package: libc6
            Status: install ok installed
            Architecture: amd64
            Source: glibc (2.36-9+deb12u7)
            Version: 2.36-9+deb12u7
        """.trimIndent()
        val distroless = "Package: tzdata\nVersion: 2024a-0+deb12u1\nArchitecture: all\n"
        val layers = trackedLayers(
            TarLayerBuilder()
                .file("etc/os-release", "ID=debian\nVERSION_ID=\"12\"\nPRETTY_NAME=\"Debian GNU/Linux 12 (bookworm)\"\n")
                .file("var/lib/dpkg/status", status),
            TarLayerBuilder()
                .file("var/lib/dpkg/status.d/tzdata", distroless)
                .file("var/lib/dpkg/status.d/tzdata.md5sums", "abc  usr/share/zoneinfo/UTC\n"),
        )

        val sbom = generateSbom(layers.sources(), "debian:12")

        sbom.packages.map { it.name } shouldContainExactlyInAnyOrder listOf("libssl3", "libc6", "tzdata")
        val ssl = sbom.packages.single { it.name == "libssl3" }
        ssl.purl shouldBe "pkg:deb/debian/libssl3@3.0.14-1~deb12u2?arch=amd64&distro=debian-12&upstream=openssl"
        ssl.sourceName shouldBe "openssl"
        sbom.packages.single { it.name == "libc6" }.sourceVersion shouldBe null
        sbom.packages.single { it.name == "tzdata" }.location shouldBe "/var/lib/dpkg/status.d/tzdata"
    }

    @Test
    fun `a package database deleted by a whiteout is not read`() {
        val layers = trackedLayers(
            TarLayerBuilder().file("lib/apk/db/installed", apkInstalled),
            TarLayerBuilder().whiteout("lib/apk"),
        )

        generateSbom(layers.sources(), "img").packages.shouldBeEmpty()
    }

    @Test
    fun `reads rpm packages from a real rpmdb sqlite (UBI 9 micro, trimmed)`() {
        val layers = trackedLayers(
            TarLayerBuilder()
                .file("etc/os-release", "ID=\"rhel\"\nVERSION_ID=\"9.9\"\nPRETTY_NAME=\"Red Hat Enterprise Linux 9.9 (Plow)\"\n")
                .file("var/lib/rpm/rpmdb.sqlite", resource("ubi9-micro-rpmdb.sqlite"))
                .file("var/lib/rpm/rpmdb.sqlite-wal", ByteArray(0)),
        )

        val sbom = generateSbom(layers.sources(), "ubi9-micro")

        sbom.packages.map { it.name } shouldContainExactlyInAnyOrder listOf(
            "basesystem",
            "pcre2-syntax",
            "libgcc",
            "libacl",
            "libattr",
            "libsepol",
            "pcre2",
            "libselinux",
        )
        val libgcc = sbom.packages.single { it.name == "libgcc" }
        libgcc.version shouldBe "11.5.0-17.el9_9"
        libgcc.arch shouldBe "x86_64"
        libgcc.sourceName shouldBe "gcc"
        libgcc.licenses.single() shouldContain "GPLv3+"
        libgcc.purl shouldBe "pkg:rpm/rhel/libgcc@11.5.0-17.el9_9?arch=x86_64&distro=rhel-9.9&upstream=gcc"
        sbom.notes.shouldBeEmpty()
    }

    @Test
    fun `reports rpm databases it cannot read instead of claiming no packages`() {
        val layers = trackedLayers(TarLayerBuilder().file("var/lib/rpm/Packages", ByteArray(64)))

        val sbom = generateSbom(layers.sources(), "centos:7")

        sbom.packages.shouldBeEmpty()
        sbom.notes.single() shouldContain "BerkeleyDB rpm database"
    }

    @Test
    fun `parses an rpm header with an epoch`() {
        val pkg =
            parseRpmHeader(rpmHeader(mapOf(1000 to "openssl-libs", 1001 to "3.0.7", 1002 to "27.el9", 1022 to "x86_64"), epoch = 1), "/db")

        pkg?.version shouldBe "1:3.0.7-27.el9"
        parseRpmHeader(ByteArray(3), "/db") shouldBe null
    }

    @Test
    fun `reads Maven packages from jars, nested Spring Boot jars and manifests`() {
        val inner = zip(
            "META-INF/MANIFEST.MF" to manifest("Implementation-Title" to "inner-lib", "Implementation-Version" to "2.0"),
            "META-INF/maven/com.example/inner/pom.properties" to "groupId=com.example\nartifactId=inner\nversion=2.0.1\n".toByteArray(),
        )
        val manifestOnly =
            zip("META-INF/MANIFEST.MF" to manifest("Bundle-SymbolicName" to "org.osgi.thing;singleton:=true", "Bundle-Version" to "1.2.3"))
        val boot = zip(
            "META-INF/maven/com.example/app/pom.properties" to "groupId=com.example\nartifactId=app\nversion=1.0.0\n".toByteArray(),
            "BOOT-INF/lib/inner-2.0.1.jar" to inner,
            "BOOT-INF/lib/thing.jar" to manifestOnly,
            stored = setOf("BOOT-INF/lib/inner-2.0.1.jar", "BOOT-INF/lib/thing.jar"),
        )
        val layers = trackedLayers(TarLayerBuilder().file("app/app.jar", boot))

        val sbom = generateSbom(layers.sources(), "spring")

        sbom.packages.map { "${it.namespace}:${it.name}@${it.version} ${it.location}" } shouldContainExactlyInAnyOrder listOf(
            "com.example:app@1.0.0 /app/app.jar",
            "com.example:inner@2.0.1 /app/app.jar!/BOOT-INF/lib/inner-2.0.1.jar",
            "null:org.osgi.thing@1.2.3 /app/app.jar!/BOOT-INF/lib/thing.jar",
        )
        sbom.packages.first { it.name == "app" }.purl shouldBe "pkg:maven/com.example/app@1.0.0"
    }

    @Test
    fun `the jars of a Java runtime are the runtime, not separate Maven packages`() {
        val jrtFs = zip(
            "META-INF/MANIFEST.MF" to manifest("Implementation-Title" to "Java Runtime Environment", "Implementation-Version" to "21.0.4"),
        )
        val app =
            zip("META-INF/maven/com.example/app/pom.properties" to "groupId=com.example\nartifactId=app\nversion=1.0.0\n".toByteArray())
        val layers = trackedLayers(
            TarLayerBuilder()
                .file("opt/java/openjdk/release", "JAVA_VERSION=\"21.0.4\"\nIMPLEMENTOR=\"Eclipse Adoptium\"\nIMAGE_TYPE=\"JRE\"\n")
                .file("opt/java/openjdk/lib/jrt-fs.jar", jrtFs)
                .file("app/app.jar", app),
        )

        val sbom = generateSbom(layers.sources(), "temurin")

        sbom.packages.map { "${it.type} ${it.name}" } shouldContainExactlyInAnyOrder listOf("jdk openjdk", "maven app")
        val jdk = sbom.packages.first { it.type == PackageTypes.JDK }
        jdk.compactLine() shouldBe "jdk openjdk 21.0.4 (Eclipse Adoptium Temurin JRE) /opt/java/openjdk"
        findPackages(sbom, "java").partial.single() shouldBe jdk
        findPackages(sbom, "jdk").partial.single() shouldBe jdk
        compactPackageList(sbom) shouldContain "maven com.example:app 1.0.0 /app/app.jar\n"
    }

    @Test
    fun `reads npm packages below node_modules only`() {
        val layers = trackedLayers(
            TarLayerBuilder()
                .file("app/package.json", """{"name":"my-app","version":"1.0.0"}""")
                .file("app/node_modules/lodash/package.json", """{"name":"lodash","version":"4.17.21","license":"MIT"}""")
                .file("app/node_modules/@types/node/package.json", """{"name":"@types/node","version":"20.1.0","license":{"type":"MIT"}}""")
                .file("app/node_modules/lodash/fp/package.json", """{"name":"lodash-fp-internal","version":"0"}""")
                .file("app/node_modules/broken/package.json", "{not json"),
        )

        val sbom = generateSbom(layers.sources(), "node")

        sbom.packages.map { it.purl } shouldContainExactlyInAnyOrder listOf("pkg:npm/lodash@4.17.21", "pkg:npm/%40types/node@20.1.0")
        sbom.packages.single { it.name == "@types/node" }.licenses shouldContainExactly listOf("MIT")
    }

    @Test
    fun `reads Python dist-info and egg-info metadata`() {
        val metadata = "Metadata-Version: 2.1\nName: Requests_OAuthlib\nVersion: 1.3.1\nLicense: ISC\n\nLicense: not a header\n"
        val egg = "Metadata-Version: 1.1\nName: six\nVersion: 1.16.0\nLicense: UNKNOWN\n" +
            "Classifier: License :: OSI Approved :: MIT License\n"
        val layers = trackedLayers(
            TarLayerBuilder()
                .file("usr/lib/python3/dist-packages/requests_oauthlib-1.3.1.dist-info/METADATA", metadata)
                .file("usr/lib/python3/dist-packages/six-1.16.0.egg-info/PKG-INFO", egg),
        )

        val sbom = generateSbom(layers.sources(), "py")

        sbom.packages.map { it.purl } shouldContainExactlyInAnyOrder listOf("pkg:pypi/requests-oauthlib@1.3.1", "pkg:pypi/six@1.16.0")
        sbom.packages.single { it.name == "six" }.licenses shouldContainExactly listOf("MIT License")
        sbom.packages.single { it.name == "Requests_OAuthlib" }.licenses shouldContainExactly listOf("ISC")
    }

    @Test
    fun `reads the build information of a Go binary (cut from a real crane binary)`() {
        val layers = trackedLayers(TarLayerBuilder().file("ko-app/crane", resource("crane-go-buildinfo.bin"), mode = 0b111_101_101))

        val sbom = generateSbom(layers.sources(), "crane")

        val purls = sbom.packages.map { it.purl }
        purls shouldContain "pkg:golang/stdlib@go1.21.13"
        purls shouldContain "pkg:golang/github.com/google/go-containerregistry@v0.20.2"
        purls shouldContain "pkg:golang/github.com/docker/cli@v27.1.1%2Bincompatible"
        sbom.packages.forEach { it.location shouldBe "/ko-app/crane" }
    }

    @Test
    fun `decodes a synthetic Go build info with a replaced module and detects old binaries`() {
        val modinfo = "path\texample.com/cmd/x\nmod\texample.com\t(devel)\t\n" +
            "dep\tgolang.org/x/net\tv0.15.0\th1:x=\n=>\tgolang.org/x/net\tv0.17.0\th1:y=\n"
        val sentinel = ByteArray(16) { 0x30 }
        val info = scanGoBinary(ByteArrayInputStream(goBinary("go1.22.5 X:boringcrypto", sentinel + (modinfo.toByteArray()) + sentinel)))
            .shouldBeInstanceOf<GoBinaryScan.Found>().info

        goPackages(info, "/x").map { "${it.name}@${it.version}" } shouldContainExactly listOf("stdlib@go1.22.5", "golang.org/x/net@v0.17.0")
        scanGoBinary(ByteArrayInputStream(goBinary("go1.16", ByteArray(0), flags = 0))) shouldBe GoBinaryScan.Unsupported
        scanGoBinary(ByteArrayInputStream("#!/bin/sh\necho hi\n".toByteArray())) shouldBe GoBinaryScan.NotGo
    }

    @Test
    fun `finds packages by exact name first, then by substring`() {
        val document = SbomDocument(
            "generated",
            "img",
            listOf(
                SbomPackage("libssl3", "3.3.1-r0", "apk", sourceName = "openssl"),
                SbomPackage("openssl", "3.3.1-r0", "apk"),
                SbomPackage("jackson-databind", "2.15.0", "maven", namespace = "com.fasterxml.jackson.core"),
            ),
        )

        val ssl = findPackages(document, "OpenSSL")
        ssl.exact.map { it.name } shouldContainExactly listOf("libssl3", "openssl")
        findPackages(document, "ssl").partial shouldHaveSize 2
        findPackages(document, "com.fasterxml.jackson.core:jackson-databind").exact.single().version shouldBe "2.15.0"
        compactPackageList(document) shouldContain "maven com.fasterxml.jackson.core:jackson-databind 2.15.0"
    }

    private fun goBinary(version: String, modinfo: ByteArray, flags: Int = 2): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
        out.write(ByteArray(300_000)) // beyond the first scan chunk
        out.write("ÿ Go buildinf:".toByteArray(Charsets.ISO_8859_1))
        out.write(byteArrayOf(8, flags.toByte()))
        out.write(ByteArray(16))
        fun varString(bytes: ByteArray) {
            var n = bytes.size
            while (n >= 0x80) {
                out.write((n and 0x7f) or 0x80)
                n = n ushr 7
            }
            out.write(n)
            out.write(bytes)
        }
        varString(version.toByteArray())
        varString(modinfo)
        return out.toByteArray()
    }

    private fun manifest(vararg attributes: Pair<String, String>): ByteArray {
        val manifest = Manifest()
        manifest.mainAttributes[Attributes.Name.MANIFEST_VERSION] = "1.0"
        for ((key, value) in attributes) manifest.mainAttributes[Attributes.Name(key)] = value
        return ByteArrayOutputStream().also { manifest.write(it) }.toByteArray()
    }

    private fun zip(vararg entries: Pair<String, ByteArray>, stored: Set<String> = emptySet()): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            for ((name, bytes) in entries) {
                val entry = ZipEntry(name)
                if (name in stored) {
                    // Spring Boot stores nested jars uncompressed with their sizes in the local header
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong()
                    entry.crc = CRC32().also { it.update(bytes) }.value
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun rpmHeader(strings: Map<Int, String>, epoch: Int): ByteArray {
        val data = ByteArrayOutputStream()
        val index = ArrayList<IntArray>()
        for ((tag, value) in strings) {
            index += intArrayOf(tag, 6, data.size(), 1)
            data.write(value.toByteArray())
            data.write(0)
        }
        while (data.size() % 4 != 0) data.write(0)
        index += intArrayOf(1003, 4, data.size(), 1)
        data.write(byteArrayOf(0, 0, 0, epoch.toByte()))
        val out = ByteBuffer.allocate(8 + 16 * index.size + data.size())
        out.putInt(index.size).putInt(data.size())
        for (entry in index) entry.forEach { out.putInt(it) }
        out.put(data.toByteArray())
        return out.array()
    }
}
