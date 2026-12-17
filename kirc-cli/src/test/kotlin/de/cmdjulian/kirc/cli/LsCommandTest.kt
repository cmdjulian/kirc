package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets

class LsCommandTest {
    @Test
    fun `ls rejects a negative --limit and a --parallelism below 1 as usage errors`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            registry.seedImage("app", "v1", Platform("linux", "amd64"))
            for (target in listOf("${registry.authority}/app", registry.authority)) {
                shouldThrow<UsageError> {
                    captureStdout { LsCommand().parse(listOf("--insecure", "--limit", "-1", target)) }
                }.message shouldContain "--limit"
                shouldThrow<UsageError> {
                    captureStdout { LsCommand().parse(listOf("--insecure", "-j", "0", target)) }
                }.message shouldContain "--parallelism"
            }
        }
    }

    @Test
    fun `ls names the platforms of an index with their variants`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            // the current platform resolves the size and layers of the tag
            val platforms = listOf(Platform.current(), Platform("linux", "arm", "v6"), Platform("linux", "arm", "v7"))
            registry.seedIndex("app", "v1", platforms.distinct())

            val out = captureStdout { LsCommand().parse(listOf("--insecure", "${registry.authority}/app")) }

            out shouldContain "linux/arm/v6,"
            out shouldContain "linux/arm/v7"
        }
    }

    @Test
    fun `ls tells Windows entries apart by their os version`(): Unit = runBlocking {
        MockRegistry().use { registry ->
            val platforms = listOf(
                Platform.current(),
                Platform("windows", "amd64", osVersion = "10.0.17763.6893"),
                Platform("windows", "amd64", osVersion = "10.0.20348.3207"),
            )
            registry.seedIndex("win", "v1", platforms.distinct())

            val out = captureStdout { LsCommand().parse(listOf("--insecure", "${registry.authority}/win")) }

            // the table may wrap the cell: compare without line breaks and padding
            val cell = out.replace(Regex("[\\s│|]+"), " ")
            cell shouldContain "(10.0.17763.6893)"
            cell shouldContain "(10.0.20348.3207)"
        }
    }

    private suspend fun captureStdout(block: suspend () -> Unit): String {
        val buf = ByteArrayOutputStream()
        val prev = System.out
        try {
            System.setOut(PrintStream(buf, true, StandardCharsets.UTF_8))
            block()
        } finally {
            System.setOut(prev)
        }
        return buf.toString(StandardCharsets.UTF_8).trim()
    }
}
