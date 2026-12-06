package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.UnexpectedStatusException
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import de.cmdjulian.kirc.transport.respond
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * F53: a source read error of an attempt the transport already retried must not be reported instead of the failure of
 * the later attempt that read the source completely.
 */
@Timeout(60)
class StaleSourceFailureTest {
    @Test
    fun `a copy reports the destination failure of the retried attempt, not the stale source error of the first`() {
        FakeRegistry().use { source ->
            FakeRegistry().use { destination ->
                val bytes = Random.nextBytes(64 * 1024)
                val layer = Digest.of(bytes)
                val image =
                    ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(TestLayer(bytes, layer, MediaTypes.OCI_LAYER_TAR)))
                source.put("src", image, "v1")
                val gets = AtomicInteger()
                // the first download of the layer is corrupt (digest mismatch when the read ends), later ones are fine
                source.blobGet = { _, digest, exchange ->
                    if (digest == layer && gets.incrementAndGet() == 1) {
                        val corrupt = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
                        exchange.respond(200, corrupt)
                        true
                    } else {
                        false
                    }
                }
                // the destination answers every completing PUT of the layer with 503
                val puts = AtomicInteger()
                destination.upload = { _, exchange ->
                    if (exchange.requestMethod == "PUT" && exchange.requestURI.rawQuery.orEmpty().contains(layer.hex)) {
                        puts.incrementAndGet()
                        try {
                            exchange.requestBody.readAllBytes()
                        } catch (_: IOException) {
                            // the first attempt aborts its body
                        }
                        exchange.respond(503, "unavailable")
                        true
                    } else {
                        false
                    }
                }

                val failure = source.client(destination) { maxAttempts(2) }.use {
                    shouldThrowAny { it.images().copy(source.reference("src:v1"), destination.reference("dst:v1")) }
                }

                withClue("the source was read again by the retried PUT") { gets.get() shouldBeGreaterThanOrEqual 2 }
                withClue("the retried PUT reached the destination") { puts.get() shouldBeGreaterThanOrEqual 1 }
                withClue("reported: $failure") {
                    (failure is DigestMismatchException) shouldBe false
                    failure.shouldBeInstanceOf<UnexpectedStatusException>()
                }
            }
        }
    }
}
