///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//JAVA_OPTIONS --sun-misc-unsafe-memory-access=allow
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.docker.DockerDaemon;
import de.cmdjulian.kirc.image.ArchiveFormat;
import de.cmdjulian.kirc.image.Compression;
import de.cmdjulian.kirc.image.CopyOption;
import de.cmdjulian.kirc.image.PlatformFilter;
import de.cmdjulian.kirc.image.TransferResult;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.nio.file.Path;

// Usage: jbang copy.java <src> <dest>
// dest: ./layout | oci:./layout | ./app.tar.zst | docker-daemon:app:dev | registry/repo:tag
void main(String[] args) throws Exception {
    var src = ImageReference.parse(args.length > 0 ? args[0] : "alpine:3.21");
    var dest = args.length > 1 ? args[1] : "./alpine-layout";
    var hosts = RegistryHosts.builder().insecure("localhost:5000").build();

    try (var client = RegistryClient.builder().dockerCredentials().registryHosts(hosts).build()) {
        TransferResult result;
        if (dest.endsWith(".tar.zst") || dest.endsWith(".tar.gz") || dest.endsWith(".tar")) {
            var compression = dest.endsWith(".zst") ? Compression.ZSTD : dest.endsWith(".gz") ? Compression.GZIP : Compression.NONE;
            result = client.images().export(src, Path.of(dest), ArchiveFormat.DOCKER_25, compression, PlatformFilter.all());
        } else if (dest.startsWith("docker-daemon:")) {
            try (var daemon = DockerDaemon.Companion.connect()) {
                result = daemon.load(client, src);
            }
        } else if (dest.startsWith("./") || dest.startsWith("/") || dest.startsWith("oci:")) {
            result = client.images().pull(src, Path.of(dest.replaceFirst("^oci:", "")), PlatformFilter.all());
        } else {
            result = client.images().copy(src, ImageReference.parse(dest), PlatformFilter.all(), CopyOption.INCLUDE_REFERRERS);
        }
        IO.println("Copied " + src + " -> " + dest + " (" + result.getRoot().getDigest() + ", " + result.getTransferredBytes() + " bytes)");
    }
}
