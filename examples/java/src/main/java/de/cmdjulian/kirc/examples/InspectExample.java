package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.ResolvedImage;
import de.cmdjulian.kirc.model.ContainerConfig;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.ImageConfig;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Platform;
import java.util.List;
import java.util.Map;

/**
 * Mirrors {@code kirc inspect}: resolves an image (or multi-platform index), prints its manifest
 * digest, platform, labels, environment variables, layers, and any attached OCI 1.1 referrers.
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=InspectExample --args="alpine:3.21 linux/amd64"
 * }</pre>
 */
public final class InspectExample {
    private InspectExample() {}

    public static void main(String[] args) throws InterruptedException {
        ImageReference ref = ImageReference.parse(args.length > 0 ? args[0] : "alpine:3.21");
        Platform platform = args.length > 1 ? Platform.parse(args[1]) : Platform.LINUX_AMD64;

        try (RegistryClient client = RegistryClient.builder().dockerCredentials().build()) {
            var images = client.images();

            System.out.println("Available platforms for " + ref + ":");
            for (ResolvedImage entry : images.resolveAll(ref)) {
                System.out.println("  - " + entry.getPlatform() + "  " + entry.getDigest());
            }

            ResolvedImage resolved = images.resolve(ref, platform);
            ImageConfig imageConfig = resolved.getConfig().getParsed();
            ContainerConfig containerConfig = imageConfig.getConfig();

            System.out.println();
            System.out.println("Image:    " + ref);
            System.out.println("Digest:   " + resolved.getDigest());
            System.out.println("Platform: " + resolved.getPlatform());
            System.out.println("Created:  " + (imageConfig.getCreated() != null ? imageConfig.getCreated() : "n/a"));
            if (containerConfig != null) {
                System.out.println("Cmd:      " + containerConfig.getCmd());
                System.out.println("Entry:    " + containerConfig.getEntrypoint());
                System.out.println("User:     " + (containerConfig.getUser() != null ? containerConfig.getUser() : "root"));

                System.out.println("Labels:");
                Map<String, String> labels = containerConfig.getLabels();
                if (labels != null) {
                    labels.forEach((k, v) -> System.out.println("  " + k + "=" + v));
                }

                System.out.println("Env:");
                List<String> env = containerConfig.getEnv();
                if (env != null) {
                    env.forEach(entry -> System.out.println("  " + entry));
                }
            }

            List<Descriptor> layers = resolved.getImageManifest().getLayers();
            System.out.println("Layers (" + layers.size() + "):");
            for (int i = 0; i < layers.size(); i++) {
                Descriptor layer = layers.get(i);
                System.out.println("  [" + i + "] " + layer.getDigest() + "  " + layer.getSize() + " bytes  " + layer.getMediaType());
            }

            List<Descriptor> referrers = client.referrers(ref.getRepositoryRef(), resolved.getManifestDigest());
            System.out.println("Referrers (" + referrers.size() + "):");
            for (Descriptor referrer : referrers) {
                String type = referrer.getArtifactType() != null ? referrer.getArtifactType() : referrer.getMediaType();
                System.out.println("  - " + referrer.getDigest() + "  " + type);
            }
        }
    }
}
