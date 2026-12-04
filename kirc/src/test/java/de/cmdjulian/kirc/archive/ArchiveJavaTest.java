package de.cmdjulian.kirc.archive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.cmdjulian.kirc.CorruptArchiveException;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.FakeRegistry;
import de.cmdjulian.kirc.image.ImageBuilder;
import de.cmdjulian.kirc.image.ExportOptions;
import de.cmdjulian.kirc.image.ImageOperations;
import de.cmdjulian.kirc.image.PlatformFilter;
import de.cmdjulian.kirc.image.PushOptions;
import de.cmdjulian.kirc.image.TestImage;
import de.cmdjulian.kirc.image.TransferResult;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Platform;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Archives must be usable from Java: factories, options builders, enums, export and import. */
class ArchiveJavaTest {
    @Test
    void exportAndImport(@TempDir Path dir) throws Exception {
        try (FakeRegistry registry = new FakeRegistry();
                RegistryClient client = RegistryClient.builder()
                        .registryHosts(RegistryHosts.builder().endpoint(registry.getRegistry(), registry.getServer().getBase()).build())
                        .build()) {
            TestImage image = ImageBuilder.INSTANCE.multiPlatform(false, true);
            registry.put("app", image, "v1");
            ImageOperations images = client.images();
            ImageReference reference = registry.reference("app:v1");

            ExportOptions options = ExportOptions.builder()
                    .format(ArchiveFormat.DOCKER_25)
                    .compression(Compression.ZSTD)
                    .platforms(PlatformFilter.all())
                    .progress(event -> { })
                    .build();
            Path file = dir.resolve("app.tar.zst");
            TransferResult exported = images.export(reference, file, options);
            assertThat(exported.getDigest()).isEqualTo(image.getDigest());
            List<TransferResult> both = images.export(List.of(reference, reference), dir.resolve("both.tar"), options);
            assertThat(both).hasSize(2);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            images.export(reference.toString(), out, ExportOptions.builder().format(ArchiveFormat.LEGACY).build());

            try (ImageArchive archive = ImageArchive.open(file, ArchiveOptions.builder().verifyDiffIds(true).maxZstdWindow(64L << 20).maxEntries(1000).build())) {
                assertThat(archive.getFormat()).isEqualTo(ArchiveFormat.DOCKER_25);
                assertThat(archive.getCompression()).isEqualTo(Compression.ZSTD);
                assertThat(archive.repoTags()).containsExactly(reference.getFamiliarString());
                ImageArchive.ArchiveImage only = archive.image();
                assertThat(only.getReference()).isEqualTo(reference);
                ArchiveMetadata metadata = only.metadata(new Platform("linux", "arm64"));
                assertThat(metadata.getPlatform()).isEqualTo(new Platform("linux", "arm64"));
                assertThat(metadata.getIndex().getDigest()).isEqualTo(image.getDigest());
                byte[] config = archive.blob(metadata.getConfigDigest(), InputStream::readAllBytes);
                assertThat(config).isEqualTo(metadata.getConfig().bytes());
                archive.verify();

                TransferResult pushed = images.push(registry.reference("copy:v1"), archive.source(),
                        PushOptions.builder().layerCompression(Compression.GZIP).build());
                assertThat(pushed.getDigest()).isEqualTo(image.getDigest());
            }

            try (ImageArchive legacy = ImageArchive.open(new ByteArrayInputStream(out.toByteArray()))) {
                assertThat(legacy.getFormat()).isEqualTo(ArchiveFormat.LEGACY);
                assertThat(legacy.metadata().getRepoTags()).containsExactly(reference.getFamiliarString());
            }
            assertThat(images.push(registry.reference("path:v1"), file).getDigest()).isEqualTo(image.getDigest());
        }
    }

    @Test
    void corruptArchives(@TempDir Path dir) throws IOException {
        Path file = Files.write(dir.resolve("broken.tar"), new byte[] {1, 2, 3});
        assertThatThrownBy(() -> ImageArchive.open(file)).isInstanceOf(CorruptArchiveException.class);
        assertThat(ArchiveOptions.DEFAULT.getVerifyDiffIds()).isTrue();
        assertThat(ExportOptions.DEFAULT.getFormat()).isEqualTo(ArchiveFormat.DOCKER_25);
        assertThat(PushOptions.DEFAULT.getLayerCompression()).isEqualTo(Compression.GZIP);
    }
}
