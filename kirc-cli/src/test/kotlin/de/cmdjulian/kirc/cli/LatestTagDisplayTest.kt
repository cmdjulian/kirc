package de.cmdjulian.kirc.cli

import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** Views, summaries and receipts name the `latest` tag a reference without tag or digest defaulted to. */
class LatestTagDisplayTest {
    @TempDir
    lateinit var dir: Path

    private val digest = "sha256:" + "a".repeat(64)

    @Test
    fun `a registry reference without tag or digest gets latest`() {
        displayLocation("cmdjulian/mopy") shouldBe "cmdjulian/mopy:latest"
        displayLocation("nginx") shouldBe "nginx:latest"
        displayLocation("ghcr.io/org/app") shouldBe "ghcr.io/org/app:latest"
        displayLocation("localhost:5000/app") shouldBe "localhost:5000/app:latest"
        displayLocation("docker://ghcr.io/org/app") shouldBe "docker://ghcr.io/org/app:latest"
    }

    @Test
    fun `a tag or digest the user gave stays as given`() {
        displayLocation("nginx:latest") shouldBe "nginx:latest"
        displayLocation("nginx:1.27") shouldBe "nginx:1.27"
        displayLocation("localhost:5000/app:v1") shouldBe "localhost:5000/app:v1"
        displayLocation("nginx@$digest") shouldBe "nginx@$digest"
        displayLocation("nginx:1.27@$digest") shouldBe "nginx:1.27@$digest"
    }

    @Test
    fun `a docker-daemon image without tag gets latest`() {
        displayLocation("docker-daemon:alpine") shouldBe "docker-daemon:alpine:latest"
        displayLocation("docker-daemon:alpine:3.21") shouldBe "docker-daemon:alpine:3.21"
    }

    @Test
    fun `layouts, archives and what does not parse stay unchanged`() {
        val layout = writeAlpineLayout(dir.resolve("layout"))
        displayLocation("oci:$layout") shouldBe "oci:$layout"
        displayLocation("oci:$layout:v1") shouldBe "oci:$layout:v1"
        displayLocation("dir:$layout") shouldBe "dir:$layout"
        displayLocation("archive:/tmp/image.tar") shouldBe "archive:/tmp/image.tar"
        displayLocation("/tmp/missing.tar") shouldBe "/tmp/missing.tar"
        displayLocation("Not A Reference") shouldBe "Not A Reference"
    }

    @Test
    fun `analyze, artifact list, diff and copy name the latest tag of an untagged registry image`() {
        MiniRegistry().use { registry ->
            pushLayout(registry, writeAlpineLayout(dir.resolve("alpine")), "team/app", "latest")
            val untagged = "${registry.authority}/team/app"

            val packages = runKirc("analyze", "packages", "--insecure", untagged)
            packages.status shouldBe 0
            packages.out shouldContain "$untagged:latest (linux/amd64)"

            val artifacts = runKirc("artifact", "list", "--insecure", untagged)
            artifacts.status shouldBe 0
            artifacts.out shouldContain "$untagged:latest (linux/amd64)"

            val diff = runKirc("diff", "--insecure", "-t", "size", untagged, "$untagged:latest")
            diff.status shouldBe 0
            diff.out shouldContain "A  $untagged:latest "
            diff.out shouldContain "B  $untagged:latest "

            val copy = runKirc("copy", "--json", "--src-insecure", "--dest-insecure", untagged, "${registry.authority}/team/copy")
            copy.status shouldBe 0
            val receipt = Json.parseToJsonElement(copy.out).jsonObject
            receipt.getValue("source").jsonPrimitive.content shouldBe "$untagged:latest"
            receipt.getValue("destination").jsonPrimitive.content shouldBe "${registry.authority}/team/copy:latest"

            val dryRun = runKirc("copy", "--dry-run", untagged, "oci:${dir.resolve("out")}")
            dryRun.out shouldBe "DRY-RUN: would copy $untagged:latest -> oci:${dir.resolve("out")}\n"
        }
    }

    @Test
    fun `a digest reference is shown without latest`() {
        MiniRegistry().use { registry ->
            val tagged = pushLayout(registry, writeAlpineLayout(dir.resolve("alpine")), "team/app", "latest")
            val manifestDigest = runKirc("inspect", "--insecure", "--digest", tagged).out.trim()
            val byDigest = "${registry.authority}/team/app@$manifestDigest"

            val packages = runKirc("analyze", "packages", "--json", "--insecure", byDigest)
            packages.status shouldBe 0
            Json.parseToJsonElement(packages.out).jsonObject.getValue("image").jsonPrimitive.content shouldBe byDigest
            packages.out shouldNotContain ":latest"
        }
    }
}
