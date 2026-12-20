package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.Digest;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.reactor.KircReactor;
import de.cmdjulian.kirc.reactor.ReactiveRegistryClient;

/**
 * Demonstrates {@code kirc-reactor} from Java: lazy Project Reactor {@code Mono} and {@code Flux}
 * wrappers running on a virtual-thread {@code Scheduler}. Disposing a subscription aborts the
 * underlying HTTP transfer.
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=ReactorExample --args="alpine:3.21"
 * }</pre>
 */
public final class ReactorExample {
    private ReactorExample() {}

    public static void main(String[] args) {
        ImageReference ref = ImageReference.parse(args.length > 0 ? args[0] : "alpine:3.21");

        try (ReactiveRegistryClient client = KircReactor.reactive(RegistryClient.builder().dockerCredentials().build())) {
            Digest digest = client.images().resolve(ref)
                .map(resolved -> resolved.getDigest())
                .block();
            System.out.println("Resolved " + ref + " -> " + digest);

            System.out.println("First 10 tags:");
            client.tagPages(ref.getRepositoryRef(), 10)
                .take(1)
                .flatMapIterable(page -> page.getItems())
                .doOnNext(tag -> System.out.println("  - " + tag))
                .blockLast();
        }
    }
}
