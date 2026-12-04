package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.ApiMethods.publicMethods
import de.cmdjulian.kirc.ApiMethods.signature
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ImageOperations
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledInNativeImage
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import kotlin.coroutines.Continuation

/**
 * Every public method of the blocking API has a twin with the same name and parameter types in the coroutine facade:
 * a `suspend` function (on the JVM: a trailing `Continuation` parameter), except for the few listed as plain, which
 * do no I/O (getters, the index an archive read when it was opened).
 *
 * Exclusions, documented on the facades: the methods returning a raw `InputStream` (`RegistryClient.blob(repository,
 * digest)` and `blobRange`) and static factories of the client (`builder`, `create`; the facade wraps a built client).
 * The `metadata` overloads of `ImageArchive.ArchiveImage` have their twins in `SuspendingImageArchive.metadata(image,
 * …)`.
 *
 * JVM only: it inspects the classes with `java.lang.reflect`, which a native image only supports for registered
 * classes (kirc registers none).
 */
@DisabledInNativeImage
class FacadeParityTest {
    @Test
    fun `RegistryClient and SuspendingRegistryClient`() {
        assertParity(
            RegistryClient::class.java,
            SuspendingRegistryClient::class.java,
            plain = setOf("getMaxParallelTransfers", "images", "close"),
            excluded = setOf("blob(RepositoryRef, Digest)", "blobRange(RepositoryRef, Digest, long)", "blobRange(RepositoryRef, Digest, long, Long)"),
        )
    }

    @Test
    fun `ImageOperations and SuspendingImageOperations`() {
        assertParity(ImageOperations::class.java, SuspendingImageOperations::class.java)
    }

    @Test
    fun `ImageArchive and SuspendingImageArchive, open in its companion`() {
        assertParity(ImageArchive::class.java, SuspendingImageArchive::class.java, plain = ARCHIVE_PLAIN)
        assertParity(ImageArchive::class.java, SuspendingImageArchive.Companion::class.java, static = true)
    }

    @Test
    fun `ArchiveImage metadata as SuspendingImageArchive metadata(image, …)`() {
        val metadata = publicMethods(ImageArchive.ArchiveImage::class.java, static = false).filter { it.name == "metadata" }
        assertThat(metadata).hasSize(3)
        val missing = metadata.filter { method ->
            SuspendingImageArchive::class.java.methods.none { twin ->
                twin.name == "metadata" && twin.parameterTypes.toList() == listOf(ImageArchive.ArchiveImage::class.java) + method.parameterTypes + Continuation::class.java
            }
        }
        assertThat(missing.map(::signature)).describedAs("ArchiveImage methods without suspend twin").isEmpty()
    }

    @Test
    fun `every facade method suspends, except the plain ones`() {
        val facades = mapOf(
            SuspendingRegistryClient::class.java to setOf("getMaxParallelTransfers", "images", "getBlocking", "tagPages", "catalogPages"),
            SuspendingImageOperations::class.java to setOf("getBlocking"),
            SuspendingImageArchive::class.java to ARCHIVE_PLAIN + "getBlocking",
            SuspendingImageArchive.Companion::class.java to emptySet(),
        )
        for ((facade, plain) in facades) {
            val methods = facade.declaredMethods.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && '$' !in it.name && it.name !in setOf("toString", "close") }
            assertThat(methods).describedAs(facade.simpleName).isNotEmpty()
            assertThat(methods.filter { it.name !in plain && !suspends(it) }.map(::signature)).describedAs("${facade.simpleName}: blocking methods").isEmpty()
            assertThat(methods.filter { it.name in plain && suspends(it) }.map(::signature)).describedAs("${facade.simpleName}: plain methods").isEmpty()
        }
    }

    @Test
    fun `the check sees the methods`() {
        assertThat(publicMethods(RegistryClient::class.java, static = false).map(::signature)).contains("manifest(ImageReference)", "blob(RepositoryRef, Digest, Path)")
        assertThat(publicMethods(ImageArchive::class.java, static = true).map(::signature)).contains("open(Path)", "open(InputStream, ArchiveOptions)")
        assertThat(publicMethods(ImageOperations::class.java, static = false)).hasSizeGreaterThan(40)
    }

    private fun suspends(method: Method) = method.parameterTypes.lastOrNull() == Continuation::class.java

    /**
     * Every public method of [blocking] not [excluded] has a twin in [facade]: plain with the same parameters if its
     * name is in [plain], otherwise `suspend`.
     */
    private fun assertParity(blocking: Class<*>, facade: Class<*>, plain: Set<String> = emptySet(), excluded: Set<String> = emptySet(), static: Boolean = false) {
        val methods = publicMethods(blocking, static)
        val missing = methods.filter { method ->
            val parameters = method.parameterTypes.toList()
            val expected = if (method.name in plain) parameters else parameters + Continuation::class.java
            signature(method) !in excluded && facade.methods.none { it.name == method.name && it.parameterTypes.toList() == expected }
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
