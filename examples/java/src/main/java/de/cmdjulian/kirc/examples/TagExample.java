package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.client.PushedManifest;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.ManifestResponse;
import de.cmdjulian.kirc.model.Tag;
import de.cmdjulian.kirc.transport.RegistryHosts;

/**
 * Mirrors {@code kirc tag}: adds a new tag to an existing image by copying only its manifest
 * (no layers are pulled or re-uploaded).
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=TagExample --args="localhost:5000/team/app:1.0 latest"
 * }</pre>
 */
public final class TagExample {
    private TagExample() {}

    public static void main(String[] args) throws InterruptedException {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: TagExample <image-ref> <new-tag>");
        }
        ImageReference source = ImageReference.parse(args[0]);
        Tag newTag = new Tag(args[1]);
        ImageReference destination = new ImageReference(source.getRegistry(), source.getRepository(), newTag);
        RegistryHosts hosts = RegistryHosts.builder().insecure("localhost:5000").build();

        try (RegistryClient client = RegistryClient.builder()
            .dockerCredentials()
            .registryHosts(hosts)
            .build()) {
            ManifestResponse manifest = client.manifest(source);
            PushedManifest pushed = client.putManifest(destination, manifest);
            System.out.println("Tagged " + source + " as " + destination + " (" + pushed.getDigest() + ")");
        }
    }
}
