///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.ImageIndex;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.MediaTypes;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.util.ArrayList;

// Usage: jbang index_create.java <dest-image> <src-image>...
void main(String[] args) throws Exception {
    if (args.length < 2) {
        throw new IllegalArgumentException("Usage: index_create.java <dest-image> <src-image>...");
    }
    var dest = ImageReference.parse(args[0]);
    var hosts = RegistryHosts.builder().insecure("localhost:5000").build();

    try (var client = RegistryClient.builder().dockerCredentials().registryHosts(hosts).build()) {
        var descriptors = new ArrayList<Descriptor>();
        for (int i = 1; i < args.length; i++) {
            var src = ImageReference.parse(args[i]);
            for (var resolved : client.images().resolveAll(src)) {
                if (!src.getRepositoryRef().equals(dest.getRepositoryRef())) {
                    client.images().copy(src.withDigest(resolved.getManifestDigest()), dest.getRepositoryRef().withDigest(resolved.getManifestDigest()));
                }
                descriptors.add(resolved.getDescriptor());
            }
        }
        var pushed = client.putManifest(dest, new ImageIndex(MediaTypes.OCI_INDEX, descriptors).encode(), MediaTypes.OCI_INDEX);
        IO.println("Created index " + dest + " with " + descriptors.size() + " manifest(s) (" + pushed.getDigest() + ")");
    }
}
