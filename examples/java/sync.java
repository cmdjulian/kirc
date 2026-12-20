///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.PlatformFilter;
import de.cmdjulian.kirc.model.RepositoryRef;
import de.cmdjulian.kirc.model.Tag;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.util.regex.Pattern;

// Usage: jbang sync.java <src-repo> <dest-repo> [tag-regex]
void main(String[] args) throws Exception {
    if (args.length < 2) {
        throw new IllegalArgumentException("Usage: sync.java <src-repo> <dest-repo> [tag-regex]");
    }
    var srcRepo = RepositoryRef.parse(args[0]);
    var destRepo = RepositoryRef.parse(args[1]);
    var pattern = args.length > 2 ? Pattern.compile(args[2]) : null;
    var hosts = RegistryHosts.builder().insecure("localhost:5000").build();

    try (var client = RegistryClient.builder().dockerCredentials().registryHosts(hosts).build()) {
        for (var tag : client.tags(srcRepo)) {
            if (pattern == null || pattern.matcher(tag).find()) {
                var result = client.images().copy(srcRepo.withTag(new Tag(tag)), destRepo.withTag(new Tag(tag)), PlatformFilter.all());
                IO.println("Synced " + tag + " (" + result.getRoot().getDigest() + ")");
            }
        }
    }
}
