package de.cmdjulian.kirc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

import com.sun.net.httpserver.HttpServer;
import de.cmdjulian.kirc.archive.ImageArchive;
import de.cmdjulian.kirc.auth.CredentialProvider;
import de.cmdjulian.kirc.auth.Credentials;
import de.cmdjulian.kirc.client.BlobSource;
import de.cmdjulian.kirc.client.PushedBlob;
import de.cmdjulian.kirc.client.PushedManifest;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.docker.CredentialHelper;
import de.cmdjulian.kirc.docker.DockerConfig;
import de.cmdjulian.kirc.docker.DockerConfigCredentialProvider;
import de.cmdjulian.kirc.image.FakeRegistry;
import de.cmdjulian.kirc.image.ImageBuilder;
import de.cmdjulian.kirc.image.PlatformFilter;
import de.cmdjulian.kirc.image.TestImage;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.Digest;
import de.cmdjulian.kirc.model.DigestingInputStream;
import de.cmdjulian.kirc.model.DigestingOutputStream;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.ManifestResponse;
import de.cmdjulian.kirc.model.MediaTypes;
import de.cmdjulian.kirc.model.Platform;
import de.cmdjulian.kirc.model.PlatformMatcher;
import de.cmdjulian.kirc.model.Registry;
import de.cmdjulian.kirc.model.Repository;
import de.cmdjulian.kirc.model.RepositoryRef;
import de.cmdjulian.kirc.model.Tag;
import de.cmdjulian.kirc.transport.Headers;
import de.cmdjulian.kirc.transport.HttpRequest;
import de.cmdjulian.kirc.transport.HttpResponse;
import de.cmdjulian.kirc.transport.HttpTransport;
import de.cmdjulian.kirc.transport.JdkHttpTransport;
import de.cmdjulian.kirc.transport.RegistryHosts;
import de.cmdjulian.kirc.transport.RequestBody;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Java surface of kirc's low-level API, next to {@link KircJavaApiTest}: the {@link RegistryClient} operations,
 * a Java {@link HttpTransport}, Docker config files, digests and their streams. Like that test it is mainly a
 * compile-time proof: the {@code catch} clauses of checked exceptions compile only while the members declare them
 * ({@code @Throws}), and the static calls only while they are {@code @JvmStatic}/{@code @JvmOverloads}.
 */
class KircJavaLowLevelApiTest {
    private static final byte[] CONTENT = "hello world".getBytes(StandardCharsets.UTF_8);

    /** A transport written in Java: it counts the exchanges and reads every getter of the response. */
    private static final class CountingTransport implements HttpTransport {
        private final HttpTransport delegate = JdkHttpTransport.create();
        private final AtomicInteger exchanges = new AtomicInteger();

        @Override
        public HttpResponse execute(HttpRequest request) throws IOException, InterruptedException {
            HttpResponse response = delegate.execute(request);
            exchanges.incrementAndGet();
            assertThat(response.getStatus()).isBetween(100, 599);
            assertThat(response.getHeaders()).isNotNull();
            return new HttpResponse(response.getStatus(), response.getHeaders(), response.getBody());
        }

        @Override
        public void close() {
            delegate.close();
        }
    }

