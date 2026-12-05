package de.cmdjulian.kirc.reactor;

import static org.assertj.core.api.Assertions.assertThat;

import de.cmdjulian.kirc.archive.ArchiveOption;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.ArchiveFormat;
import de.cmdjulian.kirc.image.Compression;
import de.cmdjulian.kirc.image.FakeRegistry;
import de.cmdjulian.kirc.image.ImageBuilder;
import de.cmdjulian.kirc.image.PlatformFilter;
import de.cmdjulian.kirc.image.ProgressEvent;
import de.cmdjulian.kirc.image.ResolvedImage;
import de.cmdjulian.kirc.image.TestImage;
import de.cmdjulian.kirc.image.TransferOption;
import de.cmdjulian.kirc.image.TransferResult;
import de.cmdjulian.kirc.model.Digest;
import de.cmdjulian.kirc.model.ImageManifest;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Platform;
import java.io.InputStream;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The Reactor facade from Java, a compile-time proof of its Java surface: the {@code KircReactor.reactive(client)}
 * factory, try-with-resources, {@code Mono<Void>}, a {@code BlobReader} lambda, operation options as trailing varargs
 * (with a {@code ProgressListener} lambda) and the static {@code ReactiveImageArchive.open} with options and
 * {@code Flux.usingWhen}.
 */
@Timeout(60)
class ReactiveJavaApiTest {
    private static final Platform AMD64 = new Platform("linux", "amd64");

    @Test
    void reactiveFacadeFromJava(@TempDir Path dir) {
        try (FakeRegistry registry = new FakeRegistry()) {
            TestImage image = ImageBuilder.INSTANCE.image(AMD64, List.of(ImageBuilder.INSTANCE.layer("layer", Compression.GZIP)));
            registry.put("app", image, "v1");
            ImageReference reference = registry.reference("app:v1");
            RegistryClient blocking = RegistryClient.builder()
                    .registryHosts(RegistryHosts.builder().endpoint(registry.getRegistry(), registry.getServer().getBase()).build())
                    .build();

            try (ReactiveRegistryClient client = KircReactor.reactive(blocking)) {
                ReactiveImageOperations images = client.images();
                assertThat(images.exists(reference).block()).isTrue();
                ResolvedImage resolved = images.resolve(reference, AMD64).block();
                assertThat(resolved.getDigest()).isEqualTo(image.getDigest());

                Digest config = ImageManifest.Companion.parse(image.manifestBytes(image.getDigest())).getConfig().getDigest();
                byte[] bytes = client.blob(registry.repository("app"), config, InputStream::readAllBytes).block();
                assertThat(bytes).isEqualTo(image.getBlobs().get(config));

                AtomicInteger completed = new AtomicInteger();
                TransferResult pulled = images.pull(reference, dir.resolve("layout"), PlatformFilter.all(), TransferOption.parallelism(2),
                        TransferOption.progress(event -> {
                            if (event.getKind() == ProgressEvent.Kind.COMPLETED) completed.incrementAndGet();
                        })).block();
                assertThat(pulled.getDigest()).isEqualTo(image.getDigest());
                assertThat(completed).hasValue(pulled.getBlobs().size());

                Path file = dir.resolve("app.tar.gz");
                TransferResult exported = images.export(reference, file, ArchiveFormat.OCI, Compression.GZIP).block();
                assertThat(exported.getDigest()).isEqualTo(image.getDigest());

                String digest = Flux.usingWhen(
                        ReactiveImageArchive.open(file, ArchiveOption.maxEntries(1_000), ArchiveOption.NO_DIFF_ID_VERIFICATION),
                        archive -> {
                            Mono<Void> verified = archive.verify();
                            return verified.then(archive.metadata()).map(metadata -> metadata.getManifest().getDigest().toString());
                        },
                        archive -> Mono.fromRunnable(archive::close))
                    .blockFirst();
                assertThat(digest).isEqualTo(image.getDigest().toString());

                assertThat(client.headManifest(registry.reference("app:missing")).blockOptional()).isEmpty();
            }
        }
    }
}
