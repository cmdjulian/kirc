package de.cmdjulian.kirc.image

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class OciLayoutPermissionsTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a new file written atomically gets the umask-based mode of a plainly created file`() {
        assumeTrue("posix" in FileSystems.getDefault().supportedFileAttributeViews())
        // a file created the normal way honours the process umask (e.g. rw-r--r-- under umask 022)
        val plain = directory.resolve("plain")
        Files.newOutputStream(plain).use { it.write(1) }

        val written = directory.resolve("index.json")
        OciLayout.writeAtomically(written) { it.write(1) }

        Files.getPosixFilePermissions(written) shouldBe Files.getPosixFilePermissions(plain)
    }

    @Test
    fun `replacing an existing file keeps its permissions`() {
        assumeTrue("posix" in FileSystems.getDefault().supportedFileAttributeViews())
        val target = directory.resolve("app.tar")
        Files.newOutputStream(target).use { it.write(1) }
        val mode = PosixFilePermissions.fromString("rw-r--r--")
        Files.setPosixFilePermissions(target, mode)

        OciLayout.writeAtomically(target) { it.write(2) }

        Files.getPosixFilePermissions(target) shouldBe mode
    }
}
