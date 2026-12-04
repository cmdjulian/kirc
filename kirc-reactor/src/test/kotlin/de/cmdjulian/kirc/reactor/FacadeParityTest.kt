package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.ApiMethods.publicMethods
import de.cmdjulian.kirc.ApiMethods.signature
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ImageOperations
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledInNativeImage
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Every public method of the blocking API has a twin with the same name and parameter types in the Reactor facade,
 * returning a `Mono`, except for the few listed as plain, which do no I/O (getters, the index an archive read when it
 * was opened).
 *
 * Exclusions, documented on the facades: the methods returning a raw `InputStream` (`RegistryClient.blob(repository,
 * digest)` and `blobRange`) and static factories of the client (`builder`, `create`; the facade wraps a built client).
 * The `metadata` overloads of `ImageArchive.ArchiveImage` have their twins in `ReactiveImageArchive.metadata(image,
 * …)`.
 *
 * JVM only: it inspects the classes with `java.lang.reflect`, which a native image only supports for registered
 * classes (kirc registers none).
 */
@DisabledInNativeImage
class FacadeParityTest {
    @Test
    fun `RegistryClient and ReactiveRegistryClient`() {
        assertParity(
            RegistryClient::class.java,
            ReactiveRegistryClient::class.java,
            plain = setOf("getMaxParallelTransfers", "images", "close"),
            excluded = setOf("blob(RepositoryRef, Digest)", "blobRange(RepositoryRef, Digest, long)", "blobRange(RepositoryRef, Digest, long, Long)"),
        )
    }

    @Test
    fun `ImageOperations and ReactiveImageOperations`() {
        assertParity(ImageOperations::class.java, ReactiveImageOperations::class.java)
    }

    @Test
    fun `ImageArchive and ReactiveImageArchive, open static`() {
        assertParity(ImageArchive::class.java, ReactiveImageArchive::class.java, plain = ARCHIVE_PLAIN)
        assertParity(ImageArchive::class.java, ReactiveImageArchive::class.java, static = true)
    }

    @Test
    fun `ArchiveImage metadata as ReactiveImageArchive metadata(image, …)`() {
        val metadata = publicMethods(ImageArchive.ArchiveImage::class.java, static = false).filter { it.name == "metadata" }
        assertThat(metadata).hasSize(3)
        val missing = metadata.filter { method ->
            ReactiveImageArchive::class.java.methods.none { twin ->
                twin.name == "metadata" && twin.returnType == Mono::class.java &&
                    twin.parameterTypes.toList() == listOf(ImageArchive.ArchiveImage::class.java) + method.parameterTypes
            }
        }
        assertThat(missing.map(::signature)).describedAs("ArchiveImage methods without Mono twin").isEmpty()
    }

    @Test
    fun `every facade method returns a Mono, except the plain ones`() {
        val facades = mapOf(
            ReactiveRegistryClient::class.java to setOf("getMaxParallelTransfers", "images", "getBlocking", "tagPages", "catalogPages"),
            ReactiveImageOperations::class.java to setOf("getBlocking"),
            ReactiveImageArchive::class.java to ARCHIVE_PLAIN + "getBlocking",
        )
        for ((facade, plain) in facades) {
            val methods = facade.declaredMethods.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && '$' !in it.name && it.name !in setOf("toString", "close") }
            assertThat(methods).describedAs(facade.simpleName).isNotEmpty()
            assertThat(methods.filter { it.name !in plain && !reactive(it) }.map(::signature)).describedAs("${facade.simpleName}: blocking methods").isEmpty()
            assertThat(methods.filter { it.name in plain && it.returnType == Mono::class.java }.map(::signature)).describedAs("${facade.simpleName}: plain methods").isEmpty()
        }
        assertThat(ReactiveRegistryClient::class.java.getMethod("tagPages", de.cmdjulian.kirc.model.RepositoryRef::class.java, Int::class.java).returnType).isEqualTo(Flux::class.java)
    }

    @Test
    fun `the check sees the methods`() {
        assertThat(publicMethods(RegistryClient::class.java, static = false).map(::signature)).contains("manifest(ImageReference)", "blob(RepositoryRef, Digest, Path)")
        assertThat(publicMethods(ImageArchive::class.java, static = true).map(::signature)).contains("open(Path)", "open(InputStream, ArchiveOptions)")
        assertThat(publicMethods(ImageOperations::class.java, static = false)).hasSizeGreaterThan(40)
    }

    /** Static methods (`open`) return a `Mono` too. */
    private fun reactive(method: Method) = method.returnType == Mono::class.java

    /**
     * Every public method of [blocking] not [excluded] has a twin with the same parameters in [facade], returning a
     * `Mono` unless its name is in [plain].
     */
    private fun assertParity(blocking: Class<*>, facade: Class<*>, plain: Set<String> = emptySet(), excluded: Set<String> = emptySet(), static: Boolean = false) {
        val methods = publicMethods(blocking, static)
        val missing = methods.filter { method ->
            signature(method) !in excluded && facade.methods.none { twin ->
                twin.name == method.name && twin.parameterTypes.toList() == method.parameterTypes.toList() &&
                    (method.name in plain || twin.returnType == Mono::class.java) &&
                    Modifier.isStatic(twin.modifiers) == static
            }
        }
        assertThat(missing.map(::signature)).describedAs("methods of ${blocking.simpleName} without twin in ${facade.simpleName}").isEmpty()
        assertThat(excluded - methods.map(::signature).toSet()).describedAs("exclusions that are not methods of ${blocking.simpleName}").isEmpty()
        assertThat(plain - methods.map { it.name }.toSet()).describedAs("plain names that are not methods of ${blocking.simpleName}").isEmpty()
    }

    private companion object {
        /** What only looks at the index an archive read when it was opened. */
        val ARCHIVE_PLAIN = setOf("getFormat", "getCompression", "images", "image", "repoTags", "source", "close")
    }
}
