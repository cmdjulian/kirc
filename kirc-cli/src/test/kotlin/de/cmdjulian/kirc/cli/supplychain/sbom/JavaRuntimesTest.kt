package de.cmdjulian.kirc.cli.supplychain.sbom

import de.cmdjulian.kirc.cli.supplychain.imagefs.TarLayerBuilder
import de.cmdjulian.kirc.cli.supplychain.imagefs.sources
import de.cmdjulian.kirc.cli.supplychain.imagefs.trackedLayers
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

class JavaRuntimesTest {
    private val temurinJre = """
        IMPLEMENTOR="Eclipse Adoptium"
        IMPLEMENTOR_VERSION="Temurin-21.0.4+7"
        JAVA_RUNTIME_VERSION="21.0.4+7-LTS"
        JAVA_VERSION="21.0.4"
        JAVA_VERSION_DATE="2024-07-16"
        IMAGE_TYPE="JRE"
        MODULES="java.base java.compiler"
    """.trimIndent()

    @Test
    fun `parses the release files of several vendors`() {
        val temurin = parseJavaRelease(temurinJre)!!
        javaRuntimeVersion(temurin) shouldBe "21.0.4+7"
        javaVendor(temurin).label shouldBe "Eclipse Adoptium Temurin"
        temurin.imageType shouldBe "JRE"

        val corretto = parseJavaRelease(
            "IMPLEMENTOR=\"Amazon.com Inc.\"\nIMPLEMENTOR_VERSION=\"Corretto-21.0.4.7.1\"\nJAVA_RUNTIME_VERSION=\"21.0.4+7-LTS\"\nJAVA_VERSION=\"21.0.4\"",
        )!!
        javaVendor(corretto).label shouldBe "Amazon Corretto"
        val zulu = parseJavaRelease(
            "IMPLEMENTOR=\"Azul Systems, Inc.\"\nIMPLEMENTOR_VERSION=\"Zulu17.52+17-CA\"\nJAVA_VERSION=\"17.0.12\"",
        )!!
        javaVendor(zulu).label shouldBe "Azul Zulu"
        javaRuntimeVersion(zulu) shouldBe "17.0.12"
        javaVendor(parseJavaRelease("IMPLEMENTOR=\"BellSoft\"\nJAVA_VERSION=\"17.0.12\"")!!).label shouldBe "BellSoft Liberica"
        javaVendor(parseJavaRelease("IMPLEMENTOR=\"Microsoft\"\nJAVA_VERSION=\"21.0.4\"")!!).label shouldBe "Microsoft Build of OpenJDK"
        javaVendor(parseJavaRelease("IMPLEMENTOR=\"Red Hat, Inc.\"\nJAVA_VERSION=\"21.0.4\"")!!).label shouldBe "Red Hat build of OpenJDK"
        javaVendor(parseJavaRelease("IMPLEMENTOR=\"SAP SE\"\nJAVA_VERSION=\"21.0.4\"")!!).label shouldBe "SAP SapMachine"
        javaVendor(parseJavaRelease("IMPLEMENTOR=\"Oracle Corporation\"\nJAVA_VERSION=\"21.0.4\"")!!).label shouldBe "Oracle OpenJDK"
        val graal = parseJavaRelease("IMPLEMENTOR=\"Oracle Corporation\"\nGRAALVM_VERSION=\"23.1.4\"\nJAVA_VERSION=\"21.0.4\"")!!
        javaVendor(graal).label shouldBe
            "GraalVM"
        javaVendor(parseJavaRelease("IMPLEMENTOR=\"AdoptOpenJDK\"\nJAVA_VERSION=\"11.0.11\"")!!).label shouldBe "AdoptOpenJDK"
        javaVendor(parseJavaRelease("IMPLEMENTOR=\"Alpine\"\nJAVA_VERSION=\"21.0.4\"")!!).label shouldBe "Alpine"
        javaVendor(parseJavaRelease("JAVA_VERSION=\"21.0.4\"")!!).label shouldBe "OpenJDK"
        val oracle8 = parseJavaRelease("JAVA_VERSION=\"1.8.0_411\"\nIMPLEMENTOR=\"Oracle Corporation\"\nBUILD_TYPE=\"commercial\"")!!
        javaVendor(oracle8).label shouldBe "Oracle Java SE"
        javaRuntimePackage("usr/java/jre", oracle8, "JRE")!!.name shouldBe "jre"
    }

