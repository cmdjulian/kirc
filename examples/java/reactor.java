///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc-reactor:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Platform;
import de.cmdjulian.kirc.reactor.KircReactor;

// Usage: jbang reactor.java [image] [platform]
void main(String[] args) {
    var ref = ImageReference.parse(args.length > 0 ? args[0] : "alpine:3.21");
    var platform = args.length > 1 ? Platform.parse(args[1]) : Platform.LINUX_AMD64;

    try (var client = KircReactor.reactive(RegistryClient.builder().dockerCredentials().build())) {
        var digest = client.images().resolve(ref, platform).map(r -> r.getDigest()).block();
        IO.println("Resolved " + ref + " -> " + digest);
        client.tagPages(ref.getRepositoryRef(), 10)
            .take(1)
            .flatMapIterable(page -> page.getItems())
            .doOnNext(IO::println)
            .blockLast();
    }
}
