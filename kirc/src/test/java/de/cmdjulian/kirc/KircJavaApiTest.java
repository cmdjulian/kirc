package de.cmdjulian.kirc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.cmdjulian.kirc.archive.ArchiveMetadata;
import de.cmdjulian.kirc.archive.ArchiveOption;
import de.cmdjulian.kirc.archive.ImageArchive;
import de.cmdjulian.kirc.auth.CredentialProvider;
import de.cmdjulian.kirc.auth.Credentials;
import de.cmdjulian.kirc.client.BlobSource;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.docker.AuthEntry;
import de.cmdjulian.kirc.docker.CredentialHelper;
import de.cmdjulian.kirc.docker.DockerConfig;
import de.cmdjulian.kirc.docker.DockerConfigCredentialProvider;
import de.cmdjulian.kirc.image.ArchiveFormat;
import de.cmdjulian.kirc.image.Compression;
import de.cmdjulian.kirc.image.CopyOption;
import de.cmdjulian.kirc.image.ExportOption;
import de.cmdjulian.kirc.image.FakeRegistry;
import de.cmdjulian.kirc.image.ImageBuilder;
import de.cmdjulian.kirc.image.ImageOperations;
import de.cmdjulian.kirc.image.ImageSink;
import de.cmdjulian.kirc.image.PlatformFilter;
import de.cmdjulian.kirc.image.ProgressEvent;
import de.cmdjulian.kirc.image.ProgressListener;
import de.cmdjulian.kirc.image.ProgressOption;
import de.cmdjulian.kirc.image.PullOption;
import de.cmdjulian.kirc.image.PushOption;
import de.cmdjulian.kirc.image.ResolvedImage;
import de.cmdjulian.kirc.image.TestImage;
import de.cmdjulian.kirc.image.TransferOption;
import de.cmdjulian.kirc.image.TransferResult;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.Digest;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.MediaTypes;
import de.cmdjulian.kirc.model.Platform;
import de.cmdjulian.kirc.model.PlatformMatcher;
import de.cmdjulian.kirc.model.RelativeReference;
import de.cmdjulian.kirc.model.Registry;
import de.cmdjulian.kirc.model.Repository;
import de.cmdjulian.kirc.model.RepositoryRef;
import de.cmdjulian.kirc.model.Tag;
import de.cmdjulian.kirc.transport.Headers;
import de.cmdjulian.kirc.transport.HttpRequest;
import de.cmdjulian.kirc.transport.HttpTransport;
import de.cmdjulian.kirc.transport.JdkHttpTransport;
import de.cmdjulian.kirc.transport.RegistryHosts;
import de.cmdjulian.kirc.transport.RequestBody;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Java surface of kirc: this file is mainly a compile-time proof that the API reads well from Java (builders,
 * static factories and constants of companions, operation options as trailing varargs, checked exceptions declared with
 * {@code @Throws}, SAM lambdas for {@code ProgressListener}, {@code CredentialProvider} and {@code BlobReader}). What the
 * calls do is tested in Kotlin; the Java + virtual threads requirement is covered by {@code VirtualThreadJavaTest} and
 * {@code PinningJavaTest}.
 */
class KircJavaApiTest {
    private static final Platform ARM64 = new Platform("linux", "arm64");

    @Test
    void buildersAndStaticFactories() throws Exception {
        assertThat(KircVersion.VERSION).isNotBlank();
        assertThat(KircVersion.USER_AGENT).startsWith("kirc/");

        RegistryHosts hosts = RegistryHosts.builder()
                .insecure("myregistry:5000")
                .insecure(new Registry("other.example"))
                .endpoint("docker.io", URI.create("https://mirror.example"))
                .build();
        assertThat(hosts.isInsecure(new Registry("myregistry:5000"))).isTrue();
        assertThat(RegistryHosts.DEFAULT.endpoints(new Registry("ghcr.io"))).containsExactly(URI.create("https://ghcr.io"));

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
            assertThat(client.images()).isInstanceOf(ImageOperations.class);
        }
        try (JdkHttpTransport transport = JdkHttpTransport.builder()
                .clients(2)
                .connectTimeout(Duration.ofSeconds(5))
                .insecureRegistries(hosts)
                .proxy(ProxySelector.of(new InetSocketAddress("127.0.0.1", 3128)))
                .proxyCredentials("user", "secret".toCharArray())
                .build();
                RegistryClient client = RegistryClient.builder().transport(transport).dockerCredentials().build()) {
            assertThat(client).isNotNull();
        }
        RegistryClient.create().close();
        JdkHttpTransport.create().close();

