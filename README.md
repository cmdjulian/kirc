[![](https://jitpack.io/v/cmdjulian/kirc.svg)](https://jitpack.io/#cmdjulian/kirc)
[![Build](https://github.com/cmdjulian/kirc/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/cmdjulian/kirc/actions/workflows/build.yml)
[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=cmdjulian_kirc&metric=alert_status)](https://sonarcloud.io/summary/new_code?id=cmdjulian_kirc)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=cmdjulian_kirc&metric=coverage)](https://sonarcloud.io/summary/new_code?id=cmdjulian_kirc)

# kirc – (k)container image registry client

![kirc](./logo.png)

kirc is a client for OCI / Docker container registries for the JVM, written in Kotlin and usable from Java. It speaks
the [OCI distribution API 1.1](https://github.com/opencontainers/distribution-spec) and understands OCI images and
Docker schema 2 images, and it behaves like the Docker daemon where both do the same thing: reference normalization,
authentication (Basic, Bearer tokens, refresh tokens, `config.json` and credential helpers), push and pull, and the
`docker save` / `docker load` archive formats.

- **One blocking core, four ways to call it:** blocking Kotlin, Java (virtual threads), Kotlin coroutines and Project
  Reactor, with the same methods in all of them.
- **High-level operations:** resolve, pull, push, copy, export to and import from image archives (`docker save` tar,
  tar.gz, tar.zst, OCI layout), with platform selection, parallel transfers and progress.
- **Bounded resources:** layers are streamed, never held in memory; memory depends on the number of parallel transfers,
  not on image size. Proven by tests with a 48 MiB heap and multi-GiB images.
- **GraalVM native image** without any reachability metadata, proven by running the test suite natively.
- **Small:** the JDK `HttpClient`, kotlinx-serialization, commons-compress (tar), aircompressor (pure Java zstd) and
  kotlin-logging over the SLF4J API.

kirc 2 is a rewrite. Coming from 1.x? See the [migration guide](docs/migration-v1-to-v2.md). The design is described
in [docs/v2-plan.md](docs/v2-plan.md).

## Modules

| Module | Contents | Depends on |
|---|---|---|
| `kirc` | the client: `model`, `transport`, `auth`, `docker` (config + credential helpers), `client` (distribution API), `image` (high-level operations), `archive` | kotlin-stdlib, kotlinx-serialization-json, commons-compress, aircompressor, kotlin-logging, slf4j-api |
| `kirc-kotlin` | opt-in Kotlin API for the blocking client: `RegistryClient { … }` configuration DSL, named arguments instead of vararg options (`images.pull(ref, dir, platforms = …) { progress -> }`) | kirc |
| `kirc-coroutines` | `RegistryClient.suspending()` / `SuspendingRegistryClient { … }`: `suspend` twins of every method with named options and a suspending progress lambda, pages as `Flow` | kirc-kotlin, kotlinx-coroutines-core |
| `kirc-reactor` | `RegistryClient.reactive()` / `KircReactor.reactive(client)`: `Mono` twins, pages as `Flux` | kirc, reactor-core |
| `kirc-testing` | Testcontainers registry (anonymous, Basic, token auth) and small image fixtures for tests | kirc, testcontainers |

Requires Java 21. Published on [JitPack](https://jitpack.io/#cmdjulian/kirc) as `com.github.cmdjulian.kirc:<module>:<version>`:

```kotlin
repositories {
    mavenCentral()
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.cmdjulian.kirc:kirc:2.0.0-RC1")
    implementation("com.github.cmdjulian.kirc:kirc-coroutines:2.0.0-RC1") // or kirc-kotlin, kirc-reactor
    testImplementation("com.github.cmdjulian.kirc:kirc-testing:2.0.0-RC1")
}
```

```xml
<repositories>
    <repository>
        <id>jitpack.io</id>
        <url>https://jitpack.io</url>
    </repository>
</repositories>

<dependency>
    <groupId>com.github.cmdjulian.kirc</groupId>
    <artifactId>kirc</artifactId>
    <version>2.0.0-RC1</version>
</dependency>
```

## Quick start

### Kotlin (blocking)

```kotlin
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import java.nio.file.Path

RegistryClient.builder().dockerCredentials().build().use { client ->
    val reference = ImageReference.parse("alpine:3.21")            // docker.io/library/alpine:3.21
    val image = client.images().resolve(reference, Platform.LINUX_ARM64)
    println("${image.digest} ${image.platform} ${image.config.parsed.config?.cmd}")

    client.tags(reference.repositoryRef).forEach(::println)
    client.images().pull(reference, Path.of("alpine-layout"))       // OCI image layout, this machine's platform
    client.images().copy(reference, ImageReference.parse("registry.example.com/mirror/alpine:3.21"))
}
```

`RegistryClient` is thread-safe; create one per application (or per set of credentials) and close it on shutdown.

### Kotlin DSL and named arguments (`kirc-kotlin`)

An opt-in module for blocking Kotlin code: a configuration DSL on top of the builder and named arguments instead of
the vararg options of the operations. A call without named options still goes to the core method.

```kotlin
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.kotlin.pull
import kotlin.time.Duration.Companion.seconds

RegistryClient {
    credentials {
        registry("ghcr.io") { basic("bot", token) }
        dockerConfig()
    }
    hosts { insecure("localhost:5000") }
    transfers { maxParallel = 8 }
    timeouts { connect = 10.seconds }
}.use { client ->
    val alpine = ImageReference.parse("alpine:3.21")
    client.images().pull(alpine, Path.of("alpine"), platforms = PlatformFilter.all()) { event -> println(event) }
}
```

The trailing progress lambda is a `ProgressListener`: it runs on the transfer threads, several at once.

### Java (virtual threads)

Calls block the calling thread, which is cheap on a virtual thread. Interrupting the thread aborts the call (HTTP
exchanges included) with a plain `InterruptedException`.

```java
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.PlatformFilter;
import de.cmdjulian.kirc.image.TransferOption;
import de.cmdjulian.kirc.model.ImageReference;
import java.nio.file.Path;
import java.util.concurrent.Executors;

ImageReference nginx = ImageReference.parse("nginx:1.27");
try (RegistryClient client = RegistryClient.builder().dockerCredentials().build();
     var executor = Executors.newVirtualThreadPerTaskExecutor()) {
    var digest = executor.submit(() -> client.images().manifestDigest(nginx));
    var pulled = executor.submit(() -> client.images().pull(nginx, Path.of("nginx"),
        PlatformFilter.all(), TransferOption.parallelism(4)));
    System.out.println(digest.get() + " " + pulled.get().getTransferredBytes());
}
```

Every method that does I/O declares `InterruptedException` (and `IOException` where Java callers must handle it);
the client is built with a builder, operation options are trailing varargs like `Files.copy(…, REPLACE_EXISTING)`,
factories and constants are static. References, tags, digests and platforms are passed typed everywhere: parse a
`String` once at the edge with `ImageReference.parse`, `Tag(…)`, `Digest.parse` or `Platform.parse`.

```java
RegistryClient mirror = RegistryClient.builder()
    .credentials("registry.example.com", Credentials.basic("user", "secret"))
    .maxParallelTransfers(8)
    .build();
ImageReference alpine = ImageReference.parse("alpine:3.21");
client.images().copy(alpine, ImageReference.parse("registry.example.com/mirror/alpine:3.21"),
    CopyOption.destinationClient(mirror), CopyOption.INCLUDE_REFERRERS, TransferOption.parallelism(8));
client.images().export(alpine, Path.of("alpine.tar.zst"),
    Compression.ZSTD, PlatformFilter.all(), ExportOption.progress(event -> System.out.println(event)));
```

Options are sealed types (`PullOption`, `PushOption`, `CopyOption`, `ExportOption`, `ArchiveOption`), so the compiler
only accepts the options an operation understands; two options of one kind, or `null`, are an
`IllegalArgumentException` before anything is transferred.

### Kotlin coroutines (`kirc-coroutines`)

```kotlin
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient

SuspendingRegistryClient { credentials { dockerConfig() } }.use { client ->   // or RegistryClient.suspending()
    val image = client.images().resolve(ImageReference.parse("ghcr.io/cmdjulian/kirc:latest"))
    client.tagPages(image.reference.repositoryRef, 100).collect { page -> println(page.items) }
    client.images().pull(image.reference, Path.of("kirc"), parallelism = 4) { event -> updateUi(event) }
}
```

Each call runs the blocking core on a new virtual thread owned by the facade and suspends until it returns; it never
blocks `Dispatchers.Default`/`IO`. Cancelling the coroutine interrupts that thread and aborts the HTTP exchanges. The
progress lambda suspends and runs in the caller's coroutine context, one event at a time; the transfer never waits for
it (pending `PROGRESS` events of a blob are conflated, the others are all delivered before the call returns).

### Project Reactor (`kirc-reactor`)

```kotlin
import de.cmdjulian.kirc.reactor.reactive

val client = RegistryClient.builder().dockerCredentials().build().reactive()
client.images().resolve(ImageReference.parse("nginx:1.27"))
    .map { it.digest }
    .subscribe(::println)
```

In Java: `ReactiveRegistryClient client = KircReactor.reactive(RegistryClient.create());`. `Mono`s are lazy (each
subscription calls again), run on the facade's virtual threads and abort the call when disposed.

## Authentication

Credentials come from a `CredentialProvider`, asked per registry:

```kotlin
RegistryClient.builder()
    .dockerCredentials()                                              // like the Docker CLI, see below
    .credentials("registry.example.com", Credentials.basic("user", "secret"))  // or one registry only
    .credentials(CredentialProvider.chain(myProvider, CredentialProvider.dockerConfig()))
    .build()
```

`Credentials` are `Anonymous`, `Basic`, `IdentityToken` (OAuth refresh token, as `docker login` stores for some
registries) and `RegistryToken` (a bearer token); `toString` masks secrets. The client pings `/v2/` once per registry,
follows the challenge (`Basic` or `Bearer` per RFC 7235), fetches and caches tokens per scope (anonymous tokens
included), refreshes them, and retries a 401 exactly once.

### Docker config

`dockerCredentials()` / `CredentialProvider.dockerConfig()` look credentials up exactly like the Docker CLI:
`DOCKER_AUTH_CONFIG`, then `$DOCKER_CONFIG/config.json` or `~/.docker/config.json`; per registry `credHelpers`, then
`credsStore`, then `auths` (`auth`, `identitytoken`, `registrytoken`). Credential helpers (`docker-credential-<name>`)
are run without a shell, with a timeout. `DockerConfigCredentialProvider.builder()` configures the file, environment,
podman's `auth.json`, helper timeout and caching.

`DockerConfig` also writes configs, e.g. for Kubernetes `dockerconfigjson` secrets or Kaniko:

```kotlin
val json = DockerConfig.of("registry.example.com", Credentials.basic("user", "secret")).toJson()
DockerConfig.load(path).toBuilder().auth("ghcr.io", "user", "token").build().write(path)
```

### TLS, proxies and plain HTTP

The transport is `JdkHttpTransport` (the JDK `HttpClient`), configurable per client and never through JVM-wide
properties:

```kotlin
val transport = JdkHttpTransport.builder()
    .trustedCertificates(listOf(myCaCertificate))     // or trustStore(...), keyStore(...) for mTLS
    .proxy(ProxySelector.of(InetSocketAddress("proxy", 3128)))
    .proxyCredentials("user", "secret".toCharArray())
    .connectTimeout(Duration.ofSeconds(10))
    .build()
val hosts = RegistryHosts.builder().insecure("registry.internal:5000").build()
RegistryClient.builder().transport(JdkHttpTransport.builder().insecureRegistries(hosts).build()).registryHosts(hosts).build()
```

Like the Docker daemon, `localhost`, `127.0.0.0/8`, `::1` and registries marked insecure are tried over `https`
without certificate verification first, then over plain `http`. Docker Hub (`docker.io`) is reached at
`registry-1.docker.io`. `RegistryHosts.builder().endpoint(registry, uri)` points a registry at any base URI.

## Image references

`ImageReference.parse` (or the `ImageReference(String)` constructor) follows the Docker CLI's grammar and
normalization: `alpine` is `docker.io/library/alpine:latest`, `index.docker.io` becomes `docker.io`, `host:port/…` and
`localhost/…` are registries, `name@sha256:…` is pinned. `toString()` is the full normalized form and parses back to
the same reference, `familiarString` is the short form Docker shows (`alpine:latest`). `withTag`, `withDigest`,
`withRegistry` and `repositoryRef` derive related references; `ImageReference.isValid` / `parseOrNull` validate.

## High-level operations

`client.images()` gives `ImageOperations`:

| Method | What it does |
|---|---|
| `resolve(ref[, platform \| matcher])` | the manifest for a platform (default: this machine's, like `docker pull`), its index, config and platform; follows nested indexes, skips attestations, falls back to the config's platform |
| `resolveAll(ref)` | every platform image of an index |
| `exists(ref)`, `manifestDigest(ref)`, `config(ref[, platform])`, `deleteManifest(ref)` | `HEAD` / digest / config; `deleteManifest` resolves a tag to its digest first |
| `pull(ref, layoutDir \| ImageSink, PullOption...)` | into an OCI image layout directory (or a custom sink), blobs verified while they stream |
| `push(ref, layoutDir \| archive \| ImageSource, PushOption...)`, `push(archive, PushOption...)` | from an OCI layout, an image archive (`push(archive)` uses its saved name) or any `ImageSource` |
| `copy(src, dst, CopyOption...)` | registry to registry, streamed, with cross-repository mount; `CopyOption.destinationClient(otherClient)` for other credentials, `CopyOption.INCLUDE_REFERRERS` copies signatures and attestations |
| `export(ref(s), OutputStream \| Path, ExportOption...)` | to an image archive, several images deduplicated in one archive |

Options are typed values passed as trailing arguments (no options = the defaults, each kind at most once):
a `PlatformFilter` – `current()` (pull/export default), `all()` (push/copy default, keeps the original index),
`single(platform)` like `docker pull --platform`, `matching(platforms…)` (a new index with a subset);
`TransferOption.parallelism(n)` (default 3 down, 5 up, like Docker, at most
`RegistryClient.Builder.maxParallelTransfers`); `TransferOption.progress(listener)` (per-blob `STARTED`, `PROGRESS`,
`COMPLETED`, `EXISTED`, `MOUNTED` events); for push `PushOption.mountFrom(repository)` and a `Compression` for the
layers of archives (`GZIP` default, `ZSTD`, `NONE`); for copy `CopyOption.INCLUDE_REFERRERS`, `CopyOption.NO_MOUNT`
and `CopyOption.destinationClient(client)`; for export an `ArchiveFormat` and a `Compression` of the whole archive.
Every transfer returns a `TransferResult` (root descriptor, manifests, blobs, transferred bytes).

Digests are always verified: a blob or manifest whose content does not match its digest fails with
`DigestMismatchException`, and a partial download never ends up in a layout. Interrupting (or cancelling) a transfer
stops all of its parallel transfers and cancels the upload sessions it left open.

The low-level `RegistryClient` methods map the distribution API 1:1: `ping`, `catalog`/`catalogPage`,
`tags`/`tagPage`, `headManifest`, `manifest`, `putManifest`, `deleteManifest`, `headBlob`, `blob` (to a `Path`, an
`OutputStream`, a `BlobReader` or as a verifying `InputStream`), `blobRange`, `deleteBlob`, `mountBlob`, upload
sessions (monolithic, chunked, streamed), `pushBlob` and `referrers` (with the tag-schema fallback).

## Image archives

```kotlin
ImageArchive.open(Path.of("app.tar.gz")).use { archive ->              // tar, tar.gz or tar.zst, sniffed
    println("${archive.format} ${archive.compression} ${archive.repoTags()}")
    val metadata = archive.metadata(Platform.LINUX_AMD64)               // offline: index, manifest, config, tags
    client.images().push(ImageReference.parse("registry.example.com/app:1"), archive.image().source())
}

client.images().export(listOf(app, sidecar), Path.of("bundle.tar.zst"), Compression.ZSTD, PlatformFilter.all())
```

- Reads `docker save` archives (legacy and Docker 25+ OCI-in-save), plain OCI layouts as tar, `docker save | gzip` and
  `| zstd`, gzip and zstd layers, partial multi-platform archives of the containerd image store. Nothing is extracted:
  a `Path` is indexed and read at the entries' offsets, an `InputStream` is spooled to one temporary file.
- Import pushes compressed layers as they are and compresses uncompressed `layer.tar` files on the fly (gzip like
  `docker push`, or zstd); the digests match what `docker push` produces for the same archive. Diff ids are verified.
- Export writes `DOCKER_25` (default: OCI layout + `manifest.json`, loads with `docker load`), `OCI` or `LEGACY`,
  optionally gzip or zstd compressed, streamed straight to the output, with original manifest bytes.

## GraalVM native image

kirc needs **no reachability metadata**: no reflection (kotlinx-serialization serializers are referenced explicitly),
no proxies, no resources, the JDK `HttpClient`. The jar ships a single `native-image.properties` with
`--initialize-at-build-time=kotlin.DeprecationLevel`, which GraalVM for JDK 21 needs for the `@Deprecated` annotations
of kotlinx-serialization's generated serializers; nothing to configure on your side. This is enforced by the build:
the whole test suite runs as native image (`nativeTest`), a reflection guard runs the JVM tests under the
`native-image-agent` and fails if anything in kirc would need metadata (`reflectionGuard`), and the sample CLI in
[`samples/native-cli`](samples/native-cli) is compiled with `nativeCompile` and smoke-tested against real registries.

## Resource usage

- Blobs always stream through a 64 KiB buffer per transfer: HTTP → digest check → destination. Manifests and configs
  are read fully only up to 4 MiB.
- Peak memory ≈ parallel transfers × (buffer + compression window) + manifests. zstd windows are limited
  (`ArchiveOption.maxZstdWindow(bytes)`, default 128 MiB) so a hostile layer cannot exhaust memory; a push compresses at most
  two layers with zstd at once (each encoder buffers about 8 MiB).
- No temporary files for pull, export or push from a `Path`; one spooled copy for an `InputStream` archive (deleted on
  close).
- Threads: transfers run on virtual threads; the transport uses a small pool of `HttpClient`s (one selector thread
  each, created on demand, `JdkHttpTransport.Builder.clients`). No platform thread per transfer.
- Proven by `resourceTest` / `nativeResourceTest`: push, pull, copy, export and import of a 2.75 GiB image with a
  48 MiB heap, eight parallel 384 MiB layers needing no more than one plus a small allowance, no files, file
  descriptors or threads left after interrupted transfers. CI runs them with `-Pkirc.resource.divisor=4` (runners have
  16 GiB of RAM for the registries' storage): a 512 MiB largest layer and 96 MiB parallel layers, still ten times the
  heap.

## Error handling

Everything kirc throws is a `KircException` (unchecked, sealed), except `InterruptedException` (never wrapped) and
`IllegalArgumentException` / `IllegalStateException` for misuse:

| Exception | When |
|---|---|
| `NotFoundException`, `UnauthorizedException`, `DeniedException`, `RateLimitedException` (`retryAfter`), `UnexpectedStatusException` | a registry answered with an error (`RegistryException`: `statusCode`, OCI `errors` / `errorCodes`) |
| `NetworkException`, `RequestTimeoutException` | connection failures (after retries) and timeouts |
| `DigestMismatchException` | content does not match its digest (`expected`, `actual`) |
| `CorruptArchiveException`, `InvalidManifestException` | broken archives, manifests or configs |
| `PlatformNotFoundException` | no image for the requested platform (`platform`, `available`) |
| `InvalidReferenceException` | a string that is not an image reference |
| `CredentialsException` | a malformed Docker config or a failing credential helper |

Idempotent requests are retried on network errors, 5xx and 429 (honoring `Retry-After`), `maxAttempts` times.

## Logging

kirc logs with [kotlin-logging](https://github.com/oshai/kotlin-logging) over the SLF4J 2 API, so its output goes
wherever the application's SLF4J provider sends it: Logback, Log4j2 (`log4j-slf4j2-impl`), `slf4j-jdk14` (JUL),
`slf4j-simple`, … Without a provider, SLF4J prints a one-time notice and logs nothing. Loggers:

| Logger | Level | What |
|---|---|---|
| `de.cmdjulian.kirc.http` | `DEBUG` | every HTTP exchange: request, status or failure, duration, retry attempt |
| `de.cmdjulian.kirc.docker` | `WARN` | a credential helper that is missing, fails or times out and is ignored (see [Docker config](#docker-config)) |

Messages are built only when their level is enabled. kirc turns off kotlin-logging's startup line on `System.out`
unless the application sets `kotlin-logging.logStartupMessage` itself. Applications without SLF4J can send kotlin-logging straight to
`java.util.logging` with `-Dkotlin-logging-to-jul=true`. In a native image SLF4J finds its provider through the
`ServiceLoader`, which GraalVM handles without configuration.

## CLI (`samples/native-cli`)

`samples/native-cli` provides a standalone GraalVM native CLI (`kirc`) combining Skopeo's multi-transport copy/sync/inspect/delete (`docker://`, `oci:`, `dir:`, `oci-archive:`, `docker-archive:`, `docker-daemon:`) with crane-style ergonomics (`ls`, `tag`, `mutate`, `index create`, `completion`) and rich terminal inspection (`Manifest Tree`, `Layers & Build History` with waterfall size bars, labels, annotations, and env). It also supports Unix stdio archive piping (`oci-archive:-` / `docker-archive:-`).

```shell
./gradlew :samples:native-cli:nativeCompile   # GraalVM native binary (uses -H:+StaticExecutableWithDynamicLibC on Linux)
./gradlew :samples:native-cli:fatJar          # runnable fat JAR

kirc inspect alpine:3.21
kirc ls ghcr.io/org/app --wide
kirc copy alpine:3.21 docker-archive:- | kirc copy docker-archive:- mirror.example.com/alpine:3.21
kirc sync --src docker --dest docker ghcr.io/org/app mirror.example.com/app
```

See [samples/native-cli/README.md](samples/native-cli/README.md) for all commands and piping examples.

## Testing with kirc-testing

```kotlin
@Testcontainers
class MyTest {
    @Container
    val registry = RegistryContainer().withTokenAuth()        // registry:3; withBasicAuth(), RegistryImages.DISTRIBUTION_2

    @Test
    fun `pushes and resolves`() {
        registry.client().use { client ->                     // reaches it over http with the generated credentials
            val image = ImageFixture.multiPlatform(Platform.LINUX_AMD64, Platform.LINUX_ARM64)
            image.push(client, registry.reference("team/app:1.0"))
            client.images().manifestDigest(registry.reference("team/app:1.0")) shouldBe image.digest
        }
    }
}
```

`RegistryContainer` runs the CNCF distribution registry with no auth, Basic auth (htpasswd generated at start) or
token auth (a `cesanta/docker_auth` container with a generated signing key and certificate, for `registry:2` and
`registry:3`); `withUser(name, password)` configures users, `endpoint`, `credentials()`, `client()` and
`reference(name)` connect to it. `ImageFixture` builds small random images (real gzip tar layers, configs with diff
ids), multi-platform indexes and Docker media types, and pushes them. JVM only. The example uses kotest's
`shouldBe`; `@Testcontainers` and `@Container` come from Testcontainers' JUnit 5 extension
(`org.testcontainers:testcontainers-junit-jupiter`), which `kirc-testing` does not bring in.

## Building

```shell
./gradlew build                 # tests incl. integration tests against registries started with docker compose
./gradlew nativeTest            # the same tests as native image (GRAALVM_HOME = a GraalVM for JDK 21)
./gradlew resourceTest          # bounded memory with multi-GiB images (-Pkirc.resource.divisor=4 for less RAM)
./gradlew reflectionGuard       # no reachability metadata needed (GraalVM JDK)
./gradlew :samples:native-cli:nativeSmokeTest
./gradlew ktlintCheck           # code style (ktlintFormat fixes what it can)
```

Only a JDK 21 and Docker are needed (GraalVM for JDK 21 for the native tasks). Integration tests run against
registries Gradle starts with `docker compose`; without Docker they are skipped (`-Pkirc.integration=false` skips them
explicitly). See [integration/README.md](integration/README.md). The Docker parity tests (JVM only) run Docker
(`docker:dind`, both image stores), crane and zstd in containers pinned by digest, so they need nothing else on the
host; `-Pkirc.dockerParity=false` leaves them out, as CI's native job does, since `nativeTest` runs the JVM tests
first. What is tested, and how, is described in the [test plan](docs/test-plan.md); CI (test results, Kover coverage,
SonarQube Cloud quality gate) in its [CI pipeline](docs/test-plan.md#ci-pipeline) section.

## License

[MIT](LICENSE)
