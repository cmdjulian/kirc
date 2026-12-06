package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.model.Registry
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.CompletableFuture

/**
 * F23: a lookup that started before [DockerConfigCredentialProvider.reload] writes its stale result back into the
 * cache afterwards, so the reload is undone for the whole TTL.
 */
@Timeout(60)
@DisabledOnOs(OS.WINDOWS)
class DockerConfigCredentialProviderReloadRaceTest {
    @TempDir
    lateinit var dir: Path

    private fun basic(user: String) = Credentials.Basic(user, "$user-pass")

    @Test
    fun `reload is not undone by a lookup that was already in progress`() {
        val bin = Files.createDirectories(dir.resolve("bin"))
        val started = bin.resolve("started")
        val release = bin.resolve("release")
        // a credential helper that answers the old credentials, but only once the test releases it
        val script = bin.resolve("docker-credential-gate")
        Files.writeString(
            script,
            """
            |#!/bin/sh
            |dir=${'$'}(cd "${'$'}(dirname "${'$'}0")" && pwd)
            |input=${'$'}(cat)
            |touch "${'$'}dir/started"
            |while [ ! -f "${'$'}dir/release" ]; do sleep 0.02; done
            |printf '{"ServerURL":"%s","Username":"old","Secret":"old-pass"}\n' "${'$'}input"
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))

        val home = dir.resolve("home")
        val configFile = home.resolve(".docker/config.json")
        DockerConfig.builder().credHelper("ghcr.io", "gate").build().write(configFile)

        val provider = DockerConfigCredentialProvider.builder()
            .environment(mapOf("PATH" to bin.toString()))
            .homeDirectory(home)
            .cacheTtl(Duration.ofMinutes(10))
            .build()
        val registry = Registry("ghcr.io")

        // thread A starts a lookup with the old config; the helper is now running
        val inFlight = CompletableFuture.supplyAsync { provider.credentials(registry) }
        while (!Files.exists(started)) Thread.onSpinWait()

        // `docker login ghcr.io` with a new token, then the application reloads
        DockerConfig.of("ghcr.io", basic("new")).write(configFile)
        provider.reload()

        // the in-flight lookup finishes with the old credentials
        Files.createFile(release)
        inFlight.get() shouldBe Credentials.Basic("old", "old-pass")

        // documented: after reload the next lookup reads everything again
        provider.credentials(registry) shouldBe basic("new")
    }

    /**
     * S07: [DockerConfigCredentialProvider.configs] checks the generation and then compare-and-sets against the cache
     * it saw. When that was empty, a [DockerConfigCredentialProvider.reload] in between (which emptied it again) did not
     * make the compare-and-set fail, so the pre-reload configs were cached for the whole TTL.
     */
    @Test
    fun `reload between the generation check and caching the configs is not undone`() {
        val home = dir.resolve("home")
        val configFile = home.resolve(".docker/config.json")
        DockerConfig.of("ghcr.io", basic("old")).write(configFile)
        val provider = DockerConfigCredentialProvider.builder()
            .environment(emptyMap())
            .homeDirectory(home)
            .cacheTtl(Duration.ofMinutes(10))
            .build()

        // `docker login` and reload() after configs() read the old file, right before it caches what it read
        var hooked = 0
        provider.beforeCachingConfigs = {
            hooked++
            DockerConfig.of("ghcr.io", basic("new")).write(configFile)
            provider.reload()
        }

        // the in-flight call returns what it read before the reload
        provider.configs().single().authEntry(Registry("ghcr.io"))?.credentials() shouldBe basic("old")
        hooked shouldBe 1
        provider.beforeCachingConfigs = {}

        // documented: after reload the next lookup reads everything again
        provider.configs().single().authEntry(Registry("ghcr.io"))?.credentials() shouldBe basic("new")
    }
}
