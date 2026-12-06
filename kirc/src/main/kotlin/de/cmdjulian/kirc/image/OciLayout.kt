package de.cmdjulian.kirc.image

import de.cmdjulian.kirc.CorruptArchiveException
import de.cmdjulian.kirc.InvalidManifestException
import de.cmdjulian.kirc.client.BlobSource
import de.cmdjulian.kirc.model.Annotations
import de.cmdjulian.kirc.model.Descriptor
import de.cmdjulian.kirc.model.Digest
import de.cmdjulian.kirc.model.ImageIndex
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.ManifestResponse
import de.cmdjulian.kirc.model.MediaTypes
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.ClosedByInterruptException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The files of an OCI image layout directory. */
internal object OciLayout {
    const val LAYOUT_FILE = "oci-layout"
    const val INDEX_FILE = "index.json"
    const val LAYOUT_CONTENT = """{"imageLayoutVersion":"1.0.0"}"""

    fun blobPath(directory: Path, digest: Digest): Path = directory.resolve("blobs").resolve(digest.algorithm.value).resolve(digest.hex)

    /** Writes [target] through a temporary file in the same directory that replaces it once [write] is done. */
    fun writeAtomically(target: Path, write: (OutputStream) -> Unit) {
        Files.createDirectories(target.parent)
        val temp = Files.createTempFile(target.parent, ".${target.fileName}.", ".part")
        try {
            Files.newOutputStream(temp).use(write)
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: ClosedByInterruptException) {
            throw InterruptedException(e.message).apply { initCause(e) }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** Copies [input] to [output] through a fixed buffer. */
    fun copy(input: InputStream, output: OutputStream): Long {
        val buffer = ByteArray(BUFFER_SIZE)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) return total
            output.write(buffer, 0, read)
            total += read
        }
    }

    const val BUFFER_SIZE = 64 * 1024
}

/**
 * [ImageSink.ociLayout]. Creating it touches nothing; the directory and `oci-layout` are created by the first write.
 * The read-modify-write of `index.json` holds a lock shared by all sinks of the same directory in this JVM (writers
 * in other processes are not coordinated).
 */
internal class OciLayoutSink(private val directory: Path) : ImageSink {
    private val lock = locks.computeIfAbsent(directory.toAbsolutePath().normalize()) { ReentrantLock() }

    @Volatile
    private var created = false

    private fun createLayout() {
        if (created) return
        Files.createDirectories(directory.resolve("blobs"))
        val layout = directory.resolve(OciLayout.LAYOUT_FILE)
        if (!Files.exists(layout)) OciLayout.writeAtomically(layout) { it.write(OciLayout.LAYOUT_CONTENT.encodeToByteArray()) }
        created = true
    }

    override fun contains(descriptor: Descriptor): Boolean {
        val path = OciLayout.blobPath(directory, descriptor.digest)
        return Files.isRegularFile(path) && Files.size(path) == descriptor.size
    }

    override fun writeBlob(descriptor: Descriptor, content: InputStream) {
        createLayout()
        OciLayout.writeAtomically(OciLayout.blobPath(directory, descriptor.digest)) { OciLayout.copy(content, it) }
    }

    override fun writeManifest(descriptor: Descriptor, bytes: ByteArray) {
        createLayout()
        val path = OciLayout.blobPath(directory, descriptor.digest)
        if (Files.isRegularFile(path) && Files.size(path) == bytes.size.toLong()) return
        OciLayout.writeAtomically(path) { it.write(bytes) }
    }

    override fun finish(reference: ImageReference, root: Descriptor) = lock.withLock {
        createLayout()
        val indexFile = directory.resolve(OciLayout.INDEX_FILE)
        val existing = if (Files.exists(indexFile)) ImageIndex.parse(Files.readAllBytes(indexFile)) else null
        val name = reference.toString()
        val annotations = buildMap {
            putAll(root.annotations)
            put(Annotations.CONTAINERD_IMAGE_NAME, name)
            reference.tag?.let { put(Annotations.REF_NAME, it.value) }
        }
        val entry = root.copy(annotations = annotations)
        val others = existing?.manifests.orEmpty().filter { it.annotations[Annotations.CONTAINERD_IMAGE_NAME] != name }
        val index =
            (existing ?: ImageIndex(MediaTypes.OCI_INDEX, emptyList())).copy(mediaType = MediaTypes.OCI_INDEX, manifests = others + entry)
        OciLayout.writeAtomically(indexFile) { it.write(index.encode()) }
    }

    override fun toString(): String = "OciLayoutSink($directory)"

    private companion object {
        /** The `index.json` lock of every layout directory written in this JVM. */
        val locks = ConcurrentHashMap<Path, ReentrantLock>()
    }
}

/** [ImageSource.ociLayout]. */
internal class OciLayoutSource(private val directory: Path, private val name: String?) : ImageSource {
    override fun root(): Descriptor {
        if (!Files.isRegularFile(directory.resolve(OciLayout.LAYOUT_FILE))) {
            corrupt(
                "$directory is no OCI image layout: ${OciLayout.LAYOUT_FILE} missing",
            )
        }
        val indexFile = directory.resolve(OciLayout.INDEX_FILE)
        val index = try {
            ImageIndex.parse(Files.readAllBytes(indexFile))
        } catch (_: NoSuchFileException) {
            corrupt("$directory is no OCI image layout: ${OciLayout.INDEX_FILE} missing")
        } catch (e: InvalidManifestException) {
            corrupt("$indexFile is invalid: ${e.message}", e)
        }
        val entries = index.manifests
        if (name != null) {
            return entries.firstOrNull {
                it.annotations[Annotations.REF_NAME] == name || it.annotations[Annotations.CONTAINERD_IMAGE_NAME] == name
            }
                ?: throw IllegalArgumentException("no image named $name in $directory, available: ${names(entries)}")
        }
        return entries.singleOrNull()
            ?: throw IllegalArgumentException("$directory holds ${entries.size} images, name the one to push: ${names(entries)}")
    }

    private fun names(entries: List<Descriptor>): String = entries.joinToString { entry ->
        entry.annotations[Annotations.CONTAINERD_IMAGE_NAME] ?: entry.annotations[Annotations.REF_NAME] ?: entry.digest.toString()
    }

    override fun manifest(descriptor: Descriptor): ByteArray {
        val path = OciLayout.blobPath(directory, descriptor.digest)
        try {
            val size = Files.size(path)
            if (size > ManifestResponse.MAX_SIZE) throw InvalidManifestException("manifest ${descriptor.digest} too large: $size bytes")
            return Files.readAllBytes(path)
        } catch (e: NoSuchFileException) {
            corrupt("manifest ${descriptor.digest} missing in $directory", e)
        }
    }

    override fun blob(descriptor: Descriptor): BlobSource {
        val path = OciLayout.blobPath(directory, descriptor.digest)
        try {
            return BlobSource.of(path, descriptor.digest)
        } catch (e: NoSuchFileException) {
            corrupt("blob ${descriptor.digest} missing in $directory", e)
        }
    }

    override fun toString(): String = "OciLayoutSource($directory${name?.let { ", $it" } ?: ""})"
}

/** Throws a [CorruptArchiveException] with [message] and [cause]. */
internal fun corrupt(message: String, cause: Throwable? = null): Nothing = throw CorruptArchiveException(message, cause)
