package de.cmdjulian.kirc.cli.skill

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test

class EmbeddedSkillTest {
    @Test
    fun `the embedded skill is the kirc skill`() {
        val source = EmbeddedSkill.source()

        skillName(source) shouldBe "kirc"
        source shouldContain "kirc skill install"
    }

    @Test
    fun `render adds the CLI version to the front matter`() {
        val rendered = EmbeddedSkill.render("2.3.0")

        rendered shouldStartWith "---\nname: kirc\n"
        rendered shouldContain "\nmetadata:\n  version: \"2.3.0\"\n---\n"
        skillName(rendered) shouldBe "kirc"
    }

    @Test
    fun `withVersion quotes the version`() {
        withVersion("---\nname: x\n---\nbody\n", "1.0\"x\\") shouldBe "---\nname: x\nmetadata:\n  version: \"1.0\\\"x\\\\\"\n---\nbody\n"
    }

    @Test
    fun `withVersion rejects a skill without front matter`() {
        shouldThrow<IllegalArgumentException> { withVersion("# no front matter", "1") }
        shouldThrow<IllegalArgumentException> { withVersion("---\nname: x\n", "1") }
    }

    @Test
    fun `withVersion merges into existing metadata and replaces an old version`() {
        withVersion("---\nname: x\nmetadata:\n  a: b\n  version: \"0\"\nlicense: MIT\n---\n", "1") shouldBe
            "---\nname: x\nmetadata:\n  version: \"1\"\n  a: b\nlicense: MIT\n---\n"
        // a stamped skill stamped again only changes the version
        withVersion(withVersion("---\nname: x\n---\n", "1"), "2") shouldBe withVersion("---\nname: x\n---\n", "2")
    }

    @Test
    fun `skillName reads the name of the front matter only`() {
        skillName("---\nname: \"kirc\"\n---\n") shouldBe "kirc"
        skillName("---\nname: 'other'\n---\n") shouldBe "other"
        skillName("---\ndescription: x\n---\nname: kirc\n").shouldBeNull()
        skillName("name: kirc\n").shouldBeNull()
    }
}
