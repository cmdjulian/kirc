package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.client.PushedManifest;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.ResolvedImage;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.ImageIndex;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.MediaTypes;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.util.ArrayList;
import java.util.List;

/**
 * Mirrors {@code kirc index create}: combines single-platform images (or entries of multi-platform
 * indexes) into a new multi-platform OCI image index and pushes it to the destination tag.
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=IndexCreateExample \
 *   --args="localhost:5000/team/app:multi localhost:5000/team/app:amd64 localhost:5000/team/app:arm64"
 * }</pre>
 */
public final class IndexCreateExample {
    private IndexCreateExample() {}

    public static void main(String[] args) throws InterruptedException {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: IndexCreateExample <dest-image> <source-image>...");
        }
        ImageReference destination = ImageReference.parse(args[0]);
        List<ImageReference> sources = new ArrayList<>();
        for (int i = 1; i < args.length; i++) {
            sources.add(ImageReference.parse(args[i]));
        }

        RegistryHosts hosts = RegistryHosts.builder().insecure("localhost:5000").build();
        try (RegistryClient client = RegistryClient.builder()
            .dockerCredentials()
            .registryHosts(hosts)
            .build()) {
            List<Descriptor> descriptors = new ArrayList<>();
            for (ImageReference source : sources) {
                for (ResolvedImage resolved : client.images().resolveAll(source)) {
                    if (!source.getRepositoryRef().equals(destination.getRepositoryRef())) {
                        client.images().copy(
                            source.withDigest(resolved.getManifestDigest()),
                            destination.getRepositoryRef().withDigest(resolved.getManifestDigest())
                        );
                    }
                    descriptors.add(resolved.getDescriptor());
                }
            }

            byte[] indexBytes = new ImageIndex(MediaTypes.OCI_INDEX, descriptors).encode();
            PushedManifest pushed = client.putManifest(destination, indexBytes, MediaTypes.OCI_INDEX);
            System.out.println("Created index " + destination + " with " + descriptors.size() + " manifest(s) (" + pushed.getDigest() + ")");
        }
    }
}
