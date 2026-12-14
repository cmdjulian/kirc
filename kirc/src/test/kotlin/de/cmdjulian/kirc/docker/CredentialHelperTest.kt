package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CredentialsException
import de.cmdjulian.kirc.auth.Credentials
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeZero
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.temporal.ChronoUnit
import java.util.concurrent.atomic.AtomicReference

@Timeout(60)
@DisabledOnOs(OS.WINDOWS)
class CredentialHelperTest {
    @TempDir
    lateinit var dir: Path

    private val fake by lazy { FakeCredentialHelper(dir.resolve("bin")) }

    private fun helper(timeout: Duration = Duration.ofSeconds(20)) =
        CredentialHelper.builder(fake.name).searchPath("/nonexistent${File.pathSeparator}${fake.dir}").timeout(timeout).build()

    @Test
    fun `get returns user name and secret`() {
        helper().get("found.example") shouldBe Credentials.Basic("helper-user", "helper:secret")
        helper().get("https://index.docker.io/v1/") shouldBe Credentials.Basic("helper-user", "helper:secret")
        fake.calls.shouldContainExactly("get found.example", "get https://index.docker.io/v1/")
    }

    // V62: a timeout too large for nanoseconds means "practically none", not an ArithmeticException
    @Test
    fun `a timeout of FOREVER works like no timeout`() {
        helper(ChronoUnit.FOREVER.duration).get("found.example") shouldBe Credentials.Basic("helper-user", "helper:secret")
        helper(Duration.ofSeconds(Long.MAX_VALUE)).get("found.example") shouldBe Credentials.Basic("helper-user", "helper:secret")
    }

    @Test
    fun `the user name token marks an identity token`() {
        helper().get("token.example") shouldBe Credentials.IdentityToken("identity-secret")
    }

    @Test
    fun `credentials not found and empty answers are anonymous`() {
        helper().get("unknown.example") shouldBe Credentials.Anonymous
        helper().get("empty.example") shouldBe Credentials.Anonymous
        // the not found message on stderr instead of stdout
        helper().get("stderr-notfound.example") shouldBe Credentials.Anonymous
    }

    @Test
    fun `a secret without user name is a password with an empty user name, like Docker`() {
        helper().get("nouser.example") shouldBe Credentials.Basic("", "only-secret")
    }

    @Test
    fun `a failing store is an exception`() {
        shouldThrow<CredentialsException> {
            helper().store("fail.example", Credentials.Basic("me", "pw"))
        }.message shouldBe "docker-credential-kirctest store failed with exit status 6: read-only keychain"
    }

    @Test
    fun `invalid list answers are exceptions`() {
        fake.listAnswer("""{"a.io":""")
        shouldThrow<CredentialsException> {
            helper().list()
        }.message shouldBe "docker-credential-kirctest list returned an invalid answer: not a JSON object"
        fake.listAnswer("""{"a.io":1}""")
        shouldThrow<CredentialsException> {
            helper().list()
        }.message shouldBe "docker-credential-kirctest list returned an invalid answer: not an object of strings"
        fake.listAnswer("""{"a.io":"me"}""")
        helper().list() shouldBe mapOf("a.io" to "me")
    }

    @Test
    fun `store, get, list and erase`() {
        val helper = helper()

        helper.store("registry.example:5000", Credentials.Basic("me", "pa:ss"))
        helper.store("https://index.docker.io/v1/x", Credentials.IdentityToken("refresh"))

        helper.get("registry.example:5000") shouldBe Credentials.Basic("me", "pa:ss")
        helper.get("https://index.docker.io/v1/x") shouldBe Credentials.IdentityToken("refresh")
        helper.list() shouldBe mapOf("registry.example:5000" to "me", "https://index.docker.io/v1/x" to "<token>")

        helper.erase("registry.example:5000")
        helper.erase("registry.example:5000") // not found is fine

        helper.get("registry.example:5000") shouldBe Credentials.Anonymous
        helper.list().keys.shouldContainExactlyInAnyOrder("https://index.docker.io/v1/x")
        shouldThrow<IllegalArgumentException> { helper.store("x", Credentials.RegistryToken("t")) }
    }

    @Test
    fun `an error exit is an exception with the helper's message`() {
        shouldThrow<CredentialsException> {
            helper().get("error.example")
        }.message shouldBe "docker-credential-kirctest get failed with exit status 2: keychain locked"
    }

