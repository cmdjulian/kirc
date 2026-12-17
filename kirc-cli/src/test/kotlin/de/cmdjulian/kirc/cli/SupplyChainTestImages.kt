package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.CoreSuspendingCliktCommand
import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.auth.CredentialProvider
import de.cmdjulian.kirc.cli.service.registryClient
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path

/** An `apk` database (`/lib/apk/db/installed`) of [packages]: name, version and origin (source package). */
internal fun apkDatabase(vararg packages: Triple<String, String, String>): String =
    packages.joinToString("\n\n", postfix = "\n") { (name, version, origin) ->
        "P:$name\nV:$version\nA:x86_64\nL:Apache-2.0\no:$origin\n"
    }

internal const val ALPINE_OS_RELEASE = "NAME=\"Alpine Linux\"\nID=alpine\nVERSION_ID=3.20.3\nPRETTY_NAME=\"Alpine Linux v3.20\"\n"

internal const val PASSWD = "root:x:0:0:root:/root:/bin/sh\n" +
    "nobody:x:65534:65534:nobody:/:/sbin/nologin\n" +
    "app:x:1000:1000::/home/app:/bin/sh\n"

internal const val JAVA_RELEASE = "IMPLEMENTOR=\"Eclipse Adoptium\"\n" +
    "JAVA_VERSION=\"21.0.5\"\n" +
    "JAVA_RUNTIME_VERSION=\"21.0.5+11-LTS\"\n"

/** Bytes that are no valid UTF-8 (a NUL and a lone continuation byte). */
internal val BINARY_CONTENT: ByteArray =
    byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 0, 1, 2, 0x80.toByte(), -1)

/**
 * A small Alpine-like image of two layers: the base has the OS, the apk database (openssl 3.3.1-r0 and zlib), users, a
 * JDK and config files; the top layer links `/usr/lib/jvm/default-jvm` to the JDK, deletes `/etc/secret` and adds a
 * binary file. It runs as `app`.
 */
internal fun writeAlpineLayout(dir: Path, gzipLayers: Boolean = true): Path = writeTestLayout(dir) {
    gzip = gzipLayers
    user = "app"
    layer {
        dir("etc")
        file("etc/os-release", ALPINE_OS_RELEASE)
        file("etc/passwd", PASSWD)
        file("etc/secret", "hunter2")
        file("etc/ssl/openssl.conf", "[openssl_init]\n")
        file("etc/nginx/conf.d/default.conf", "server {}\n")
        file("etc/nginx/nginx.conf", "events {}\n")
        file(
            "lib/apk/db/installed",
            apkDatabase(
                Triple("libssl3", "3.3.1-r0", "openssl"),
                Triple("libcrypto3", "3.3.1-r0", "openssl"),
                Triple("zlib", "1.3.1-r1", "zlib"),
            ),
        )
        file("usr/lib/jvm/java-21-openjdk/release", JAVA_RELEASE)
        file("bin/busybox", "#!/bin/busybox\n", mode = 0b111_101_101)
    }
    layer {
        symlink("usr/lib/jvm/default-jvm", "java-21-openjdk")
        whiteout("etc/secret")
        file("app/data.bin", BINARY_CONTENT)
    }
}

/**
 * Turns the single-image OCI layout [layout] (see [writeTestLayout]) into one whose root is an image index with the
 * image (as linux/amd64) and a BuildKit attestation manifest of [statements] (predicate type to in-toto statement).
 * Returns the digest of the image manifest.
 */
