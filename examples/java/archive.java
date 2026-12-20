///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//JAVA_OPTIONS --sun-misc-unsafe-memory-access=allow
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.archive.ArchiveOption;
import de.cmdjulian.kirc.archive.ImageArchive;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Platform;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.nio.file.Path;

// Usage: jbang archive.java <archive.tar[.gz|.zst]> [push-dest]
void main(String[] args) throws Exception {
    if (args.length == 0) {
        throw new IllegalArgumentException("Usage: archive.java <archive.tar[.gz|.zst]> [push-dest]");
    }
    var archivePath = Path.of(args[0]);
    var pushDest = args.length > 1 ? ImageReference.parse(args[1]) : null;
    var hosts = RegistryHosts.builder().insecure("localhost:5000").build();

    try (var archive = ImageArchive.open(archivePath, ArchiveOption.VERIFY_DIFF_IDS)) {
        IO.println("Format: " + archive.getFormat() + " (" + archive.getCompression() + ")  Tags: " + archive.repoTags());
        var meta = archive.metadata(Platform.LINUX_AMD64);
        var config = meta.getConfig().getParsed().getConfig();
        IO.println("Layers: " + meta.getImageManifest().getLayers().size() + "  Labels: " + (config != null ? config.getLabels() : null));
        archive.verify();

        if (pushDest != null) {
            try (var client = RegistryClient.builder().dockerCredentials().registryHosts(hosts).build()) {
                var result = client.images().push(pushDest, archive.image().source());
                IO.println("Pushed -> " + pushDest + " (" + result.getRoot().getDigest() + ")");
            }
        }
    }
}
