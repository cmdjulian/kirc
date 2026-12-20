///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.BlobSource;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.ContainerConfig;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.ImageConfig;
import de.cmdjulian.kirc.model.ImageManifest;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.MediaTypes;
import de.cmdjulian.kirc.model.Platform;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;

// Usage: jbang mutate.java <src-image> <dest-image>
void main(String[] args) throws Exception {
    if (args.length < 2) {
        throw new IllegalArgumentException("Usage: mutate.java <src-image> <dest-image>");
    }
    var src = ImageReference.parse(args[0]);
    var dest = ImageReference.parse(args[1]);
    var hosts = RegistryHosts.builder().insecure("localhost:5000").build();

    try (var client = RegistryClient.builder().dockerCredentials().registryHosts(hosts).build()) {
        var resolved = client.images().resolve(src, Platform.LINUX_AMD64);
        var oldConfig = resolved.getConfig().getParsed();
        var oldC = oldConfig.getConfig() != null ? oldConfig.getConfig() : new ContainerConfig();

        var labels = new LinkedHashMap<String, String>(oldC.getLabels() != null ? oldC.getLabels() : Map.of());
        labels.put("org.example.team", "platform");

        var env = new ArrayList<String>();
        if (oldC.getEnv() != null) {
            oldC.getEnv().stream().filter(e -> !e.startsWith("APP_ENV=")).forEach(env::add);
        }
        env.add("APP_ENV=production");

        var newC = new ContainerConfig(oldC.getUser(), oldC.getExposedPorts(), env, oldC.getEntrypoint(), oldC.getCmd(),
            oldC.getVolumes(), oldC.getWorkingDir(), labels, oldC.getStopSignal(), oldC.getArgsEscaped(),
            oldC.getHealthcheck(), oldC.getShell(), oldC.getOnBuild());
        var configBytes = new ImageConfig(oldConfig.getCreated(), oldConfig.getAuthor(), oldConfig.getArchitecture(),
            oldConfig.getOsFeatures(), oldConfig.getOs(), oldConfig.getOsVersion(), oldConfig.getVariant(),
            newC, oldConfig.getRootfs(), oldConfig.getHistory()).encode();
        var configBlob = client.pushBlob(dest.getRepositoryRef(), BlobSource.of(configBytes));

        var oldM = resolved.getImageManifest();
        var manifest = new ImageManifest(oldM.getSchemaVersion(), oldM.getMediaType(), oldM.getArtifactType(),
            new Descriptor(MediaTypes.OCI_CONFIG, configBlob.getDigest(), configBytes.length),
            oldM.getLayers(), oldM.getSubject(), oldM.getAnnotations());
        var mediaType = manifest.getMediaType() != null ? manifest.getMediaType() : MediaTypes.OCI_MANIFEST;
        var pushed = client.putManifest(dest, manifest.encode(), mediaType);
        IO.println("Mutated " + src + " -> " + dest + " (" + pushed.getDigest() + ")");
    }
}
