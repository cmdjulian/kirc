package de.cmdjulian.kirc.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.cmdjulian.kirc.NetworkException;
import de.cmdjulian.kirc.auth.CredentialProvider;
import de.cmdjulian.kirc.auth.Credentials;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.Digest;
import de.cmdjulian.kirc.model.ImageManifest;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.ManifestResponse;
import de.cmdjulian.kirc.model.MediaTypes;
import de.cmdjulian.kirc.model.Registry;
import de.cmdjulian.kirc.model.RepositoryRef;
import de.cmdjulian.kirc.transport.JdkHttpTransport;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The low-level client must be usable from Java, on virtual threads. */
class RegistryClientJavaTest {
    @Test
    void builder() {
        RegistryHosts hosts = RegistryHosts.builder()
                .insecure("myregistry:5000")
                .endpoint("docker.io", URI.create("https://mirror.example"))
                .build();
        try (RegistryClient client = RegistryClient.builder()
                .credentials(CredentialProvider.of("ghcr.io", Credentials.basic("user", "token")))
                .registryHosts(hosts)
                .userAgent("test/1.0")
                .maxAttempts(5)
                .connectTimeout(Duration.ofSeconds(5))
                .idleTimeout(Duration.ofSeconds(30))
                .responseTimeout(null)
                .maxParallelTransfers(8)
                .chunkSize(5L * 1024 * 1024)
                .build()) {
            assertThat(client.getMaxParallelTransfers()).isEqualTo(8);
        }
        try (JdkHttpTransport transport = JdkHttpTransport.create();
                RegistryClient client = RegistryClient.builder().transport(transport).build()) {
            assertThat(client).isNotNull();
        }
        RegistryClient.create().close();

        RepositoryRef repository = RepositoryRef.parse("ubuntu");
        assertThat(repository.toString()).isEqualTo("docker.io/library/ubuntu");
        assertThat(new RepositoryRef("localhost:5000", "a/b").withTag("v1"))
                .isEqualTo(ImageReference.parse("localhost:5000/a/b:v1"));
        assertThat(ImageReference.parse("ghcr.io/a/b:v1").getRepositoryRef()).isEqualTo(new RepositoryRef(new Registry("ghcr.io"), new de.cmdjulian.kirc.model.Repository("a/b")));

        BlobSource bytes = BlobSource.of("x".getBytes(StandardCharsets.UTF_8));
        assertThat(bytes.getSize()).isEqualTo(1L);
        assertThat(bytes.getDigest()).isEqualTo(Digest.of("x".getBytes(StandardCharsets.UTF_8)));
        BlobSource stream = BlobSource.of(() -> new ByteArrayInputStream(new byte[0]));
        assertThat(stream.getDigest()).isNull();
    }

    @Test
    void blockingCallsDeclareTheirCheckedExceptions() {
        // compiles only because the client declares InterruptedException and IOException (a port nobody listens on)
        Registry nowhere = new Registry("127.0.0.1:1");
        RepositoryRef repository = new RepositoryRef(nowhere, new de.cmdjulian.kirc.model.Repository("a/b"));
        try (RegistryClient client = RegistryClient.builder().maxAttempts(1).build()) {
            assertThatThrownBy(() -> client.ping(nowhere)).isInstanceOf(NetworkException.class);
            try {
                client.manifest(repository.withTag("v1"));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            } catch (NetworkException expected) {
                // nothing listens there
            }
            try {
                client.pushBlob(repository, BlobSource.of(() -> new ByteArrayInputStream(new byte[1])));
            } catch (IOException | InterruptedException e) {
                throw new AssertionError(e);
            } catch (NetworkException expected) {
                // nothing listens there
            }
        }
    }

    @Test
    @Tag("integration")
    void pushAndPullOnAVirtualThread(@TempDir Path dir) throws Exception {
        IntegrationRegistries.INSTANCE.assumeAvailable();
        IntegrationRegistries.Target target = IntegrationRegistries.Target.REGISTRY2_BASIC;
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = Thread.ofVirtual().start(() -> {
            try {
                run(target, dir);
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        thread.join();
        if (failure.get() != null) throw new AssertionError(failure.get());
    }

    private static void run(IntegrationRegistries.Target target, Path dir) throws Exception {
        try (RegistryClient client = RegistryClient.builder()
                .credentials(CredentialProvider.of(target.getRegistry().getValue(), Credentials.basic("kirc", "kirc-secret")))
                .build()) {
            assertThat(client.ping(target.getRegistry()).getAuthSchemes()).containsExactly("basic");
            RepositoryRef repository = target.repository("java");

            byte[] config = "{\"architecture\":\"amd64\",\"os\":\"linux\"}".getBytes(StandardCharsets.UTF_8);
            Path layerFile = Files.write(dir.resolve("layer"), new byte[300_000]);
            PushedBlob configBlob = client.pushBlob(repository, BlobSource.of(config));
            PushedBlob layer = client.pushBlob(repository, BlobSource.of(layerFile));
            assertThat(layer.getOutcome()).isEqualTo(PushedBlob.Outcome.UPLOADED);

            byte[] manifest = new ImageManifest(
                    MediaTypes.OCI_MANIFEST,
                    new Descriptor(MediaTypes.OCI_CONFIG, configBlob.getDigest(), config.length),
                    List.of(new Descriptor(MediaTypes.OCI_LAYER_TAR, layer.getDigest(), layer.getSize())))
                    .encode();
            PushedManifest pushed = client.putManifest(repository.withTag("v1"), manifest, MediaTypes.OCI_MANIFEST);

            ManifestResponse fetched = client.manifest(repository.withTag("v1"));
            assertThat(fetched.getDigest()).isEqualTo(pushed.getDigest());
            assertThat(client.headManifest(repository.withDigest(pushed.getDigest()))).isNotNull();
            assertThat(client.tags(repository)).containsExactly("v1");

            try (InputStream input = client.blob(repository, layer.getDigest())) {
                assertThat(input.readAllBytes()).hasSize(300_000);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            client.blob(repository, layer.getDigest(), out);
            assertThat(out.size()).isEqualTo(300_000);
            Integer read = client.blob(repository, configBlob.getDigest(), input -> input.readAllBytes().length);
            assertThat(read).isEqualTo(config.length);

            client.deleteManifest(repository.withTag("v1"));
            assertThat(client.headManifest(repository.withTag("v1"))).isNull();
        }
    }
}
