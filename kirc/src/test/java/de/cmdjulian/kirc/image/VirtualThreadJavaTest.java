package de.cmdjulian.kirc.image;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import de.cmdjulian.kirc.TestThreads;
import de.cmdjulian.kirc.client.IntegrationRegistries;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.Digest;
import de.cmdjulian.kirc.model.ImageManifest;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.MediaTypes;
import de.cmdjulian.kirc.model.Platform;
import de.cmdjulian.kirc.model.Tag;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The blocking API from Java on virtual threads: many concurrent calls, and interrupts that abort transfers with a
 * plain {@code InterruptedException} (checked, never wrapped) and leave no threads behind.
 */
@Timeout(120)
class VirtualThreadJavaTest {
    private static final Platform AMD64 = new Platform("linux", "amd64");

    @Test
    @org.junit.jupiter.api.Tag("integration") // qualified: the model Tag is imported
    void hundredConcurrentResolvesOnVirtualThreads() throws Exception {
        IntegrationRegistries.INSTANCE.assumeAvailable();
        // token auth: the first requests of the 100 share one token fetch
        IntegrationRegistries.Target target = IntegrationRegistries.Target.REGISTRY3_TOKEN;
        TestImage image = ImageBuilder.INSTANCE.multiPlatform(false, true);
        Set<Thread> baseline = TestThreads.INSTANCE.platformThreads();
        try (RegistryClient client = RegistryClient.builder().credentials(target.admin()).build()) {
            ImageReference reference = target.repository("concurrent").withTag(new Tag("v1"));
            image.push(client, reference);
            List<Callable<ResolvedImage>> resolves = new ArrayList<>();
            for (int i = 0; i < 100; i++) resolves.add(() -> client.images().resolve(reference, AMD64));

            List<ResolvedImage> resolved = new ArrayList<>();
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                for (Future<ResolvedImage> future : executor.invokeAll(resolves)) resolved.add(future.get());
            }

            assertThat(resolved).hasSize(100);
            assertThat(resolved).extracting(ResolvedImage::getPlatform).containsOnly(AMD64);
            assertThat(resolved).extracting(ResolvedImage::getDigest).containsOnly(image.getDigest());
            assertThat(resolved.stream().map(ResolvedImage::getManifestDigest).distinct().count()).isEqualTo(1);
        }
        TestThreads.INSTANCE.awaitEnded(baseline, Duration.ofSeconds(30));
    }

    @Test
    void interruptingAPullThrowsInterruptedException(@TempDir Path dir) throws Exception {
        try (FakeRegistry registry = new FakeRegistry()) {
            TestImage image = imageWithLayers(3);
            registry.put("app", image, "v1");
            List<Digest> layers = layers(image);
            CountDownLatch aborted = new CountDownLatch(layers.size());
            registry.setBlobGet((repository, digest, exchange) -> {
                if (!layers.contains(digest)) return false;
                dribble(exchange, aborted);
                return true;
            });
            assertInterrupted(registry, layers.size(), aborted, client -> client.images().pull(registry.reference("app:v1"), dir.resolve("layout")));
            try (var files = Files.walk(dir)) {
                assertThat(files.filter(it -> it.getFileName().toString().endsWith(".part"))).isEmpty();
            }
        }
    }

    @Test
    void interruptingAnExportThrowsInterruptedException(@TempDir Path dir) throws Exception {
        try (FakeRegistry registry = new FakeRegistry()) {
            // larger than the dribble sends before the interrupt: a blob longer than its tar entry fails the export
            TestImage image = ImageBuilder.INSTANCE.image(AMD64, randomLayers(2, 1 << 20));
            registry.put("app", image, "v1");
            List<Digest> layers = layers(image);
            CountDownLatch aborted = new CountDownLatch(1);
            registry.setBlobGet((repository, digest, exchange) -> {
                if (!layers.contains(digest)) return false;
                dribble(exchange, aborted);
                return true;
            });
            Path target = dir.resolve("app.tar.gz");
            ImageReference reference = registry.reference("app:v1");
            assertInterrupted(registry, 1, aborted, client -> client.images().export(reference, target, Compression.GZIP));
            assertThat(target).doesNotExist();
            try (var files = Files.list(dir)) {
                assertThat(files).describedAs("no partial archive").isEmpty();
            }
        }
    }

    @Test
    void interruptingAPushThrowsInterruptedException() throws Exception {
        try (FakeRegistry registry = new FakeRegistry()) {
            // larger than the socket buffers, so the uploads cannot complete into them
            long layerBytes = 32L << 20;
            List<TestLayer> layers = randomLayers(2, (int) layerBytes);
            TestImage image = ImageBuilder.INSTANCE.image(AMD64, layers);
            CountDownLatch aborted = new CountDownLatch(layers.size());
            registry.setUpload((id, exchange) -> {
                if (!exchange.getRequestMethod().equals("PATCH")) return false;
                readSlowly(exchange, layerBytes, aborted);
                return true;
            });
            assertInterrupted(registry, layers.size(), aborted, client -> client.images().push(registry.reference("app:v1"), image.source()));
            assertThat(registry.manifest("app", "v1")).isNull();
        }
    }

    /** A blocking call of the client that may throw anything, as Java code would write it. */
    @FunctionalInterface
    interface Operation {
        void run(RegistryClient client) throws Exception;
    }

    /**
     * Runs {@code operation} on a virtual thread, interrupts it once the registry holds up {@code transfers} blob
     * transfers and checks
     * that it throws exactly {@code InterruptedException}, that the registry saw every transfer aborted and that no
     * platform thread of the client is left after closing it.
     */
    private static void assertInterrupted(FakeRegistry registry, int transfers, CountDownLatch aborted, Operation operation) throws Exception {
        Set<Thread> baseline = TestThreads.INSTANCE.platformThreads();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (RegistryClient client = RegistryClient.builder()
                .registryHosts(RegistryHosts.builder().endpoint(registry.getRegistry(), registry.getServer().getBase()).build())
                .maxAttempts(1)
                .build()) {
            Thread caller = Thread.ofVirtual().start(() -> {
                try {
                    operation.run(client);
                } catch (Throwable e) {
                    failure.set(e);
                }
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (serving.get() < transfers) {
                assertThat(System.nanoTime()).describedAs("transfers started").isLessThan(deadline);
                Thread.sleep(10);
            }

            caller.interrupt();

            assertThat(caller.join(Duration.ofSeconds(10))).describedAs("the operation stopped").isTrue();
        } finally {
            serving.set(0);
        }
        assertThat(failure.get()).isExactlyInstanceOf(InterruptedException.class);
        assertThat(aborted.await(25, TimeUnit.SECONDS)).describedAs("the registry saw every transfer aborted").isTrue();
        TestThreads.INSTANCE.awaitEnded(baseline, Duration.ofSeconds(30));
    }

    /** Blob downloads and uploads the registry is holding up. */
    private static final AtomicInteger serving = new AtomicInteger();

    private static TestImage imageWithLayers(int count) {
        List<TestLayer> layers = new ArrayList<>();
        for (int i = 0; i < count; i++) layers.add(ImageBuilder.INSTANCE.layer("layer-" + i, Compression.GZIP));
        return ImageBuilder.INSTANCE.image(AMD64, layers);
    }

    /** {@code count} uncompressed layers of {@code size} random bytes. */
    private static List<TestLayer> randomLayers(int count, int size) {
        List<TestLayer> layers = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            byte[] bytes = new byte[size];
            new Random(i).nextBytes(bytes);
            layers.add(new TestLayer(bytes, Digest.Companion.of(bytes), MediaTypes.OCI_LAYER_TAR, bytes));
        }
        return layers;
    }

    private static List<Digest> layers(TestImage image) {
        return ImageManifest.Companion.parse(image.manifestBytes(image.getDigest())).getLayers().stream().map(Descriptor::getDigest).toList();
    }

    /**
     * Sends a blob very slowly (one byte every 50 ms, chunked so no Content-Length contradicts the descriptor size)
     * until the client aborts, then counts down {@code aborted}.
     */
    private static void dribble(HttpExchange exchange, CountDownLatch aborted) {
        serving.incrementAndGet();
        try (exchange) {
            exchange.sendResponseHeaders(200, 0);
            OutputStream out = exchange.getResponseBody();
            while (true) {
                out.write(new byte[1]);
                out.flush();
                Thread.sleep(50);
            }
        } catch (IOException e) {
            aborted.countDown();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Holds the upload open briefly so the caller's interrupt fires while the client is blocked on the
     * full socket buffer, then drains at full speed and counts down {@code aborted} if the upload
     * ended before {@code expectedBytes}.
     */
    private static void readSlowly(HttpExchange exchange, long expectedBytes, CountDownLatch aborted) {
        serving.incrementAndGet();
        long totalRead = 0;
        boolean sawIoError = false;
        try (exchange) {
            Thread.sleep(500);
            byte[] buffer = new byte[128 * 1024];
            int n;
            while ((n = exchange.getRequestBody().read(buffer)) >= 0) {
                totalRead += n;
            }
        } catch (IOException e) {
            sawIoError = true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            if (sawIoError || totalRead < expectedBytes) {
                aborted.countDown();
            }
        }
    }
}
