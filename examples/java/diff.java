///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.Digest;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Platform;
import java.util.HashSet;

// Usage: jbang diff.java [image-a] [image-b]
void main(String[] args) throws Exception {
    var first = ImageReference.parse(args.length > 0 ? args[0] : "alpine:3.20");
    var second = ImageReference.parse(args.length > 1 ? args[1] : "alpine:3.21");

    try (var client = RegistryClient.builder().dockerCredentials().build()) {
        var a = client.images().resolve(first, Platform.LINUX_AMD64).getImageManifest().getLayers();
        var b = client.images().resolve(second, Platform.LINUX_AMD64).getImageManifest().getLayers();
        var sizeA = a.stream().mapToLong(Descriptor::getSize).sum();
        var sizeB = b.stream().mapToLong(Descriptor::getSize).sum();
        var setA = new HashSet<Digest>();
        a.forEach(l -> setA.add(l.getDigest()));
        var setB = new HashSet<Digest>();
        b.forEach(l -> setB.add(l.getDigest()));

        var shared = new HashSet<>(setA);
        shared.retainAll(setB);
        var added = new HashSet<>(setB);
        added.removeAll(setA);
        var removed = new HashSet<>(setA);
        removed.removeAll(setB);

        IO.println("Diff " + first + " -> " + second);
        IO.println("  Size:    " + sizeA + " -> " + sizeB + " bytes (delta: " + (sizeB - sizeA) + ")");
        IO.println("  Shared:  " + shared.size());
        IO.println("  Added:   " + added.size());
        IO.println("  Removed: " + removed.size());
    }
}