    @Test
    fun `large error output is truncated without blocking the helper`() {
        val message = shouldThrow<CredentialsException> { helper().get("noisy.example") }.message.shouldNotBeNull()
        message shouldStartWith "docker-credential-kirctest get failed with exit status 3: eeee"
        message.length shouldBeLessThan 1200
    }

    @Test
    fun `invalid answers are exceptions without the output`() {
        shouldThrow<CredentialsException> {
            helper().get("garbage.example")
        }.message shouldBe "docker-credential-kirctest get returned an invalid answer: not a JSON object"
    }

    @Test
    fun `secrets never appear in error messages`() {
        val script = fake.dir.resolve("docker-credential-echo")
        Files.writeString(script, "#!/bin/sh\ncat >&2\nexit 1\n")
        script.toFile().setExecutable(true)
        val echo = CredentialHelper.builder("echo").searchPath(fake.dir.toString()).build()

        shouldThrow<CredentialsException> {
            echo.store("x.io", Credentials.Basic("me", "top-secret"))
        }.message shouldNotContain "top-secret"
        Files.writeString(script, "#!/bin/sh\necho 'something top-secret'\nexit 1\n")
        shouldThrow<CredentialsException> {
            echo.store("x.io", Credentials.Basic("me", "top-secret"))
        }.message shouldBe "docker-credential-echo store failed with exit status 1: something ****"
    }

    @Test
    fun `a slow helper is killed after the timeout`() {
        val started = System.nanoTime()

        shouldThrow<CredentialsException> {
            helper(Duration.ofMillis(500)).get("slow.example")
        }.message shouldBe "docker-credential-kirctest get timed out after 500 ms"

        Duration.ofNanos(System.nanoTime() - started) shouldBeLessThan Duration.ofSeconds(10)
        assertNoSleepLeft()
    }

    @Test
    fun `interrupting the caller kills the helper`() {
        val failure = AtomicReference<Throwable>()
        val thread = Thread.ofVirtual().start {
            try {
                helper().get("slow.example")
            } catch (e: Throwable) {
                failure.set(e)
            }
        }
        while (fake.calls.isEmpty()) Thread.sleep(10)
        Thread.sleep(100)

        thread.interrupt()
        thread.join(Duration.ofSeconds(10))

        thread.isAlive.shouldBeFalse()
        failure.get().shouldBeInstanceOf<InterruptedException>()
        assertNoSleepLeft()
    }

    private fun assertNoSleepLeft() {
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        fun leftovers() = ProcessHandle.current().descendants().filter { it.isAlive }.count()
        while (leftovers() > 0 && System.nanoTime() < deadline) Thread.sleep(20)
        leftovers().shouldBeZero()
    }

    @Test
    fun `huge output is rejected`() {
        shouldThrow<CredentialsException> {
            helper().get("huge.example")
        }.message shouldBe "docker-credential-kirctest get returned more than 4194304 bytes"
        assertNoSleepLeft()
    }

    @Test
    fun `missing helpers and invalid names`() {
        val missing = CredentialHelper.builder("missing").searchPath(fake.dir.toString()).build()

        missing.isInstalled().shouldBeFalse()
        helper().executable() shouldBe fake.dir.resolve("docker-credential-kirctest")
        CredentialHelper.builder(fake.name).searchPath(null).build().executable().shouldBeNull()
        shouldThrow<CredentialsException> {
            missing.get("x")
        }.message shouldBe "credential helper docker-credential-missing not found in the search path"
        for (name in listOf("", "../kirctest", "a/b", "a b", "-flag")) {
            shouldThrow<IllegalArgumentException> { CredentialHelper.of(name) }
        }
        // not executable
        Files.writeString(fake.dir.resolve("docker-credential-plain"), "#!/bin/sh\n")
        CredentialHelper.builder("plain").searchPath(fake.dir.toString()).build().isInstalled().shouldBeFalse()
    }

    @Test
    fun `on Windows the PATHEXT extensions are tried`() {
        Files.createFile(fake.dir.resolve("docker-credential-win.exe"))
        val helper = CredentialHelper.builder("win").searchPath("C:\\nowhere;${fake.dir}").windows(true, ".COM;.EXE").build()

        helper.executable() shouldBe fake.dir.resolve("docker-credential-win.exe")
        CredentialHelper.builder("win").searchPath(fake.dir.toString()).windows(true, null).build().isInstalled().shouldBeTrue()
        CredentialHelper.builder("win").searchPath(fake.dir.toString()).build().isInstalled().shouldBeFalse()
    }
}