    @Test
    void registryClientOperations(@TempDir Path dir) throws Exception {
        try (FakeRegistry registry = new FakeRegistry();
                CountingTransport transport = new CountingTransport();
                RegistryClient client = RegistryClient.builder()
                        .transport(transport)
                        .registryHosts(RegistryHosts.builder().endpoint(registry.getRegistry(), registry.getServer().getBase()).build())
                        .build()) {
            RepositoryRef repository = registry.repository("java");
            TestImage image = ImageBuilder.INSTANCE.multiPlatform(false, false);
            registry.put("java", image, "v1");
            ImageReference v1 = repository.withTag(new Tag("v1"));

            try {
                assertThat(client.tags(repository)).contains("v1");

                ManifestResponse index = client.manifest(v1);
                assertThat(index.getDigest()).isEqualTo(image.getRoot().getDigest());
                assertThat(MediaTypes.isIndex(index.getMediaType())).isTrue();
                Descriptor head = client.headManifest(v1);
                assertThat(head).isNotNull();
                assertThat(head.getDigest()).isEqualTo(index.getDigest());
                assertThat(client.headManifest(repository.withTag(new Tag("missing")))).isNull();

                PushedBlob layer = client.pushBlob(repository, BlobSource.of(CONTENT));
                assertThat(layer.getDigest()).isEqualTo(Digest.of(CONTENT));
                PushedManifest pushed = client.putManifest(repository.withTag(new Tag("v2")), index.bytes(), index.getMediaType());
                assertThat(pushed.getDigest()).isEqualTo(index.getDigest());
                ManifestResponse v2 = client.manifest(repository.withTag(new Tag("v2")));
                assertThat(client.putManifest(repository.withTag(new Tag("v3")), v2).getDigest())
                        .isEqualTo(pushed.getDigest());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }

            Digest layer = Digest.of(CONTENT);
            try (InputStream input = client.blob(repository, layer)) {
                assertThat(input.readAllBytes()).isEqualTo(CONTENT);
            } catch (IOException | InterruptedException e) {
                throw new AssertionError(e);
            }
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                assertThat(client.blob(repository, layer, out)).isEqualTo(CONTENT.length);
                assertThat(client.blob(repository, layer, dir.resolve("blob"))).isEqualTo(CONTENT.length);
                Integer read = client.blob(repository, layer, input -> input.readAllBytes().length);
                assertThat(read).isEqualTo(CONTENT.length);
            } catch (IOException | InterruptedException e) {
                throw new AssertionError(e);
            }

            // the fake registry has neither a catalog nor manifest deletion: the calls compile and fail like on a
            // registry without them
            assertThatThrownBy(() -> client.catalog(registry.getRegistry())).isInstanceOf(KircException.class);
            assertThatThrownBy(() -> client.deleteManifest(v1)).isInstanceOf(KircException.class);
            assertThat(transport.exchanges.get()).isPositive();
        }
    }

    @Test
    void javaTransportAgainstAServer() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("X-Multi", "a");
            exchange.getResponseHeaders().add("X-Multi", "b");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try (HttpTransport transport = new CountingTransport()) {
            URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/echo");
            RequestBody body = RequestBody.bytes(CONTENT, "text/plain");
            try (HttpResponse response = transport.execute(new HttpRequest("POST", uri, Headers.EMPTY, body))) {
                assertThat(response.getStatus()).isEqualTo(200);
                assertThat(response.getHeaders().values("x-multi")).containsExactly("a", "b");
                assertThat(response.getBody().readAllBytes()).isEqualTo(CONTENT);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void requestBodies(@TempDir Path dir) {
        assertThat(RequestBody.bytes(CONTENT).getLength()).isEqualTo(CONTENT.length);
        try {
            Path file = Files.write(dir.resolve("layer"), CONTENT);
            assertThat(RequestBody.file(file).getLength()).isEqualTo(CONTENT.length);
            assertThat(RequestBody.file(file, "application/octet-stream").getContentType()).isEqualTo("application/octet-stream");
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void dockerConfigFiles(@TempDir Path dir) throws InterruptedException {
        Path file = dir.resolve(".docker").resolve("config.json");
        DockerConfig config = DockerConfig.parse("""
                {"auths": {
                  "https://index.docker.io/v1/": {"auth": "dXNlcjpwYXNz"},
                  "ghcr.io": {"identitytoken": "refresh"}
                }}
                """);
        try {
            config.write(file);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        assertThat(DockerConfig.load(file)).isEqualTo(config);
        assertThat(DockerConfig.load(Map.of(), dir)).isEqualTo(config);
        assertThat(DockerConfig.parse(config.toJson().getBytes(StandardCharsets.UTF_8))).isEqualTo(config);
        assertThat(DockerConfig.of("registry-1.docker.io", Credentials.basic("u", "p")).getAuths()).containsOnlyKeys(DockerConfig.DOCKER_HUB_KEY);
        assertThat(DockerConfig.normalizeKey("https://index.docker.io/v1")).isEqualTo(DockerConfig.DOCKER_HUB_KEY);
        assertThatThrownBy(() -> DockerConfig.parse("{\"auths\":{\"a\":{\"auth\":\"!!\"}}}")).isInstanceOf(CredentialsException.class);

        DockerConfigCredentialProvider provider = DockerConfigCredentialProvider.builder().environment(Map.of()).homeDirectory(dir).build();
        assertThat(provider.credentials(Registry.DOCKER_HUB)).isEqualTo(Credentials.basic("user", "pass"));
        provider.reload();
        CredentialProvider chain = CredentialProvider.chain(CredentialProvider.anonymous(), CredentialProvider.fromDockerConfig(file));
        assertThat(chain.credentials(new Registry("ghcr.io"))).isEqualTo(Credentials.identityToken("refresh"));
        assertThat(Credentials.registryToken("bearer")).isInstanceOf(Credentials.RegistryToken.class);

        CredentialHelper helper = CredentialHelper.builder("kirc-java-missing").searchPath("/nonexistent").timeout(Duration.ofSeconds(1)).build();
        assertThat(helper.executable()).isNull();
        try {
            helper.get("x");
            throw new AssertionError("the helper is not installed");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        } catch (CredentialsException expected) {
            // the helper is not installed
        }
    }

    @Test
    void digestsAndModel() throws IOException {
        Digest digest = Digest.of(CONTENT);
        assertThat(Digest.parse(digest.toString())).isEqualTo(digest);
        try {
            assertThat(Digest.compute(new ByteArrayInputStream(CONTENT))).isEqualTo(digest);
            assertThat(Digest.compute(new ByteArrayInputStream(CONTENT), Digest.Algorithm.SHA512).getHex()).hasSize(128);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        try (DigestingInputStream in = new DigestingInputStream(new ByteArrayInputStream(CONTENT), digest, CONTENT.length)) {
            assertThat(in.readAllBytes()).isEqualTo(CONTENT);
            assertThat(in.digest()).isEqualTo(digest);
            assertThat(in.getBytesRead()).isEqualTo(CONTENT.length);
        }
        DigestingOutputStream out = new DigestingOutputStream(new ByteArrayOutputStream());
        out.write(CONTENT);
        out.close();
        assertThat(out.digest()).isEqualTo(digest);
        assertThat(out.getBytesWritten()).isEqualTo(CONTENT.length);

        assertThat(ImageReference.isValid("ubuntu:22.04")).isTrue();
        assertThat(ImageReference.isValid("Not Valid")).isFalse();
        assertThat(MediaTypes.isIndex(MediaTypes.DOCKER_MANIFEST_LIST)).isTrue();
        assertThat(PlatformMatcher.current().matches(Platform.current())).isTrue();
        assertThat(PlatformMatcher.host(Platform.LINUX_AMD64).select(List.of(Platform.LINUX_ARM64, Platform.LINUX_AMD64)))
                .isEqualTo(Platform.LINUX_AMD64);
    }

    @Test
    void archiveTagsAndPlatforms(@TempDir Path dir) throws Exception {
        try (FakeRegistry registry = new FakeRegistry();
                RegistryClient client = RegistryClient.builder()
                        .registryHosts(RegistryHosts.builder().endpoint(registry.getRegistry(), registry.getServer().getBase()).build())
                        .build()) {
            registry.put("app", ImageBuilder.INSTANCE.multiPlatform(false, false), "v1");
            ImageReference reference = registry.reference("app:v1");
            Path file = dir.resolve("app.tar");
            client.images().export(reference, file, PlatformFilter.all());

            try (ImageArchive archive = ImageArchive.open(file)) {
                assertThat(archive.repoTags()).containsExactly(reference.getFamiliarString());
                Platform arm64 = new Platform("linux", "arm64");
                assertThat(archive.metadata(arm64).getPlatform()).isEqualTo(arm64);
                assertThat(archive.image().metadata(arm64).getPlatform()).isEqualTo(arm64);
            }
        }
    }

    @Test
    void lowLevelCallsDeclareTheirCheckedExceptions() {
        // compiles only because the methods declare InterruptedException (a port nobody listens on)
        Registry nowhere = new Registry("127.0.0.1:1");
        RepositoryRef repository = new RepositoryRef(nowhere, new Repository("a/b"));
        try (RegistryClient client = RegistryClient.builder().maxAttempts(1).build()) {
            try {
                client.catalog(nowhere);
                fail("expected NetworkException");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } catch (NetworkException expected) {
                // nothing listens there
            }
            try {
                client.deleteManifest(repository.withTag(new Tag("v1")));
                fail("expected NetworkException");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } catch (NetworkException expected) {
                // nothing listens there
            }
            try {
                client.images().deleteManifest(repository.withTag(new Tag("v1")));
                fail("expected NetworkException");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } catch (NetworkException expected) {
                // nothing listens there
            }
        }
    }
}
