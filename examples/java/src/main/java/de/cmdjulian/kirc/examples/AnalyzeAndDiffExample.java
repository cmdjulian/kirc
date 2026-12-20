package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.ResolvedImage;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.Digest;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Platform;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

/**
 * Mirrors {@code kirc analyze files}, {@code kirc analyze file}, and {@code kirc diff}:
 * streams image layers directly from a registry through verifying {@link InputStream}s (bounded
 * memory) to inspect files without pulling the whole image, and compares two images' sizes, layers,
 * and labels.
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=AnalyzeAndDiffExample --args="alpine:3.21 /etc/os-release"
 * ./gradlew run -Pexample=AnalyzeAndDiffExample --args="diff alpine:3.20 alpine:3.21"
 * }</pre>
 */
public final class AnalyzeAndDiffExample {
    private AnalyzeAndDiffExample() {}

    public static void main(String[] args) throws IOException, InterruptedException {
        try (RegistryClient client = RegistryClient.builder().dockerCredentials().build()) {
            if (args.length >= 3 && "diff".equals(args[0])) {
                diffImages(client, ImageReference.parse(args[1]), ImageReference.parse(args[2]));
                return;
            }

            ImageReference ref = ImageReference.parse(args.length > 0 ? args[0] : "alpine:3.21");
            String targetPath = (args.length > 1 ? args[1] : "etc/os-release").replaceFirst("^/", "");
            ResolvedImage resolved = client.images().resolve(ref, Platform.LINUX_AMD64);
            List<Descriptor> layers = resolved.getImageManifest().getLayers();

            for (int i = layers.size() - 1; i >= 0; i--) {
                Descriptor layer = layers.get(i);
                String content = readFileFromLayer(client, ref, layer, targetPath);
                if (content != null) {
                    System.out.println("Found /" + targetPath + " in layer [" + i + "] (" + layer.getDigest() + "):");
                    System.out.println(content);
                    return;
                }
            }
            System.out.println("File /" + targetPath + " not found in " + ref);
        }
    }

    private static String readFileFromLayer(
        RegistryClient client,
        ImageReference ref,
        Descriptor layer,
        String targetPath
    ) throws IOException, InterruptedException {
        try (InputStream raw = client.blob(ref.getRepositoryRef(), layer.getDigest());
             BufferedInputStream buffered = new BufferedInputStream(raw);
             InputStream decoded = layer.getMediaType().endsWith("+gzip") ? new GZIPInputStream(buffered) : buffered;
             TarArchiveInputStream tar = new TarArchiveInputStream(decoded)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                String normalized = entry.getName().replaceFirst("^\\./", "");
                if (normalized.equals(targetPath)) {
                    return new String(tar.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        return null;
    }

    private static void diffImages(RegistryClient client, ImageReference first, ImageReference second) throws InterruptedException {
        ResolvedImage a = client.images().resolve(first, Platform.LINUX_AMD64);
        ResolvedImage b = client.images().resolve(second, Platform.LINUX_AMD64);

        long sizeA = a.getImageManifest().getLayers().stream().mapToLong(Descriptor::getSize).sum();
        long sizeB = b.getImageManifest().getLayers().stream().mapToLong(Descriptor::getSize).sum();

        Set<Digest> layersA = new HashSet<>();
        a.getImageManifest().getLayers().forEach(l -> layersA.add(l.getDigest()));
        Set<Digest> layersB = new HashSet<>();
        b.getImageManifest().getLayers().forEach(l -> layersB.add(l.getDigest()));

        Set<Digest> shared = new HashSet<>(layersA);
        shared.retainAll(layersB);
        Set<Digest> added = new HashSet<>(layersB);
        added.removeAll(layersA);
        Set<Digest> removed = new HashSet<>(layersA);
        removed.removeAll(layersB);

        System.out.println("Diff " + first + " -> " + second);
        System.out.println("  Compressed size: " + sizeA + " -> " + sizeB + " bytes (delta: " + (sizeB - sizeA) + ")");
        System.out.println("  Shared layers:   " + shared.size());
        System.out.println("  Added layers:    " + added.size());
        System.out.println("  Removed layers:  " + removed.size());

        Map<String, String> labelsA = a.getConfig().getParsed().getConfig() != null
            && a.getConfig().getParsed().getConfig().getLabels() != null
            ? a.getConfig().getParsed().getConfig().getLabels()
            : Map.of();
        Map<String, String> labelsB = b.getConfig().getParsed().getConfig() != null
            && b.getConfig().getParsed().getConfig().getLabels() != null
            ? b.getConfig().getParsed().getConfig().getLabels()
            : Map.of();

        Set<String> allKeys = new TreeSet<>();
        allKeys.addAll(labelsA.keySet());
        allKeys.addAll(labelsB.keySet());
        for (String key : allKeys) {
            String valA = labelsA.get(key);
            String valB = labelsB.get(key);
            if (!Objects.equals(valA, valB)) {
                System.out.println("  Label " + key + ": " + valA + " -> " + valB);
            }
        }
    }
}
