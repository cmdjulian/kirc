package de.cmdjulian.kirc.docker

import de.cmdjulian.kirc.chance
import de.cmdjulian.kirc.model.Registry
import de.cmdjulian.kirc.pick
import de.cmdjulian.kirc.propertyConfig
import de.cmdjulian.kirc.propertyTest
import de.cmdjulian.kirc.stringOf
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.choice
import io.kotest.property.arbitrary.codepoints
import io.kotest.property.arbitrary.filter
import io.kotest.property.arbitrary.map
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import org.junit.jupiter.api.Test
import java.util.Base64

/** Property-based tests of the Docker `config.json` parsing helpers: `auth` decoding and key normalization. */
class DockerConfigPropertyTest {
    @Test
    fun `auth fields decode to user name and password`(): Unit = propertyTest {
        checkAll(propertyConfig(), usernames, passwords) { username, password ->
            val bytes = "$username:$password".encodeToByteArray()

            AuthEntry.decodeAuth(Base64.getEncoder().encodeToString(bytes)) shouldBe AuthEntry.DecodedAuth(username, password)
            // line breaks (base64 -w76, MIME) are ignored
            AuthEntry.decodeAuth(Base64.getMimeEncoder().encodeToString(bytes)) shouldBe AuthEntry.DecodedAuth(username, password)
        }
    }

    @Test
    fun `credentials survive writing and parsing config json`(): Unit = propertyTest {
        checkAll(propertyConfig(), usernames, passwords.filter { it.isNotEmpty() }) { username, password ->
            val json = DockerConfig.builder().auth("ghcr.io", username, password).build().toJson()
            val entry = DockerConfig.parse(json).authEntry(Registry("ghcr.io")).shouldNotBeNull()

            entry.username shouldBe username
            entry.password shouldBe password
        }
    }

    @Test
    fun `invalid auth fields are rejected with IllegalArgumentException`(): Unit = propertyTest {
        val inputs = Arb.choice(Arb.string(0..40), stringOf("QUJDabc=+/:\n", 0..40))
        checkAll(propertyConfig(), inputs) { auth ->
            runCatching { AuthEntry.decodeAuth(auth) }.exceptionOrNull()?.shouldBeInstanceOf<IllegalArgumentException>()
        }
    }

    @Test
    fun `an auth without user name is rejected`(): Unit = propertyTest {
        checkAll(propertyConfig(), passwords) { password ->
            val auth = Base64.getEncoder().encodeToString(":$password".encodeToByteArray())

            shouldThrow<IllegalArgumentException> { AuthEntry.decodeAuth(auth) }.message shouldBe
                "auth must be base64 of \"username:password\" with a non-empty user name"
        }
    }

    @Test
    fun `keys normalize to the host name or the Docker Hub key`(): Unit = propertyTest {
        checkAll(propertyConfig(), keys) { [host, key] ->
            val expected = if (host.lowercase() in HUB_HOSTS) DockerConfig.DOCKER_HUB_KEY else host

            DockerConfig.normalizeKey(key) shouldBe expected
        }
    }

    @Test
    fun `key normalization is idempotent`(): Unit = propertyTest {
        val inputs = Arb.choice(keys.map { it.key }, Arb.string(0..40), stringOf("htps:/ .Docker.io\t", 0..30))
        checkAll(propertyConfig(), inputs) { key ->
            val normalized = runCatching { DockerConfig.normalizeKey(key) }
            normalized.exceptionOrNull()?.shouldBeInstanceOf<IllegalArgumentException>()
            normalized.getOrNull()?.let { DockerConfig.normalizeKey(it) shouldBe it }
        }
    }

    /** A generated `config.json` key and the host name in it. */
    data class Key(val host: String, val key: String)

    private companion object {
        val HUB_HOSTS = setOf("docker.io", "index.docker.io", "registry-1.docker.io")

        /** No `:` (the separator) and well-formed UTF-16, so the bytes decode back to the same string. */
        val usernames: Arb<String> = Arb.choice(Arb.string(1..20), Arb.string(1..10, Arb.codepoints()))
            .filter { it.isNotEmpty() && ':' !in it && it.isWellFormed() }

        /** Anything but leading or trailing NUL characters, which Docker trims. */
        val passwords: Arb<String> = Arb.choice(Arb.string(0..30), Arb.string(0..10, Arb.codepoints()), stringOf("a:b\u0000", 0..10))
            .filter { it.trim('\u0000') == it && it.isWellFormed() }

        val keys: Arb<Key> = arbitrary { random ->
            val host = if (random.chance(0.3)) {
                random.pick(listOf("docker.io", "index.docker.io", "registry-1.docker.io", "Docker.IO"))
            } else {
                stringOf("abcxyz019.-", 1..12).bind() + if (random.chance(0.3)) ":${random.random.nextInt(1, 65536)}" else ""
            }
            val scheme = random.pick(listOf("", "http://", "https://"))
            val path = random.pick(listOf("", "/", "/v1/", "/v2/", "/org/repo"))
            val whitespace = random.pick(listOf("", " ", "\t"))
            Key(host, whitespace + scheme + host + path + whitespace)
        }

        fun String.isWellFormed(): Boolean = encodeToByteArray().decodeToString() == this
    }
}
