package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.cli.skill.EmbeddedSkill
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path

/**
 * The agent skill has one real copy, `.agents/skills/kirc/SKILL.md`: `docs/SKILL.md` is a relative symlink to it, and
 * the CLI embeds it unchanged. Fails when someone replaces the symlink with a copy or edits a stale one.
 */
class SkillFilesTest {
    private val skillFile: Path = Path.of(System.getProperty("kirc.skillFile", "../.agents/skills/kirc/SKILL.md"))
    private val skillLink: Path = Path.of(System.getProperty("kirc.skillLink", "../docs/SKILL.md"))

    @Test
    fun `the canonical skill is a real file`() {
        Files.isSymbolicLink(skillFile).shouldBeFalse()
        Files.isRegularFile(skillFile).shouldBeTrue()
    }

    @Test
    fun `docs SKILL md is a relative symlink to the canonical skill`() {
        Files.isSymbolicLink(skillLink).shouldBeTrue()
        val target = Files.readSymbolicLink(skillLink)
        target.isAbsolute.shouldBeFalse()
        skillLink.resolveSibling(target).toRealPath() shouldBe skillFile.toRealPath()
    }

    @Test
    fun `the CLI embeds the canonical skill unchanged`() {
        EmbeddedSkill.source() shouldBe Files.readString(skillFile)
    }
}
