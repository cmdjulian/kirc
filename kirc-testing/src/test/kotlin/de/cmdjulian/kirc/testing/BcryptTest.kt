package de.cmdjulian.kirc.testing

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class BcryptTest {
    @Test
    fun `blowfish tables are the digits of pi`() {
        val words = Bcrypt.PI_WORDS
        assertThat(words).hasSize(18 + 1024)
        assertThat(words[0]).isEqualTo(0x243f6a88)
        assertThat(words[17]).isEqualTo(0x8979fb1b.toInt())
        // first and last entry of the S-boxes
        assertThat(words[18]).isEqualTo(0xd1310ba6.toInt())
        assertThat(words.last()).isEqualTo(0x3ac372e6)
    }

    @Test
    fun `verifies htpasswd entries written by htpasswd -B`() {
        // integration/htpasswd of kirc's own integration tests
        assertThat(Bcrypt.verify("kirc-secret", "\$2y\$05\$96aVxgtZZAHg2QEdP4mwg.lwaZ/LMo5WnrC1LbcbxKFeBSSrkK9FO")).isTrue()
        assertThat(Bcrypt.verify("reader-secret", "\$2y\$05\$v38qXc6sO//Yc/r/odnEZOJh/BpAPmWz3xZXlzJN8RvHp.U0KlPB2")).isTrue()
        assertThat(Bcrypt.verify("kirc-secreT", "\$2y\$05\$96aVxgtZZAHg2QEdP4mwg.lwaZ/LMo5WnrC1LbcbxKFeBSSrkK9FO")).isFalse()
    }

    @Test
    fun `hashes verify and differ by salt`() {
        val first = Bcrypt.hash("p@ssw0rd ü")
        val second = Bcrypt.hash("p@ssw0rd ü")
        assertThat(first).startsWith("\$2y\$05\$").hasSize(60).isNotEqualTo(second)
        assertThat(Bcrypt.verify("p@ssw0rd ü", first)).isTrue()
        assertThat(Bcrypt.verify("p@ssw0rd u", first)).isFalse()
        assertThat(Bcrypt.verify("anything", "not a hash")).isFalse()
    }
}
