package de.cmdjulian.kirc.cli

import com.github.ajalt.clikt.command.parse
import de.cmdjulian.kirc.archive.ImageArchive
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** `kirc copy` picks the compression of an archive destination from its name, for every spelling it accepts as an archive. */
class CopyArchiveCompressionTest {
    @Test
    fun `an archive destination is compressed as its name says`(@TempDir dir: Path): Unit = runBlocking {
        MiniRegistry().use { registry ->
            registry.tagImage("app", "v1", Platform("linux", "amd64"))
            mapOf(
                "out.tar" to Compression.NONE,
                "out.tar.gz" to Compression.GZIP,
                "out.tgz" to Compression.GZIP,
                "out.tar.zst" to Compression.ZSTD,
                "out.tar.zstd" to Compression.ZSTD,
                "out.tzst" to Compression.ZSTD,
                "OUT.TAR.ZSTD" to Compression.ZSTD,
            ).forEach { (name, compression) ->
                val target = dir.resolve(name)
                CopyCommand().parse(listOf("--quiet", "docker://${registry.authority}/app:v1", target.toString()))
                withClue(name) { ImageArchive.open(target).use { it.compression } shouldBe compression }
            }
        }
    }
}
