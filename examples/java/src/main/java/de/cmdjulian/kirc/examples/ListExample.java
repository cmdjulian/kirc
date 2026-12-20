package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.client.Page;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.Registry;
import de.cmdjulian.kirc.model.RepositoryRef;
import de.cmdjulian.kirc.transport.RegistryHosts;

/**
 * Mirrors {@code kirc ls}: lists tags in a repository (with pagination) or repositories in a
 * registry catalog.
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=ListExample --args="docker.io/library/alpine"
 * ./gradlew run -Pexample=ListExample --args="catalog localhost:5000"
 * }</pre>
 */
public final class ListExample {
    private ListExample() {}

    public static void main(String[] args) throws InterruptedException {
        String mode = args.length > 0 ? args[0] : "docker.io/library/alpine";
        RegistryHosts hosts = RegistryHosts.builder().insecure("localhost:5000").build();

        try (RegistryClient client = RegistryClient.builder()
            .dockerCredentials()
            .registryHosts(hosts)
            .build()) {
            if ("catalog".equals(mode)) {
                Registry registry = new Registry(args.length > 1 ? args[1] : "localhost:5000");
                System.out.println("Repositories in " + registry + ":");
                for (String repo : client.catalog(registry)) {
                    System.out.println("  - " + repo);
                }
                return;
            }

            RepositoryRef repository = RepositoryRef.parse(mode);
            System.out.println("First page(s) of tags in " + repository + ":");
            String last = null;
            int shown = 0;
            Page page;
            do {
                page = client.tagPage(repository, 25, last);
                for (Object tag : page.getItems()) {
                    System.out.println("  - " + tag);
                    shown++;
                }
                last = page.getLast();
            } while (page.getHasMore() && shown < 50);
        }
    }
}
