package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.DigestMismatchException
import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.Compression
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.image.TestLayer
import de.cmdjulian.kirc.model.Platform
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * F33: verify() deduplicates layers by blob digest, so the diff id a second image's config lists for a shared layer
 * is never checked, while pushing that image (which checks every (layer, diff id) pair) rejects it.
 */
class ArchiveVerifySharedLayerTest {
    @Test
    fun `verify checks the diff id every config lists for a shared layer`(@TempDir dir: Path) {
        val good = ImageBuilder.layer("shared", Compression.GZIP)
        val other = ImageBuilder.layer("other", Compression.GZIP)
        // same layer blob, but the second image's config claims the diff id of another layer
        val lying = TestLayer(good.bytes, other.diffId, good.mediaType, good.tar)
        val one = ImageBuilder.image(Platform("linux", "amd64"), layers = listOf(good))
        val two = ImageBuilder.image(Platform("linux", "arm64"), layers = listOf(lying))
        val tar = ArchiveBuilder.tar(ArchiveBuilder.oci(Saved(one, "one:v1"), Saved(two, "two:v1")))
        ImageArchive.open(ArchiveBuilder.write(dir, "image.tar", tar)).use { archive ->
            // what a push of image two checks (ArchiveImageSource.plan -> verifyLayers(diffIds(graph))): it fails
            val twoImage = archive.image("two:v1")
            shouldThrow<DigestMismatchException> {
                archive.verifyLayers(archive.diffIds(twoImage.graph()))
            }.message shouldContain "diff id"
            // so verify(), documented to check every layer of every image against the diff id its config lists, must too
            withClue("verify() accepted an archive whose image two push rejects") {
                shouldThrow<DigestMismatchException> { archive.verify() }.message shouldContain "diff id"
            }
        }
    }
}
