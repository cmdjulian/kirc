package de.cmdjulian.kirc.transport

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.inspectors.forAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpRequest as JdkRequest

/**
 * W72: header names are RFC 9110 tokens, as the JDK client checks them; a name [Headers] accepts is never rejected
 * by the transport when it is sent.
 */
class HeaderNameTest {
    @Test
    fun `names with separators are rejected when the headers are built`() {
        listOf("X-Trace(id)", "X/Meta", "X\"q\"", "a@b", "x;y", "x=y", "x,y", "[x]", "x?", "{x}", "x\\y").forAll { name ->
            shouldThrow<IllegalArgumentException> { Headers.of(name, "v") }.message shouldContain "invalid header name"
            shouldThrow<IllegalArgumentException> { Headers.builder().add(name, "v") }
        }
    }

    @Test
    fun `every token character is a valid name, as for the JDK`() {
        val name = "!#$%&'*+-.^_`|~09azAZ"

        Headers.of(name, "v")[name] shouldBe "v"
        JdkRequest.newBuilder(URI("http://example.com/")).header(name, "v").build().headers().firstValue(name).get() shouldBe "v"
    }
}
