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
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.ClosedByInterruptException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The files of an OCI image layout directory. */
internal object OciLayout {
    const val LAYOUT_FILE = "oci-layout"
    const val INDEX_FILE = "index.json"
    const val LAYOUT_CONTENT = """{"imageLayoutVersion":"1.0.0"}"""

    fun blobPath(directory: Path, digest: Digest): Path = directory.resolve("blobs").resolve(digest.algorithm.value).resolve(digest.hex)

    /**
     * Writes [target] through a temporary file next to the file it names that replaces that file once [write] is
     * done; see [atomicTarget] for symbolic links and for the targets that are written directly.
     */
    fun writeAtomically(target: Path, write: (OutputStream) -> Unit) {
        val absolute = target.toAbsolutePath()
        val file = atomicTarget(absolute)
        if (file == null) {
            try {
                Files.newOutputStream(absolute).use(write)
            } catch (e: ClosedByInterruptException) {
                throw InterruptedException(e.message).apply { initCause(e) }
            }
            return
        }
        Files.createDirectories(file.parent)
        val existingPerms = existingPosixPermissions(file)
        val temp = createTempFileFor(file)
        try {
            Files.newOutputStream(temp).use(write)
            if (existingPerms != null) Files.setPosixFilePermissions(temp, existingPerms)
            moveReplacing(temp, file)
        } catch (e: ClosedByInterruptException) {
            throw InterruptedException(e.message).apply { initCause(e) }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /**
     * The file an atomic write of [target] (absolute) replaces: [target] itself, or the end of its chain of symbolic
     * links, so the links are kept and the file they point to is replaced. `null` if [target] is to be written directly
     * instead: it exists and is neither a regular file nor a directory (a pipe such as `/dev/fd/63` or a device such as
     * `/dev/null`), or one of its links points into `/proc` (`/dev/stdout` → `/proc/self/fd/1`, an open file
     * descriptor). A temporary file would land in `/dev` or `/proc` then and replace the link, pipe or device node.
     * Link targets are not normalized: a `..` after a linked directory is the OS's to resolve, not to drop lexically.
     */
    fun atomicTarget(target: Path): Path? {
        if (Files.exists(target) && !Files.isRegularFile(target) && !Files.isDirectory(target)) return null
        var file = target
        repeat(MAX_SYMLINK_HOPS) {
            if (!Files.isSymbolicLink(file)) return file
            file = file.resolveSibling(Files.readSymbolicLink(file)).toAbsolutePath()
            if (file.startsWith(PROC)) return null
        }
        throw FileSystemException(target.toString(), null, "too many levels of symbolic links")
    }

    /**
     * Creates the empty temporary file `.<name>.<token>.part` next to [target] honoring the process umask. `<name>` is
     * the file name of [target] cut to [TEMP_NAME_BYTES] UTF-8 bytes, so the temporary name stays within the usual
     * 255-byte limit whenever [target]'s is.
     */
    fun createTempFileFor(target: Path): Path {
        val name = target.fileName.toString()
        var end = 0
        var bytes = 0
        while (end < name.length) {
            val codePoint = name.codePointAt(end)
            val size = String(Character.toChars(codePoint)).encodeToByteArray().size
            if (bytes + size > TEMP_NAME_BYTES) break
            bytes += size
            end += Character.charCount(codePoint)
        }
        return createUmaskTempFile(target.parent, ".${name.substring(0, end)}.", ".part")
    }

    /** Creates an empty temporary file in [directory] honoring the process umask. */
    fun createUmaskTempFile(directory: Path, prefix: String, suffix: String): Path {
        while (true) {
            val token = ThreadLocalRandom.current().nextLong().toULong().toString()
            val candidate = directory.resolve("$prefix$token$suffix")
            try {
                Files.newByteChannel(candidate, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).close()
                return candidate
            } catch (_: FileAlreadyExistsException) {
                // retry with another random token
            }
        }
    }

    /** Returns the POSIX permissions of [target] if it exists on a POSIX filesystem, or `null`. */
    fun existingPosixPermissions(target: Path): Set<PosixFilePermission>? = try {
        if ("posix" in target.fileSystem.supportedFileAttributeViews() && Files.exists(target)) {
            Files.getPosixFilePermissions(target)
        } else {
            null
        }
    } catch (_: IOException) {
        null
    }

    /** Moves [temp] onto [target], atomically when the filesystem supports it. */
    fun moveReplacing(temp: Path, target: Path) {
        try {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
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

    /** The most bytes of a target's file name kept in the name of its temporary file. */
    private const val TEMP_NAME_BYTES = 64

    /** The most symbolic links [atomicTarget] follows, Linux's limit. */
    private const val MAX_SYMLINK_HOPS = 40

    private val PROC: Path = Path.of("/proc")
}

/**
 * [ImageSink.ociLayout]. Creating it touches nothing; the directory and `oci-layout` are created by the first write.
 * The read-modify-write of `index.json` holds a lock shared by all sinks of the same directory in this JVM (writers
 * in other processes are not coordinated).
 */
internal class OciLayoutSink(private val directory: Path) : ImageSink {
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

    /**
     * Throws [IllegalArgumentException] unless [reference] can be stored by name; checked before a pull or copy
     * writes anything, and again by [finish].
     */
    fun requireStorable(reference: ImageReference) = reference.requireSavableFullName()

    override fun finish(reference: ImageReference, root: Descriptor) {
        requireStorable(reference)
        createLayout()
        withDirectoryLock(directory) {
            val indexFile = directory.resolve(OciLayout.INDEX_FILE)
            val existing = if (Files.exists(indexFile)) ImageIndex.parse(Files.readAllBytes(indexFile)) else null
            val name = reference.toString()
            val annotations = buildMap {
                // the source's own names are stale: the image is named after [reference] only
                putAll(root.annotations - Annotations.REF_NAME - Annotations.CONTAINERD_IMAGE_NAME)
                put(Annotations.CONTAINERD_IMAGE_NAME, name)
                reference.tag?.let { put(Annotations.REF_NAME, it.value) }
            }
            val entry = root.copy(annotations = annotations)
            val others = existing?.manifests.orEmpty().filter { it.annotations[Annotations.CONTAINERD_IMAGE_NAME] != name }
            val index =
                (existing ?: ImageIndex(MediaTypes.OCI_INDEX, emptyList())).copy(
                    mediaType = MediaTypes.OCI_INDEX,
                    manifests = others + entry,
                )
            OciLayout.writeAtomically(indexFile) { it.write(index.encode()) }
        }
    }

    override fun toString(): String = "OciLayoutSink($directory)"

    private class LockEntry {
        val lock = ReentrantLock()
        var refs = 0
    }

    internal companion object {
        /** The `index.json` lock of every layout directory currently finishing in this JVM. */
        private val locks = ConcurrentHashMap<Path, LockEntry>()

        /** The number of directories with a live lock entry (for tests: entries must not outlive their sinks). */
        internal fun lockCount(): Int = locks.size

        internal fun realKey(directory: Path): Path = try {
            directory.toRealPath()
        } catch (_: IOException) {
            directory.toAbsolutePath().normalize()
        }

        internal fun <T> withDirectoryLock(directory: Path, block: () -> T): T {
            val key = realKey(directory)
            val entry = locks.compute(key) { _, existing ->
                (existing ?: LockEntry()).also { it.refs++ }
            }!!
            try {
                return entry.lock.withLock(block)
            } finally {
                locks.computeIfPresent(key) { _, existing ->
                    if (existing === entry && --existing.refs == 0) null else existing
                }
            }
        }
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
            entries.singleOrNull { it.annotations[Annotations.CONTAINERD_IMAGE_NAME] == name }?.let { return it }
            val matches = entries.filter {
                it.annotations[Annotations.REF_NAME] == name || it.annotations[Annotations.CONTAINERD_IMAGE_NAME] == name
            }
            return when (matches.size) {
                0 -> throw IllegalArgumentException("no image named $name in $directory, available: ${names(entries)}")

                1 -> matches.single()

                else -> throw IllegalArgumentException(
                    "$name names ${matches.size} images in $directory, name the one to use: ${names(matches)}",
                )
            }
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

    override fun toString(): String = "OciLayoutSource($directory${name?.let { ", $it" }.orEmpty()})"
}

/** Throws a [CorruptArchiveException] with [message] and [cause]. */
internal fun corrupt(message: String, cause: Throwable? = null): Nothing = throw CorruptArchiveException(message, cause)
