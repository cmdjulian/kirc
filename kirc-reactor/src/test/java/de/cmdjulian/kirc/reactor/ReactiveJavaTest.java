package de.cmdjulian.kirc.reactor;

import static org.assertj.core.api.Assertions.assertThat;

import de.cmdjulian.kirc.archive.Compression;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.FakeRegistry;
import de.cmdjulian.kirc.image.ImageBuilder;
import de.cmdjulian.kirc.image.ResolvedImage;
import de.cmdjulian.kirc.image.TestImage;
import de.cmdjulian.kirc.image.TransferResult;
import de.cmdjulian.kirc.model.Digest;
import de.cmdjulian.kirc.model.ImageManifest;
import de.cmdjulian.kirc.model.Platform;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * The Reactor facade from Java: the {@code KircReactor.reactive(client)} factory, try-with-resources, {@code Mono<Void>},
 * a {@code BlobReader} lambda and the static {@code ReactiveImageArchive.open} with {@code Flux.usingWhen}.
 */
@Timeout(60)
class ReactiveJavaTest {
    private static final Platform AMD64 = new Platform("linux", "amd64");

    @Test
    void reactiveFacadeFromJava(@TempDir Path dir) throws Exception {
        try (FakeRegistry registry = new FakeRegistry()) {
            TestImage image = ImageBuilder.INSTANCE.image(AMD64, List.of(ImageBuilder.INSTANCE.layer("layer", Compression.GZIP)));
            registry.put("app", image, "v1");
            String reference = "%s/app:v1".formatted(registry.getRegistry());
            RegistryClient blocking = RegistryClient.builder()
                    .registryHosts(RegistryHosts.builder().endpoint(registry.getRegistry(), registry.getServer().getBase()).build())
                    .build();

            try (ReactiveRegistryClient client = KircReactor.reactive(blocking)) {
                ReactiveImageOperations images = client.images();
                assertThat(images.exists(reference).block()).isTrue();
                ResolvedImage resolved = images.resolve(reference, AMD64).block();
                assertThat(resolved.getDigest()).isEqualTo(image.getDigest());

                Digest config = ImageManifest.Companion.parse(image.manifestBytes(image.getDigest())).getConfig().getDigest();
                byte[] bytes = client.blob(registry.repository("app"), config, in -> in.readAllBytes()).block();
                assertThat(bytes).isEqualTo(image.getBlobs().get(config));

                Path file = dir.resolve("app.tar");
                TransferResult exported = images.export(reference, file).block();
                assertThat(exported.getDigest()).isEqualTo(image.getDigest());

                String digest = Flux.usingWhen(
                        ReactiveImageArchive.open(file),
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
