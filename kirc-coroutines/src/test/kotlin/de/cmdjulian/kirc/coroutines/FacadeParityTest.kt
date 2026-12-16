package de.cmdjulian.kirc.coroutines

import de.cmdjulian.kirc.ApiMethods.ApiMethod
import de.cmdjulian.kirc.ApiMethods.allMethods
import de.cmdjulian.kirc.ApiMethods.declaredMethods
import de.cmdjulian.kirc.ApiMethods.desc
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
import kotlin.coroutines.Continuation

/**
 * Every public method of the blocking API has a twin with the same name and parameter types in the coroutine facade:
 * a `suspend` function (on the JVM: a trailing `Continuation` parameter), except for the few listed as plain, which
 * do no I/O (getters, the index an archive read when it was opened). The transfers of [ImageOperations] and
 * `ImageArchive.open` take their options as named arguments in the facade instead of varargs: their twins start with
 * the same parameters, followed by the options.
 *
 * Exclusions, documented on the facades: the methods returning a raw `InputStream` (`RegistryClient.blob(repository,
 * digest)`, the `blob(repository, descriptor)` overloads and `blobRange`) and static factories of the client (`builder`, `create`; the facade wraps a built client).
 * The `metadata` overloads of `ImageArchive.ArchiveImage` have their twins in `SuspendingImageArchive.metadata(image,
 * …)`.
 *
 * JVM only: it reads the classes' class files (see [de.cmdjulian.kirc.ApiMethods]), which a native image does not have.
 */
@DisabledInNativeImage
class FacadeParityTest {
    @Test
    fun `RegistryClient and SuspendingRegistryClient`() {
        assertParity(
            RegistryClient::class.java,
            SuspendingRegistryClient::class.java,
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
    fun `ImageOperations and SuspendingImageOperations`() {
        assertParity(ImageOperations::class.java, SuspendingImageOperations::class.java, namedOptions = true)
    }

    @Test
    fun `ImageArchive and SuspendingImageArchive, open in its companion`() {
        assertParity(ImageArchive::class.java, SuspendingImageArchive::class.java, plain = ARCHIVE_PLAIN)
        assertParity(ImageArchive::class.java, SuspendingImageArchive.Companion::class.java, static = true, namedOptions = true)
    }

    @Test
    fun `ArchiveImage metadata as SuspendingImageArchive metadata with the image first`() {
        val metadata = publicMethods(ImageArchive.ArchiveImage::class.java, static = false).filter { it.name == "metadata" }
        metadata shouldHaveSize 3
        val missing = metadata.filter { method ->
            allMethods(SuspendingImageArchive::class.java).none { twin ->
                twin.name == "metadata" &&
                    twin.parameterTypes ==
                    listOf(desc(ImageArchive.ArchiveImage::class.java)) + method.parameterTypes + desc(Continuation::class.java)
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
            val methods =
                declaredMethods(facade).filter {
                    it.isPublic && !it.isSynthetic && '$' !in it.name && it.name !in setOf("toString", "close")
                }
            withClue(facade.simpleName) { methods.shouldNotBeEmpty() }
            withClue("${facade.simpleName}: blocking methods") {
                methods.filter { it.name !in plain && !suspends(it) }.map(::signature).shouldBeEmpty()
            }
            withClue("${facade.simpleName}: plain methods") {
                methods.filter { it.name in plain && suspends(it) }.map(::signature).shouldBeEmpty()
            }
        }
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

    private fun suspends(method: ApiMethod) = method.parameterTypes.lastOrNull() == desc(Continuation::class.java)

    /**
     * Every public method of [blocking] not [excluded] has a twin in [facade]: plain with the same parameters if its
     * name is in [plain], otherwise `suspend`. With [namedOptions], the trailing vararg options of a blocking method
     * are named parameters with defaults in its twin: the twin starts with the other parameters and may add more.
     */
    private fun assertParity(
        blocking: Class<*>,
        facade: Class<*>,
        plain: Set<String> = emptySet(),
        excluded: Set<String> = emptySet(),
        static: Boolean = false,
        namedOptions: Boolean = false,
    ) {
        val methods = publicMethods(blocking, static)
        val missing = methods.filter { method ->
            val parameters = method.parameterTypes
            val twins = allMethods(facade).filter { it.name == method.name }.map { it.parameterTypes }
            val found = if (namedOptions && method.isVarArgs) {
                val leading = parameters.dropLast(1)
                twins.any { it.size >= leading.size + 1 && it.take(leading.size) == leading && it.last() == desc(Continuation::class.java) }
            } else {
                twins.any { it == if (method.name in plain) parameters else parameters + desc(Continuation::class.java) }
            }
            signature(method) !in excluded && !found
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
