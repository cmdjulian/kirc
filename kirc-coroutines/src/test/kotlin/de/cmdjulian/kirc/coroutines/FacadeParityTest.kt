package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.ApiMethods.publicMethods
import de.cmdjulian.kirc.ApiMethods.signature
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ImageOperations
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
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
        metadata shouldHaveSize 3
        val missing = metadata.filter { method ->
            SuspendingImageArchive::class.java.methods.none { twin ->
                twin.name == "metadata" && twin.parameterTypes.toList() == listOf(ImageArchive.ArchiveImage::class.java) + method.parameterTypes + Continuation::class.java
            }
        }
        withClue("ArchiveImage methods without suspend twin") { missing.map(::signature).shouldBeEmpty() }
    }

    @Test
    fun `every facade method suspends, except the plain ones`() {
        val facades = mapOf(
            SuspendingRegistryClient::class.java to setOf("getMaxParallelTransfers", "images", "getBlocking", "tagPages", "catalogPages"),
            SuspendingImageOperations::class.java to setOf("getBlocking"),
            SuspendingImageArchive::class.java to ARCHIVE_PLAIN + "getBlocking",
            SuspendingImageArchive.Companion::class.java to emptySet(),
        )
        for ([facade, plain] in facades) {
            val methods = facade.declaredMethods.filter { Modifier.isPublic(it.modifiers) && !it.isSynthetic && '$' !in it.name && it.name !in setOf("toString", "close") }
            withClue(facade.simpleName) { methods.shouldNotBeEmpty() }
            withClue("${facade.simpleName}: blocking methods") { methods.filter { it.name !in plain && !suspends(it) }.map(::signature).shouldBeEmpty() }
            withClue("${facade.simpleName}: plain methods") { methods.filter { it.name in plain && suspends(it) }.map(::signature).shouldBeEmpty() }
        }
    }

    @Test
    fun `the check sees the methods`() {
        publicMethods(RegistryClient::class.java, static = false).map(::signature).shouldContainAll("manifest(ImageReference)", "blob(RepositoryRef, Digest, Path)")
        publicMethods(ImageArchive::class.java, static = true).map(::signature).shouldContainAll("open(Path, ArchiveOption[])", "open(InputStream, ArchiveOption[])")
        publicMethods(ImageOperations::class.java, static = false) shouldHaveAtLeastSize 34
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
        withClue("methods of ${blocking.simpleName} without twin in ${facade.simpleName}") { missing.map(::signature).shouldBeEmpty() }
        withClue("exclusions that are not methods of ${blocking.simpleName}") { (excluded - methods.map(::signature).toSet()).shouldBeEmpty() }
        withClue("plain names that are not methods of ${blocking.simpleName}") { (plain - methods.map { it.name }.toSet()).shouldBeEmpty() }
    }

    private companion object {
        /** What only looks at the index an archive read when it was opened. */
        val ARCHIVE_PLAIN = setOf("getFormat", "getCompression", "images", "image", "repoTags", "source", "close")
    }
}
