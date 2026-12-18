# Testing (`kirc-testing`)

`kirc-testing` (`de.cmdjulian.kirc.testing`) provides Testcontainers-based registry fixtures and deterministic in-memory OCI images for JVM integration tests.

## `RegistryContainer`

`RegistryContainer` is a `GenericContainer<RegistryContainer>` wrapping `registry:3` (or `registry:2` via `RegistryImages.DISTRIBUTION_2`) with optional Basic or Bearer token authentication (`cesanta/docker_auth`):

```kotlin
import de.cmdjulian.kirc.testing.ImageFixture
import de.cmdjulian.kirc.testing.RegistryContainer
import de.cmdjulian.kirc.testing.RegistryContainer.Auth

val registry = RegistryContainer()
    .withAuth(Auth.TOKEN) // or .withBasicAuth() / .withTokenAuth()
    .withUser("ci", "ci-secret")
registry.start()

registry.client().use { client ->
    val fixture = ImageFixture.builder()
        .file("/etc/hello.txt", "hello world\n")
        .label("org.example.version", "1.0")
        .cmd("/bin/sh")
        .build()

    val ref = registry.reference("team/app:1.0")
    fixture.push(client, ref)
    assert(client.images().exists(ref))
}
```

### `RegistryContainer` helpers

- `withAuth(Auth.ANONYMOUS | Auth.BASIC | Auth.TOKEN)`, `withBasicAuth()`, `withTokenAuth()`
- `withUser(username, password)` — first call replaces the default `kirc` user
- `client()`, `client(username, password)`, `anonymousClient()`, `clientBuilder()`
- `registryHosts()`, `credentials()`, `reference(name)`, `repository(name)`, `endpoint`, `baseUri`, `tokenRealm`

## `ImageFixture`

`ImageFixture` implements `ImageSource` and builds immutable, deterministic in-memory images and multi-platform indexes with real gzipped tar layers:

- `ImageFixture.random()` / `ImageFixture.random(layers, layerSize)`
- `ImageFixture.multiPlatform(Platform.LINUX_AMD64, Platform.LINUX_ARM64)`
- `ImageFixture.index(vararg images)` / `ImageFixture.index(list)`
- `ImageFixture.builder()` → `.platform(...)`, `.layers(...)`, `.layerSize(...)`, `.seed(...)`, `.docker(Boolean)`, `.file(path, content)`, `.label(key, value)`, `.cmd(...)`, `.config { ... }`, `.build()`
- `fixture.push(client, reference)` pushes directly to a registry and returns a `TransferResult`.

Next steps: build the client under test as described in [Client & transport](client.md).