internal fun attachBuildKitAttestations(layout: Path, statements: List<Pair<String, ByteArray>>): Digest {
    fun blob(bytes: ByteArray): Digest = Digest.of(bytes).also { Files.write(layout.resolve("blobs/sha256/${it.hex}"), bytes) }
    val entry = ImageIndex.parse(Files.readAllBytes(layout.resolve("index.json"))).manifests.single()
    val image = Descriptor(entry.mediaType, entry.digest, entry.size, platform = Platform("linux", "amd64"))
    val config = """{"architecture":"unknown","os":"unknown","rootfs":{"type":"layers","diff_ids":[]}}""".encodeToByteArray()
    val layers = statements.map { (predicateType, bytes) ->
        Descriptor(MediaTypes.IN_TOTO, blob(bytes), bytes.size.toLong(), annotations = mapOf("in-toto.io/predicate-type" to predicateType))
    }
    val manifest =
        ImageManifest(MediaTypes.OCI_MANIFEST, Descriptor(MediaTypes.OCI_CONFIG, blob(config), config.size.toLong()), layers).encode()
    val attestation = Descriptor(
        MediaTypes.OCI_MANIFEST,
        blob(manifest),
        manifest.size.toLong(),
        platform = Platform("unknown", "unknown"),
        annotations = mapOf(
            "vnd.docker.reference.type" to "attestation-manifest",
            "vnd.docker.reference.digest" to image.digest.toString(),
        ),
    )
    val index = ImageIndex(MediaTypes.OCI_INDEX, listOf(image, attestation)).encode()
    val indexDigest = blob(index)
    Files.writeString(
        layout.resolve("index.json"),
        """{"schemaVersion":2,"manifests":[{"mediaType":"${MediaTypes.OCI_INDEX}","digest":"$indexDigest","size":${index.size},""" +
            """"annotations":{"org.opencontainers.image.ref.name":"v1"}}]}""",
    )
    return image.digest
}

/** Pushes the OCI layout [layout] (all platforms, attestations included) to [registry] as [repository]:[tag]. */
internal fun pushLayout(registry: MiniRegistry, layout: Path, repository: String, tag: String): String {
    val reference = "${registry.authority}/$repository:$tag"
    registryClient(CredentialProvider.anonymous(), false, emptyList()).use { client ->
        client.blocking.images().push(ImageReference.parse(reference), layout)
    }
    return reference
}

/** Pushes [bytes] as a blob of [repository] to [registry]. */
internal fun pushBlob(registry: MiniRegistry, repository: String, bytes: ByteArray): Digest =
    registryClient(CredentialProvider.anonymous(), false, emptyList()).use { client ->
        client.blocking.pushBlob(ImageReference.parse("${registry.authority}/$repository:x").repositoryRef, BlobSource.of(bytes))
        Digest.of(bytes)
    }

/** What a command printed and its exit status. */
internal class CommandRun(val stdout: ByteArray, val stderr: String, val status: Int) {
    val out: String get() = stdout.decodeToString()
}

/**
 * Runs `kirc <args>` as the binary does ([runCli]): stdout and stderr captured, the exit status of a failure (usage
 * errors 2, failed operations and `ProgramResult(1)` 1).
 */
internal fun runKirc(vararg args: String): CommandRun = runKircWithConfig(null, *args)

internal fun runKircWithConfig(configFile: Path?, vararg args: String): CommandRun {
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    val previousOut = System.out
    val previousErr = System.err
    val status = try {
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        System.setErr(PrintStream(err, true, Charsets.UTF_8))
        runBlocking { runCli(arrayOf(*args), System.err, KircCli(GlobalCliConfig(configFile = configFile))) }
    } finally {
        System.setOut(previousOut)
        System.setErr(previousErr)
    }
    return CommandRun(out.toByteArray(), err.toString(Charsets.UTF_8), status)
}

/** Parses [args] with [command] and returns what it printed to stdout. */
internal fun CoreSuspendingCliktCommand.stdoutOf(vararg args: String): String {
    val out = ByteArrayOutputStream()
    val previous = System.out
    try {
        System.setOut(PrintStream(out, true, Charsets.UTF_8))
        runBlocking { parse(listOf(*args)) }
    } finally {
        System.setOut(previous)
    }
    return out.toString(Charsets.UTF_8)
}
