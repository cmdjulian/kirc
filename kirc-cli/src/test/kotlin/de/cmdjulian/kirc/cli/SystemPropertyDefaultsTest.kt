package de.cmdjulian.kirc.cli

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.Properties

class SystemPropertyDefaultsTest {
    @Test
    fun `the HttpClient buffer is 64 KiB, the quiet simple logger is the default`() {
        val properties = Properties()
        applySystemPropertyDefaults(properties)

        properties.getProperty("jdk.httpclient.bufsize") shouldBe "65536"
        properties.getProperty("org.slf4j.simpleLogger.defaultLogLevel") shouldBe "warn"
        properties.getProperty("org.slf4j.simpleLogger.showThreadName") shouldBe "false"
    }

    @Test
    fun `a property the user set is kept`() {
        val properties = Properties()
        properties.setProperty("jdk.httpclient.bufsize", "16384")
        properties.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "debug")
        applySystemPropertyDefaults(properties)

        properties.getProperty("jdk.httpclient.bufsize") shouldBe "16384"
        properties.getProperty("org.slf4j.simpleLogger.defaultLogLevel") shouldBe "debug"
    }
}
