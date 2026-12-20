package de.cmdjulian.kirc.examples

import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.docker.DockerDaemon
import de.cmdjulian.kirc.image.ArchiveFormat
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.kotlin.copy
import de.cmdjulian.kirc.kotlin.export
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.kotlin.pull
import de.cmdjulian.kirc.kotlin.push
import de.cmdjulian.kirc.model.ImageReference
import java.nio.file.Path

/**
 * Mirrors `kirc copy`: copies images across registries (with separate credentials and OCI 1.1 referrers),
 * OCI layout directories, compressed archives (`.tar.zst` / `.tar.gz`), and the local Docker daemon.
 *
 * Run:
 * ```shell
 * ./gradlew run -Pexample=CopyExample --args="alpine:3.21 ./alpine.tar.zst"
 * ```
 */
fun main(args: Array<String>) {
    val srcRef = ImageReference.parse(args.getOrElse(0) { "alpine:3.21" })
    val destArg = args.getOrElse(1) { "./alpine-layout" }

    RegistryClient {
        credentials { dockerConfig() }
        hosts { insecure("localhost:5000") }
        transfers { maxParallel = 8 }
    }.use { client ->
        val images = client.images()

        when {
            // 1. Registry -> archive (.tar / .tar.gz / .tar.zst)
            destArg.endsWith(".tar.zst") || destArg.endsWith(".tar.gz") || destArg.endsWith(".tar") -> {
                val compression = when {
                    destArg.endsWith(".zst") -> Compression.ZSTD
                    destArg.endsWith(".gz") -> Compression.GZIP
                    else -> Compression.NONE
                }
                val result = images.export(
                    reference = srcRef,
                    target = Path.of(destArg),
                    format = ArchiveFormat.DOCKER_25,
                    compression = compression,
                    platforms = PlatformFilter.all(),
                    parallelism = 4,
                ) { event -> println(event) }
                println("Exported $srcRef -> $destArg (${result.transferredBytes} bytes)")
            }

            // 2. Registry -> local Docker daemon (`docker-daemon:`)
            destArg.startsWith("docker-daemon:") -> {
                val daemonRef = ImageReference.parse(destArg.removePrefix("docker-daemon:"))
                DockerDaemon.connect().use { daemon ->
                    val result = daemon.load(client, srcRef)
                    println("Loaded $srcRef -> docker-daemon:$daemonRef (${result.transferredBytes} bytes)")
                }
            }

            // 3. Registry -> local OCI layout directory
            destArg.startsWith("./") || destArg.startsWith("/") || destArg.startsWith("oci:") -> {
                val layoutDir = Path.of(destArg.removePrefix("oci:"))
                val result = images.pull(
                    reference = srcRef,
                    target = layoutDir,
                    platforms = PlatformFilter.all(),
                    parallelism = 4,
                ) { event -> println(event) }
                println("Pulled $srcRef -> oci:$layoutDir (${result.transferredBytes} bytes)")
            }

            // 4. Registry -> registry (with optional separate destination client & referrers)
            else -> {
                val destRef = ImageReference.parse(destArg)
                RegistryClient {
                    credentials {
                        val user = System.getenv("DEST_USER")
                        val pass = System.getenv("DEST_PASSWORD")
                        if (user != null && pass != null) {
                            registry(destRef.registry) { basic(user, pass) }
                        } else {
                            dockerConfig()
                        }
                    }
                    hosts { insecure("localhost:5000") }
                }.use { destClient ->
                    val result = images.copy(
                        source = srcRef,
                        destination = destRef,
                        platforms = PlatformFilter.all(),
                        parallelism = 4,
                        referrers = true,
                        destinationClient = destClient,
                    ) { event -> println(event) }
                    println("Copied $srcRef -> $destRef (${result.root.digest})")
                }
            }
        }
    }
}

/** Also demonstrates pushing an OCI layout directory back to a registry. */
fun pushLayoutExample(layoutDir: Path, destRef: ImageReference) {
    RegistryClient {
        credentials { dockerConfig() }
        hosts { insecure("localhost:5000") }
    }.use { client ->
        val result = client.images().push(
            reference = destRef,
            source = layoutDir,
            platforms = PlatformFilter.all(),
            layerCompression = Compression.ZSTD,
            parallelism = 4,
        ) { event -> println(event) }
        println("Pushed $layoutDir -> $destRef (${result.root.digest})")
    }
}
