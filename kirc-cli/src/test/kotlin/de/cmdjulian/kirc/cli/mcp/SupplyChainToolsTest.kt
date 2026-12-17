package de.cmdjulian.kirc.cli.mcp

import de.cmdjulian.kirc.cli.BINARY_CONTENT
import de.cmdjulian.kirc.cli.JAVA_RELEASE
import de.cmdjulian.kirc.cli.MiniRegistry
import de.cmdjulian.kirc.cli.PASSWD
import de.cmdjulian.kirc.cli.attachBuildKitAttestations
import de.cmdjulian.kirc.cli.pushLayout
import de.cmdjulian.kirc.cli.supplychain.nvd.FakeNvd
import de.cmdjulian.kirc.cli.supplychain.osv.FakeOsv
import de.cmdjulian.kirc.cli.supplychain.osv.queries
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.CHAINGUARD_IDENTITY
import de.cmdjulian.kirc.cli.supplychain.sigstore.SigstoreFixture.Companion.GITHUB_ISSUER
import de.cmdjulian.kirc.cli.writeAlpineLayout
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.Base64

@Timeout(120)
class SupplyChainToolsTest {
    @TempDir
    lateinit var dir: Path

    private val image: String by lazy { "oci:${writeAlpineLayout(dir.resolve("alpine"))}" }

