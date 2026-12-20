package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.auth.Credentials;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.docker.DockerDaemon;
import de.cmdjulian.kirc.image.ArchiveFormat;
import de.cmdjulian.kirc.image.Compression;
import de.cmdjulian.kirc.image.CopyOption;
import de.cmdjulian.kirc.image.ExportOption;
import de.cmdjulian.kirc.image.PlatformFilter;
import de.cmdjulian.kirc.image.TransferOption;
import de.cmdjulian.kirc.image.TransferResult;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.nio.file.Path;

/**
 * Mirrors {@code kirc copy}: copies images across registries (with separate credentials and OCI 1.1
 * referrers), OCI layout directories, compressed archives ({@code .tar.zst} / {@code .tar.gz}), and
 * the local Docker daemon.
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=CopyExample --args="alpine:3.21 ./alpine.tar.zst"
 * }</pre>
 */
public final class CopyExample {
    private CopyExample() {}

    public static void main(String[] args) throws Exception {
        ImageReference srcRef = ImageReference.parse(args.length > 0 ? args[0] : "alpine:3.21");
        String destArg = args.length > 1 ? args[1] : "./alpine-layout";
        RegistryHosts hosts = RegistryHosts.builder().insecure("localhost:5000").build();

        try (RegistryClient client = RegistryClient.builder()
            .dockerCredentials()
            .registryHosts(hosts)
            .maxParallelTransfers(8)
            .build()) {
            var images = client.images();

            if (destArg.endsWith(".tar.zst") || destArg.endsWith(".tar.gz") || destArg.endsWith(".tar")) {
                Compression compression = destArg.endsWith(".zst")
                    ? Compression.ZSTD
                    : destArg.endsWith(".gz") ? Compression.GZIP : Compression.NONE;
                TransferResult result = images.export(
                    srcRef,
                    Path.of(destArg),
                    ArchiveFormat.DOCKER_25,
                    compression,
                    PlatformFilter.all(),
                    ExportOption.parallelism(4),
                    ExportOption.progress(System.out::println)
                );
                System.out.println("Exported " + srcRef + " -> " + destArg + " (" + result.getTransferredBytes() + " bytes)");
            } else if (destArg.startsWith("docker-daemon:")) {
                String daemonTarget = destArg.substring("docker-daemon:".length());
                try (DockerDaemon daemon = DockerDaemon.Companion.connect()) {
                    TransferResult result = daemon.load(client, srcRef);
                    System.out.println("Loaded " + srcRef + " -> docker-daemon:" + daemonTarget + " (" + result.getTransferredBytes() + " bytes)");
                }
            } else if (destArg.startsWith("./") || destArg.startsWith("/") || destArg.startsWith("oci:")) {
                Path layoutDir = Path.of(destArg.replaceFirst("^oci:", ""));
                TransferResult result = images.pull(
                    srcRef,
                    layoutDir,
                    PlatformFilter.all(),
                    TransferOption.parallelism(4),
                    TransferOption.progress(System.out::println)
                );
                System.out.println("Pulled " + srcRef + " -> oci:" + layoutDir + " (" + result.getTransferredBytes() + " bytes)");
            } else {
                ImageReference destRef = ImageReference.parse(destArg);
                String user = System.getenv("DEST_USER");
                String pass = System.getenv("DEST_PASSWORD");
                RegistryClient.Builder destBuilder = RegistryClient.builder().registryHosts(hosts);
                if (user != null && pass != null) {
                    destBuilder.credentials(destRef.getRegistry().getValue(), Credentials.basic(user, pass));
                } else {
                    destBuilder.dockerCredentials();
                }

                try (RegistryClient destClient = destBuilder.build()) {
                    TransferResult result = images.copy(
                        srcRef,
                        destRef,
                        PlatformFilter.all(),
                        CopyOption.destinationClient(destClient),
                        CopyOption.INCLUDE_REFERRERS,
                        TransferOption.parallelism(4),
                        TransferOption.progress(System.out::println)
                    );
                    System.out.println("Copied " + srcRef + " -> " + destRef + " (" + result.getDigest() + ")");
                }
            }
        }
    }
}
