package de.cmdjulian.kirc.docker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.cmdjulian.kirc.CredentialsException;
import de.cmdjulian.kirc.auth.CredentialProvider;
import de.cmdjulian.kirc.auth.Credentials;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.model.Registry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Docker config reading, writing and the credential provider must be usable from Java. */
class DockerConfigJavaTest {
    @Test
    void loadAndProvide(@TempDir Path dir) throws IOException, InterruptedException {
        Path file = dir.resolve(".docker").resolve("config.json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, """
                {"auths": {
                  "https://index.docker.io/v1/": {"auth": "dXNlcjpwYXNz"},
                  "ghcr.io": {"identitytoken": "refresh"}
                }, "currentContext": "default"}
                """);

        DockerConfig config = DockerConfig.load(file);
        assertThat(config.authEntry(Registry.DOCKER_HUB).credentials()).isEqualTo(Credentials.basic("user", "pass"));
        assertThat(config.getExtra()).containsOnlyKeys("currentContext");
        assertThat(DockerConfig.load(Map.of(), dir)).isEqualTo(config);
        assertThat(DockerConfig.load(Map.of("DOCKER_AUTH_CONFIG", "{}"), dir).isEmpty()).isTrue();

        DockerConfigCredentialProvider provider = DockerConfigCredentialProvider.builder()
                .environment(Map.of())
                .homeDirectory(dir)
                .helperTimeout(Duration.ofSeconds(5))
                .cacheTtl(Duration.ofMinutes(1))
                .build();
        assertThat(provider.credentials(new Registry("docker.io"))).isEqualTo(Credentials.basic("user", "pass"));
        assertThat(provider.credentials(new Registry("ghcr.io"))).isEqualTo(Credentials.identityToken("refresh"));
        assertThat(provider.credentials(new Registry("quay.io"))).isSameAs(Credentials.anonymous());
        provider.reload();

        CredentialProvider chained = CredentialProvider.chain(
                CredentialProvider.fromDockerConfig(file),
                CredentialProvider.of("quay.io", Credentials.basic("q", "p")));
        assertThat(chained.credentials(new Registry("quay.io"))).isEqualTo(Credentials.basic("q", "p"));

        try (RegistryClient client = RegistryClient.builder().credentials(provider).build()) {
            assertThat(client).isNotNull();
        }
        try (RegistryClient client = RegistryClient.builder().dockerCredentials().build()) {
            assertThat(client).isNotNull();
        }
    }

    @Test
    void write(@TempDir Path dir) throws IOException {
        DockerConfig config = DockerConfig.builder()
                .auth("docker.io", "user", "pass")
                .auth("ghcr.io", Credentials.identityToken("me", "refresh"))
                .auth("quay.io", AuthEntry.of(Credentials.basic("q", "p"), "me@example.com"))
                .credHelper("gcr.io", "gcloud")
                .build();
        Path file = dir.resolve("kaniko/.docker/config.json");

        config.write(file);

        assertThat(DockerConfig.load(file)).isEqualTo(config);
        assertThat(config.toJson()).startsWith("{\"auths\":{\"ghcr.io\":{\"auth\":\"bWU6\",\"identitytoken\":\"refresh\"}");
        assertThat(DockerConfig.of("registry-1.docker.io", Credentials.basic("u", "p")).getAuths())
                .containsOnlyKeys(DockerConfig.DOCKER_HUB_KEY);
        assertThat(DockerConfig.normalizeKey("https://index.docker.io/v1")).isEqualTo(DockerConfig.DOCKER_HUB_KEY);
        assertThat(DockerConfig.registryKey(Registry.DOCKER_HUB)).isEqualTo(DockerConfig.DOCKER_HUB_KEY);
        assertThatThrownBy(() -> DockerConfig.parse("{\"auths\":{\"a\":{\"auth\":\"!!\"}}}"))
                .isInstanceOf(CredentialsException.class);
    }

    @Test
    void credentialHelper() {
        CredentialHelper helper = CredentialHelper.builder("kirc-java-missing")
                .searchPath("/nonexistent")
                .timeout(Duration.ofSeconds(1))
                .build();

        assertThat(helper.getProgram()).isEqualTo("docker-credential-kirc-java-missing");
        assertThat(helper.isInstalled()).isFalse();
        assertThat(helper.executable()).isNull();
        assertThat(CredentialHelper.DEFAULT_TIMEOUT).isEqualTo(Duration.ofSeconds(30));
        assertThatThrownBy(() -> helper.get("x")).isInstanceOf(CredentialsException.class);
    }
}
