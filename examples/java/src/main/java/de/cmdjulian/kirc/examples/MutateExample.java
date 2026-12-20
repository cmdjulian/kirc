package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.client.BlobSource;
import de.cmdjulian.kirc.client.PushedBlob;
import de.cmdjulian.kirc.client.PushedManifest;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.ResolvedImage;
import de.cmdjulian.kirc.model.ContainerConfig;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.History;
import de.cmdjulian.kirc.model.ImageConfig;
import de.cmdjulian.kirc.model.ImageManifest;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.MediaTypes;
import de.cmdjulian.kirc.model.Platform;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mirrors {@code kirc mutate}: updates labels, environment variables, and manifest annotations on
 * an image without touching its layers, uploads only the new config blob + manifest, and pushes to
 * a target tag.
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=MutateExample --args="localhost:5000/team/app:1.0 localhost:5000/team/app:1.0-mutated"
 * }</pre>
 */
public final class MutateExample {
    private MutateExample() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: MutateExample <source-image> <dest-image>");
        }
        ImageReference source = ImageReference.parse(args[0]);
        ImageReference destination = ImageReference.parse(args[1]);
        RegistryHosts hosts = RegistryHosts.builder().insecure("localhost:5000").build();

        try (RegistryClient client = RegistryClient.builder()
            .dockerCredentials()
            .registryHosts(hosts)
            .build()) {
            ResolvedImage resolved = client.images().resolve(source, Platform.LINUX_AMD64);
            ImageConfig oldConfig = resolved.getConfig().getParsed();
            ContainerConfig oldContainer = oldConfig.getConfig() != null ? oldConfig.getConfig() : new ContainerConfig();

            Map<String, String> newLabels = new LinkedHashMap<>();
            if (oldContainer.getLabels() != null) {
                newLabels.putAll(oldContainer.getLabels());
            }
            newLabels.put("org.example.team", "platform");

            List<String> newEnv = new ArrayList<>();
            if (oldContainer.getEnv() != null) {
                for (String entry : oldContainer.getEnv()) {
                    if (!entry.startsWith("APP_ENV=")) {
                        newEnv.add(entry);
                    }
                }
            }
            newEnv.add("APP_ENV=production");

            ContainerConfig newContainer = new ContainerConfig(
                oldContainer.getUser(),
                oldContainer.getExposedPorts(),
                newEnv,
                oldContainer.getEntrypoint(),
                oldContainer.getCmd(),
                oldContainer.getVolumes(),
                oldContainer.getWorkingDir(),
                newLabels,
                oldContainer.getStopSignal(),
                oldContainer.getArgsEscaped(),
                oldContainer.getHealthcheck(),
                oldContainer.getShell(),
                oldContainer.getOnBuild()
            );

            List<History> newHistory = new ArrayList<>();
            if (oldConfig.getHistory() != null) {
                newHistory.addAll(oldConfig.getHistory());
            }
            newHistory.add(new History(Instant.now().toString(), null, "kirc mutate example", null, true));

            ImageConfig newConfig = new ImageConfig(
                oldConfig.getCreated(),
                oldConfig.getAuthor(),
                oldConfig.getArchitecture(),
                oldConfig.getOsFeatures(),
                oldConfig.getOs(),
                oldConfig.getOsVersion(),
                oldConfig.getVariant(),
                newContainer,
                oldConfig.getRootfs(),
                newHistory
            );
            byte[] newConfigBytes = newConfig.encode();

            PushedBlob pushedConfig = client.pushBlob(destination.getRepositoryRef(), BlobSource.of(newConfigBytes));
            ImageManifest oldManifest = resolved.getImageManifest();
            String configMediaType = oldManifest.getConfig().getMediaType().isEmpty()
                ? MediaTypes.OCI_CONFIG
                : oldManifest.getConfig().getMediaType();

            Map<String, String> newAnnotations = new LinkedHashMap<>();
            if (oldManifest.getAnnotations() != null) {
                newAnnotations.putAll(oldManifest.getAnnotations());
            }
            newAnnotations.put("org.opencontainers.image.title", "mutated-example");

            ImageManifest newManifest = new ImageManifest(
                oldManifest.getSchemaVersion(),
                oldManifest.getMediaType(),
                oldManifest.getArtifactType(),
                new Descriptor(configMediaType, pushedConfig.getDigest(), newConfigBytes.length),
                oldManifest.getLayers(),
                oldManifest.getSubject(),
                newAnnotations
            );

            PushedManifest pushedManifest = client.putManifest(
                destination,
                newManifest.encode(),
                newManifest.getMediaType()
            );
            System.out.println("Mutated " + source + " -> " + destination + " (" + pushedManifest.getDigest() + ")");
        }
    }
}
