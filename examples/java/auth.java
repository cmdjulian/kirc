///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.auth.Credentials;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.Registry;
import de.cmdjulian.kirc.transport.RegistryHosts;

// Usage: jbang auth.java [registry]
void main(String[] args) throws Exception {
    var registry = new Registry(args.length > 0 ? args[0] : "docker.io");
    var user = System.getenv("REGISTRY_USER");
    var token = System.getenv("REGISTRY_TOKEN");
    var hosts = RegistryHosts.builder().insecure("localhost:5000").build();

    var builder = RegistryClient.builder().registryHosts(hosts).dockerCredentials();
    if (user != null && token != null) {
        builder.credentials(registry.getValue(), Credentials.basic(user, token));
    }

    try (var client = builder.build()) {
        var ping = client.ping(registry);
        IO.println("Ping " + registry + ": HTTP " + ping.getStatusCode()
            + " (auth: " + ping.getRequiresAuthentication() + ", schemes: " + ping.getAuthSchemes() + ")");
        client.verifyCredentials(registry);
        IO.println("Credentials verified.");
    }
}
