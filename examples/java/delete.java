///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.docker.DockerDaemon;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.transport.RegistryHosts;

// Usage: jbang delete.java <image-ref | docker-daemon:image-ref>
void main(String[] args) throws Exception {
    if (args.length == 0) {
        throw new IllegalArgumentException("Usage: delete.java <image-ref | docker-daemon:image-ref>");
    }
    var target = args[0];

    if (target.startsWith("docker-daemon:")) {
        var ref = ImageReference.parse(target.substring("docker-daemon:".length()));
        try (var daemon = DockerDaemon.Companion.connect()) {
            daemon.remove(ref, false);
        }
        IO.println("Deleted docker-daemon:" + ref);
    } else {
        var ref = ImageReference.parse(target);
        var hosts = RegistryHosts.builder().insecure("localhost:5000").build();
        try (var client = RegistryClient.builder().dockerCredentials().registryHosts(hosts).build()) {
            var tag = ref.getDigest() == null ? ref.getTag() : null;
            if (tag != null) {
                client.deleteTag(ref.getRepositoryRef(), tag);
            } else {
                client.images().deleteManifest(ref);
            }
            IO.println("Deleted " + ref);
        }
    }
}
