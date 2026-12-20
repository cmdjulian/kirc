///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.Platform;

// Usage: jbang inspect.java [image] [platform]
void main(String[] args) throws Exception {
    var ref = ImageReference.parse(args.length > 0 ? args[0] : "alpine:3.21");
    var platform = args.length > 1 ? Platform.parse(args[1]) : Platform.LINUX_AMD64;

    try (var client = RegistryClient.builder().dockerCredentials().build()) {
        var image = client.images().resolve(ref, platform);
        var config = image.getConfig().getParsed();
        IO.println("Image:    " + ref);
        IO.println("Digest:   " + image.getDigest());
        IO.println("Platform: " + image.getPlatform());
        IO.println("Created:  " + (config.getCreated() != null ? config.getCreated() : "n/a"));
        IO.println("Cmd:      " + (config.getConfig() != null ? config.getConfig().getCmd() : null));
        IO.println("Labels:   " + (config.getConfig() != null ? config.getConfig().getLabels() : null));
        IO.println("Layers:   " + image.getImageManifest().getLayers().size());
    }
}
