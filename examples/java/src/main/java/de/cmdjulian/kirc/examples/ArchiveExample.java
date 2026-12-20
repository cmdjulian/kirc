package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.archive.ArchiveMetadata;
import de.cmdjulian.kirc.archive.ArchiveOption;
import de.cmdjulian.kirc.archive.ImageArchive;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.TransferResult;
import de.cmdjulian.kirc.model.ContainerConfig;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Platform;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.nio.file.Path;

/**
 * Works with {@code docker save} / OCI tar archives ({@code .tar}, {@code .tar.gz}, {@code .tar.zst})
 * without extracting them to disk: inspects metadata offline, verifies layer digests and
 * {@code diff_ids}, and optionally pushes to a registry.
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=ArchiveExample --args="./alpine.tar.zst"
 * ./gradlew run -Pexample=ArchiveExample --args="./alpine.tar.zst localhost:5000/mirror/alpine:3.21"
 * }</pre>
 */
public final class ArchiveExample {
    private ArchiveExample() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            throw new IllegalArgumentException("Usage: ArchiveExample <archive-path> [push-dest-image]");
        }
        Path archivePath = Path.of(args[0]);
        ImageReference pushDest = args.length > 1 ? ImageReference.parse(args[1]) : null;
        RegistryHosts hosts = RegistryHosts.builder().insecure("localhost:5000").build();

        try (ImageArchive archive = ImageArchive.open(archivePath, ArchiveOption.VERIFY_DIFF_IDS)) {
            System.out.println("Format:      " + archive.getFormat());
            System.out.println("Compression: " + archive.getCompression());
            System.out.println("Repo tags:   " + archive.repoTags());
            System.out.println("Images:      " + archive.images().size());

            ArchiveMetadata metadata = archive.metadata(Platform.LINUX_AMD64);
            ContainerConfig config = metadata.getConfig().getParsed().getConfig();
            System.out.println("Labels:      " + (config != null ? config.getLabels() : null));
            System.out.println("Layers:      " + metadata.getImageManifest().getLayers().size());

            archive.verify();
            System.out.println("Verified all layers and diff_ids.");

            if (pushDest != null) {
                try (RegistryClient client = RegistryClient.builder()
                    .dockerCredentials()
                    .registryHosts(hosts)
                    .build()) {
                    TransferResult result = client.images().push(pushDest, archive.image().source());
                    System.out.println("Pushed " + archivePath + " -> " + pushDest + " (" + result.getDigest() + ")");
                }
            }
        }
    }
}
