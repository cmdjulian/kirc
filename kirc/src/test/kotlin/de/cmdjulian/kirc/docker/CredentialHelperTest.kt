package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CredentialsException
import de.cmdjulian.kirc.auth.Credentials
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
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
        assertThat(helper().get("found.example")).isEqualTo(Credentials.Basic("helper-user", "helper:secret"))
        assertThat(helper().get("https://index.docker.io/v1/")).isEqualTo(Credentials.Basic("helper-user", "helper:secret"))
        assertThat(fake.calls).containsExactly("get found.example", "get https://index.docker.io/v1/")
    }

    @Test
    fun `the user name token marks an identity token`() {
        assertThat(helper().get("token.example")).isEqualTo(Credentials.IdentityToken("identity-secret"))
    }

    @Test
    fun `credentials not found and empty answers are anonymous`() {
        assertThat(helper().get("unknown.example")).isEqualTo(Credentials.Anonymous)
        assertThat(helper().get("empty.example")).isEqualTo(Credentials.Anonymous)
        // the not found message on stderr instead of stdout
        assertThat(helper().get("stderr-notfound.example")).isEqualTo(Credentials.Anonymous)
    }

    @Test
    fun `a secret without user name is a password with an empty user name, like Docker`() {
        assertThat(helper().get("nouser.example")).isEqualTo(Credentials.Basic("", "only-secret"))
    }

    @Test
    fun `a failing store is an exception`() {
        assertThatThrownBy { helper().store("fail.example", Credentials.Basic("me", "pw")) }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("docker-credential-kirctest store failed with exit status 6: read-only keychain")
    }

    @Test
    fun `invalid list answers are exceptions`() {
        fake.listAnswer("""{"a.io":""")
        assertThatThrownBy { helper().list() }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("docker-credential-kirctest list returned an invalid answer: not a JSON object")
        fake.listAnswer("""{"a.io":1}""")
        assertThatThrownBy { helper().list() }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("docker-credential-kirctest list returned an invalid answer: not an object of strings")
        fake.listAnswer("""{"a.io":"me"}""")
        assertThat(helper().list()).isEqualTo(mapOf("a.io" to "me"))
    }

    @Test
    fun `store, get, list and erase`() {
        val helper = helper()

        helper.store("registry.example:5000", Credentials.Basic("me", "pa:ss"))
        helper.store("https://index.docker.io/v1/x", Credentials.IdentityToken("refresh"))

        assertThat(helper.get("registry.example:5000")).isEqualTo(Credentials.Basic("me", "pa:ss"))
        assertThat(helper.get("https://index.docker.io/v1/x")).isEqualTo(Credentials.IdentityToken("refresh"))
        assertThat(helper.list()).containsExactlyInAnyOrderEntriesOf(
            mapOf("registry.example:5000" to "me", "https://index.docker.io/v1/x" to "<token>"),
        )

        helper.erase("registry.example:5000")
        helper.erase("registry.example:5000") // not found is fine

        assertThat(helper.get("registry.example:5000")).isEqualTo(Credentials.Anonymous)
        assertThat(helper.list()).containsOnlyKeys("https://index.docker.io/v1/x")
        assertThatThrownBy { helper.store("x", Credentials.RegistryToken("t")) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `an error exit is an exception with the helper's message`() {
        assertThatThrownBy { helper().get("error.example") }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("docker-credential-kirctest get failed with exit status 2: keychain locked")
    }

    @Test
    fun `large error output is truncated without blocking the helper`() {
        assertThatThrownBy { helper().get("noisy.example") }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessageStartingWith("docker-credential-kirctest get failed with exit status 3: eeee")
            .satisfies({ assertThat(it.message!!.length).isLessThan(1200) })
    }

    @Test
    fun `invalid answers are exceptions without the output`() {
        assertThatThrownBy { helper().get("garbage.example") }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("docker-credential-kirctest get returned an invalid answer: not a JSON object")
    }

    @Test
    fun `secrets never appear in error messages`() {
        val script = fake.dir.resolve("docker-credential-echo")
        Files.writeString(script, "#!/bin/sh\ncat >&2\nexit 1\n")
        script.toFile().setExecutable(true)
        val echo = CredentialHelper.builder("echo").searchPath(fake.dir.toString()).build()

        assertThatThrownBy { echo.store("x.io", Credentials.Basic("me", "top-secret")) }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessageNotContaining("top-secret")
        Files.writeString(script, "#!/bin/sh\necho 'something top-secret'\nexit 1\n")
        assertThatThrownBy { echo.store("x.io", Credentials.Basic("me", "top-secret")) }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("docker-credential-echo store failed with exit status 1: something ****")
    }

    @Test
    fun `a slow helper is killed after the timeout`() {
        val started = System.nanoTime()

        assertThatThrownBy { helper(Duration.ofMillis(500)).get("slow.example") }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("docker-credential-kirctest get timed out after 500 ms")

        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(10))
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

        assertThat(thread.isAlive).isFalse()
        assertThat(failure.get()).isInstanceOf(InterruptedException::class.java)
        assertNoSleepLeft()
    }

    private fun assertNoSleepLeft() {
        val deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos()
        fun leftovers() = ProcessHandle.current().descendants().filter { it.isAlive }.count()
        while (leftovers() > 0 && System.nanoTime() < deadline) Thread.sleep(20)
        assertThat(leftovers()).isZero()
    }

    @Test
    fun `huge output is rejected`() {
        assertThatThrownBy { helper().get("huge.example") }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("docker-credential-kirctest get returned more than 4194304 bytes")
        assertNoSleepLeft()
    }

    @Test
    fun `missing helpers and invalid names`() {
        val missing = CredentialHelper.builder("missing").searchPath(fake.dir.toString()).build()

        assertThat(missing.isInstalled()).isFalse()
        assertThat(helper().executable()).isEqualTo(fake.dir.resolve("docker-credential-kirctest"))
        assertThat(CredentialHelper.builder(fake.name).searchPath(null).build().executable()).isNull()
        assertThatThrownBy { missing.get("x") }
            .isInstanceOf(CredentialsException::class.java)
            .hasMessage("credential helper docker-credential-missing not found in the search path")
        for (name in listOf("", "../kirctest", "a/b", "a b", "-flag")) {
            assertThatThrownBy { CredentialHelper.of(name) }.isInstanceOf(IllegalArgumentException::class.java)
        }
        // not executable
        Files.writeString(fake.dir.resolve("docker-credential-plain"), "#!/bin/sh\n")
        assertThat(CredentialHelper.builder("plain").searchPath(fake.dir.toString()).build().isInstalled()).isFalse()
    }

    @Test
    fun `on Windows the PATHEXT extensions are tried`() {
        Files.createFile(fake.dir.resolve("docker-credential-win.exe"))
        val helper = CredentialHelper.builder("win").searchPath("C:\\nowhere;${fake.dir}").windows(true, ".COM;.EXE").build()

        assertThat(helper.executable()).isEqualTo(fake.dir.resolve("docker-credential-win.exe"))
        assertThat(CredentialHelper.builder("win").searchPath(fake.dir.toString()).windows(true, null).build().isInstalled()).isTrue()
        assertThat(CredentialHelper.builder("win").searchPath(fake.dir.toString()).build().isInstalled()).isFalse()
    }
}
