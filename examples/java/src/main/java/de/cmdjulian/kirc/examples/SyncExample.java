package de.cmdjulian.kirc.examples;

import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.PlatformFilter;
import de.cmdjulian.kirc.image.TransferOption;
import de.cmdjulian.kirc.image.TransferResult;
import de.cmdjulian.kirc.model.ImageReference;
import de.cmdjulian.kirc.model.RepositoryRef;
import de.cmdjulian.kirc.model.Tag;
import de.cmdjulian.kirc.transport.RegistryHosts;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Mirrors {@code kirc sync}: mirrors all tags of a source repository matching a regex to a
 * destination repository.
 *
 * <p>Run:
 * <pre>{@code
 * ./gradlew run -Pexample=SyncExample --args="docker.io/library/alpine localhost:5000/mirror/alpine ^3\.21"
 * }</pre>
 */
public final class SyncExample {
    private SyncExample() {}

    public static void main(String[] args) throws InterruptedException {
        if (args.length < 2) {
            throw new IllegalArgumentException("Usage: SyncExample <src-repo> <dest-repo> [tag-regex]");
        }
        RepositoryRef srcRepo = RepositoryRef.parse(args[0]);
        RepositoryRef destRepo = RepositoryRef.parse(args[1]);
        Pattern tagPattern = args.length > 2 ? Pattern.compile(args[2]) : null;
        RegistryHosts hosts = RegistryHosts.builder().insecure("localhost:5000").build();

        try (RegistryClient client = RegistryClient.builder()
            .dockerCredentials()
            .registryHosts(hosts)
            .maxParallelTransfers(8)
            .build()) {
            List<String> tags = client.tags(srcRepo).stream()
                .filter(tag -> tagPattern == null || tagPattern.matcher(tag).find())
                .sorted()
                .toList();

            System.out.println("Syncing " + tags.size() + " tag(s) from " + srcRepo + " -> " + destRepo);
            for (String tagName : tags) {
                ImageReference src = srcRepo.withTag(new Tag(tagName));
                ImageReference dest = destRepo.withTag(new Tag(tagName));
                TransferResult result = client.images().copy(
                    src,
                    dest,
                    PlatformFilter.all(),
                    TransferOption.parallelism(4)
                );
                System.out.println("  synced " + tagName + " (" + result.getDigest() + ", " + result.getTransferredBytes() + " bytes)");
            }
        }
    }
}
