package de.cmdjulian.kirc.cli.service

import com.github.ajalt.clikt.core.UsageError
import de.cmdjulian.kirc.cli.MiniRegistry
import de.cmdjulian.kirc.cli.parseCommandLine
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout

@Timeout(60)
class MutateEditTest {
    private val withHistory =
        """{"architecture":"amd64","os":"linux","config":{"Labels":{"a":"1"}},""" +
            """"rootfs":{"type":"layers","diff_ids":["sha256:${"1".repeat(64)}"]},""" +
            """"history":[{"created_by":"ADD rootfs"},{"created_by":"LABEL a=1","empty_layer":true}]}"""

    private fun history(config: ByteArray) =
        Json.parseToJsonElement(config.decodeToString()).jsonObject.getValue("history").jsonArray.map { it.jsonObject }

    @Test
    fun `a config change and an appended layer are recorded in an aligned history`() {
        val labelled = ConfigEdit(labels = mapOf("a" to "1", "b" to "2"), history = listOf(HistoryEntry("kirc mutate --label b", true)))
            .apply(withHistory)
        val entries = history(labelled)
        entries.size shouldBe 3
        entries.last().getValue("created_by").jsonPrimitive.content shouldBe "kirc mutate --label b"
        entries.last().getValue("empty_layer").jsonPrimitive.content shouldBe "true"

        val appended = ConfigEdit(
            diffIds = listOf(Digest.of("1".encodeToByteArray()), Digest.of("2".encodeToByteArray())),
            history = listOf(HistoryEntry("kirc mutate --append layer.tar", false)),
        ).apply(withHistory)
        history(appended).last().getValue("created_by").jsonPrimitive.content shouldBe "kirc mutate --append layer.tar"
        history(appended).last().containsKey("empty_layer").shouldBeFalse()

        // a history that does not pair with the layers stays as it is
        val misaligned = ConfigEdit(
            diffIds = List(3) { Digest.of("$it".encodeToByteArray()) },
            history = listOf(HistoryEntry("kirc mutate --append layer.tar", false)),
        ).apply(withHistory)
        history(misaligned).size shouldBe 2
        // and an image without history gets none
        ConfigEdit(labels = mapOf("b" to "2"), history = listOf(HistoryEntry("x", true)))
            .apply("""{"config":{}}""").decodeToString() shouldNotContain "history"
    }

    @Test
    fun `an edit that sets what is there changes nothing and adds no empty fields`() {
        ConfigEdit(labels = mapOf("a" to "1"), history = listOf(HistoryEntry("x", true))).changesNothing(withHistory).shouldBeTrue()
        ConfigEdit(labels = mapOf("a" to "2")).changesNothing(withHistory).shouldBeFalse()
        // removing an env var that is not there
        ConfigEdit(env = emptyList()).changesNothing(withHistory).shouldBeTrue()
        ConfigEdit(env = emptyList()).apply(withHistory).decodeToString() shouldNotContain "Env"
    }

    @Test
    fun `--cmd and --entrypoint take a JSON array or comma separated words`() {
        parseCommandLine("""["sh", "-c", "echo a,b"]""", "--cmd") shouldContainExactly listOf("sh", "-c", "echo a,b")
        parseCommandLine("/bin/app,--flag", "--cmd") shouldContainExactly listOf("/bin/app", "--flag")
        parseCommandLine("[]", "--cmd") shouldBe emptyList()
        shouldThrow<UsageError> { parseCommandLine("""["sh", 1]""", "--entrypoint") }.message shouldContain "--entrypoint"
        shouldThrow<UsageError> { parseCommandLine("[sh", "--cmd") }
    }

    @Test
    fun `a mutation that changes nothing is refused, one that changes no setting keeps the digest`(): Unit = runBlocking {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "1", Platform("linux", "amd64"))
            val image = "${registry.authority}/app:1"
            val before = Digest.of(registry.manifest("app", "1")!!.second).toString()
            val operation = MutateOperation()

            shouldThrow<InvalidRequestException> {
                operation.mutate(MutateRequest(image, tag = "${registry.authority}/app:2", insecure = true))
            }.message shouldContain "to add a tag use kirc tag (MCP: tag)"

            val dry = operation.mutate(MutateRequest(image, labels = listOf("x=1"), insecure = true, dryRun = true))
            dry.output.sourceDigest shouldBe before

            val removal = operation.mutate(MutateRequest(image, removeEnv = listOf("NOPE"), insecure = true))
            removal.output.unchanged shouldBe true
            removal.output.digest shouldBe before
            removal.summary shouldContain "unchanged"

            val changed = operation.mutate(MutateRequest(image, labels = listOf("x=1"), insecure = true))
            changed.output.digest shouldNotBe before
            val again = operation.mutate(MutateRequest(image, labels = listOf("x=1"), insecure = true))
            again.output.unchanged shouldBe true
            again.output.digest shouldBe changed.output.digest
            registry.manifest("app", "1").shouldNotBeNull()
        }
    }
}
