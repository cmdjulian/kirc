package de.cmdjulian.kirc.auth;

import static org.assertj.core.api.Assertions.assertThat;

import de.cmdjulian.kirc.model.Registry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Credentials must be usable from Java without Kotlin specifics. */
class CredentialsJavaTest {
    @Test
    void credentialsAreMasked() {
        Credentials basic = Credentials.basic("user", "s3cret");
        Credentials identity = Credentials.identityToken("refresh-s3cret");
        Credentials token = Credentials.registryToken("bearer-s3cret");

        assertThat(Credentials.anonymous()).isSameAs(Credentials.Anonymous.INSTANCE);
        assertThat(Credentials.anonymous().toString()).isEqualTo("Anonymous");
        assertThat(basic.toString()).isEqualTo("Basic(username=user, password=****)");
        assertThat(identity.toString()).isEqualTo("IdentityToken(****)");
        assertThat(token.toString()).isEqualTo("RegistryToken(****)");

        assertThat(basic).isEqualTo(new Credentials.Basic("user", "s3cret"));
        assertThat(((Credentials.Basic) basic).getPassword()).isEqualTo("s3cret");
        assertThat(((Credentials.IdentityToken) identity).getToken()).isEqualTo("refresh-s3cret");
        assertThat(((Credentials.RegistryToken) token).getToken()).isEqualTo("bearer-s3cret");
    }

    @Test
    void providers() throws InterruptedException {
        Registry ghcr = new Registry("ghcr.io");
        Registry hub = Registry.DOCKER_HUB;
        Credentials basic = Credentials.basic("user", "pass");

        CredentialProvider lambda = registry -> registry.isDockerHub() ? Credentials.identityToken("t") : Credentials.anonymous();
        CredentialProvider chain = CredentialProvider.chain(
                CredentialProvider.anonymous(),
                lambda,
                CredentialProvider.of("ghcr.io", basic));

        assertThat(chain.credentials(ghcr)).isEqualTo(basic);
        assertThat(chain.credentials(hub)).isEqualTo(Credentials.identityToken("t"));
        assertThat(chain.credentials(new Registry("quay.io"))).isEqualTo(Credentials.anonymous());
        assertThat(CredentialProvider.chain(List.of(lambda)).credentials(hub)).isInstanceOf(Credentials.IdentityToken.class);
        assertThat(CredentialProvider.of(basic).credentials(hub)).isEqualTo(basic);
        assertThat(CredentialProvider.of(Map.of(ghcr, basic)).credentials(ghcr)).isEqualTo(basic);
    }
}
