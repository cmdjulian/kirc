# Client & transport

`RegistryClient` (`de.cmdjulian.kirc.client.RegistryClient`) is the entry point for all registry communication. It is **thread-safe** and `AutoCloseable` — create one client per application (or credential set) and close it on shutdown.

## Constructing a client

Use the `kirc-kotlin` DSL or the plain builder; both configure the same options.

=== "Kotlin DSL (`kirc-kotlin`)"

    ```kotlin
    import de.cmdjulian.kirc.client.RegistryClient
    import de.cmdjulian.kirc.kotlin.invoke
    import kotlin.time.Duration.Companion.seconds

    val client = RegistryClient {
        credentials {
            registry("ghcr.io") { basic("bot", token) }
            dockerConfig()
        }
        hosts {
            insecure("localhost:5000")
        }
        transfers {
            maxParallel = 8
        }
        timeouts {
            connect = 10.seconds
            idle = 60.seconds
            response = 300.seconds
        }
        maxAttempts = 3
        userAgent = "my-app/1.0"
    }
    ```

=== "Builder (`kirc` / Java)"

    ```java
    import de.cmdjulian.kirc.client.RegistryClient;
    import de.cmdjulian.kirc.transport.RegistryHosts;
    import java.time.Duration;

    RegistryClient client = RegistryClient.builder()
        .dockerCredentials()
        .registryHosts(RegistryHosts.builder().insecure("localhost:5000").build())
        .maxParallelTransfers(8)
        .connectTimeout(Duration.ofSeconds(10))
        .idleTimeout(Duration.ofSeconds(60))
        .responseTimeout(Duration.ofMinutes(5))
        .maxAttempts(3)
        .userAgent("my-app/1.0")
        .build();
    ```

For an unauthenticated client with default settings, call `RegistryClient.create()`.

### Builder options

Every option has a builder method and a DSL equivalent:

| Builder method | DSL (`RegistryClient { … }`) | Default | Description |
|---|---|---|---|
| `credentials(...)` / `dockerCredentials()` | `credentials { … }` | `CredentialProvider.anonymous()` | Registry credential resolution (see [Authentication](authentication.md)) |
| `registryHosts(hosts)` | `hosts { … }` or `hosts(hosts)` | `RegistryHosts.DEFAULT` | Insecure registries and custom endpoint overrides |
| `transport(transport)` | `transport(transport)` | Internal `JdkHttpTransport` | Custom `HttpTransport` (TLS, mTLS, proxy) |
| `blobCache(cache)` | `blobCache = cache` | `null` | Optional [BlobCache](blob-cache.md) for layers and configs |
| `maxParallelTransfers(n)` | `transfers { maxParallel = n }` | `5` (`>= 1`) | Upper bound on parallel blob transfers per high-level operation (`pull` / `copy` / `export` default to `3`, `push` to this value); also the size of the default transport's `HttpClient` pool |
| `chunkSize(bytes)` | `transfers { chunkSize = bytes }` | `null` (streamed) | Optional chunk size (`> 0`) for chunked blob uploads |
| `connectTimeout(d)` | `timeouts { connect = d }` | `30s` | TCP/TLS connect timeout of the default transport |
| `idleTimeout(d)` | `timeouts { idle = d }` | `60s` | How long a response body read may block |
| `responseTimeout(d)` | `timeouts { response = d }` | `5m` | How long to wait for response headers |
| `maxAttempts(n)` | `maxAttempts = n` | `3` | Retry attempts for idempotent requests |
| `userAgent(ua)` | `userAgent = ua` | `kirc/<version>` | `User-Agent` header sent to registries |

Disabling a timeout differs between the two APIs:

- **Builder:** `null` disables a timeout, as does a duration too large to count in nanoseconds, such as `ChronoUnit.FOREVER.getDuration()`.
- **DSL:** `Duration.INFINITE` disables a timeout; `null` keeps the default.

## TLS, proxies & custom transport (`JdkHttpTransport`)

HTTP settings are configured **per client** via `JdkHttpTransport` (`de.cmdjulian.kirc.transport.JdkHttpTransport`), never via JVM-wide system properties.

```kotlin
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.transport.JdkHttpTransport
import de.cmdjulian.kirc.transport.RegistryHosts
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.time.Duration

val hosts = RegistryHosts.builder()
    .insecure("registry.internal:5000")
    .build()

val transport = JdkHttpTransport.builder()
    .trustedCertificates(listOf(myCaCertificate)) // or .trustStore(ks)
    .keyStore(clientKeyStore, keyPassword)        // optional mTLS client certificate
    .proxy(ProxySelector.of(InetSocketAddress("proxy.internal", 3128)))
    .proxyCredentials("proxy-user", "secret".toCharArray())
    .connectTimeout(Duration.ofSeconds(10))
    .insecureRegistries(hosts)
    .build()

val client = RegistryClient.builder()
    .transport(transport)
    .registryHosts(hosts)
    .build()
```

!!! note "Transport ownership"
    A `RegistryClient` **does not close** an `HttpTransport` passed to `.transport(...)`. Close `transport` yourself after closing the `RegistryClient`. An internal transport created by `RegistryClient` when `.transport(...)` is omitted is closed automatically by `client.close()`.

### `JdkHttpTransport.Builder` options

- `clients(count: Int)` — size of the internal `HttpClient` pool.
- `sslContext(SSLContext)` / `trustStore(KeyStore)` / `trustedCertificates(Collection<X509Certificate>)` — custom server CA verification.
- `keyStore(KeyStore, CharArray)` — client certificate for mutual TLS (mTLS).
- `insecureSkipTlsVerify(Boolean)` — skip TLS certificate verification globally on this transport.
- `insecureRegistries(RegistryHosts)` — skip TLS certificate verification only for registries marked insecure in `RegistryHosts`.
- `proxy(ProxySelector)` / `proxyCredentials(String, CharArray)` — HTTP proxy configuration.
- `connectTimeout(Duration?)` — transport connect timeout.

## Registry routing & insecure hosts (`RegistryHosts`)

`RegistryHosts` (`de.cmdjulian.kirc.transport.RegistryHosts`) controls endpoint routing and TLS verification per registry:

```kotlin
import de.cmdjulian.kirc.transport.RegistryHosts
import java.net.URI

val hosts = RegistryHosts.builder()
    .insecure("localhost:5000")
    .endpoint("docker.io", URI.create("https://mirror.internal:5000"))
    .build()
```

- `docker.io` routes to `registry-1.docker.io` by default.
- Loopback hosts (`localhost`, `127.0.0.0/8`, `::1`) and registries marked `insecure(...)` try HTTPS without certificate verification first, then fall back to plain HTTP.
- `endpoint(registry, baseUri)` overrides the base URI(s) used for a registry (useful for pull-through mirrors or local test registries).

Next steps: configure [authentication](authentication.md), then run [image operations](image-operations.md).
