package de.cmdjulian.kirc.archive

import de.cmdjulian.kirc.archive.ArchiveBuilder.Saved
import de.cmdjulian.kirc.image.ImageBuilder
import de.cmdjulian.kirc.model.ImageConfig
import de.cmdjulian.kirc.model.ImageManifest
import de.cmdjulian.kirc.model.MediaTypes
import de.cmdjulian.kirc.model.Platform
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** A legacy archive whose manifest.json lists a foreign layer that is not in the tar, as kirc's LEGACY export writes it. */
class ImageArchiveForeignLayerTest {
    @Test
    fun `legacy archive with a foreign layer described only by LayerSources opens`(@TempDir dir: Path) {
        val image =
            ImageBuilder.image(Platform("windows", "amd64"), layers = listOf(ImageBuilder.layer("base"), ImageBuilder.layer("app")))
        val entries = ArchiveBuilder.legacy(Saved(image, "app:v1"), layerSources = true)
        val entry = ArchiveJson.manifest(entries.getValue("manifest.json"), "test").single()
        val foreignDiffId = ImageConfig.parse(image.blobs.getValue(ImageManifest.parse(image.manifestBytes()).config.digest)).rootfs.diffIds
            .first()
        val sources = entry.layerSources!!.mapValues { (k, v) ->
            if (k == foreignDiffId) v.copy(mediaType = MediaTypes.DOCKER_FOREIGN_LAYER_GZIP) else v
        }
        // like ArchiveWriter in LEGACY format: the foreign layer stays in Layers and LayerSources but its file is not written
        entries.remove(entry.layers.first())
        entries["manifest.json"] =
            ArchiveJson.encodeManifest(listOf(ManifestJsonEntry(entry.config, entry.repoTags, entry.layers, sources)))

        ImageArchive.open(ArchiveBuilder.write(dir, "foreign.tar", ArchiveBuilder.tar(entries))).use { archive ->
            val layers = archive.metadata(Platform("windows", "amd64")).imageManifest.layers
            layers.first().mediaType shouldBe MediaTypes.DOCKER_FOREIGN_LAYER_GZIP
            layers.first().digest shouldBe sources.getValue(foreignDiffId).digest
        }
    }
}
