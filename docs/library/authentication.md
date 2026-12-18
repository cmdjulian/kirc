# Authentication & Docker config

kirc resolves credentials per registry through a single `CredentialProvider` (`de.cmdjulian.kirc.auth.CredentialProvider`) and handles OCI/Docker `/v2/` challenge-response authentication automatically.

## Credential types (`Credentials`)

`Credentials` (`de.cmdjulian.kirc.auth.Credentials`) is a sealed hierarchy whose `toString()` always masks secrets:

| Type | Factory | Purpose |
|---|---|---|
| `Credentials.Anonymous` | `Credentials.anonymous()` | Unauthenticated access (still exchanges `/v2/` anonymous Bearer tokens when required) |
| `Credentials.Basic` | `Credentials.basic(username, password)` | Username & password (Basic auth or Bearer token exchange) |
| `Credentials.IdentityToken` | `Credentials.identityToken([username, ]token)` | OAuth refresh token (`identitytoken` in Docker `config.json`) |
| `Credentials.RegistryToken` | `Credentials.registryToken(token)` | Pre-issued Bearer token |

## Combining credential sources

Each `.credentials(...)` or `.dockerCredentials()` call on `RegistryClient.Builder` replaces the previous one. Combine multiple sources explicitly with `CredentialProvider.chain(...)`, or use the additive `credentials { ... }` block in `kirc-kotlin`:

=== "Kotlin DSL (`kirc-kotlin`)"

    ```kotlin
    import de.cmdjulian.kirc.client.RegistryClient
    import de.cmdjulian.kirc.kotlin.invoke

    RegistryClient {
        credentials {
            registry("ghcr.io") { basic("bot", token) }
            registry("registry.example.com") { identityToken(oauthToken) }
            dockerConfig()
            anyRegistry { anonymous() }
        }
    }
    ```

    In `CredentialsDsl`, per-registry entries (`registry(...)`) are checked first, followed by `dockerConfig()`, `provider(...)`, and `anyRegistry(...)` in addition order; the first non-anonymous credentials win.

=== "Builder (`kirc`, Kotlin)"

    ```kotlin
    import de.cmdjulian.kirc.auth.CredentialProvider
    import de.cmdjulian.kirc.auth.Credentials
    import de.cmdjulian.kirc.client.RegistryClient
    import de.cmdjulian.kirc.model.Registry

    val provider = CredentialProvider.chain(
        CredentialProvider.of(
            mapOf(
                Registry("ghcr.io") to Credentials.basic("bot", token),
            ),
        ),
        myCustomProvider,
        CredentialProvider.dockerConfig(),
    )

    val client = RegistryClient.builder()
        .credentials(provider)
        .build()
    ```

=== "Builder (`kirc`, Java)"

    ```java
    import de.cmdjulian.kirc.auth.CredentialProvider;
    import de.cmdjulian.kirc.auth.Credentials;
    import de.cmdjulian.kirc.client.RegistryClient;
    import de.cmdjulian.kirc.model.Registry;
    import java.util.Map;

    CredentialProvider provider = CredentialProvider.chain(
        CredentialProvider.of(Map.of(new Registry("ghcr.io"), Credentials.basic("bot", token))),
        myCustomProvider,
        CredentialProvider.dockerConfig()
    );

    RegistryClient client = RegistryClient.builder()
        .credentials(provider)
        .build();
    ```

### How `/v2/` challenge handling works

1. When a registry responds with `401 Unauthorized` and a `WWW-Authenticate` header (`Basic` or `Bearer` per RFC 7235), kirc resolves credentials for that registry from the `CredentialProvider`.
2. For `Bearer` challenges, kirc requests a scoped token from the announced `realm` / `service` / `scope` endpoint (using Basic credentials or `IdentityToken` refresh flow), caches the token per scope, refreshes it when expired, and retries the `401` once.
3. Calling `client.verifyCredentials(registry)` performs an authenticated `GET /v2/` without a repository scope to validate credentials upfront.

## Docker config (`DockerConfig`)

`CredentialProvider.dockerConfig()` (and `DockerConfigCredentialProvider`) follows Docker CLI resolution order:

1. `DOCKER_AUTH_CONFIG` environment variable (inline JSON)
2. `$DOCKER_CONFIG/config.json`
3. `~/.docker/config.json`

It supports `auths`, `credsStore`, and `credHelpers` — invoking `docker-credential-<name>` directly without a shell.

### Reading, creating & editing `config.json`

`DockerConfig` (`de.cmdjulian.kirc.docker.DockerConfig`) is an immutable `@Serializable` model with a builder for generating or updating Docker config files (for example Kubernetes `dockerconfigjson` secrets):

```kotlin
import de.cmdjulian.kirc.auth.Credentials
import de.cmdjulian.kirc.docker.DockerConfig
import java.nio.file.Path

// Create a config JSON string from scratch
val json = DockerConfig.of("registry.example.com", Credentials.basic("user", "secret")).toJson()

// Load, edit, and write back
DockerConfig.load(Path.of("config.json"))
    .toBuilder()
    .auth("ghcr.io", "user", "token")
    .credHelper("123456789012.dkr.ecr.us-east-1.amazonaws.com", "ecr-login")
    .build()
    .write(Path.of("config.json"))
```

Key methods on `DockerConfig`:
- `DockerConfig.load()` / `DockerConfig.load(path)` / `DockerConfig.parse(stringOrBytes)` / `DockerConfig.empty()`
- `authEntry(registry)` and `credentialHelper(registry)`
- `toBuilder()` → `auth(...)`, `removeAuth(...)`, `credsStore(...)`, `credHelper(...)`, `extra(...)`
- `toJson(pretty = false)`, `toJsonObject()`, `write(path)`

Next steps: pass the provider to a [client](client.md), or see [image operations](image-operations.md).
