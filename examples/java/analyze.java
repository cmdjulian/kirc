///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.apache.commons:commons-compress:1.28.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Platform;
import java.io.BufferedInputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;

// Usage: jbang analyze.java [image] [file-path]
void main(String[] args) throws Exception {
    var ref = ImageReference.parse(args.length > 0 ? args[0] : "alpine:3.21");
    var target = (args.length > 1 ? args[1] : "etc/alpine-release").replaceFirst("^/", "");

    try (var client = RegistryClient.builder().dockerCredentials().build()) {
        var layers = client.images().resolve(ref, Platform.LINUX_AMD64).getImageManifest().getLayers();
        for (int i = layers.size() - 1; i >= 0; i--) {
            var layer = layers.get(i);
            try (var raw = client.blob(ref.getRepositoryRef(), layer.getDigest());
                 var buf = new BufferedInputStream(raw);
                 var in = layer.getMediaType().endsWith("+gzip") ? new GZIPInputStream(buf) : buf;
                 var tar = new TarArchiveInputStream(in)) {
                TarArchiveEntry entry;
                while ((entry = tar.getNextEntry()) != null) {
                    if (entry.getName().replaceFirst("^\\./", "").equals(target)) {
                        if (entry.isSymbolicLink()) {
                            IO.println("/" + target + " -> " + entry.getLinkName());
                        } else {
                            IO.print(new String(tar.readAllBytes(), StandardCharsets.UTF_8));
                        }
                        return;
                    }
                }
            }
        }
        IO.println("Not found: /" + target);
    }
}
