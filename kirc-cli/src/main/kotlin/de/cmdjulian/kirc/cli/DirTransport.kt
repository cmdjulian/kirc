package de.cmdjulian.kirc.cli

import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.image.ImageSink
import de.cmdjulian.kirc.image.ImageSource
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.io.InputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom

/** The file name Skopeo's `dir:` transport uses for the manifest of an index entry. */
internal fun childManifestFileName(digest: Digest): String = "${digest.hex}.manifest.json"

/** Reads a manifest [file], rejecting it before reading when it is larger than [ManifestResponse.MAX_SIZE]. */
private fun readManifestFile(file: Path): ByteArray {
    val size = Files.size(file)
    if (size > ManifestResponse.MAX_SIZE) {
        throw InvalidManifestException("manifest $file too large: $size bytes, at most ${ManifestResponse.MAX_SIZE} are allowed")
    }
    return Files.readAllBytes(file)
}

/**
 * [ImageSource] for Skopeo's `dir:<path>` format (`manifest.json`, `version`, `<hex>` blob files and
 * `<hex>.manifest.json` for the manifests of an index).
 */
internal class DirImageSource(private val directory: Path) : ImageSource {
    private val rootBytes: ByteArray by lazy {
        val file = directory.resolve("manifest.json")
        if (!Files.isRegularFile(file)) throw IOException("missing manifest.json in dir transport: $directory")
        readManifestFile(file)
    }

    private val rootDescriptor: Descriptor by lazy {
        // a corrupt file is bad data, not bad usage: kotlinx reports it as an IllegalArgumentException
        val mediaType = try {
            val json = Json.parseToJsonElement(rootBytes.decodeToString()) as? JsonObject
                ?: throw IOException("invalid manifest.json in $directory")
            json["mediaType"]?.jsonPrimitive?.contentOrNull
                ?: if ("manifests" in json) MediaTypes.OCI_INDEX else MediaTypes.OCI_MANIFEST
        } catch (e: IllegalArgumentException) {
            throw IOException("invalid manifest.json in $directory: ${e.message}", e)
        }
        Descriptor(mediaType, Digest.of(rootBytes), rootBytes.size.toLong())
    }

    override fun root(): Descriptor = rootDescriptor

    /** The bytes of `manifest.json`, read at most once and bounded by [ManifestResponse.MAX_SIZE]. */
    internal fun rootManifest(): ByteArray = rootBytes

    override fun manifest(descriptor: Descriptor): ByteArray {
        if (descriptor.digest == rootDescriptor.digest) return rootBytes
        // Skopeo's `<hex>.manifest.json` first, then the names earlier kirc versions wrote
        val hex = descriptor.digest.hex
        val file = sequenceOf(childManifestFileName(descriptor.digest), hex, "manifest-$hex.json")
            .map(directory::resolve)
            .firstOrNull(Files::isRegularFile)
            ?: throw IOException("missing manifest ${descriptor.digest} in $directory")
        return readManifestFile(file)
    }

    override fun blob(descriptor: Descriptor): BlobSource {
        val file = directory.resolve(descriptor.digest.hex)
        if (!Files.isRegularFile(file)) throw IOException("missing blob ${descriptor.digest} in $directory")
        return BlobSource.of(file, descriptor.digest)
    }
}

/**
 * [ImageSink] for Skopeo's `dir:<path>` format (`manifest.json`, `version`, `<hex>` blob files and
 * `<hex>.manifest.json` for the manifests of an index).
 */
internal class DirImageSink(private val directory: Path) : ImageSink {
    private val manifests = ConcurrentHashMap<Digest, ByteArray>()

    override fun contains(descriptor: Descriptor): Boolean {
        val file = directory.resolve(descriptor.digest.hex)
        return Files.isRegularFile(file) && Files.size(file) == descriptor.size
    }

    override fun writeBlob(descriptor: Descriptor, content: InputStream) {
        Files.createDirectories(directory)
        val target = directory.resolve(descriptor.digest.hex)
        val tmp = createUmaskTempFile(directory, ".blob-", ".tmp")
        try {
            Files.newOutputStream(tmp).use { out -> content.copyTo(out) }
            existingPosixPermissions(target)?.let { Files.setPosixFilePermissions(tmp, it) }
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        } catch (t: Throwable) {
            Files.deleteIfExists(tmp)
            throw t
        }
    }

    override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) {
        manifests[descriptor.digest] = bytes
    }

    /**
     * Writes the child manifests, then `version`, then `manifest.json` last, each through a temporary file that
     * replaces the target, so a failure never leaves a truncated file or a root that names missing manifests.
     */
    override fun finish(reference: ImageReference, root: Descriptor) {
        Files.createDirectories(directory)
        val rootBytes = manifests[root.digest] ?: throw IOException("missing root manifest ${root.digest}")
        for ((digest, bytes) in manifests) {
            if (digest != root.digest) writeAtomically(directory.resolve(childManifestFileName(digest)), bytes)
        }
        writeAtomically(directory.resolve("version"), VERSION.encodeToByteArray())
        writeAtomically(directory.resolve("manifest.json"), rootBytes)
    }

    /**
     * Writes [bytes] to [target] through a temporary file that replaces it. The file gets the permissions of the
     * [target] it replaces, a new one those of the umask (like Skopeo and the `oci:` transport).
     */
    private fun writeAtomically(target: Path, bytes: ByteArray) {
        val tmp = createUmaskTempFile(directory, ".${target.fileName}.", ".part")
        try {
            Files.write(tmp, bytes)
            existingPosixPermissions(target)?.let { Files.setPosixFilePermissions(tmp, it) }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }

    private companion object {
        /**
         * Creates an empty temporary file in [directory] with the permissions of the umask: `Files.createTempFile`
         * always creates it with `0600`.
         */
        fun createUmaskTempFile(directory: Path, prefix: String, suffix: String): Path {
            while (true) {
                val candidate = directory.resolve("$prefix${ThreadLocalRandom.current().nextLong().toULong()}$suffix")
                try {
                    Files.newByteChannel(candidate, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).close()
                    return candidate
                } catch (_: FileAlreadyExistsException) {
                    // retry with another random name
                }
            }
        }

        /** The POSIX permissions of [target] if it exists on a POSIX file system, else `null`. */
        fun existingPosixPermissions(target: Path): Set<PosixFilePermission>? = try {
            if ("posix" in target.fileSystem.supportedFileAttributeViews() && Files.exists(target)) {
                Files.getPosixFilePermissions(target)
            } else {
                null
            }
        } catch (_: IOException) {
            null
        }

        /** The exact `version` file content of Skopeo's `dir:` transport, which it compares byte for byte. */
        const val VERSION = "Directory Transport Version: 1.1\n"
    }
}
