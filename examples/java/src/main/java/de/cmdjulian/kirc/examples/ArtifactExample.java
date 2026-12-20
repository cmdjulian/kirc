package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.client.BlobSource;
import de.cmdjulian.kirc.client.PushedBlob;
import de.cmdjulian.kirc.client.PushedManifest;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.Digest;
import de.cmdjulian.kirc.model.ImageManifest;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.MediaTypes;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * Mirrors {@code kirc artifact list}, {@code kirc artifact push --subject}, and
 * {@code kirc artifact pull}: attaches a file (for example an SPDX SBOM) as an OCI 1.1 referrer
 * to an image, lists all referrers, and downloads the first referrer's payload back to disk.
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=ArtifactExample --args="localhost:5000/team/app:1.0 ./sbom.json application/spdx+json"
 * }</pre>
 */
public final class ArtifactExample {
    private ArtifactExample() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            throw new IllegalArgumentException("Usage: ArtifactExample <subject-image> [file] [media-type]");
        }
        ImageReference subjectRef = ImageReference.parse(args[0]);
        Path file = args.length > 1 ? Path.of(args[1]) : null;
        String fileMediaType = args.length > 2 ? args[2] : "application/spdx+json";
        RegistryHosts hosts = RegistryHosts.builder().insecure("localhost:5000").build();

        try (RegistryClient client = RegistryClient.builder()
            .dockerCredentials()
            .registryHosts(hosts)
            .build()) {
            Descriptor subjectDescriptor = client.headManifest(subjectRef);
            if (subjectDescriptor == null) {
                throw new IllegalStateException("Subject image not found: " + subjectRef);
            }

            if (file != null) {
                byte[] fileBytes = Files.readAllBytes(file);
                PushedBlob pushedBlob = client.pushBlob(subjectRef.getRepositoryRef(), BlobSource.of(fileBytes));
                PushedBlob emptyConfig = client.pushBlob(
                    subjectRef.getRepositoryRef(),
                    BlobSource.of("{}".getBytes(StandardCharsets.UTF_8))
                );

                Map<String, String> title = Map.of("org.opencontainers.image.title", file.getFileName().toString());
                Descriptor layer = new Descriptor(fileMediaType, pushedBlob.getDigest(), fileBytes.length, null, title, null);
                ImageManifest artifactManifest = new ImageManifest(
                    2,
                    MediaTypes.OCI_MANIFEST,
                    fileMediaType,
                    new Descriptor(MediaTypes.OCI_EMPTY, emptyConfig.getDigest(), 2),
                    List.of(layer),
                    subjectDescriptor,
                    title
                );

                byte[] artifactBytes = artifactManifest.encode();
                Digest artifactDigest = Digest.of(artifactBytes);
                PushedManifest pushed = client.putManifest(
                    subjectRef.getRepositoryRef().withDigest(artifactDigest),
                    artifactBytes,
                    MediaTypes.OCI_MANIFEST
                );
                System.out.println("Attached artifact " + pushed.getDigest() + " -> subject " + subjectDescriptor.getDigest());
            }

            List<Descriptor> referrers = client.referrers(subjectRef.getRepositoryRef(), subjectDescriptor.getDigest());
            System.out.println("Referrers for " + subjectRef + " (" + referrers.size() + "):");
            for (Descriptor ref : referrers) {
                String type = ref.getArtifactType() != null ? ref.getArtifactType() : ref.getMediaType();
                System.out.println("  - " + ref.getDigest() + "  " + type + "  (" + ref.getSize() + " bytes)");
            }

            if (referrers.isEmpty()) {
                return;
            }
            Descriptor first = referrers.getFirst();
            ImageManifest manifest = ImageManifest.parse(
                client.manifest(subjectRef.getRepositoryRef().withDigest(first.getDigest())).bytes()
            );
            if (manifest.getLayers().isEmpty()) {
                return;
            }
            Descriptor payloadLayer = manifest.getLayers().getFirst();
            String fileName = payloadLayer.getAnnotations() != null
                ? payloadLayer.getAnnotations().getOrDefault("org.opencontainers.image.title", "artifact.bin")
                : "artifact.bin";
            Path outFile = Path.of(fileName);
            long bytes = client.blob(subjectRef.getRepositoryRef(), payloadLayer.getDigest(), outFile);
            System.out.println("Pulled " + outFile + " (" + bytes + " bytes)");
        }
    }
}
