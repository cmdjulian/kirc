package de.cmdjulian.kirc.model

import de.cmdjulian.kirc.InvalidReferenceException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.Arguments.arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * Ports the test tables of `github.com/distribution/reference` v0.6.0 (normalize_test.go, reference_test.go) to the
 * normalized [ImageReference], which behaves like `ParseNormalizedNamed`.
 */
class ImageReferenceTest {
    @Nested
    inner class ValidateReferenceName {
        @ParameterizedTest
        @ValueSource(
            strings = [
                "docker/docker",
                "library/debian",
                "debian",
                "localhost/library/debian",
                "localhost/debian",
                "LOCALDOMAIN/library/debian",
                "LOCALDOMAIN/debian",
                "docker.io/docker/docker",
                "docker.io/library/debian",
                "docker.io/debian",
                "index.docker.io/docker/docker",
                "index.docker.io/library/debian",
                "index.docker.io/debian",
                "127.0.0.1:5000/docker/docker",
                "127.0.0.1:5000/library/debian",
                "127.0.0.1:5000/debian",
                "192.168.0.1",
                "192.168.0.1:80",
                "192.168.0.1:8/debian",
                "192.168.0.2:25000/debian",
                "thisisthesongthatneverendsitgoesonandonandonthisisthesongthatnev",
                "[fc00::1]:5000/docker",
                "[fc00::1]:5000/docker/docker",
                "[fc00:1:2:3:4:5:6:7]:5000/library/debian",
                "docker.io/1a3f5e7d9c1b3a5f7e9d1c3b5a7f9e1d3c5b7a9f1e3d5d7c9b1a3f5e7d9c1b3a",
                "Docker/docker",
                "DOCKER/docker",
            ],
        )
        fun `valid names`(name: String) {
            assertThat(ImageReference.isValid(name)).isTrue()
            assertThat(ImageReference.parse(name).toString()).isNotEmpty()
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "https://github.com/docker/docker",
                "docker/Docker",
                "-docker",
                "-docker/docker",
                "-docker.io/docker/docker",
                "docker///docker",
                "docker.io/docker/Docker",
                "docker.io/docker///docker",
                "[fc00::1]",
                "[fc00::1]:5000",
                "fc00::1:5000/debian",
                "[fe80::1%eth0]:5000/debian",
                "[2001:db8:3:4::192.0.2.33]:5000/debian",
                "1a3f5e7d9c1b3a5f7e9d1c3b5a7f9e1d3c5b7a9f1e3d5d7c9b1a3f5e7d9c1b3a",
            ],
        )
        fun `invalid names`(name: String) {
            assertThat(ImageReference.isValid(name)).isFalse()
            assertThat(ImageReference.parseOrNull(name)).isNull()
            assertThatThrownBy { ImageReference.parse(name) }
                .isInstanceOf(InvalidReferenceException::class.java)
                .hasMessageContaining(name)
        }
    }

    @Nested
    inner class ValidateRemoteName {
        @ParameterizedTest
        @ValueSource(
            strings = [
                "docker/docker",
                "thisisthesongthatneverendsitgoesonandonandonthisisthesongthatnev",
                "docker-rules/docker",
                "docker---rules/docker",
                "doc/docker",
                "d/docker",
                "jess/t",
                "dock__er/docker",
            ],
        )
        fun `valid repository names`(name: String) {
            assertThat(ImageReference.isValid(name)).isTrue()
        }

        @ParameterizedTest
        @ValueSource(
            strings = [
                "docker/Docker",
                "docker///docker",
                "1a3f5e7d9c1b3a5f7e9d1c3b5a7f9e1d3c5b7a9f1e3d5d7c9b1a3f5e7d9c1b3a",
                "-docker/docker",
                "docker-/docker",
                "-docker-/docker",
                "____/____",
                "_docker/_docker",
                "dock..er/docker",
                "dock_.er/docker",
                "dock-.er/docker",
                "docker/",
                "this_is_not_a_valid_namespace_because_its_lenth_is_greater_than_255_this_is_not_a_valid_namespace_" +
                    "because_its_lenth_is_greater_than_255_this_is_not_a_valid_namespace_because_its_lenth_is_greater_" +
                    "than_255_this_is_not_a_valid_namespace_because_its_lenth_is_greater_than_255/docker",
            ],
        )
        fun `invalid repository names`(name: String) {
            assertThat(ImageReference.isValid(name)).isFalse()
        }
    }

    @Nested
    inner class ParseRepositoryInfo {
        @ParameterizedTest(name = "{0}")
        @MethodSource("de.cmdjulian.kirc.model.ImageReferenceTest#repositoryInfo")
        fun `familiar name, full name, domain and remote name`(
            input: String,
            remoteName: String,
            familiarName: String,
            fullName: String,
            domain: String,
        ) {
            val reference = ImageReference.parse(input)

            assertThat(reference.familiarName).isEqualTo(familiarName)
            assertThat(reference.name).isEqualTo(fullName)
            assertThat(reference.registry.value).isEqualTo(domain)
            assertThat(reference.repository.path).isEqualTo(remoteName)
        }
    }

    @Test
    fun `parse reference with tag and digest`() {
        val short = "busybox:latest@sha256:86e0e091d0da6bde2456dbb48306f3956bbeb2eae1b5b9a43045843f69fe4aaa"

        val reference = ImageReference.parse(short)

        assertThat(reference.toString()).isEqualTo("docker.io/library/$short")
        assertThat(reference.tag).isEqualTo(Tag("latest"))
        assertThat(reference.digest)
            .isEqualTo(Digest.parse("sha256:86e0e091d0da6bde2456dbb48306f3956bbeb2eae1b5b9a43045843f69fe4aaa"))
        assertThat(reference.familiarString).isEqualTo(short)
        assertThat(reference.manifestReference)
            .isEqualTo("sha256:86e0e091d0da6bde2456dbb48306f3956bbeb2eae1b5b9a43045843f69fe4aaa")
    }

    @Test
    fun `invalid reference components`() {
        assertThat(ImageReference.isValid("-foo")).isFalse()
        val reference = ImageReference.parse("busybox")
        assertThatThrownBy { reference.withTag("-foo") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { reference.withDigest("foo") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("anyReferences")
    fun `parse any reference`(input: String, equivalent: String) {
        val reference = ImageReference.parse(input)

        assertThat(reference.toString()).isEqualTo(equivalent)
        assertThat(reference).isEqualTo(ImageReference.parse(equivalent))
    }

    @Test
    fun `bare 64 hex identifiers are not repository names`() {
        assertThatThrownBy {
            ImageReference.parse("dbcc1c35ac38df41fd2f5e4130b32ffdb93ebae8b3dbe638c23575912276fc9c")
        }.isInstanceOf(InvalidReferenceException::class.java).hasMessageContaining("64-byte hexadecimal")
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("splitHostnames")
    fun `normalized split hostname`(input: String, domain: String, path: String) {
        val reference = ImageReference.parse(input)

        assertThat(reference.registry.value).isEqualTo(domain)
        assertThat(reference.path).isEqualTo(path)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("dockerRefs")
    fun `parse docker ref`(input: String, expected: String) {
        val reference = ImageReference.parse(input)
        // ParseDockerRef drops the tag of references with both; kirc keeps it but resolves by digest.
        val dockerRef = if (reference.digest != null) "${reference.name}@${reference.digest}" else reference.toString()

        assertThat(dockerRef).isEqualTo(expected)
        assertThat(ImageReference.parse(reference.toString())).isEqualTo(reference)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("referenceParse")
    fun `reference parse`(input: String, error: String?, registry: String?, path: String?, tag: String?, digest: String?) {
        if (error != null) {
            assertThatThrownBy { ImageReference.parse(input) }
                .isInstanceOf(InvalidReferenceException::class.java)
                .hasMessageContaining(error)
            return
        }

        val reference = ImageReference.parse(input)

        assertThat(reference.registry.value).isEqualTo(registry)
        assertThat(reference.path).isEqualTo(path)
        assertThat(reference.tag?.value).isEqualTo(tag ?: if (digest == null) "latest" else null)
        assertThat(reference.digest?.toString()).isEqualTo(digest)
        assertThat(ImageReference.parse(reference.toString())).isEqualTo(reference)
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("parseNamed")
    fun `canonical names`(input: String, canonical: Boolean) {
        assertThat(ImageReference.parse(input).name == input).isEqualTo(canonical)
    }

    @Nested
    inner class WithComponents {
        private val digest = Digest.parse("sha256:" + "1234567890".repeat(6) + "1234")

        @Test
        fun `with tag keeps the digest`() {
            val reference = ImageReference.parse("test.com:8000/foo@$digest")

            assertThat(reference.withTag("TAG5").toString()).isEqualTo("test.com:8000/foo:TAG5@$digest")
            assertThat(ImageReference.parse("test.com/foo").withTag("tag").toString()).isEqualTo("test.com/foo:tag")
            assertThat(ImageReference.parse("foo").withTag("tag2").toString()).isEqualTo("docker.io/library/foo:tag2")
        }

        @Test
        fun `with digest keeps the tag`() {
            val reference = ImageReference.parse("test.com:8000/foo:latest")

            assertThat(reference.withDigest(digest).toString()).isEqualTo("test.com:8000/foo:latest@$digest")
            assertThat(reference.withDigest(digest.toString()).digest).isEqualTo(digest)
        }

        @Test
        fun `with digest drops the defaulted latest tag`() {
            val implicit = ImageReference.parse("ubuntu").withDigest(digest)

            assertThat(implicit.toString()).isEqualTo("docker.io/library/ubuntu@$digest")
            assertThat(implicit.familiarString).isEqualTo("ubuntu@$digest")
            assertThat(implicit).isEqualTo(ImageReference.parse("ubuntu@$digest"))
            assertThat(ImageReference.parse("ubuntu").withRegistry("ghcr.io").withDigest(digest).tag).isNull()
            assertThat(ImageReference(Registry.DOCKER_HUB, Repository("ubuntu")).withDigest(digest).tag).isNull()
            assertThat(ImageReference.parse("ubuntu:latest").withDigest(digest).tag).isEqualTo(Tag.LATEST)
            assertThat(ImageReference.parse("ubuntu").withTag("latest").withDigest(digest).tag).isEqualTo(Tag.LATEST)
        }

        @Test
        fun `sha384 digests are supported like go-digest`() {
            val sha384 = "sha384:" + "ab".repeat(48)

            assertThat(ImageReference.parse("foo@$sha384").digest.toString()).isEqualTo(sha384)
        }

        @Test
        fun `with registry`() {
            val reference = ImageReference.parse("ubuntu:22.04")

            val moved = reference.withRegistry("ghcr.io")
            assertThat(moved.toString()).isEqualTo("ghcr.io/library/ubuntu:22.04")
            assertThat(moved.familiarName).isEqualTo("ghcr.io/library/ubuntu")

            val back = ImageReference.parse("localhost:5000/alpine").withRegistry(Registry.DOCKER_HUB)
            assertThat(back.toString()).isEqualTo("docker.io/library/alpine:latest")
            assertThat(ImageReference.parse("foo/bar").withRegistry("index.docker.io").registry).isEqualTo(Registry.DOCKER_HUB)
        }

        @Test
        fun `constructor from parts normalizes like parse`() {
            assertThat(ImageReference(Registry.DOCKER_HUB, Repository("alpine")))
                .isEqualTo(ImageReference.parse("alpine"))
            assertThat(ImageReference(Registry("ghcr.io"), Repository("a/b"), null, digest).tag).isNull()
        }
    }

    @Nested
    inner class Normalization {
        @Test
        fun `default tag only without tag and digest`() {
            assertThat(ImageReference.parse("ubuntu").tag).isEqualTo(Tag.LATEST)
            assertThat(ImageReference.parse("ubuntu@sha256:${"a".repeat(64)}").tag).isNull()
            assertThat(ImageReference.parse("ubuntu@sha256:${"a".repeat(64)}").manifestReference)
                .isEqualTo("sha256:${"a".repeat(64)}")
            assertThat(ImageReference.parse("ubuntu:22.04").manifestReference).isEqualTo("22.04")
        }

        @Test
        fun `familiar forms`() {
            assertThat(ImageReference.parse("docker.io/library/ubuntu:22.04").familiarString).isEqualTo("ubuntu:22.04")
            assertThat(ImageReference.parse("cmdjulian/kirc").familiarName).isEqualTo("cmdjulian/kirc")
            assertThat(ImageReference.parse("cmdjulian/kirc").familiarString).isEqualTo("cmdjulian/kirc:latest")
            assertThat(ImageReference.parse("library/foo/bar").familiarName).isEqualTo("library/foo/bar")
            assertThat(ImageReference.parse("ghcr.io/cmdjulian/kirc:1").familiarString).isEqualTo("ghcr.io/cmdjulian/kirc:1")
        }

        @Test
        fun `string constructor equals parse`() {
            assertThat(ImageReference("index.docker.io/ubuntu")).isEqualTo(ImageReference.parse("ubuntu"))
            assertThat(ImageReference("ubuntu").hashCode()).isEqualTo(ImageReference.parse("docker.io/library/ubuntu:latest").hashCode())
            assertThatThrownBy { ImageReference("UPPER") }.isInstanceOf(InvalidReferenceException::class.java)
        }

        @Test
        fun `registry host, port and api host`() {
            assertThat(Registry.DOCKER_HUB.apiHost).isEqualTo("registry-1.docker.io")
            assertThat(Registry("index.docker.io")).isEqualTo(Registry.DOCKER_HUB)
            assertThat(Registry("localhost:5000").port).isEqualTo(5000)
            assertThat(Registry("localhost:5000").host).isEqualTo("localhost")
            assertThat(Registry("localhost:5000").apiHost).isEqualTo("localhost:5000")
            assertThat(Registry("[::1]").port).isNull()
            assertThat(Registry("[::1]").host).isEqualTo("[::1]")
            assertThat(Registry("[::1]:5000").port).isEqualTo(5000)
            assertThat(Registry("[::1]:5000").host).isEqualTo("[::1]")
            assertThatThrownBy { Registry("https://x") }.isInstanceOf(IllegalArgumentException::class.java)
            // the grammar allows any digits; host and port must still agree
            assertThat(Registry("registry:99999999999").host).isEqualTo("registry")
            assertThat(Registry("registry:99999999999").port).isNull()
            assertThatThrownBy { Registry("a.".repeat(5000) + "a") }.isInstanceOf(IllegalArgumentException::class.java)
        }

        @Test
        fun `repository components and tag limits`() {
            assertThat(Repository("library/ubuntu").components).containsExactly("library", "ubuntu")
            assertThat(Tag("a".repeat(128)).value).hasSize(128)
            assertThatThrownBy { Tag("a".repeat(129)) }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { Tag(".a") }.isInstanceOf(IllegalArgumentException::class.java)
            assertThatThrownBy { Repository("Upper") }.isInstanceOf(IllegalArgumentException::class.java)
            assertThat(ImageReference.isValid("foo:" + "a".repeat(129))).isFalse()
        }

        @ParameterizedTest
        @ValueSource(ints = [1, 2, 3, 4, 5])
        fun `long input does not overflow the stack`(case: Int) {
            val input = when (case) {
                1 -> "ghcr.io/" + "a.".repeat(3000) + "a"
                2 -> "a.".repeat(5000) + "a/x"
                3 -> "docker.io/library/" + "a.".repeat(2000) + "a"
                4 -> "a-".repeat(5000) + "a/x"
                else -> "x/" + "a/".repeat(5000) + "a"
            }

            // a small stack makes a recursive regex overflow reliably, on the JVM and in native images
            val results = onSmallStack {
                listOf(
                    ImageReference.isValid(input),
                    ImageReference.parseOrNull(input) == null,
                    runCatching { ImageReference.parse(input) }.exceptionOrNull(),
                )
            }

            assertThat(results[0]).isEqualTo(false)
            assertThat(results[1]).isEqualTo(true)
            assertThat(results[2]).isInstanceOf(InvalidReferenceException::class.java)
            assertThat((results[2] as InvalidReferenceException).message).contains("reference too long")
        }

        @Test
        fun `long components below the limit are matched without recursion`() {
            // within the 1024 character limit but deep enough to overflow a 256 KiB stack with a recursive regex
            val domain = "a." + "b.".repeat(380) + "io"
            val path = "a" + "_b".repeat(127)

            val results = onSmallStack {
                listOf(ImageReference.isValid("$domain/x"), ImageReference.isValid("$domain/$path"), Registry(domain).host)
            }

            assertThat(results).containsExactly(true, true, domain)
        }

        private fun <T> onSmallStack(block: () -> T): T {
            var result: Result<T>? = null
            val thread = Thread(null, { result = runCatching(block) }, "small-stack", 256 * 1024)
            thread.start()
            thread.join()
            return result!!.getOrThrow()
        }

        @Test
        fun `pathological input is rejected quickly`() {
            val input = "a".repeat(5000) + "-".repeat(5000) + "!"
            val start = System.nanoTime()

            assertThat(ImageReference.isValid(input)).isFalse()
            assertThat(ImageReference.isValid("a/".repeat(3000) + "A")).isFalse()
            assertThat(System.nanoTime() - start).isLessThan(2_000_000_000L)
        }
    }

    companion object {
        private const val FF = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff"

        @JvmStatic
        fun repositoryInfo(): List<Arguments> {
            // remoteName, familiarName, fullName, ambiguousName, domain
            val cases = listOf(
                listOf("fooo", "localhost/fooo", "localhost/fooo", "localhost/fooo", "localhost"),
                listOf("fooo/bar", "localhost/fooo/bar", "localhost/fooo/bar", "localhost/fooo/bar", "localhost"),
                listOf("fooo", "LOCALDOMAIN/fooo", "LOCALDOMAIN/fooo", "LOCALDOMAIN/fooo", "LOCALDOMAIN"),
                listOf("fooo/bar", "LOCALDOMAIN/fooo/bar", "LOCALDOMAIN/fooo/bar", "LOCALDOMAIN/fooo/bar", "LOCALDOMAIN"),
                listOf("fooo/bar", "fooo/bar", "docker.io/fooo/bar", "index.docker.io/fooo/bar", "docker.io"),
                listOf("library/ubuntu", "ubuntu", "docker.io/library/ubuntu", "library/ubuntu", "docker.io"),
                listOf("nonlibrary/ubuntu", "nonlibrary/ubuntu", "docker.io/nonlibrary/ubuntu", "", "docker.io"),
                listOf("other/library", "other/library", "docker.io/other/library", "", "docker.io"),
                listOf("private/moonbase", "127.0.0.1:8000/private/moonbase", "127.0.0.1:8000/private/moonbase", "", "127.0.0.1:8000"),
                listOf("privatebase", "127.0.0.1:8000/privatebase", "127.0.0.1:8000/privatebase", "", "127.0.0.1:8000"),
                listOf("private/moonbase", "example.com/private/moonbase", "example.com/private/moonbase", "", "example.com"),
                listOf("privatebase", "example.com/privatebase", "example.com/privatebase", "", "example.com"),
                listOf("private/moonbase", "example.com:8000/private/moonbase", "example.com:8000/private/moonbase", "", "example.com:8000"),
                listOf("privatebasee", "example.com:8000/privatebasee", "example.com:8000/privatebasee", "", "example.com:8000"),
                listOf(
                    "library/ubuntu-12.04-base",
                    "ubuntu-12.04-base",
                    "docker.io/library/ubuntu-12.04-base",
                    "index.docker.io/library/ubuntu-12.04-base",
                    "docker.io",
                ),
                listOf("library/foo", "foo", "docker.io/library/foo", "docker.io/foo", "docker.io"),
                listOf("library/foo/bar", "library/foo/bar", "docker.io/library/foo/bar", "", "docker.io"),
                listOf("store/foo/bar", "store/foo/bar", "docker.io/store/foo/bar", "", "docker.io"),
                listOf("bar", "Foo/bar", "Foo/bar", "", "Foo"),
                listOf("bar", "FOO/bar", "FOO/bar", "", "FOO"),
            )
            return cases.flatMap { (remote, familiar, full, ambiguous, domain) ->
                listOf(familiar, full, ambiguous).filter { it.isNotEmpty() }.map { input ->
                    arguments(input, remote, familiar, full, domain)
                }
            }
        }

        @JvmStatic
        fun anyReferences(): List<Arguments> = listOf(
            arguments("redis", "docker.io/library/redis:latest"),
            arguments("redis:latest", "docker.io/library/redis:latest"),
            arguments("docker.io/library/redis:latest", "docker.io/library/redis:latest"),
            arguments(
                "redis@sha256:dbcc1c35ac38df41fd2f5e4130b32ffdb93ebae8b3dbe638c23575912276fc9c",
                "docker.io/library/redis@sha256:dbcc1c35ac38df41fd2f5e4130b32ffdb93ebae8b3dbe638c23575912276fc9c",
            ),
            arguments(
                "docker.io/library/redis@sha256:dbcc1c35ac38df41fd2f5e4130b32ffdb93ebae8b3dbe638c23575912276fc9c",
                "docker.io/library/redis@sha256:dbcc1c35ac38df41fd2f5e4130b32ffdb93ebae8b3dbe638c23575912276fc9c",
            ),
            arguments("dmcgowan/myapp", "docker.io/dmcgowan/myapp:latest"),
            arguments("dmcgowan/myapp:latest", "docker.io/dmcgowan/myapp:latest"),
            arguments("docker.io/mcgowan/myapp:latest", "docker.io/mcgowan/myapp:latest"),
            arguments(
                "dmcgowan/myapp@sha256:dbcc1c35ac38df41fd2f5e4130b32ffdb93ebae8b3dbe638c23575912276fc9c",
                "docker.io/dmcgowan/myapp@sha256:dbcc1c35ac38df41fd2f5e4130b32ffdb93ebae8b3dbe638c23575912276fc9c",
            ),
            arguments(
                "docker.io/dmcgowan/myapp@sha256:dbcc1c35ac38df41fd2f5e4130b32ffdb93ebae8b3dbe638c23575912276fc9c",
                "docker.io/dmcgowan/myapp@sha256:dbcc1c35ac38df41fd2f5e4130b32ffdb93ebae8b3dbe638c23575912276fc9c",
            ),
            arguments(
                "dbcc1c35ac38df41fd2f5e4130b32ffdb93ebae8b3dbe638c23575912276fc9",
                "docker.io/library/dbcc1c35ac38df41fd2f5e4130b32ffdb93ebae8b3dbe638c23575912276fc9:latest",
            ),
            arguments("dbcc1", "docker.io/library/dbcc1:latest"),
        )

        @JvmStatic
        fun splitHostnames(): List<Arguments> = listOf(
            arguments("test.com/foo", "test.com", "foo"),
            arguments("test_com/foo", "docker.io", "test_com/foo"),
            arguments("docker/migrator", "docker.io", "docker/migrator"),
            arguments("test.com:8080/foo", "test.com:8080", "foo"),
            arguments("test-com:8080/foo", "test-com:8080", "foo"),
            arguments("foo", "docker.io", "library/foo"),
            arguments("xn--n3h.com/foo", "xn--n3h.com", "foo"),
            arguments("xn--n3h.com:18080/foo", "xn--n3h.com:18080", "foo"),
            arguments("docker.io/foo", "docker.io", "library/foo"),
            arguments("docker.io/library/foo", "docker.io", "library/foo"),
            arguments("docker.io/library/foo/bar", "docker.io", "library/foo/bar"),
        )

        @JvmStatic
        fun dockerRefs(): List<Arguments> {
            val digest = "sha256:e6693c20186f837fc393390135d8a598a96a833917917789d63766cab6c59582"
            return listOf(
                arguments("busybox", "docker.io/library/busybox:latest"),
                arguments("busybox:latest", "docker.io/library/busybox:latest"),
                arguments("busybox@$digest", "docker.io/library/busybox@$digest"),
                arguments("library/busybox", "docker.io/library/busybox:latest"),
                arguments("docker.io/busybox", "docker.io/library/busybox:latest"),
                arguments("docker.io/library/busybox", "docker.io/library/busybox:latest"),
                arguments("docker.io/busybox:latest", "docker.io/library/busybox:latest"),
                arguments("library/busybox:latest", "docker.io/library/busybox:latest"),
                arguments("docker.io/library/busybox:latest", "docker.io/library/busybox:latest"),
                arguments("gcr.io/library/busybox", "gcr.io/library/busybox:latest"),
                arguments("gcr.io/library/busybox:latest@$digest", "gcr.io/library/busybox@$digest"),
            )
        }

        /**
         * TestReferenceParse of reference_test.go. Upstream tests the non-normalizing `Parse`; the expectations here
         * are the normalized ones (inputs without a registry are on Docker Hub, single components get `library/`).
         * Columns: input, error, registry, path, tag, digest.
         */
        @JvmStatic
        fun referenceParse(): List<Arguments> = listOf(
            arguments("test_com", null, "docker.io", "library/test_com", null, null),
            arguments("test.com:tag", null, "docker.io", "library/test.com", "tag", null),
            arguments("test.com:5000", null, "docker.io", "library/test.com", "5000", null),
            arguments("test.com/repo:tag", null, "test.com", "repo", "tag", null),
            arguments("test:5000/repo", null, "test:5000", "repo", null, null),
            arguments("test:5000/repo:tag", null, "test:5000", "repo", "tag", null),
            arguments("test:5000/repo@sha256:$FF", null, "test:5000", "repo", null, "sha256:$FF"),
            arguments("test:5000/repo:tag@sha256:$FF", null, "test:5000", "repo", "tag", "sha256:$FF"),
            arguments("", "at least one component", null, null, null, null),
            arguments(":justtag", "invalid reference format", null, null, null, null),
            arguments("@sha256:$FF", "invalid reference format", null, null, null, null),
            arguments("repo@sha256:ffffffffffffffffffffffffffffffffff", "lowercase hex", null, null, null, null),
            arguments("validname@invaliddigest:$FF", "unsupported digest algorithm", null, null, null, null),
            // upstream rejects sha512 only because crypto/sha512 is not linked into its test binary
            arguments("validname@sha512:$FF$FF", null, "docker.io", "library/validname", null, "sha512:$FF$FF"),
            arguments("Uppercase:tag", "must be lowercase", null, null, null, null),
            // "Uppercase" is a registry, as in Docker
            arguments("Uppercase/lowercase:tag", null, "Uppercase", "lowercase", "tag", null),
            arguments("test:5000/Uppercase/lowercase:tag", "must be lowercase", null, null, null, null),
            arguments("lowercase:Uppercase", null, "docker.io", "library/lowercase", "Uppercase", null),
            arguments("domain/" + "a".repeat(256) + ":tag", "must not be more than 255 characters", null, null, null, null),
            arguments("a/".repeat(127) + "a:tag-puts-this-over-max", null, "docker.io", "a/".repeat(127) + "a", "tag-puts-this-over-max", null),
            arguments("aa/asdf$$^/aa", "invalid reference format", null, null, null, null),
            arguments("sub-dom1.foo.com/bar/baz/quux", null, "sub-dom1.foo.com", "bar/baz/quux", null, null),
            arguments("sub-dom1.foo.com/bar/baz/quux:some-long-tag", null, "sub-dom1.foo.com", "bar/baz/quux", "some-long-tag", null),
            arguments("b.gcr.io/test.example.com/my-app:test.example.com", null, "b.gcr.io", "test.example.com/my-app", "test.example.com", null),
            arguments("xn--n3h.com/myimage:xn--n3h.com", null, "xn--n3h.com", "myimage", "xn--n3h.com", null),
            arguments("xn--7o8h.com/myimage:xn--7o8h.com@sha256:$FF", null, "xn--7o8h.com", "myimage", "xn--7o8h.com", "sha256:$FF"),
            arguments("foo_bar.com:8080", null, "docker.io", "library/foo_bar.com", "8080", null),
            arguments("foo/foo_bar.com:8080", null, "docker.io", "foo/foo_bar.com", "8080", null),
            arguments("192.168.1.1", null, "docker.io", "library/192.168.1.1", null, null),
            arguments("192.168.1.1:tag", null, "docker.io", "library/192.168.1.1", "tag", null),
            arguments("192.168.1.1:5000", null, "docker.io", "library/192.168.1.1", "5000", null),
            arguments("192.168.1.1/repo", null, "192.168.1.1", "repo", null, null),
            arguments("192.168.1.1:5000/repo", null, "192.168.1.1:5000", "repo", null, null),
            arguments("192.168.1.1:5000/repo:5050", null, "192.168.1.1:5000", "repo", "5050", null),
            arguments("[2001:db8::1]", "invalid reference format", null, null, null, null),
            arguments("[2001:db8::1]:5000", "invalid reference format", null, null, null, null),
            arguments("[2001:db8::1]:tag", "invalid reference format", null, null, null, null),
            arguments("[2001:db8::1]/repo", null, "[2001:db8::1]", "repo", null, null),
            arguments("[2001:db8:1:2:3:4:5:6]/repo:tag", null, "[2001:db8:1:2:3:4:5:6]", "repo", "tag", null),
            arguments("[2001:db8::1]:5000/repo", null, "[2001:db8::1]:5000", "repo", null, null),
            arguments("[2001:db8::1]:5000/repo:tag", null, "[2001:db8::1]:5000", "repo", "tag", null),
            arguments("[2001:db8::1]:5000/repo@sha256:$FF", null, "[2001:db8::1]:5000", "repo", null, "sha256:$FF"),
            arguments("[2001:db8::1]:5000/repo:tag@sha256:$FF", null, "[2001:db8::1]:5000", "repo", "tag", "sha256:$FF"),
            arguments("[2001:db8::]:5000/repo", null, "[2001:db8::]:5000", "repo", null, null),
            arguments("[::1]:5000/repo", null, "[::1]:5000", "repo", null, null),
            arguments("[fe80::1%eth0]:5000/repo", "invalid reference format", null, null, null, null),
            arguments("[fe80::1%@invalidzone]:5000/repo", "invalid reference format", null, null, null, null),
            arguments("example.com/" + "a".repeat(255) + ":tag", null, "example.com", "a".repeat(255), "tag", null),
        )

        @JvmStatic
        fun parseNamed(): List<Arguments> = listOf(
            arguments("test.com/foo", true),
            arguments("test:8080/foo", true),
            arguments("test_com/foo", false),
            arguments("test.com", false),
            arguments("foo", false),
            arguments("library/foo", false),
            arguments("docker.io/library/foo", true),
            arguments("docker.io/foo", false),
        )
    }
}
