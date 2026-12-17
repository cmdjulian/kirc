package de.cmdjulian.kirc.cli.service

import de.cmdjulian.kirc.ArchiveException
import de.cmdjulian.kirc.RateLimitedException
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.image.ProgressEvent
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Registry
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Duration

class ServiceHelpersTest {
    @Test
    fun `platforms are split on commas and parsed`() {
        splitPlatforms(listOf("linux/amd64, linux/arm64", " ", "linux/arm/v7")) shouldBe
            listOf("linux/amd64", "linux/arm64", "linux/arm/v7")
        parsePlatform("linux/arm64").architecture shouldBe "arm64"
        shouldThrow<InvalidRequestException> { parsePlatform("nope") }.message shouldBe "invalid platform: nope"
    }

    @Test
    fun `the platform filter takes all, none, one or several platforms`() {
        val _ = platformFilter(emptyList(), all = true)
        shouldThrow<InvalidRequestException> { platformFilter(listOf("linux/amd64"), all = true) }
            .message shouldContain "exclude each other"
        val _ = platformFilter(emptyList())
        val _ = platformFilter(listOf("linux/amd64"))
        val _ = platformFilter(listOf("linux/amd64", "linux/arm64"))
        shouldThrow<InvalidRequestException> { platformFilter(listOf("bad")) }
    }

    @Test
    fun `a single platform is optional and never more than one`() {
        singlePlatform(emptyList(), "mutate").shouldBeNull()
        singlePlatform(listOf("linux/amd64"), "mutate")?.os shouldBe "linux"
        shouldThrow<InvalidRequestException> { singlePlatform(listOf("linux/amd64", "linux/arm64"), "mutate") }
            .message shouldBe "mutate accepts at most one --platform"
        shouldThrow<InvalidRequestException> { singlePlatform(listOf("linux/amd64", "linux/arm64"), null) }
            .message shouldBe "this command accepts at most one --platform"
    }

    @Test
    fun `failures are described as the structured errors of --json`() {
        describeFailure(NoSuchFileException("/x"))?.error shouldBe "file_not_found"
        describeFailure(AccessDeniedException("/x"))?.message shouldBe "permission denied: /x"
        describeFailure(IOException("broken"))?.message shouldBe "I/O error: broken"
        describeFailure(InvalidRequestException("bad"))?.let {
            it.error shouldBe "usage_error"
            it.exitCode shouldBe 2
        }
        describeFailure(OperationFailedException("too big\nhint: use a filter", exitCode = 3)) shouldBe
            OperationFailure("execution_error", "too big", "use a filter", 3)
        describeFailure(InterruptedException())?.exitCode shouldBe INTERRUPTED_STATUS
        describeFailure(IllegalStateException("bug")).shouldBeNull()
    }

    @Test
    fun `a rate limit and an archive of several images say what to do`() {
        val hub = describeFailure(RateLimitedException("GET https://registry-1.docker.io/v2/x: 429", retryAfter = Duration.ofSeconds(30)))
        hub?.error shouldBe "rate_limited"
        hub?.exitCode shouldBe 1
        hub?.hint shouldBe
            "Docker Hub limits anonymous pulls: log in (kirc login docker.io) or retry later (the registry asks to wait 30 s)"
        describeFailure(RateLimitedException("GET https://ghcr.io/v2/x: 429"))?.hint shouldBe
            "the registry rate limited the requests: retry later, or log in for a higher limit"

        val several = describeFailure(ArchiveException("the archive holds 2 images (a:1, b:1); name the one to use"))
        several?.error shouldBe "registry_error"
        several?.hint shouldBe "pick one with archive:<path>:<name> (a name or tag from the list)"
        describeFailure(ArchiveException("broken archive"))?.hint.shouldBeNull()
    }

    @Test
    fun `a message without a hint keeps all of it`() {
        splitMessageAndHint("just a message") shouldBe ("just a message" to null)
        splitMessageAndHint("a\nhint: b") shouldBe ("a" to "b")
    }

    @Test
    fun `auth settings never print a password`() {
        val settings = AuthSettings(creds = "user:secret", username = "user", password = "secret")
        settings.toString() shouldNotContain "secret"
        settings.toString() shouldContain "username=user"
        settings.isExplicit shouldBe true
        AuthSettings().isExplicit shouldBe false
        AuthSettings(noCreds = true).isExplicit shouldBe true
    }

    @Test
    fun `explicit credentials apply to their registry only`(@TempDir dir: Path) {
        val authfile = dir.resolve("config.json").also { Files.writeString(it, "{}") }
        val registry = Registry("registry.example.com")
        val provider = AuthSettings(creds = "user:secret").resolveProvider(authfile, registry)
        val own = provider.credentials(registry).shouldBeInstanceOf<Credentials.Basic>()
        own.username shouldBe "user"
        own.password shouldBe "secret"
        provider.credentials(Registry("other.example.com")) shouldBe Credentials.Anonymous

        val everywhere = AuthSettings(username = "u").resolveProvider(authfile).credentials(Registry("any.example.com"))
        everywhere.shouldBeInstanceOf<Credentials.Basic>().password shouldBe ""
        AuthSettings(creds = "token").resolveProvider(authfile).credentials(registry)
            .shouldBeInstanceOf<Credentials.Basic>().username shouldBe "token"
        AuthSettings(noCreds = true, creds = "user:secret").resolveProvider(authfile).credentials(registry) shouldBe
            Credentials.Anonymous
    }

    @Test
    fun `stdio stays usable until a protocol reserves it`(@TempDir dir: Path) {
        val file = dir.resolve("image.tar")
        if (StdioPolicy.reservedFor == null) {
            StdioPolicy.checkReadable(Path.of("-"))
            StdioPolicy.checkWritable(Path.of("-"))
        }
        StdioPolicy.reserve("TEST")
        try {
            shouldThrow<InvalidRequestException> { StdioPolicy.checkReadable(Path.of("-")) }
                .message shouldContain "stdin carries the TEST protocol"
            shouldThrow<InvalidRequestException> { StdioPolicy.checkWritable(Path.of("-")) }
                .message shouldContain "stdout carries the TEST protocol"
            StdioPolicy.checkReadable(file)
            StdioPolicy.checkWritable(file)
            // a nested reservation that ends leaves the outer one in place
            StdioPolicy.reserve("TEST")
            StdioPolicy.release()
            shouldThrow<InvalidRequestException> { StdioPolicy.checkReadable(Path.of("-")) }
        } finally {
            StdioPolicy.release()
        }
    }

    @Test
    fun `the silent progress ignores everything`() {
        OperationProgress.None.step("nothing")
        OperationProgress.None.advance(1, 2)
        OperationProgress.None.transfer("Copying")
        OperationProgress.None.layer(LayerProgress(ProgressEvent.Kind.STARTED, "aaaaaaaaaaaa", 0, 1))
        LayerProgress.isConfig(MediaTypes.OCI_CONFIG) shouldBe true
        LayerProgress.isConfig(MediaTypes.OCI_LAYER_TAR_GZIP) shouldBe false
    }
}