    private fun args(block: JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject(block)

    private fun <T> client(osv: FakeOsv? = null, nvd: FakeNvd? = null, readOnly: Boolean = true, block: (McpTestClient) -> T): T =
        McpTestClient().use { client ->
            val supplyChain = SupplyChainTools(
                osvUrl = { osv?.baseUrl?.toString() },
                nvdUrl = { nvd?.baseUrl?.toString() ?: UNREACHABLE_NVD },
                nvdCacheDir = { null },
            )
            client.start(kircMcpServer(readOnly, tools = KircTools(supplyChain = supplyChain)))
            client.initialize()
            block(client)
        }

    private fun McpTestClient.ok(name: String, arguments: JsonObject): JsonObject = callTool(name, arguments).also {
        withClue(it.toString()) { it.isError.shouldBeFalse() }
    }

    private fun JsonObject.strings(key: String): List<String> = getValue(key).jsonArray.map { it.jsonPrimitive.content }

    private fun fakeOsv(): FakeOsv = FakeOsv().apply {
        for (id in listOf("ALPINE-CVE-2024-6119", "ALPINE-CVE-2024-9143", "CVE-2024-6119")) vulns[id] = FakeOsv.resource("vulns-$id.json")
        batch = { body ->
            val results = body.queries().map { query ->
                if (query.getValue("package").jsonObject.getValue("name").jsonPrimitive.content == "openssl") {
                    """{"vulns":[{"id":"ALPINE-CVE-2024-6119"},{"id":"ALPINE-CVE-2024-9143"}]}"""
                } else {
                    "{}"
                }
            }
            """{"results":[${results.joinToString(",")}]}"""
        }
        query = { FakeOsv.resource("query-openssl-alpine-3.20-3.3.1-r0.json") }
    }

    @Test
    fun `the supply-chain tools are read-only and listed in read-only mode`() {
        client { client ->
            val tools = client.request("tools/list").getValue("result").jsonObject.getValue("tools").jsonArray.map { it.jsonObject }
            val names =
                listOf("analyze_packages", "analyze_files", "analyze_file", "artifact_sbom", "scan", "artifact_provenance", "verify")
            tools.map { it.str("name") }.filter { it in names } shouldContainExactlyInAnyOrder names
            for (tool in tools.filter { it.str("name") in names }) {
                withClue(tool.str("name")) {
                    obj(tool["annotations"]).str("readOnlyHint") shouldBe "true"
                    obj(tool["inputSchema"]).getValue("required").jsonArray.first().jsonPrimitive.content shouldBe "image"
                }
            }
        }
    }

    @Test
    fun `analyze_files lists a directory, globs at any depth and one layer`() {
        client { client ->
            val etc = client.ok(
                "analyze_files",
                args {
                    put("image", image)
                    put("path", "/etc")
                },
            )
            etc.structured.str("directory") shouldBe "/etc"
            etc.structured.strings("files").joinToString("\n") shouldContain "/etc/passwd"
            etc.structured.strings("files").joinToString("\n") shouldNotContain "/etc/nginx/nginx.conf"
            etc.structured.strings("files").first() shouldContain " 0:0 "
            etc.text shouldContain "paths below /etc in "
            val deep = client.ok(
                "analyze_files",
                args {
                    put("image", image)
                    put("path", "/etc")
                    put("depth", 0)
                },
            )
            deep.structured.strings("files").joinToString("\n") shouldContain "/etc/nginx/nginx.conf"

            val confs = client.ok(
                "analyze_files",
                args {
                    put("image", image)
                    put("path", "/etc/**/*.conf")
                },
            )
            confs.structured.strings("files").map { it.substringAfterLast(' ') } shouldContainExactlyInAnyOrder
                listOf("/etc/nginx/conf.d/default.conf", "/etc/nginx/nginx.conf", "/etc/ssl/openssl.conf")
            confs.structured.int("count") shouldBe 3

            val top = client.ok(
                "analyze_files",
                args {
                    put("image", image)
                    put("path", "/**")
                    put("layer", -1)
                },
            )
            top.structured.str("layer") shouldStartWith "2"
            top.structured.strings("files").joinToString("\n") shouldContain "/app/data.bin"

            val limited = client.ok(
                "analyze_files",
                args {
                    put("image", image)
                    put("path", "/**")
                    put("limit", 2)
                },
            )
            limited.structured.int("count") shouldBe 2
            limited.structured.str("truncated") shouldBe "true"
            limited.text shouldContain "more not shown"
        }
    }

    @Test
    fun `analyze_file returns text, base64 and truncated content and resolves symlinked directories`() {
        client { client ->
            val passwd = client.ok(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/etc/passwd")
                },
            )
            passwd.structured.str("encoding") shouldBe "text"
            passwd.structured.str("content") shouldBe PASSWD
            passwd.structured.str("truncated") shouldBe "false"
            val users = PASSWD.lines().filter { it.isNotBlank() }.map { it.substringBefore(':') }
            users shouldContainExactly listOf("root", "nobody", "app")

            val java = client.ok(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/usr/lib/jvm/default-jvm/release")
                },
            )
            java.structured.str("content") shouldBe JAVA_RELEASE
            java.structured.str("resolvedPath") shouldBe "/usr/lib/jvm/java-21-openjdk/release"

            val binary = client.ok(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/app/data.bin")
                },
            )
            // a binary file comes as metadata only unless maxBytes asks for its bytes
            binary.structured.str("encoding") shouldBe "binary"
            binary.structured.containsKey("content") shouldBe false
            binary.structured.str("hint") shouldContain "maxBytes"
            binary.structured.int("layer") shouldBe 2
            val bytes = client.ok(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/app/data.bin")
                    put("maxBytes", 1024)
                },
            )
            bytes.structured.str("encoding") shouldBe "base64"
            Base64.getDecoder().decode(bytes.structured.str("content")) shouldBe BINARY_CONTENT

            val cut = client.ok(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/etc/passwd")
                    put("maxBytes", 4)
                },
            )
            cut.structured.str("content") shouldBe "root"
            cut.structured.str("truncated") shouldBe "true"

            val base = client.ok(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/etc/os-release")
                    put("layer", "1")
                },
            )
            base.structured.str("content") shouldContain "ID=alpine"
        }
    }

    @Test
    fun `analyze_file explains directories, deleted files and bad layers`() {
        client { client ->
            val directory = client.callTool(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/etc")
                },
            )
            directory.isError.shouldBeTrue()
            directory.text shouldContain "is a directory"
            directory.structured.str("hint") shouldContain "analyze_files"

            val deleted = client.callTool(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/etc/secret")
                },
            )
            deleted.isError.shouldBeTrue()
            deleted.text shouldContain "deleted in layer 2"

            val missing = client.callTool(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/nope")
                },
            )
            missing.isError.shouldBeTrue()
            missing.text shouldContain "no such file in the image"

            val layer = client.callTool(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/etc/passwd")
                    put("layer", 9)
                },
            )
            layer.isError.shouldBeTrue()
            layer.structured.str("error") shouldBe "usage_error"
        }
    }

    @Test
    fun `the image user comes from inspect and its passwd entry from analyze file`() {
        client(readOnly = false) { client ->
            val user = client.ok("inspect", args { put("image", image) }).structured.str("user")
            user shouldBe "app"
            val passwd = client.ok(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/etc/passwd")
                },
            ).structured.str("content")
            passwd.lines().single { it.startsWith("$user:") } shouldContain ":1000:1000:"
        }
    }

    @Test
    fun `analyze_packages returns the packages of the layers as counts, a capped list and package searches`() {
        client { client ->
            val all = client.ok("analyze_packages", args { put("image", image) })
            all.structured.int("packageCount") shouldBe 4
            obj(all.structured["byType"]).int("apk") shouldBe 3
            obj(all.structured["byType"]).int("jdk") shouldBe 1
            obj(all.structured["source"]).str("kind") shouldBe "generated"
            all.structured.str("os") shouldBe "Alpine Linux v3.20"
            // like the CLI table: who built a JDK, then where the package was found
            all.structured.strings("packages") shouldContainExactly listOf(
                "apk libcrypto3 3.3.1-r0 /lib/apk/db/installed",
                "apk libssl3 3.3.1-r0 /lib/apk/db/installed",
                "apk zlib 1.3.1-r1 /lib/apk/db/installed",
                "jdk openjdk 21.0.5+11 (Eclipse Adoptium Temurin) /usr/lib/jvm/java-21-openjdk",
            )
            all.text shouldStartWith "4 packages in "
            all.text shouldContain "from the layers"

            val capped = client.ok(
                "analyze_packages",
                args {
                    put("image", image)
                    put("limit", 1)
                },
            )
            capped.structured.strings("packages").size shouldBe 1
            capped.structured.str("truncated") shouldBe "true"

            val search = client.ok(
                "analyze_packages",
                args {
                    put("image", image)
                    put("name", "libssl3")
                },
            )
            search.structured.strings("exact").single() shouldStartWith "apk libssl3 3.3.1-r0"
            search.text shouldContain "'libssl3': 1 exact"

            val none = client.ok(
                "analyze_packages",
                args {
                    put("image", image)
                    put("name", "glibc")
                },
            )
            none.text shouldContain "no package named like 'glibc'"
        }
    }

    @Test
    fun `the analyze tools reject bad arguments as usage errors`() {
        client { client ->
            fun usage(tool: String, vararg pairs: Pair<String, Any>): String {
                val result = client.callTool(
                    tool,
                    args {
                        put("image", image)
                        for ((key, value) in pairs) if (value is Int) put(key, value) else put(key, value.toString())
                    },
                )
                result.isError.shouldBeTrue()
                result.structured.str("error") shouldBe "usage_error"
                return result.text
            }
            usage("analyze_file") shouldContain "path"
            usage("analyze_files", "depth" to -1) shouldContain "depth"
            usage("analyze_packages", "layer" to 0) shouldContain "layers count from 1"
        }
    }

    @Test
    fun `analyze_files sorts by size and limit 0 lists all`() {
        client { client ->
            val all = client.ok(
                "analyze_files",
                args {
                    put("image", image)
                    put("path", "/**")
                    put("limit", 0)
                },
            )
            all.structured.str("truncated") shouldBe "false"
            val largest = client.ok(
                "analyze_files",
                args {
                    put("image", image)
                    put("path", "/**")
                    put("sort", "size")
                    put("limit", 1)
                },
            )
            val sizes = all.structured.strings("files").map { it.split(Regex(" +"))[2].toLong() }
            largest.structured.strings("files").single().split(Regex(" +"))[2].toLong() shouldBe sizes.max()

            // the sort is an enum: any case is accepted, an unknown value is refused instead of sorting by name
            val upper = client.ok(
                "analyze_files",
                args {
                    put("image", image)
                    put("path", "/**")
                    put("sort", "SIZE")
                    put("limit", 1)
                },
            )
            upper.structured.strings("files") shouldBe largest.structured.strings("files")
            val bad = client.callTool(
                "analyze_files",
                args {
                    put("image", image)
                    put("path", "/**")
                    put("sort", "date")
                },
            )
            bad.isError.shouldBeTrue()
            bad.structured.str("error") shouldBe "usage_error"
            bad.text shouldContain "argument 'sort' must be one of name, size, got 'date'"
        }
    }

    @Test
    fun `analyze_file on a missing path is not_found with a hint to list the directory`() {
        client { client ->
            val missing = client.callTool(
                "analyze_file",
                args {
                    put("image", image)
                    put("path", "/nope")
                },
            )
            missing.isError.shouldBeTrue()
            missing.structured.str("error") shouldBe "not_found"
            missing.text shouldContain "/nope: no such file in the image"
            missing.text shouldContain "hint: list the directory"
            missing.text shouldContain "analyze_files"
        }
    }

    @Test
    fun `sbom shows the attached SBOM only and fails with a hint without one`() {
        client { client ->
            val none = client.callTool("artifact_sbom", args { put("image", image) })
            none.isError.shouldBeTrue()
            none.text shouldContain "no SBOM is attached to $image"
            none.text shouldContain "analyze_packages $image"

            val layout = writeAlpineLayout(dir.resolve("attested"))
            val spdx = checkNotNull(SupplyChainToolsTest::class.java.getResourceAsStream(SPDX_RESOURCE)).use { it.readAllBytes() }
            attachBuildKitAttestations(layout, listOf("https://spdx.dev/Document" to spdx))
            val attached = client.ok("artifact_sbom", args { put("image", "oci:$layout") })
            obj(attached.structured["source"]).str("kind") shouldBe "attached-sbom"
            attached.structured.int("packageCount") shouldBe 7
            attached.text shouldContain "from attached-sbom"
        }
    }

    @Test
    fun `scan lists findings with fake OSV and checks a single CVE`() {
        fakeOsv().use { osv ->
            client(osv) { client ->
                val full = client.ok(
                    "scan",
                    args {
                        put("image", image)
                        put("source", "osv")
                    },
                )
                full.structured.int("scannedPackages") shouldBe 3
                val findings = full.structured.getValue("findings").jsonArray.map { it.jsonObject }
                findings.size shouldBe 2
                findings.map { it.str("source") }.distinct() shouldContainExactly listOf("osv")
                findings.flatMap { it.strings("packages") }.joinToString("\n") shouldContain "libssl3 3.3.1-r0 -> 3.3.2-r0"
                full.text shouldContain "2 vulnerabilities"

                val capped = client.ok(
                    "scan",
                    args {
                        put("image", image)
                        put("limit", 1)
                    },
                )
                capped.structured.getValue("findings").jsonArray.size shouldBe 1
                capped.structured.str("truncated") shouldBe "true"

                val filtered =
                    client.ok(
                        "scan",
                        args {
                            put("image", image)
                            put("package", "zlib")
                            put("severity", "high")
                            put("fixable", true)
                        },
                    )
                filtered.structured.getValue("findings").jsonArray.size shouldBe 0

                // the JDK of the image has no OSV ecosystem; the unreachable NVD leaves a note, not a failure
                val all = client.ok("scan", args { put("image", image) })
                all.structured.int("scannedPackages") shouldBe 3
                all.structured.strings("unscanned").joinToString("\n") shouldContain "1 package: NVD could not be asked"
                all.structured.strings("notes").joinToString("\n") shouldContain "NVD was not asked about a:oracle:jdk"

                val cve = client.ok(
                    "scan",
                    args {
                        put("image", image)
                        put("cve", "CVE-2024-6119")
                    },
                )
                cve.structured.str("affected") shouldBe "true"
                cve.structured.getValue("packages").jsonArray.map { it.jsonObject.str("name") } shouldContainExactlyInAnyOrder
                    listOf("libssl3", "libcrypto3")
                cve.text shouldContain "affected"

                val bad = client.callTool(
                    "scan",
                    args {
                        put("image", image)
                        put("cve", "CVE-2024-6119")
                        put("fixable", true)
                    },
                )
                bad.isError.shouldBeTrue()
                bad.structured.str("error") shouldBe "usage_error"
            }
        }
    }

    @Test
    fun `scan asks NVD about the JDK and labels the findings with their source`() {
        fakeOsv().use { osv ->
            FakeNvd.forTestJdk().use { nvd ->
                client(osv, nvd) { client ->
                    val full = client.ok("scan", args { put("image", image) })
                    full.structured.strings("sources") shouldContainExactly listOf("osv", "nvd")
                    full.structured.int("scannedPackages") shouldBe 4
                    val findings = full.structured.getValue("findings").jsonArray.map { it.jsonObject }
                    findings.filter { it.str("source") == "nvd" }.map { it.str("id") } shouldContainExactlyInAnyOrder
                        listOf("CVE-2025-21502", "CVE-2026-114938")
                    full.text shouldContain "4 vulnerabilities"

                    val nvdOnly = client.ok(
                        "scan",
                        args {
                            put("image", image)
                            put("source", "nvd")
                        },
                    )
                    nvdOnly.structured.strings("sources") shouldContainExactly listOf("nvd")
                    nvdOnly.structured.getValue("findings").jsonArray.size shouldBe 2

                    val cve = client.ok(
                        "scan",
                        args {
                            put("image", image)
                            put("cve", "CVE-2025-21502")
                        },
                    )
                    cve.structured.str("affected") shouldBe "true"
                    val pkg = cve.structured.getValue("packages").jsonArray.single().jsonObject
                    pkg.str("name") shouldBe "openjdk"
                    pkg.str("source") shouldBe "nvd"
                }
            }
        }
    }

    @Test
    fun `provenance summarises the BuildKit attestation and checks the base images`() {
        MiniRegistry().use { registry ->
            registry.tagImage("base", "3.20", Platform("linux", "amd64"))
            val baseDigest = Digest.of(registry.manifest("base", "3.20").shouldNotBeNull().second).hex
            val statement = checkNotNull(javaClass.getResourceAsStream("/supplychain/provenance/buildkit-v1.intoto.json"))
                .use { it.readAllBytes().decodeToString() }
                .replace("{{REGISTRY}}", registry.authority)
                .replace("{{SUBJECT}}", baseDigest)
                .replace("{{BASE_DIGEST}}", baseDigest)
                .replace("{{OLD_DIGEST}}", "1".repeat(64))
            val layout = writeAlpineLayout(dir.resolve("built"))
            attachBuildKitAttestations(layout, listOf("https://slsa.dev/provenance/v1" to statement.encodeToByteArray()))
            val reference = pushLayout(registry, layout, "app", "1")

            client { client ->
                val checked = client.ok(
                    "artifact_provenance",
                    args {
                        put("image", reference)
                        put("insecure", true)
                    },
                )
                checked.structured.str("origin") shouldBe "buildkit-attestation"
                checked.structured.str("sourceCommit") shouldBe "9b8c7d6e5f4a3b2c1d0e9f8a7b6c5d4e3f2a1b0c"
                checked.text shouldContain "from https://github.com/example/app.git@9b8c7d6e5f4a"
                checked.text shouldContain "${registry.authority}/base:3.20 current"

                val unchecked = client.ok(
                    "artifact_provenance",
                    args {
                        put("image", reference)
                        put("insecure", true)
                        put("noCheckBase", true)
                    },
                )
                unchecked.structured.getValue("materials").jsonArray.none { "baseImage" in it.jsonObject }.shouldBeTrue()

                val none = client.callTool("artifact_provenance", args { put("image", image) })
                none.isError.shouldBeTrue()
                none.text shouldContain "has no SLSA provenance"
            }
        }
    }

    @Test
    fun `verify reports the signer and checks a pinned identity`() {
        MiniRegistry().use { registry ->
            SigstoreFixture.client().use { sigstore ->
                val reference = "${SigstoreFixture.CHAINGUARD.serve(registry, sigstore)}@${SigstoreFixture.CHAINGUARD.digest}"
                client { client ->
                    val discovered = client.ok(
                        "verify",
                        args {
                            put("image", reference)
                            put("insecure", true)
                        },
                    )
                    discovered.structured.str("status") shouldBe "verified"
                    discovered.text shouldContain CHAINGUARD_IDENTITY

                    val pinned = client.ok(
                        "verify",
                        args {
                            put("image", reference)
                            put("insecure", true)
                            put("certificateIdentity", CHAINGUARD_IDENTITY)
                            put("certificateOidcIssuer", GITHUB_ISSUER)
                        },
                    )
                    pinned.structured.str("status") shouldBe "verified-identity"

                    val wrong = client.ok(
                        "verify",
                        args {
                            put("image", reference)
                            put("insecure", true)
                            put("certificateIdentityRegexp", "^https://example.com/")
                            put("certificateOidcIssuerRegexp", ".*")
                        },
                    )
                    wrong.structured.str("status") shouldBe "signed-unverified"

                    val local = client.callTool("verify", args { put("image", image) })
                    local.isError.shouldBeTrue()
                    local.structured.str("error") shouldBe "usage_error"
                }
            }
        }
    }

    private companion object {
        const val SPDX_RESOURCE = "/supplychain/sbom/alpine-3.20-buildkit-spdx.intoto.json"
    }
}

private fun JsonObject.int(key: String): Int = getValue(key).jsonPrimitive.int

/** An NVD endpoint nothing listens on (port 9, discard), so tests never reach the real NVD. */
private const val UNREACHABLE_NVD = "http://127.0.0.1:9/rest/json/cves/2.0"
