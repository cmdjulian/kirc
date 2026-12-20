package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.auth.Credentials;
import de.cmdjulian.kirc.client.PingResult;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.Registry;
import de.cmdjulian.kirc.transport.RegistryHosts;

/**
 * Mirrors {@code kirc login} / registry checks: shows Docker config authentication, explicit
 * per-registry credentials (Basic / token / anonymous), {@code ping}, and
 * {@code verifyCredentials}.
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=AuthExample --args="ghcr.io"
 * }</pre>
 */
public final class AuthExample {
    private AuthExample() {}

    public static void main(String[] args) throws InterruptedException {
        Registry registry = new Registry(args.length > 0 ? args[0] : "docker.io");
        String user = System.getenv("REGISTRY_USER");
        String token = System.getenv("REGISTRY_TOKEN");
        RegistryHosts hosts = RegistryHosts.builder().insecure("localhost:5000").build();

        RegistryClient.Builder builder = RegistryClient.builder()
            .registryHosts(hosts)
            .dockerCredentials();
        if (user != null && token != null) {
            builder.credentials(registry.getValue(), Credentials.basic(user, token));
        }

        try (RegistryClient client = builder.build()) {
            PingResult ping = client.ping(registry);
            System.out.println(
                "Ping " + registry + " -> HTTP " + ping.getStatusCode()
                    + " (auth required: " + ping.getRequiresAuthentication()
                    + ", schemes: " + ping.getAuthSchemes() + ")"
            );

            client.verifyCredentials(registry);
            System.out.println("Credentials verified for " + registry);
        }
    }
}
