package de.cmdjulian.kirc.testing

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldHaveLength
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test

class BcryptTest {
    @Test
    fun `blowfish tables are the digits of pi`() {
        val words = Bcrypt.PI_WORDS
        words shouldHaveSize 18 + 1024
        words[0] shouldBe 0x243f6a88
        words[17] shouldBe 0x8979fb1b.toInt()
        // first and last entry of the S-boxes
        words[18] shouldBe 0xd1310ba6.toInt()
        words.last() shouldBe 0x3ac372e6
    }

    @Test
    fun `verifies htpasswd entries written by htpasswd -B`() {
        // integration/htpasswd of kirc's own integration tests
        Bcrypt.verify("kirc-secret", "\$2y\$05\$96aVxgtZZAHg2QEdP4mwg.lwaZ/LMo5WnrC1LbcbxKFeBSSrkK9FO").shouldBeTrue()
        Bcrypt.verify("reader-secret", "\$2y\$05\$v38qXc6sO//Yc/r/odnEZOJh/BpAPmWz3xZXlzJN8RvHp.U0KlPB2").shouldBeTrue()
        Bcrypt.verify("kirc-secreT", "\$2y\$05\$96aVxgtZZAHg2QEdP4mwg.lwaZ/LMo5WnrC1LbcbxKFeBSSrkK9FO").shouldBeFalse()
    }

    @Test
    fun `hashes verify and differ by salt`() {
        val first = Bcrypt.hash("p@ssw0rd ü")
        val second = Bcrypt.hash("p@ssw0rd ü")
        first.shouldStartWith("\$2y\$05\$").shouldHaveLength(60) shouldNotBe second
        Bcrypt.verify("p@ssw0rd ü", first).shouldBeTrue()
        Bcrypt.verify("p@ssw0rd u", first).shouldBeFalse()
        Bcrypt.verify("anything", "not a hash").shouldBeFalse()
    }
}
