///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Tag;
import de.cmdjulian.kirc.transport.RegistryHosts;

// Usage: jbang tag.java <image-ref> <new-tag>
void main(String[] args) throws Exception {
    if (args.length < 2) {
        throw new IllegalArgumentException("Usage: tag.java <image-ref> <new-tag>");
    }
    var src = ImageReference.parse(args[0]);
    var dest = new ImageReference(src.getRegistry(), src.getRepository(), new Tag(args[1]));
    var hosts = RegistryHosts.builder().insecure("localhost:5000").build();

    try (var client = RegistryClient.builder().dockerCredentials().registryHosts(hosts).build()) {
        var pushed = client.putManifest(dest, client.manifest(src));
        IO.println("Tagged " + src + " as " + dest + " (" + pushed.getDigest() + ")");
    }
}
