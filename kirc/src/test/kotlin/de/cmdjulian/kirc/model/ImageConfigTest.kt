package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidManifestException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainOnly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.maps.shouldContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

class ImageConfigTest {
    @Test
    fun `docker config with nulls and docker only fields`() {
        val bytes = Fixtures.bytes("docker-config.json")
        val response = ConfigResponse(bytes)

        val config = response.parsed

        response.digest shouldBe Digest.parse("sha256:e7b300aee9f9bf3433d32bc9305bfdd22183beb59d933b48d77ab56ba53a197a")
        response.bytes() shouldBe bytes
        config.platform shouldBe Platform("linux", "amd64")
        config.created shouldBe "2021-04-14T19:20:05.338397761Z"
        (val env, val cmd, val entrypoint, val labels, val volumes, val onBuild, val user) = config.config!!
        env.shouldContainExactly("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        cmd.shouldContainExactly("/bin/sh")
        entrypoint.shouldBeNull()
        labels.shouldBeEmpty()
        volumes.shouldBeEmpty()
        onBuild.shouldBeEmpty()
        user.shouldBeEmpty()
        config.rootfs.type shouldBe "layers"
        config.rootfs.diffIds.shouldContainExactly(Digest.parse("sha256:9fb3aa2f8b8023a4bebbf92aa567caf88e38e969ada9f0ac12643b2847391635"))
        config.history shouldHaveSize 2
        config.history[1].emptyLayer.shouldBeTrue()
        config.history[0].emptyLayer.shouldBeFalse()
        config.history[1].createdBy shouldBe "/bin/sh -c #(nop)  CMD [\"/bin/sh\"]"
    }

    @Test
    fun `oci config written by buildkit`() {
        (val config, val history, val rootfs) = ConfigResponse(Fixtures.bytes("oci-config.json")).parsed

        config!!.workingDir shouldBe "/"
        history.map { it.comment }.shouldContainOnly("buildkit.dockerfile.v0")
        rootfs.diffIds shouldHaveSize 1
        // the digest of the config bytes is the one the manifest refers to
        Digest.of(Fixtures.bytes("oci-config.json")) shouldBe ImageManifest.parse(Fixtures.bytes("oci-manifest.json")).config.digest
    }

    @Test
    fun `windows config with keys in odd case`() {
        val config = ImageConfig.parse(Fixtures.bytes("windows-config.json"))

        config.platform shouldBe Platform("windows", "amd64", osVersion = "10.0.17763.1040")
        config.rootfs.diffIds.shouldContainExactly(Digest.parse("sha256:26fd2d9d4c64a4f965bbc77939a454a31b607470f430b5d69fc21ded301fa55e"))
        config.config!!.user shouldBe "ContainerUser"
        config.config.cmd.shouldContainExactly("c:\\windows\\system32\\cmd.exe")
        config.created shouldBe "2020-02-16T01:25:57.339+00:00"
    }

    @Test
    fun `exact keys win over case-insensitive matches`() {
        (val os, val architecture) = ImageConfig.parse("""{"OS":"windows","os":"linux","Architecture":"arm64"}""".encodeToByteArray())

        os shouldBe "linux"
        architecture shouldBe "arm64"
    }

    @Test
    fun `full container config`() {
        val json = """
            {"architecture":"arm","variant":"v7","os":"linux","os.features":["f"],"author":"me",
             "config":{"User":"1000:1000","ExposedPorts":{"80/tcp":{},"53/udp":{}},"Env":["A=1"],
               "Entrypoint":["/entry"],"Cmd":["run"],"Volumes":{"/data":{}},"WorkingDir":"/app",
               "Labels":{"org.opencontainers.image.title":"t"},"StopSignal":"SIGQUIT","ArgsEscaped":true,
               "Healthcheck":{"Test":["CMD-SHELL","true"],"Interval":30000000000,"Timeout":5000000000,
                 "StartPeriod":1000000000,"StartInterval":2000000000,"Retries":3},
               "OnBuild":["RUN x"],"Shell":["/bin/bash","-c"]},
             "rootfs":{"type":"layers","diff_ids":[]},"history":[]}
        """.trimIndent()

        val config = ImageConfig.parse(json.encodeToByteArray())

        config.platform shouldBe Platform("linux", "arm", "v7", null, listOf("f"))
        config.author shouldBe "me"
        (
            val user, val exposedPorts, val volumes, val entrypoint, val labels,
            val stopSignal, val argsEscaped, val healthcheck, val onBuild, val shell,
        ) = config.config!!
        user shouldBe "1000:1000"
        exposedPorts.toList().shouldContainExactly("80/tcp", "53/udp")
        volumes.shouldContainExactly("/data")
        entrypoint.shouldContainExactly("/entry")
        labels.shouldContain("org.opencontainers.image.title", "t")
        stopSignal shouldBe "SIGQUIT"
        argsEscaped.shouldBeTrue()
        healthcheck shouldBe Healthcheck(listOf("CMD-SHELL", "true"), 30_000_000_000, 5_000_000_000, 1_000_000_000, 2_000_000_000, 3)
        onBuild.shouldContainExactly("RUN x")
        shell.shouldContainExactly("/bin/bash", "-c")
        ImageConfig.parse(config.encode()) shouldBe config
        config.encode().decodeToString() shouldContain """"ExposedPorts":{"80/tcp":{},"53/udp":{}}"""
    }

    @Test
    fun `encoded configs always contain rootfs with its type, as the image spec requires`() {
        ImageConfig(architecture = "amd64", os = "linux").encode().decodeToString() shouldContain
            """"rootfs":{"type":"layers","diff_ids":[]}"""
    }

    @Test
    fun `invalid config`() {
        shouldThrow<InvalidManifestException> { ConfigResponse("{".encodeToByteArray()).parsed }
        shouldThrow<InvalidManifestException> {
            ImageConfig.parse("""{"rootfs":{"diff_ids":["nope"]}}""".encodeToByteArray())
        }
    }
}
