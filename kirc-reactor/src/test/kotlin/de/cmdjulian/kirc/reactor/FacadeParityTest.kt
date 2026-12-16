package de.cmdjulian.kirc.reactor

import de.cmdjulian.kirc.ApiMethods.ApiMethod
import de.cmdjulian.kirc.ApiMethods.allMethods
import de.cmdjulian.kirc.ApiMethods.declaredMethods
import de.cmdjulian.kirc.ApiMethods.desc
import de.cmdjulian.kirc.ApiMethods.method
import de.cmdjulian.kirc.ApiMethods.publicMethods
import de.cmdjulian.kirc.ApiMethods.signature
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.ImageOperations
import de.cmdjulian.kirc.model.RepositoryRef
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveAtLeastSize
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledInNativeImage
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

/**
 * Every public method of the blocking API has a twin with the same name and parameter types in the Reactor facade,
 * returning a `Mono`, except for the few listed as plain, which do no I/O (getters, the index an archive read when it
 * was opened).
 *
 * Exclusions, documented on the facades: the methods returning a raw `InputStream` (`RegistryClient.blob(repository,
 * digest)`, the `blob(repository, descriptor)` overloads and `blobRange`) and static factories of the client (`builder`, `create`; the facade wraps a built client).
 * The `metadata` overloads of `ImageArchive.ArchiveImage` have their twins in `ReactiveImageArchive.metadata(image,
 * …)`.
 *
 * JVM only: it reads the classes' class files (see [de.cmdjulian.kirc.ApiMethods]), which a native image does not have.
 */
@DisabledInNativeImage
class FacadeParityTest {
    @Test
    fun `RegistryClient and ReactiveRegistryClient`() {
        assertParity(
            RegistryClient::class.java,
            ReactiveRegistryClient::class.java,
            plain = setOf("getMaxParallelTransfers", "images", "close"),
            excluded = setOf(
                "blob(RepositoryRef, Digest)",
                "blob(RepositoryRef, Descriptor)",
                "blob(RepositoryRef, Descriptor, ProgressListener)",
                "blobRange(RepositoryRef, Digest, long)",
                "blobRange(RepositoryRef, Digest, long, Long)",
                "blobRange(RepositoryRef, Descriptor, long, Long)",
            ),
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
    fun `ArchiveImage metadata as ReactiveImageArchive metadata with the image first`() {
        val metadata = publicMethods(ImageArchive.ArchiveImage::class.java, static = false).filter { it.name == "metadata" }
        metadata shouldHaveSize 3
        val missing = metadata.filter { method ->
            allMethods(ReactiveImageArchive::class.java).none { twin ->
                twin.name == "metadata" && twin.returnType == desc(Mono::class.java) &&
                    twin.parameterTypes == listOf(desc(ImageArchive.ArchiveImage::class.java)) + method.parameterTypes
            }
        }
        withClue("ArchiveImage methods without Mono twin") { missing.map(::signature).shouldBeEmpty() }
    }

    @Test
    fun `every facade method returns a Mono, except the plain ones`() {
        val facades = mapOf(
            ReactiveRegistryClient::class.java to setOf("getMaxParallelTransfers", "images", "getBlocking", "tagPages", "catalogPages"),
            ReactiveImageOperations::class.java to setOf("getBlocking"),
            ReactiveImageArchive::class.java to ARCHIVE_PLAIN + "getBlocking",
        )
        for ([facade, plain] in facades) {
            val methods =
                declaredMethods(facade).filter {
                    it.isPublic && !it.isSynthetic && '$' !in it.name && it.name !in setOf("toString", "close")
                }
            withClue(facade.simpleName) { methods.shouldNotBeEmpty() }
            withClue("${facade.simpleName}: blocking methods") {
                methods.filter { it.name !in plain && !reactive(it) }.map(::signature).shouldBeEmpty()
            }
            withClue("${facade.simpleName}: plain methods") {
                methods.filter { it.name in plain && it.returnType == desc(Mono::class.java) }.map(::signature).shouldBeEmpty()
            }
        }
        val tagPages = method(ReactiveRegistryClient::class.java, "tagPages", RepositoryRef::class.java, Int::class.java)
        tagPages.returnType shouldBe desc(Flux::class.java)
    }

    @Test
    fun `the check sees the methods`() {
        publicMethods(RegistryClient::class.java, static = false).map(::signature).shouldContainAll(
            "manifest(ImageReference)",
            "blob(RepositoryRef, Digest, Path)",
        )
        publicMethods(ImageArchive::class.java, static = true).map(::signature).shouldContainAll(
            "open(Path, ArchiveOption[])",
            "open(InputStream, ArchiveOption[])",
        )
        publicMethods(ImageOperations::class.java, static = false) shouldHaveAtLeastSize 20
    }

    /** Static methods (`open`) return a `Mono` too. */
    private fun reactive(method: ApiMethod) = method.returnType == desc(Mono::class.java)

    /**
     * Every public method of [blocking] not [excluded] has a twin with the same parameters in [facade], returning a
     * `Mono` unless its name is in [plain].
     */
    private fun assertParity(
        blocking: Class<*>,
        facade: Class<*>,
        plain: Set<String> = emptySet(),
        excluded: Set<String> = emptySet(),
        static: Boolean = false,
    ) {
        val methods = publicMethods(blocking, static)
        val missing = methods.filter { method ->
            signature(method) !in excluded && allMethods(facade).none { twin ->
                twin.name == method.name && twin.parameterTypes == method.parameterTypes &&
                    (method.name in plain || twin.returnType == desc(Mono::class.java)) &&
                    twin.isStatic == static
            }
        }
        withClue("methods of ${blocking.simpleName} without twin in ${facade.simpleName}") { missing.map(::signature).shouldBeEmpty() }
        withClue("exclusions that are not methods of ${blocking.simpleName}") {
            (excluded - methods.map(::signature).toSet()).shouldBeEmpty()
        }
        withClue("plain names that are not methods of ${blocking.simpleName}") { (plain - methods.map { it.name }.toSet()).shouldBeEmpty() }
    }

    private companion object {
        /** What only looks at the index an archive read when it was opened. */
        val ARCHIVE_PLAIN = setOf("getFormat", "getCompression", "images", "image", "repoTags", "source", "close")
    }
}
