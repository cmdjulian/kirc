package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.UnexpectedStatusException;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.docker.DockerDaemon;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Tag;
import de.cmdjulian.kirc.transport.RegistryHosts;

/**
 * Mirrors {@code kirc delete}: deletes an image from a registry (by OCI 1.1 tag delete when
 * supported, falling back to digest delete) or removes an image from the local Docker daemon
 * ({@code docker-daemon:}).
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=DeleteExample --args="localhost:5000/team/app:old"
 * ./gradlew run -Pexample=DeleteExample --args="docker-daemon:myapp:dev"
 * }</pre>
 */
public final class DeleteExample {
    private DeleteExample() {}

    public static void main(String[] args) throws InterruptedException {
        if (args.length == 0) {
            throw new IllegalArgumentException("Usage: DeleteExample <image-ref | docker-daemon:image-ref>");
        }
        String target = args[0];

        if (target.startsWith("docker-daemon:")) {
            ImageReference ref = ImageReference.parse(target.substring("docker-daemon:".length()));
            try (DockerDaemon daemon = DockerDaemon.Companion.connect()) {
                daemon.remove(ref, false);
                System.out.println("Deleted docker-daemon:" + ref);
            }
            return;
        }

        ImageReference ref = ImageReference.parse(target);
        RegistryHosts hosts = RegistryHosts.builder().insecure("localhost:5000").build();

        try (RegistryClient client = RegistryClient.builder()
            .dockerCredentials()
            .registryHosts(hosts)
            .build()) {
            Tag tag = ref.getDigest() == null ? ref.getTag() : null;
            if (tag != null) {
                try {
                    client.deleteTag(ref.getRepositoryRef(), tag);
                    System.out.println("Deleted tag " + ref);
                    return;
                } catch (UnexpectedStatusException e) {
                    boolean unsupported = e.getStatusCode() == 400
                        || e.getStatusCode() == 404
                        || e.getStatusCode() == 405;
                    if (!unsupported) {
                        throw e;
                    }
                }
            }
            client.images().deleteManifest(ref);
            System.out.println("Deleted manifest " + ref);
        }
    }
}
