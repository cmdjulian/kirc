package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.CredentialsException
import de.cmdjulian.kirc.auth.Credentials
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/**
 * F35: the stdin payload is written before the timeout- and interrupt-aware polling loop. A helper that is alive but
 * does not read stdin, given a payload larger than the OS pipe buffer, blocks the caller in FileOutputStream.write
 * forever: the timeout never fires, interrupting has no effect and the helper is never killed.
 */
@Timeout(60)
@DisabledOnOs(OS.WINDOWS)
class CredentialHelperStdinBlockTest {
    @TempDir
    lateinit var dir: Path

    // Far larger than any OS pipe buffer (64 KiB on Linux, 16-64 KiB on macOS, about 4 KiB on Windows).
    private val bigToken = "t".repeat(1024 * 1024)

    private fun helper(timeout: Duration): CredentialHelper {
        val bin = Files.createDirectories(dir.resolve("bin"))
        val script = bin.resolve("docker-credential-nostdin")
        // Alive, but never reads stdin (e.g. stuck on a locked keychain during initialization).
        Files.writeString(script, "#!/bin/sh\nexec sleep 60\n")
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        return CredentialHelper.builder("nostdin").searchPath(bin.toString()).timeout(timeout).build()
    }

    @AfterEach
    fun killLeftovers() {
        // Unblocks a caller stuck in the stdin write (the pipe breaks) so the test JVM does not keep it.
        ProcessHandle.current().descendants().forEach { it.destroyForcibly() }
    }

    @Test
    fun `a helper that does not read stdin is killed after the timeout`() {
        val helper = helper(Duration.ofSeconds(1))
        val error = AtomicReference<Throwable>()
        val thread = Thread.ofPlatform().start {
            try {
                helper.store("big.example", Credentials.IdentityToken(bigToken))
            } catch (e: Throwable) {
                error.set(e)
            }
        }
        // The timeout is 1 s; give it generous slack.
        thread.join(Duration.ofSeconds(15))
        thread.isAlive.shouldBeFalse()
        error.get().shouldNotBeNull().shouldBeInstanceOf<CredentialsException>()
    }

    @Test
    fun `interrupting the caller while stdin is being written kills the helper`() {
        val helper = helper(Duration.ofMinutes(5))
        val error = AtomicReference<Throwable>()
        val thread = Thread.ofPlatform().start {
            try {
                helper.store("big.example", Credentials.IdentityToken(bigToken))
            } catch (e: Throwable) {
                error.set(e)
            }
        }
        // Wait until the helper process has been started (the caller then writes stdin and blocks).
        while (ProcessHandle.current().descendants().noneMatch { it.isAlive }) Thread.sleep(10)
        thread.interrupt()
        thread.join(Duration.ofSeconds(10))
        thread.isAlive.shouldBeFalse()
        error.get().shouldNotBeNull().shouldBeInstanceOf<InterruptedException>()
    }
}
