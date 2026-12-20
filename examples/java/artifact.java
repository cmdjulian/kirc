///usr/bin/env jbang --quiet "$0" "$@" ; exit $?
//JAVA 25
//DEPS de.cmdjulian.kirc:kirc:2.3.0
//DEPS org.slf4j:slf4j-nop:2.0.20

import de.cmdjulian.kirc.client.BlobSource;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.Descriptor;
import de.cmdjulian.kirc.model.Digest;
import de.cmdjulian.kirc.model.ImageManifest;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.MediaTypes;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

// Usage: jbang artifact.java <subject-image> [file] [media-type]
void main(String[] args) throws Exception {
    if (args.length == 0) {
        throw new IllegalArgumentException("Usage: artifact.java <subject-image> [file] [media-type]");
    }
    var subjectRef = ImageReference.parse(args[0]);
    var file = args.length > 1 ? Path.of(args[1]) : null;
    var mediaType = args.length > 2 ? args[2] : "application/spdx+json";
    var hosts = RegistryHosts.builder().insecure("localhost:5000").build();

    try (var client = RegistryClient.builder().dockerCredentials().registryHosts(hosts).build()) {
        var subject = client.headManifest(subjectRef);
        if (subject == null) {
            throw new IllegalStateException("Not found: " + subjectRef);
        }

        if (file != null) {
            var bytes = Files.readAllBytes(file);
            var blob = client.pushBlob(subjectRef.getRepositoryRef(), BlobSource.of(bytes));
            var empty = client.pushBlob(subjectRef.getRepositoryRef(), BlobSource.of("{}".getBytes(StandardCharsets.UTF_8)));
            var title = Map.of("org.opencontainers.image.title", file.getFileName().toString());
            var manifest = new ImageManifest(2, MediaTypes.OCI_MANIFEST, mediaType,
                new Descriptor(MediaTypes.OCI_EMPTY, empty.getDigest(), 2),
                List.of(new Descriptor(mediaType, blob.getDigest(), bytes.length, null, title, null)),
                subject, title).encode();
            var pushed = client.putManifest(subjectRef.getRepositoryRef().withDigest(Digest.of(manifest)), manifest, MediaTypes.OCI_MANIFEST);
            IO.println("Attached " + pushed.getDigest() + " -> " + subject.getDigest());
        }

        for (var ref : client.referrers(subjectRef.getRepositoryRef(), subject.getDigest())) {
            var type = ref.getArtifactType() != null ? ref.getArtifactType() : ref.getMediaType();
            IO.println("Referrer: " + ref.getDigest() + "  " + type + "  (" + ref.getSize() + " bytes)");
        }
    }
}
