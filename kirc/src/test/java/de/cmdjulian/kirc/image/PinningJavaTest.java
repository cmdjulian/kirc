package de.cmdjulian.kirc.image;

import static org.assertj.core.api.Assertions.assertThat;

import de.cmdjulian.kirc.archive.ImageArchive;
import de.cmdjulian.kirc.client.IntegrationRegistries;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Tag;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.DisabledInNativeImage;
import org.junit.jupiter.api.io.TempDir;

/**
 * No virtual thread is pinned to its carrier while it blocks (e.g. inside native frames): a JFR recording of
 * {@code jdk.VirtualThreadPinned} events (any duration) during push, pull, copy, export and import against real
 * registries must be empty. Several workloads run at once on virtual threads, like a Java service would use kirc.
 *
 * <p>JVM only: JFR's consumer API ({@code RecordingFile}) is not available in a native image.
 */
@org.junit.jupiter.api.Tag("integration") // qualified: the model Tag is imported
@DisabledInNativeImage
@Timeout(300)
class PinningJavaTest {
    @Test
    void noVirtualThreadIsPinnedDuringTransfers(@TempDir Path dir) throws Exception {
        IntegrationRegistries.INSTANCE.assumeAvailable();
        IntegrationRegistries.Target source = IntegrationRegistries.Target.REGISTRY2_TOKEN;
        IntegrationRegistries.Target destination = IntegrationRegistries.Target.REGISTRY3_BASIC;
        TestImage image = ImageBuilder.INSTANCE.multiPlatform(false, true);

        // once without recording: class loading and initialization may block in native frames once
        workload(image, source, destination, dir.resolve("warmup"));

        Path file = dir.resolve("recording.jfr");
        try (Recording recording = new Recording()) {
            recording.enable("jdk.VirtualThreadPinned").withThreshold(Duration.ZERO).withStackTrace();
            recording.start();
            workload(image, source, destination, dir.resolve("recorded"));
            recording.stop();
            recording.dump(file);
        }

        List<RecordedEvent> events = RecordingFile.readAllEvents(file).stream()
                .filter(event -> event.getEventType().getName().equals("jdk.VirtualThreadPinned"))
                .toList();
        List<RecordedEvent> pinned = events.stream().filter(event -> !inHttpClientTask(event)).toList();
        assertThat(pinned)
                .describedAs(() -> "pinned virtual threads:\n" + pinned.stream().map(PinningJavaTest::describe).collect(Collectors.joining("\n\n")))
                .isEmpty();
    }

    /** Push, pull, copy, export (gzip and zstd) and import of [image], four times at once on virtual threads. */
    private static void workload(TestImage image, IntegrationRegistries.Target source, IntegrationRegistries.Target destination, Path dir) throws Exception {
        Files.createDirectories(dir);
        try (RegistryClient sourceClient = RegistryClient.builder().credentials(source.admin()).build();
                RegistryClient destinationClient = RegistryClient.builder().credentials(destination.admin()).build();
                ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<Void>> runs = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                Path work = Files.createDirectories(dir.resolve("run-" + i));
                runs.add(() -> {
                    ImageReference reference = source.repository("pinning").withTag(new Tag("v1"));
                    ImageOperations images = sourceClient.images();
                    images.push(reference, image.source(), PlatformFilter.all());
                    images.pull(reference, work.resolve("layout"), PlatformFilter.all());
                    ImageReference copy = destination.repository("pinning").withTag(new Tag("v1"));
                    images.copy(reference, copy, CopyOption.destinationClient(destinationClient));
                    Path gzip = work.resolve("image.tar.gz");
                    images.export(reference, gzip, Compression.GZIP);
                    images.export(reference, work.resolve("image.tar.zst"), Compression.ZSTD);
                    try (ImageArchive archive = ImageArchive.open(gzip)) {
                        archive.verify();
                        destinationClient.images().push(destination.repository("pinning-import").withTag(new Tag("v1")), archive.source());
                    }
                    return null;
                });
            }
            for (Future<Void> run : executor.invokeAll(runs)) run.get();
        }
    }

    /**
     * Pinning inside a task of the JDK {@code HttpClient} itself, on the virtual-thread executor kirc gives it.
     */
    private static boolean inHttpClientTask(RecordedEvent event) {
        if (event.getStackTrace() == null || event.getStackTrace().isTruncated()) return false;
        var frames = event.getStackTrace().getFrames();
        return frames.stream().anyMatch(frame -> frame.getMethod().getType().getName().startsWith("jdk.internal.net.http."))
                && frames.stream().noneMatch(frame -> frame.getMethod().getType().getName().startsWith("de.cmdjulian."));
    }

    private static String describe(RecordedEvent event) {
        StringBuilder text = new StringBuilder(event.getDuration().toString());
        if (event.getThread() != null) text.append(" on ").append(event.getThread().getJavaName());
        if (event.getStackTrace() != null) {
            event.getStackTrace().getFrames().stream().limit(40).forEach(frame -> text.append("\n  at ")
                    .append(frame.getMethod().getType().getName()).append('.').append(frame.getMethod().getName())
                    .append(':').append(frame.getLineNumber()));
        }
        return text.toString();
    }
}
