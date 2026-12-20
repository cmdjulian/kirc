///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.Registry;
import de.cmdjulian.kirc.model.RepositoryRef;
import de.cmdjulian.kirc.transport.RegistryHosts;

// Usage: jbang ls.java [repository]
//        jbang ls.java catalog [registry]
void main(String[] args) throws Exception {
    var first = args.length > 0 ? args[0] : "docker.io/library/alpine";
    var hosts = RegistryHosts.builder().insecure("localhost:5000").build();

    try (var client = RegistryClient.builder().dockerCredentials().registryHosts(hosts).build()) {
        if ("catalog".equals(first)) {
            var registry = new Registry(args.length > 1 ? args[1] : "localhost:5000");
            client.catalog(registry).forEach(IO::println);
        } else {
            var repo = RepositoryRef.parse(first);
            client.tagPage(repo, 25, null).getItems().forEach(IO::println);
        }
    }
}
