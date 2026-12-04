package de.cmdjulian.kirc.kotlin

import de.cmdjulian.kirc.client.RegistryClient
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledInNativeImage
import java.lang.reflect.Modifier

/**
 * Every public method of [RegistryClient.Builder] has a counterpart in [RegistryClientDsl]: a new builder setting fails
 * this test until the DSL covers it and it is added to [COVERED].
 *
 * JVM only: it inspects the builder with `java.lang.reflect`, which a native image only supports for registered
 * classes (kirc registers none).
 */
@DisabledInNativeImage
class DslCoverageTest {
    @Test
    fun `every builder method has a DSL counterpart`() {
        val methods = RegistryClient.Builder::class.java.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && '$' !in it.name }
            .map { "${it.name}(${it.parameterTypes.joinToString { type -> type.simpleName }})" }
            .toSet()

        withClue("builder methods without DSL counterpart: cover them in RegistryClientDsl and list them here") {
            (methods - COVERED.keys).shouldBeEmpty()
        }
        withClue("covered methods the builder no longer has") { (COVERED.keys - methods).shouldBeEmpty() }
    }

    private companion object {
        /** The builder methods and the DSL that covers each. */
        val COVERED = mapOf(
            "transport(HttpTransport)" to "transport(transport)",
            "credentials(CredentialProvider)" to "credentials { provider(provider) }",
            "credentials(Credentials)" to "credentials { anyRegistry(credentials) }",
            "credentials(String, Credentials)" to "credentials { registry(registry) { … } }",
            "dockerCredentials()" to "credentials { dockerConfig() }",
            "registryHosts(RegistryHosts)" to "hosts { … }, hosts(hosts)",
            "userAgent(String)" to "userAgent = …",
            "maxAttempts(int)" to "maxAttempts = …",
            "connectTimeout(Duration)" to "timeouts { connect = … }",
            "idleTimeout(Duration)" to "timeouts { idle = … }",
            "responseTimeout(Duration)" to "timeouts { response = … }",
            "maxParallelTransfers(int)" to "transfers { maxParallel = … }",
            "chunkSize(Long)" to "transfers { chunkSize = … }",
            "build()" to "RegistryClient { … }",
        )
    }
}