        // model
        ImageReference reference = ImageReference.parse("ubuntu:22.04");
        assertThat(reference.getFamiliarString()).isEqualTo("ubuntu:22.04");
        assertThat(ImageReference.parseOrNull("Not Valid")).isNull();
        RelativeReference relative = RelativeReference.parse("team/app:1.0");
        assertThat(relative.withRegistry(new Registry("ghcr.io"))).isEqualTo(ImageReference.parse("ghcr.io/team/app:1.0"));
        assertThat(ImageReference.parse("ghcr.io/team/app:1.0").getRelative()).isEqualTo(relative);
        assertThat(RelativeReference.of(new Repository("foo"), new Tag("1")).toString()).isEqualTo("foo:1");
        assertThat(new RepositoryRef(new Registry("localhost:5000"), new Repository("a/b")).withTag(new Tag("v1")))
                .isEqualTo(ImageReference.parse("localhost:5000/a/b:v1"));
        assertThat(RepositoryRef.parse("ubuntu")).isEqualTo(new RepositoryRef(Registry.DOCKER_HUB, new Repository("library/ubuntu")));
        assertThat(Platform.parse("linux/arm64/v8").normalize()).isEqualTo(ARM64);
        assertThat(PlatformMatcher.only(ARM64).select(List.of(Platform.LINUX_AMD64, Platform.LINUX_ARM64))).isEqualTo(Platform.LINUX_ARM64);
        byte[] bytes = "x".getBytes(StandardCharsets.UTF_8);
        assertThat(Digest.of(bytes, Digest.Algorithm.SHA512).getHex()).hasSize(128);
        assertThat(new Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(bytes), 1).getUrls()).isEmpty();
        assertThat(BlobSource.of(bytes).getDigest()).isEqualTo(Digest.of(bytes));
        assertThat(BlobSource.of(() -> new ByteArrayInputStream(bytes)).getDigest()).isNull();

        // credentials: factories, sealed subclasses and a CredentialProvider lambda
        CredentialProvider lambda = registry -> registry.isDockerHub() ? Credentials.identityToken("t") : Credentials.anonymous();
        CredentialProvider chain = CredentialProvider.chain(lambda, CredentialProvider.of(Map.of(new Registry("ghcr.io"), Credentials.basic("u", "p"))));
        assertThat(chain.credentials(Registry.DOCKER_HUB)).isInstanceOf(Credentials.IdentityToken.class);
        assertThat(((Credentials.Basic) chain.credentials(new Registry("ghcr.io"))).getPassword()).isEqualTo("p");
        assertThat(Credentials.anonymous()).isSameAs(Credentials.Anonymous.INSTANCE);

        // docker config
        DockerConfig config = DockerConfig.builder()
                .auth("docker.io", "user", "pass")
                .auth("quay.io", AuthEntry.of(Credentials.basic("q", "p"), "me@example.com"))
                .credHelper("gcr.io", "gcloud")
                .build();
        assertThat(DockerConfig.registryKey(Registry.DOCKER_HUB)).isEqualTo(DockerConfig.DOCKER_HUB_KEY);
        assertThat(config.authEntry(Registry.DOCKER_HUB).credentials()).isEqualTo(Credentials.basic("user", "pass"));
        DockerConfigCredentialProvider provider = DockerConfigCredentialProvider.builder()
                .environment(Map.of())
                .homeDirectory(Path.of("/nonexistent"))
                .helperTimeout(Duration.ofSeconds(5))
                .cacheTtl(Duration.ofMinutes(1))
                .build();
        assertThat(provider.credentials(new Registry("quay.io"))).isSameAs(Credentials.anonymous());
        CredentialHelper helper = CredentialHelper.builder("kirc-java-missing").searchPath("/nonexistent").timeout(Duration.ofSeconds(1)).build();
        assertThat(helper.isInstalled()).isFalse();
        assertThat(CredentialHelper.DEFAULT_TIMEOUT).isEqualTo(Duration.ofSeconds(30));

        // transport
        Headers headers = Headers.builder().add("Accept", "a").set("Authorization", "Bearer secret").build();
        assertThat(Headers.of("X-A", "1", "X-B", "2").getNames()).containsExactly("X-A", "X-B");
        HttpRequest request = new HttpRequest("PUT", URI.create("https://registry.example/v2/"), headers,
                RequestBody.stream(1L, () -> new ByteArrayInputStream(bytes)));
        assertThat(request.getBody().getLength()).isEqualTo(1L);
        assertThat(RequestBody.empty()).isSameAs(RequestBody.Empty.INSTANCE);
    }

    @Test
    void optionFactoriesAndConstants() {
        // every option is a value of its marker types, so it can be passed to the varargs of the operations
        PullOption platforms = PlatformFilter.matching(Platform.LINUX_AMD64, ARM64);
        PushOption layerCompression = Compression.ZSTD;
        ExportOption archiveCompression = Compression.GZIP;
        ExportOption format = ArchiveFormat.valueOf("OCI");
        TransferOption parallelism = TransferOption.parallelism(4);
        // the typed locals prove from Java that a progress option is a ProgressOption and, as such, an ExportOption
        //noinspection UnnecessaryLocalVariable
        ProgressOption progress = TransferOption.progress(ProgressListener.NONE);
        //noinspection UnnecessaryLocalVariable
        ExportOption exportProgress = progress;
        PushOption mount = PushOption.mountFrom(RepositoryRef.parse("registry.example/team/base"));
        CopyOption referrers = CopyOption.INCLUDE_REFERRERS;
        CopyOption noMount = CopyOption.NO_MOUNT;
        ArchiveOption verifyDiffIds = ArchiveOption.VERIFY_DIFF_IDS;
        assertThat(List.of(platforms, layerCompression, archiveCompression, format, parallelism, exportProgress, mount, referrers, noMount, verifyDiffIds))
                .doesNotContainNull();
        assertThat(ProgressEvent.PROGRESS_STEP).isEqualTo(512L * 1024);

        assertThatThrownBy(() -> TransferOption.parallelism(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ArchiveOption.maxEntries(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ArchiveOption.maxZstdWindow(10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ArchiveOption.maxMetadata(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void operationsWithVarargsOptions(@TempDir Path dir) throws Exception {
        try (FakeRegistry registry = new FakeRegistry();
                RegistryClient client = RegistryClient.builder()
                        .registryHosts(RegistryHosts.builder().endpoint(registry.getRegistry(), registry.getServer().getBase()).build())
                        .build()) {
            // with the host's platform: the calls without a PlatformFilter use it
            TestImage image = ImageBuilder.INSTANCE.multiPlatformWithHost(false, true);
            registry.put("app", image, "v1");
            ImageOperations images = client.images();
            ImageReference reference = registry.reference("app:v1");

            ResolvedImage resolved = images.resolve(reference, ARM64);
            assertThat(resolved.getPlatform()).isEqualTo(ARM64);

            // no options: the defaults
            TransferResult current = images.pull(reference, dir.resolve("current"));
            assertThat(current.getDigest()).isNotEqualTo(image.getDigest());

            AtomicInteger completed = new AtomicInteger();
            TransferResult all = images.pull(reference, ImageSink.ociLayout(dir.resolve("all")),
                    PlatformFilter.all(),
                    TransferOption.parallelism(2),
                    TransferOption.progress(event -> {
                        if (event.getKind() == ProgressEvent.Kind.COMPLETED) completed.incrementAndGet();
                    }));
            assertThat(all.getDigest()).isEqualTo(image.getDigest());
            assertThat(completed).hasValue(all.getBlobs().size());

            TransferResult copied = images.copy(reference, registry.reference("copy:v1"),
                    CopyOption.INCLUDE_REFERRERS, CopyOption.NO_MOUNT, CopyOption.destinationClient(client), TransferOption.parallelism(1));
            assertThat(copied.getDigest()).isEqualTo(image.getDigest());

            TransferResult pushed = images.push(registry.reference("pushed:v1"), image.source(),
                    PushOption.mountFrom(registry.repository("app")), PlatformFilter.single(ARM64));
            assertThat(pushed.getDigest()).isEqualTo(resolved.getManifestDigest());

            Path file = dir.resolve("app.tar.zst");
            TransferResult exported = images.export(reference, file, ArchiveFormat.DOCKER_25, Compression.ZSTD, PlatformFilter.all(),
                    TransferOption.progress(event -> { }));
            assertThat(exported.getDigest()).isEqualTo(image.getDigest());
            List<TransferResult> both = images.export(List.of(reference, registry.reference("copy:v1")), dir.resolve("both.tar"));
            assertThat(both).hasSize(2);
            ByteArrayOutputStream legacy = new ByteArrayOutputStream();
            images.export(reference, legacy, ArchiveFormat.LEGACY);

            try (ImageArchive archive = ImageArchive.open(file, ArchiveOption.maxZstdWindow(64L << 20), ArchiveOption.maxEntries(1000),
                    ArchiveOption.maxMetadata(1L << 20), ArchiveOption.VERIFY_DIFF_IDS)) {
                assertThat(archive.getFormat()).isEqualTo(ArchiveFormat.DOCKER_25);
                assertThat(archive.getCompression()).isEqualTo(Compression.ZSTD);
                ArchiveMetadata metadata = archive.image().metadata(ARM64);
                assertThat(metadata.getIndex().getDigest()).isEqualTo(image.getDigest());
                byte[] config = archive.blob(metadata.getConfigDigest(), InputStream::readAllBytes);
                assertThat(config).isEqualTo(metadata.getConfig().bytes());
                archive.verify();
                assertThat(images.push(registry.reference("imported:v1"), archive.source(), Compression.GZIP).getDigest())
                        .isEqualTo(image.getDigest());
            }
            try (ImageArchive archive = ImageArchive.open(new ByteArrayInputStream(legacy.toByteArray()))) {
                assertThat(archive.getFormat()).isEqualTo(ArchiveFormat.LEGACY);
                assertThatThrownBy(() -> archive.image("missing:tag")).isInstanceOf(ArchiveException.class);
            }
            Path savedAsFile = dir.resolve("saved-as.tar");
            images.export(reference, savedAsFile, ExportOption.savedAs(RelativeReference.parse("local/app:v9")));
            try (ImageArchive savedArchive = ImageArchive.open(savedAsFile)) {
                assertThat(savedArchive.repoTags()).containsExactly("local/app:v9");
            }
            // to the reference the archive was saved as
            assertThat(images.push(file).getReference()).isEqualTo(reference);
            assertThat(images.push(reference, file, TransferOption.parallelism(3)).getDigest()).isEqualTo(image.getDigest());
        }
    }

    @Test
    void twoOptionsOfAKindAreRejected(@TempDir Path dir) {
        try (RegistryClient client = RegistryClient.create()) {
            ImageOperations images = client.images();
            Path target = dir.resolve("layout");
            ImageReference busybox = ImageReference.parse("busybox");
            assertThatThrownBy(() -> images.pull(busybox, target, PlatformFilter.all(), PlatformFilter.current()))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("conflicting options");
            assertThatThrownBy(() -> images.export(busybox, target, Compression.GZIP, Compression.ZSTD))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> images.copy(busybox, busybox, CopyOption.NO_MOUNT, CopyOption.NO_MOUNT))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> images.pull(busybox, target, (PullOption) null))
                    .isInstanceOf(IllegalArgumentException.class);
            // open rejects the options before it opens anything, there is no archive to close
            //noinspection resource
            assertThatThrownBy(() -> ImageArchive.open(target, ArchiveOption.maxEntries(1), ArchiveOption.maxEntries(2)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("ArchiveOption.maxEntries(1)");
            assertThat(target).doesNotExist();
        }
    }

    @Test
    void blockingCallsDeclareTheirCheckedExceptions(@TempDir Path dir) {
        // compiles only because the methods declare InterruptedException and IOException (a port nobody listens on)
        Registry nowhere = new Registry("127.0.0.1:1");
        RepositoryRef repository = new RepositoryRef(nowhere, new Repository("a/b"));
        try (RegistryClient client = RegistryClient.builder().maxAttempts(1).build()) {
            assertThatThrownBy(() -> client.ping(nowhere)).isInstanceOf(NetworkException.class);
            try {
                client.manifest(repository.withTag(new Tag("v1")));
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
            try {
                client.images().pull(repository.withTag(new Tag("v1")), dir.resolve("layout"), PlatformFilter.all());
            } catch (IOException | InterruptedException e) {
                throw new AssertionError(e);
            } catch (KircException expected) {
                // nothing listens there
            }
            try {
                client.images().copy(repository.withTag(new Tag("v1")), repository.withTag(new Tag("v2")));
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            } catch (KircException expected) {
                // nothing listens there
            }
        }
        try (HttpTransport transport = JdkHttpTransport.create()) {
            assertThat(transport).isNotNull();
        }
    }
}
