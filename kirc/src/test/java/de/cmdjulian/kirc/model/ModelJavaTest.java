package de.cmdjulian.kirc.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.cmdjulian.kirc.DigestMismatchException;
import de.cmdjulian.kirc.InvalidReferenceException;
import de.cmdjulian.kirc.KircException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The model must be usable from Java without Kotlin specifics. */
class ModelJavaTest {
    @Test
    void imageReference() {
        ImageReference reference = ImageReference.parse("ubuntu:22.04");

        assertThat(reference.toString()).isEqualTo("docker.io/library/ubuntu:22.04");
        assertThat(reference.getFamiliarString()).isEqualTo("ubuntu:22.04");
        assertThat(reference.getRegistry()).isEqualTo(Registry.DOCKER_HUB);
        assertThat(reference.getRegistry().getApiHost()).isEqualTo("registry-1.docker.io");
        assertThat(reference.getRepository().getPath()).isEqualTo("library/ubuntu");
        assertThat(reference.getTag()).isEqualTo(new Tag("22.04"));
        assertThat(reference.getDigest()).isNull();
        assertThat(new ImageReference("docker.io/library/ubuntu:22.04")).isEqualTo(reference);
        assertThat(new ImageReference(Registry.DOCKER_HUB, new Repository("ubuntu")).getTag()).isEqualTo(Tag.LATEST);
        assertThat(reference.withTag("24.04").withRegistry("ghcr.io").toString()).isEqualTo("ghcr.io/library/ubuntu:24.04");
        assertThat(ImageReference.isValid("Not Valid")).isFalse();
        assertThat(ImageReference.parseOrNull("Not Valid")).isNull();
        assertThatThrownBy(() -> ImageReference.parse("Not Valid"))
                .isInstanceOf(InvalidReferenceException.class)
                .isInstanceOf(KircException.class);
    }

    @Test
    void platform() {
        Platform platform = Platform.parse("linux/arm64/v8");

        assertThat(platform.getOs()).isEqualTo("linux");
        assertThat(platform.getArchitecture()).isEqualTo("arm64");
        assertThat(platform.getVariant()).isEqualTo("v8");
        assertThat(platform.normalize()).isEqualTo(new Platform("linux", "arm64"));
        assertThat(platform.format()).isEqualTo("linux/arm64/v8");
        assertThat(Platform.current()).isNotNull();

        PlatformMatcher matcher = PlatformMatcher.only(platform);
        List<Platform> candidates = List.of(Platform.LINUX_AMD64, new Platform("linux", "arm", "v7"), Platform.LINUX_ARM64);
        assertThat(matcher.select(candidates)).isEqualTo(Platform.LINUX_ARM64);
        assertThat(candidates.stream().sorted(matcher).toList().get(0)).isEqualTo(Platform.LINUX_ARM64);
        assertThat(matcher.matches(Platform.LINUX_AMD64)).isFalse();
        assertThat(PlatformMatcher.current().matches(Platform.current())).isTrue();
        assertThat(PlatformMatcher.host(Platform.LINUX_AMD64).select(candidates)).isEqualTo(Platform.LINUX_AMD64);
    }

    @Test
    void digest() throws IOException {
        byte[] content = "hello world".getBytes(StandardCharsets.UTF_8);
        Digest digest = Digest.of(content);

        assertThat(digest.getAlgorithm()).isEqualTo(Digest.Algorithm.SHA256);
        assertThat(digest).isEqualTo(Digest.parse("sha256:b94d27b9934d3e08a52e52d7da7dabfac484efe37a5380ee9088f7ace2efcde9"));
        assertThat(Digest.of(content, Digest.Algorithm.SHA512).getHex()).hasSize(128);
        assertThat(Digest.compute(new ByteArrayInputStream(content))).isEqualTo(digest);

        try (DigestingInputStream in = new DigestingInputStream(new ByteArrayInputStream(content), digest, content.length)) {
            assertThat(in.readAllBytes()).isEqualTo(content);
            assertThat(in.digest()).isEqualTo(digest);
        }

        InputStream wrong = new DigestingInputStream(new ByteArrayInputStream(content), Digest.of(new byte[0]));
        assertThatThrownBy(wrong::readAllBytes).isInstanceOf(DigestMismatchException.class);

        DigestingInputStream unread = new DigestingInputStream(new ByteArrayInputStream(content), Digest.of(new byte[0]));
        assertThatThrownBy(unread::close).isInstanceOf(DigestMismatchException.class);
        new DigestingInputStream(new ByteArrayInputStream(content), digest).abort();

        DigestingOutputStream out = new DigestingOutputStream(new ByteArrayOutputStream());
        out.write(content);
        out.close();
        assertThat(out.digest()).isEqualTo(digest);
    }

    @Test
    void manifest() {
        byte[] bytes = ("{\"schemaVersion\":2,\"mediaType\":\"" + MediaTypes.OCI_MANIFEST + "\",\"config\":"
                + "{\"mediaType\":\"" + MediaTypes.OCI_EMPTY + "\",\"digest\":\"" + Descriptor.EMPTY.getDigest()
                + "\",\"size\":2},\"layers\":[]}").getBytes(StandardCharsets.UTF_8);

        ManifestResponse response = new ManifestResponse(bytes, null);

        assertThat(response.getMediaType()).isEqualTo(MediaTypes.OCI_MANIFEST);
        assertThat(response.getParsed()).isInstanceOf(ImageManifest.class);
        ImageManifest manifest = (ImageManifest) response.getParsed();
        assertThat(manifest.getConfig().getDigest()).isEqualTo(Descriptor.EMPTY.getDigest());
        assertThat(new Descriptor(MediaTypes.OCI_LAYER_TAR_GZIP, Digest.of(bytes), bytes.length).getUrls()).isEmpty();
        assertThat(MediaTypes.isIndex(MediaTypes.DOCKER_MANIFEST_LIST)).isTrue();
    }
}