    @Test
    fun `release files without a version are ignored, missing fields tolerated`() {
        parseJavaRelease("IMPLEMENTOR=\"Eclipse Adoptium\"\n").shouldBeNull()
        parseJavaRelease("# comment\n\nnot a field\n").shouldBeNull()
        val minimal = parseJavaRelease("JAVA_VERSION=\"21\"")!!
        javaRuntimeVersion(minimal) shouldBe "21"
        minimal.implementor.shouldBeNull()
        javaRuntimeVersion(JavaRelease(javaVersion = "unknown")).shouldBeNull()
        javaRuntimeVersion(parseJavaRelease("JAVA_RUNTIME_VERSION=\"1.8.0_412-b08\"")!!) shouldBe "1.8.0_412-b08"
    }

    @Test
    fun `builds the CPEs NVD uses and a generic purl`() {
        javaCpes("21.0.4+7", jre = false) shouldContainExactly listOf(
            "cpe:2.3:a:oracle:openjdk:21.0.4:*:*:*:*:*:*:*",
            "cpe:2.3:a:oracle:jdk:21.0.4:*:*:*:*:*:*:*",
        )
        javaCpes("1.8.0_412-b08", jre = true) shouldContainExactly listOf(
            "cpe:2.3:a:oracle:openjdk:1.8.0:update412:*:*:*:*:*:*",
            "cpe:2.3:a:oracle:jre:1.8.0:update412:*:*:*:*:*:*",
        )
        javaCpes("1.8.0", jre = true).first() shouldBe "cpe:2.3:a:oracle:openjdk:1.8.0:-:*:*:*:*:*:*"
        javaCpes("garbage", jre = false).shouldBeEmpty()

        val pkg = javaRuntimePackage("opt/java/openjdk", parseJavaRelease(temurinJre)!!, "JRE")!!
        purlOf(pkg, null).toString() shouldBe "pkg:generic/openjdk@21.0.4%2B7"
        val corretto = parseJavaRelease(
            "IMPLEMENTOR=\"Amazon.com Inc.\"\nIMPLEMENTOR_VERSION=\"Corretto-21.0.4.7.1\"\nJAVA_VERSION=\"21.0.4\"",
        )!!
        javaRuntimePackage("usr/lib/jvm/corretto", corretto, "JDK")!!.cpes.last() shouldBe
            "cpe:2.3:a:amazon:corretto:21.0.4.7.1:*:*:*:*:*:*:*"
        val redHat = parseJavaRelease("IMPLEMENTOR=\"Red Hat, Inc.\"\nJAVA_RUNTIME_VERSION=\"17.0.12+7-LTS\"")!!
        javaRuntimePackage("opt/jdk", redHat, null)!!.cpes.last() shouldBe "cpe:2.3:a:redhat:build_of_openjdk:17.0.12:*:*:*:*:*:*:*"
        javaRuntimePackage("opt/graal", parseJavaRelease("GRAALVM_VERSION=\"23\"\nJAVA_VERSION=\"21.0.4\"")!!, "JDK")!!.name shouldBe
            "graalvm"
    }

