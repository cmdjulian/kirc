package de.cmdjulian.kirc.cli.service

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.nio.file.Path

class UserConfigDirTest {
    @Test
    fun `XDG_CONFIG_HOME wins on every platform`() {
        for (os in listOf("Linux", "Mac OS X", "Windows 11")) {
            userConfigDir(mapOf("XDG_CONFIG_HOME" to "/x", "APPDATA" to "/a", "HOME" to "/h"), "/u", os) shouldBe Path.of("/x", "kirc")
        }
    }

    @Test
    fun `linux and other unixes use dot config in the home`() {
        userConfigDir(mapOf("HOME" to "/home/u"), "/u", "Linux") shouldBe Path.of("/home/u", ".config", "kirc")
        userConfigDir(mapOf("HOME" to " "), "/u", "FreeBSD") shouldBe Path.of("/u", ".config", "kirc")
        userConfigDir(emptyMap(), null, "Linux").shouldBeNull()
    }

    @Test
    fun `macOS uses Library Application Support`() {
        userConfigDir(mapOf("HOME" to "/Users/u"), "/u", "Mac OS X") shouldBe
            Path.of("/Users/u", "Library", "Application Support", "kirc")
    }

    @Test
    fun `windows uses APPDATA, else AppData Roaming in the profile`() {
        userConfigDir(mapOf("APPDATA" to "/a", "USERPROFILE" to "/p"), "/u", "Windows 11") shouldBe Path.of("/a", "kirc")
        userConfigDir(mapOf("USERPROFILE" to "/p", "HOME" to "/h"), "/u", "Windows 11") shouldBe
            Path.of("/p", "AppData", "Roaming", "kirc")
        userConfigDir(emptyMap(), "/u", "Windows Server 2025") shouldBe Path.of("/u", "AppData", "Roaming", "kirc")
        userConfigDir(emptyMap(), null, "Windows 11").shouldBeNull()
    }

    @Test
    fun `defaultConfigFile appends config json`() {
        defaultConfigFile(mapOf("XDG_CONFIG_HOME" to "/x"), "/u", "Linux") shouldBe Path.of("/x", "kirc", "config.json")
        defaultConfigFile(emptyMap(), null, "Linux").shouldBeNull()
    }
}
