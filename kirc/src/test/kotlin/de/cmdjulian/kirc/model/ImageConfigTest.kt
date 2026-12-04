package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidManifestException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class ImageConfigTest {
    @Test
    fun `docker config with nulls and docker only fields`() {
        val bytes = Fixtures.bytes("docker-config.json")
        val response = ConfigResponse(bytes)

        val config = response.parsed

        assertThat(response.digest).isEqualTo(Digest.parse("sha256:e7b300aee9f9bf3433d32bc9305bfdd22183beb59d933b48d77ab56ba53a197a"))
        assertThat(response.bytes()).isEqualTo(bytes)
        assertThat(config.platform).isEqualTo(Platform("linux", "amd64"))
        assertThat(config.created).isEqualTo("2021-04-14T19:20:05.338397761Z")
        val container = config.config!!
        assertThat(container.env).containsExactly("PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
        assertThat(container.cmd).containsExactly("/bin/sh")
        assertThat(container.entrypoint).isNull()
        assertThat(container.labels).isEmpty()
        assertThat(container.volumes).isEmpty()
        assertThat(container.onBuild).isEmpty()
        assertThat(container.user).isEmpty()
        assertThat(config.rootfs.type).isEqualTo("layers")
        assertThat(config.rootfs.diffIds)
            .containsExactly(Digest.parse("sha256:9fb3aa2f8b8023a4bebbf92aa567caf88e38e969ada9f0ac12643b2847391635"))
        assertThat(config.history).hasSize(2)
        assertThat(config.history[1].emptyLayer).isTrue()
        assertThat(config.history[0].emptyLayer).isFalse()
        assertThat(config.history[1].createdBy).isEqualTo("/bin/sh -c #(nop)  CMD [\"/bin/sh\"]")
    }

    @Test
    fun `oci config written by buildkit`() {
        val config = ConfigResponse(Fixtures.bytes("oci-config.json")).parsed

        assertThat(config.config!!.workingDir).isEqualTo("/")
        assertThat(config.history.map { it.comment }).containsOnly("buildkit.dockerfile.v0")
        assertThat(config.rootfs.diffIds).hasSize(1)
        // the digest of the config bytes is the one the manifest refers to
        assertThat(Digest.of(Fixtures.bytes("oci-config.json")))
            .isEqualTo(ImageManifest.parse(Fixtures.bytes("oci-manifest.json")).config.digest)
    }

    @Test
    fun `windows config with keys in odd case`() {
        val config = ImageConfig.parse(Fixtures.bytes("windows-config.json"))

        assertThat(config.platform).isEqualTo(Platform("windows", "amd64", osVersion = "10.0.17763.1040"))
        assertThat(config.rootfs.diffIds)
            .containsExactly(Digest.parse("sha256:26fd2d9d4c64a4f965bbc77939a454a31b607470f430b5d69fc21ded301fa55e"))
        assertThat(config.config!!.user).isEqualTo("ContainerUser")
        assertThat(config.config!!.cmd).containsExactly("c:\\windows\\system32\\cmd.exe")
        assertThat(config.created).isEqualTo("2020-02-16T01:25:57.339+00:00")
    }

    @Test
    fun `exact keys win over case-insensitive matches`() {
        val config = ImageConfig.parse("""{"OS":"windows","os":"linux","Architecture":"arm64"}""".encodeToByteArray())

        assertThat(config.os).isEqualTo("linux")
        assertThat(config.architecture).isEqualTo("arm64")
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

        assertThat(config.platform).isEqualTo(Platform("linux", "arm", "v7", null, listOf("f")))
        assertThat(config.author).isEqualTo("me")
        val c = config.config!!
        assertThat(c.user).isEqualTo("1000:1000")
        assertThat(c.exposedPorts).containsExactly("80/tcp", "53/udp")
        assertThat(c.volumes).containsExactly("/data")
        assertThat(c.entrypoint).containsExactly("/entry")
        assertThat(c.labels).containsEntry("org.opencontainers.image.title", "t")
        assertThat(c.stopSignal).isEqualTo("SIGQUIT")
        assertThat(c.argsEscaped).isTrue()
        assertThat(c.healthcheck).isEqualTo(Healthcheck(listOf("CMD-SHELL", "true"), 30_000_000_000, 5_000_000_000, 1_000_000_000, 2_000_000_000, 3))
        assertThat(c.onBuild).containsExactly("RUN x")
        assertThat(c.shell).containsExactly("/bin/bash", "-c")
        assertThat(ImageConfig.parse(config.encode())).isEqualTo(config)
        assertThat(config.encode().decodeToString()).contains(""""ExposedPorts":{"80/tcp":{},"53/udp":{}}""")
    }

    @Test
    fun `encoded configs always contain rootfs with its type, as the image spec requires`() {
        assertThat(ImageConfig(architecture = "amd64", os = "linux").encode().decodeToString())
            .contains(""""rootfs":{"type":"layers","diff_ids":[]}""")
    }

    @Test
    fun `invalid config`() {
        assertThatThrownBy { ConfigResponse("{".encodeToByteArray()).parsed }.isInstanceOf(InvalidManifestException::class.java)
        assertThatThrownBy { ImageConfig.parse("""{"rootfs":{"diff_ids":["nope"]}}""".encodeToByteArray()) }
            .isInstanceOf(InvalidManifestException::class.java)
    }
}