    @Test
    fun `compares Java versions by feature, interim, update and patch, ignoring the build`() {
        javaVersionKey("21.0.4+7") shouldBe listOf(21, 0, 4)
        javaVersionKey("1.8.0_412-b08") shouldBe listOf(8, 0, 412)
        javaVersionKey("1.8.0", "update411") shouldBe listOf(8, 0, 411)
        javaVersionKey("8", "update_302") shouldBe listOf(8, 0, 302)
        javaVersionKey("1.8.0", "update511_b32") shouldBe listOf(8, 0, 511)
        javaVersionKey("1.8.0", "*") shouldBe listOf(8, 0)
        javaVersionKey("21.0.12.1") shouldBe listOf(21, 0, 12, 1)
        javaVersionKey("x").shouldBeNull()
        compareJavaVersionKeys(javaVersionKey("21.0.4+7")!!, javaVersionKey("21.0.4+9")!!) shouldBe 0
        compareJavaVersionKeys(javaVersionKey("21.0.10")!!, javaVersionKey("21.0.9")!!) shouldBe 1
        compareJavaVersionKeys(javaVersionKey("21")!!, javaVersionKey("21.0.0")!!) shouldBe 0
        compareJavaVersionKeys(javaVersionKey("21.0.12")!!, javaVersionKey("21.0.12.1")!!) shouldBe -1
        javaFeatureVersion("1.8.0_412") shouldBe 8
        javaFeatureVersion("17.0.12") shouldBe 17
        javaFeatureVersion("abc").shouldBeNull()
    }

    @Test
    fun `tells Java runtime OS packages by name`() {
        osJavaPackageFeature("openjdk21-jre-headless") shouldBe 21
        osJavaPackageFeature("openjdk-17-jre-headless") shouldBe 17
        osJavaPackageFeature("java-21-openjdk-headless") shouldBe 21
        osJavaPackageFeature("java-1.8.0-openjdk") shouldBe 8
        osJavaPackageFeature("temurin-21-jdk") shouldBe 21
        osJavaPackageFeature("java-17-amazon-corretto-devel") shouldBe 17
        osJavaPackageFeature("zlib").shouldBeNull()
        osJavaPackageFeature("libjavascriptcoregtk-4.1-0").shouldBeNull()
    }

    @Test
    fun `detects a tarball JDK, a JRE without IMAGE_TYPE, and skips runtimes OS packages installed`() {
        val layers = trackedLayers(
            TarLayerBuilder()
                .file("etc/os-release", "ID=debian\nVERSION_ID=12\n")
                .file(
                    "var/lib/dpkg/status",
                    "Package: openjdk-17-jre-headless\nStatus: install ok installed\nVersion: 17.0.12+7-1~deb12u1\nArchitecture: amd64\n",
                )
                .file("usr/lib/jvm/java-17-openjdk-amd64/release", "JAVA_VERSION=\"17.0.12\"\n")
                .file("usr/lib/jvm/java-17-openjdk-amd64/lib/modules", "jimage")
                .file("opt/java/openjdk/release", temurinJre)
                .file("opt/java/openjdk/bin/java", "ELF", mode = 0b111_101_101)
                .file("opt/jdk8/release", "JAVA_VERSION=\"1.8.0_412\"\n")
                .file("opt/jdk8/bin/javac", "ELF", mode = 0b111_101_101)
                .file("opt/jre17/release", "JAVA_VERSION=\"17.0.12\"\nIMPLEMENTOR=\"Azul Systems, Inc.\"\n")
                .file("opt/jre17/bin/java", "ELF", mode = 0b111_101_101)
                .file("opt/nojava/release", "VERSION=1\n")
                .file("opt/mystery/lib/modules", "jimage"),
        )

        val sbom = generateSbom(layers.sources(), "test")

        val jdks = sbom.packages.filter { it.type == PackageTypes.JDK }.sortedBy { it.location }
        jdks.map { it.location } shouldContainExactly listOf("/opt/java/openjdk", "/opt/jdk8", "/opt/jre17")
        val temurin = jdks[0]
        temurin.name shouldBe "openjdk"
        temurin.version shouldBe "21.0.4+7"
        temurin.supplier shouldBe "Eclipse Adoptium Temurin"
        temurin.variant shouldBe "JRE"
        temurin.purl shouldBe "pkg:generic/openjdk@21.0.4%2B7"
        temurin.cpes.last() shouldBe "cpe:2.3:a:oracle:jre:21.0.4:*:*:*:*:*:*:*"
        temurin.layerIndex shouldBe 0
        jdks[1].variant shouldBe "JDK"
        jdks[1].cpes.first() shouldBe "cpe:2.3:a:oracle:openjdk:1.8.0:update412:*:*:*:*:*:*"
        jdks[2].variant shouldBe "JRE"
        jdks[2].supplier shouldBe "Azul Zulu"
        sbom.notes.single() shouldContain "/opt/mystery looks like a Java runtime (lib/modules) but has no release file"

        val doc = toCycloneDx(sbom.copy(packages = listOf(temurin)), "test")
        val component = doc.getValue("components").jsonArray.last().jsonObject
        component.getValue("type").jsonPrimitive.content shouldBe "platform"
        component.getValue("cpe").jsonPrimitive.content shouldBe "cpe:2.3:a:oracle:openjdk:21.0.4:*:*:*:*:*:*:*"
        component.getValue("supplier").jsonObject.getValue("name").jsonPrimitive.content shouldBe "Eclipse Adoptium Temurin"
        component.toString() shouldContain "kirc:variant"
        component.toString() shouldContain "cpe:2.3:a:oracle:jre:21.0.4"
        val compact = compactPackageJson(sbom.copy(packages = listOf(temurin))).getValue("packages").jsonArray.single().jsonObject
        compact.getValue("supplier").jsonPrimitive.content shouldBe "Eclipse Adoptium Temurin"
        compact.getValue("cpes").jsonArray.size shouldBe 2

        // a CycloneDX SBOM kirc wrote reads back as the same runtime with its CPEs
        val parsed = parseSbom(doc.toString().toByteArray(), "roundtrip").packages.single()
        parsed.type shouldBe PackageTypes.JDK
        parsed.cpes shouldContainExactly temurin.cpes
    }

