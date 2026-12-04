package de.cmdjulian.kirc.testing;

import static org.assertj.core.api.Assertions.assertThat;

import de.cmdjulian.kirc.auth.Credentials;
import de.cmdjulian.kirc.model.MediaTypes;
import de.cmdjulian.kirc.model.Platform;
import org.junit.jupiter.api.Test;

/** The API from Java: fluent configuration and fixtures (the container is not started). */
class RegistryContainerJavaTest {
    @Test
    void configuresFluently() {
        try (RegistryContainer registry = new RegistryContainer(RegistryImages.DISTRIBUTION_2)
            .withBasicAuth()
            .withUser("alice", "secret")
            .withLegacyTokenKeyId(true)) {
            assertThat(registry.getAuth()).isEqualTo(RegistryContainer.Auth.BASIC);
            assertThat(registry.getUsername()).isEqualTo("alice");
            assertThat(registry.credentials()).isInstanceOf(Credentials.Basic.class);
        }
        try (RegistryContainer registry = new RegistryContainer()) {
            assertThat(registry.getUsername()).isEqualTo(RegistryContainer.DEFAULT_USERNAME);
            assertThat(registry.getPassword()).hasSize(24);
            assertThat(registry.credentials()).isSameAs(Credentials.Anonymous.INSTANCE);
        }
    }

    @Test
    void buildsFixtures() {
        ImageFixture image = ImageFixture.builder().platform(Platform.LINUX_ARM64).layers(2).layerSize(16).seed(1).build();
        ImageFixture index = ImageFixture.index(image, ImageFixture.random(1, 8));
        assertThat(index.root().getMediaType()).isEqualTo(MediaTypes.OCI_INDEX);
        assertThat(index.images()).hasSize(2);
        assertThat(ImageFixture.multiPlatform("linux/amd64", "linux/arm64").images()).hasSize(2);
    }
}
