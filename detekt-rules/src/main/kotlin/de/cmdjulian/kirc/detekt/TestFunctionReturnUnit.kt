package de.cmdjulian.kirc.detekt

import dev.detekt.api.Config
import dev.detekt.api.Entity
import dev.detekt.api.Finding
import dev.detekt.api.Rule
import org.jetbrains.kotlin.psi.KtNamedFunction

/**
 * Ensures JUnit test functions (`@Test`, `@ParameterizedTest`, `@RepeatedTest`) return `Unit`.
 *
 * JUnit 6 silently skips test methods whose return type is not `Unit` (for example `@Test fun foo() = runBlocking { ... }`
 * without an explicit `: Unit`).
 */
class TestFunctionReturnUnit(config: Config) :
    Rule(
        config,
        "JUnit test functions must return Unit so JUnit 6 does not silently skip them.",
    ) {
    override fun visitNamedFunction(function: KtNamedFunction) {
        super.visitNamedFunction(function)
        val isJunitTest = function.annotationEntries.any { it.shortName?.asString() in TEST_ANNOTATIONS }
        if (!isJunitTest || !function.hasBody()) return

        val returnType = function.typeReference?.text
        val invalidExpressionBody = !function.hasBlockBody() && returnType != "Unit"
        val invalidBlockBody = function.hasBlockBody() && returnType != null && returnType != "Unit"
        if (invalidExpressionBody || invalidBlockBody) {
            report(
                Finding(
                    Entity.atName(function),
                    "Test function '${function.name}' must return Unit (use ': Unit = ...' or a block body).",
                ),
            )
        }
    }

    private companion object {
        val TEST_ANNOTATIONS = setOf("Test", "ParameterizedTest", "RepeatedTest")
    }
}