    @Test
    fun `reads Java runtimes of attached SBOMs by CPE or name`() {
        val spdx = """
            {"spdxVersion":"SPDX-2.3","packages":[
              {"name":"openjdk","versionInfo":"21.0.13.1+2-LTS","externalRefs":[
                {"referenceCategory":"PACKAGE-MANAGER","referenceType":"purl","referenceLocator":"pkg:generic/oraclelinux/openjdk@21.0.13.1%2B2-LTS"}]},
              {"name":"java","versionInfo":"17.0.12","externalRefs":[
                {"referenceCategory":"SECURITY","referenceType":"cpe23Type","referenceLocator":"cpe:2.3:a:oracle:jre:17.0.12:*:*:*:*:*:*:*"}]},
              {"name":"zlib","versionInfo":"1.3","externalRefs":[
                {"referenceCategory":"SECURITY","referenceType":"cpe23Type","referenceLocator":"cpe:2.3:a:zlib:zlib:1.3:*:*:*:*:*:*:*"}]}
            ]}
        """.trimIndent()

        val packages = parseSbom(spdx.toByteArray(), "spdx").packages

        packages[0].type shouldBe PackageTypes.JDK
        packages[0].cpes shouldContainExactly listOf(
            "cpe:2.3:a:oracle:openjdk:21.0.13.1:*:*:*:*:*:*:*",
            "cpe:2.3:a:oracle:jdk:21.0.13.1:*:*:*:*:*:*:*",
        )
        packages[1].type shouldBe PackageTypes.JDK
        packages[1].cpes shouldContainExactly listOf(
            "cpe:2.3:a:oracle:jre:17.0.12:*:*:*:*:*:*:*",
            "cpe:2.3:a:oracle:openjdk:17.0.12:*:*:*:*:*:*:*",
        )
        packages[2].type shouldBe PackageTypes.GENERIC
        packages[2].cpes shouldContainExactly listOf("cpe:2.3:a:zlib:zlib:1.3:*:*:*:*:*:*:*")
    }
}
