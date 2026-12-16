package de.cmdjulian.kirc.cli.service

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.nio.file.Path

class UserCacheDirTest {
    @Test
    fun `XDG_CACHE_HOME wins on every platform`() {
        for (os in listOf("Linux", "Mac OS X", "Windows 11")) {
            userCacheDir(mapOf("XDG_CACHE_HOME" to "/x", "LOCALAPPDATA" to "/l", "HOME" to "/h"), "/u", os) shouldBe Path.of("/x", "kirc")
        }
    }

    @Test
    fun `linux and other unixes use dot cache in the home`() {
        userCacheDir(mapOf("HOME" to "/home/u"), "/u", "Linux") shouldBe Path.of("/home/u", ".cache", "kirc")
        userCacheDir(mapOf("HOME" to " "), "/u", "FreeBSD") shouldBe Path.of("/u", ".cache", "kirc")
        userCacheDir(emptyMap(), null, "Linux").shouldBeNull()
    }

    @Test
    fun `macOS uses Library Caches`() {
        userCacheDir(mapOf("HOME" to "/Users/u"), "/u", "Mac OS X") shouldBe Path.of("/Users/u", "Library", "Caches", "kirc")
    }

    @Test
    fun `windows uses LOCALAPPDATA, else AppData Local in the profile`() {
        userCacheDir(mapOf("LOCALAPPDATA" to "/l", "USERPROFILE" to "/p"), "/u", "Windows 11") shouldBe Path.of("/l", "kirc", "cache")
        userCacheDir(mapOf("USERPROFILE" to "/p", "HOME" to "/h"), "/u", "Windows 11") shouldBe
            Path.of("/p", "AppData", "Local", "kirc", "cache")
        userCacheDir(emptyMap(), "/u", "Windows Server 2025") shouldBe Path.of("/u", "AppData", "Local", "kirc", "cache")
        userCacheDir(emptyMap(), null, "Windows 11").shouldBeNull()
    }
}
