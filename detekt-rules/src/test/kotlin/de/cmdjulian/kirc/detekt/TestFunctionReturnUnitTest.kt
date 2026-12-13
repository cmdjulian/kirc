package de.cmdjulian.kirc.detekt

import dev.detekt.api.Config
import dev.detekt.test.lint
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import org.junit.jupiter.api.Test

class TestFunctionReturnUnitTest {
    @Test
    fun `flags expression-body test without Unit return type`() {
        val findings = TestFunctionReturnUnit(Config.empty).lint(
            """
            import org.junit.jupiter.api.Test
            class SampleTest {
                @Test
                fun broken() = runBlocking { }
            }
            """.trimIndent(),
        )
        findings shouldHaveSize 1
    }

    @Test
    fun `flags block-body test with non-Unit return type`() {
        val findings = TestFunctionReturnUnit(Config.empty).lint(
            """
            import org.junit.jupiter.api.Test
            class SampleTest {
                @Test
                fun broken(): Int { return 1 }
            }
            """.trimIndent(),
        )
        findings shouldHaveSize 1
    }

    @Test
    fun `allows expression-body test with explicit Unit and block-body test`() {
        val findings = TestFunctionReturnUnit(Config.empty).lint(
            """
            import org.junit.jupiter.api.Test
            class SampleTest {
                @Test
                fun okExpr(): Unit = runBlocking { }

                @Test
                fun okBlock() { }
            }
            """.trimIndent(),
        )
        findings.shouldBeEmpty()
    }
}
