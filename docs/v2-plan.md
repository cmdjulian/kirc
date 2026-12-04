# kirc v2 – Plan

Status: agreed design, 2026-12-03. v2 is a breaking rewrite; v1 stays on the `1.x` line.

## Goals

1. Model the OCI distribution API (1.1) and the OCI image / Docker schema2 formats faithfully.
2. Provide a client usable from **Java (virtual threads), blocking Kotlin, suspending Kotlin and Reactor**, with an almost identical API in all four.
3. Keep high-level operations used by our products: resolve, pull, push, copy, **import/export of `docker save` tar and tar.gz** (and OCI layout).
4. **Behave exactly like the Docker daemon**: reference normalization, auth (Basic + token, anonymous, refresh tokens), `config.json` + credential helpers, push/pull protocol, save/load formats.
5. **Bounded resource usage**: layers are never buffered in RAM, and tests prove it.
6. **GraalVM native image** compatible without any reflection metadata, and proven by running the full test suite natively.
7. Small dependency footprint, simple code, good tests.

Non-goals: Kotlin Multiplatform (kept possible, not built), registry server features, image building.

## Decisions

| Topic | Decision | Why |
|---|---|---|
| JDK baseline | 21 | virtual threads, `HttpClient.close()` |
| HTTP | JDK `java.net.http.HttpClient` behind an exchangeable `HttpTransport` interface; `JdkHttpTransport` spreads parallel blob transfers over a small pool of `HttpClient`s (default = max parallel transfers) | zero dependencies, native-friendly; one client's single selector thread caps at ~1.1 GiB/s (phase-0 benchmark), a pool reaches Ktor CIO throughput at similar CPU |
| Concurrency model | **one blocking core**, thin facades for coroutines and Reactor | the hard logic exists once; virtual threads make blocking cheap |
| Threads | no blocking platform threads: facades run the core on a client-owned virtual-thread executor; the `HttpClient` executor is virtual threads | requirement |
| Serialization | kotlinx.serialization, serializers referenced explicitly | no reflection → native without metadata |
| Manifests | keep original bytes + media type + digest; parsed view is lazy; push original bytes only | digests never change |
| Push of uncompressed `docker save` layers | gzip on the fly, like `docker push`; zstd selectable | parity with the daemon |
| Compression | gzip via JDK `java.util.zip`; **zstd** via `io.airlift:aircompressor` **2.x** (pure Java, Java 8+, no runtime deps, ~250 KB) — everywhere: archives, layers, import, export. Both behind one internal `Compression` enum | zstd images (buildx `compression=zstd`) are common; aircompressor's own gzip only wraps the JDK, and `aircompressor-v3` needs JDK 25 + bundles native libs (FFM), so not v3 |
| Reactive | thin `kirc-reactor` facade | almost free given the core |
| Tar | commons-compress (tar only); accept its transitive commons-io, commons-lang3, commons-codec | battle-tested tar handling (PAX, GNU long names) outweighs three small jars |
| Publishing | JitPack | owner's choice |
| Errors | one sealed `KircException` hierarchy | v1 had three error systems + Result monad |

Validated in phase 0 by a benchmark (`benchmarks/README.md`): coroutine facade has no measurable overhead; JDK push ≥ Ktor at ~⅓ less CPU; a single JDK client pulls ~35% slower than Ktor CIO, a client pool closes that to ~6%. Decision: keep the design, with the client pool.

## Modules

| Artifact | Contents | Dependencies |
|---|---|---|
| `kirc` | `model`, `transport`, `auth`, `docker` (config + credential helpers), `client` (low level), `image` (high-level ops), `archive` | kotlin-stdlib, kotlinx-serialization-json, commons-compress (tar; brings commons-io/-lang3/-codec), aircompressor 2.x (pure-Java zstd) |
| `kirc-coroutines` | `SuspendingRegistryClient`, `SuspendingImageOperations` | kirc, kotlinx-coroutines-core |
| `kirc-reactor` | `ReactiveRegistryClient`, `ReactiveImageOperations` | kirc, reactor-core |
| `kirc-testing` (optional) | Testcontainers registry (anonymous / Basic / token), image fixture builder | testcontainers |

The `model` package must not import `java.*` (except where unavoidable behind `expect`-able seams such as hashing), so it can later move to a multiplatform module unchanged.

Dropped from v1: `kirc-core`, `kirc-image`, `kirc-suspending`, `kirc-blocking`, `kirc-reactive`, `aot-smoke-test`, kapt + goodforgod hints, Jackson, Ktor, kittinunf Result, Caffeine, `libs.publisher`, git-versioning plugin, OWASP / ben-manes plugins.

## Architecture

```
 Java / blocking Kotlin ──┐
 kirc-coroutines ─────────┼─(virtual thread)─► RegistryClient / ImageOperations   (blocking core)
 kirc-reactor ────────────┘                          │
                                                     ▼
                         Authorizer · Redirects · Retry · IdleTimeout · Logging · ErrorMapping
                                                     │
                                                     ▼
                                       HttpTransport (interface)
                                                     │
                                         JdkHttpTransport (built-in)
```

### Transport

```kotlin
interface HttpTransport : AutoCloseable {
    /** Never follows redirects, never retries. Closing the response body aborts the exchange. */
    fun execute(request: HttpRequest): HttpResponse
}

class HttpRequest(val method: String, val uri: URI, val headers: Headers, val body: RequestBody)
sealed interface RequestBody {
    data object Empty : RequestBody
    class Bytes(val bytes: ByteArray, val contentType: String?) : RequestBody
    class File(val path: Path, val contentType: String?) : RequestBody
    class Stream(val length: Long?, val contentType: String?, val open: () -> InputStream) : RequestBody // null length = chunked
}
class HttpResponse(val status: Int, val headers: Headers, val body: InputStream) : AutoCloseable
```

`JdkHttpTransport` (~150 lines):
- HTTP/1.1 forced, `Redirect.NEVER`, executor = virtual threads.
- TLS: custom truststore/keystore, `insecureSkipVerify` via no-op `X509ExtendedTrustManager` (no JVM-global properties).
- Proxy via `ProxySelector`; proxy credentials as a preemptive `Proxy-Authorization` header sent only to proxies. Not via `Authenticator`: with one, the JDK client fails on a registry's `Basic` 401 ("No credentials provided") instead of returning it. Known JDK limitation for both: Basic credentials are stripped from `CONNECT` (https targets) unless the JVM is started with `-Djdk.http.auth.tunneling.disabledSchemes=`.
- Interrupt of the calling thread aborts the exchange (verified by test).

Above the transport, in kirc code: `Authorizer`, redirects (max 10, drop `Authorization` on cross-host hops), retries (network errors, 5xx, 429 with `Retry-After`, idempotent requests only), idle-read timeout watchdog that closes stalled bodies, User-Agent, logging, mapping of OCI error bodies to exceptions.

### Facades

```kotlin
// kirc (core); a final class built with RegistryClient.builder(), see below
class RegistryClient : AutoCloseable {
    fun manifest(ref: ImageReference): ManifestResponse
    fun images(): ImageOperations
    fun suspending(): SuspendingRegistryClient   // extension in kirc-coroutines
    fun reactive(): ReactiveRegistryClient       // extension in kirc-reactor
}

// kirc-coroutines
suspend fun manifest(ref: ImageReference) = withContext(vt) { runInterruptible { core.manifest(ref) } }

// kirc-reactor
fun manifest(ref: ImageReference): Mono<ManifestResponse> = Mono.fromCallable { core.manifest(ref) }.subscribeOn(vtScheduler)
```

Rules:
- `RegistryClient` is a final class created by its builder, not an interface (decided in phase 3): one implementation, no parallel interface to keep in sync. Code using it is tested against a fake `HttpTransport` or a mock registry; the facades wrap the class and the parity test compares their methods with its public methods.
- Facade methods are one-liners; a reflection test asserts method parity across the three APIs.
- Facades never return a raw `InputStream` (reading it would block the caller). Streaming goes through sinks/callbacks that run on the virtual thread: `blob(repo, digest, target: Path)`, `blob(repo, digest) { input -> … }`, `export(refs, out: OutputStream)`.
- Cancellation (coroutine cancel / Reactor dispose) → `Thread.interrupt()` → exchange aborted.
- MDC is copied into the virtual thread.
- Locks are `ReentrantLock`, never `synchronized` (JDK 21 pinning).
- Java ergonomics: overloads instead of default args, `Options` builders, `@JvmStatic` factories, `String` overloads for references.

### Model (`model`)

- `ImageReference` with Docker grammar and normalization (`docker.io`, `index.docker.io`, `library/`, default `latest`, digest refs, host:port / localhost detection), `familiarName`, `withTag`, `withDigest`; static `parse`, `parseOrNull`, `isValid`; `toString` round-trips.
- `Registry`, `Repository`, `Tag`, `Digest` (sha256/sha512, `algorithm`, `hex`, verification streams).
- `MediaTypes`, `Descriptor(mediaType, digest, size, urls, annotations, data, platform, artifactType)`.
- `ImageManifest`, `ImageIndex` (OCI + Docker schema2 / manifest list), `subject`, `artifactType`; `ImageConfig` (typed, raw bytes always available).
- `Platform(os, architecture, variant, osVersion, osFeatures)` with open strings, containerd normalization and matching (`arm64`→`v8`, `arm`→`v7`, …), `Platform.current()`.
- `ManifestResponse(bytes, mediaType, digest)` with lazy `parsed`. Manifest decoding: `Content-Type` → body `mediaType` → structural sniffing.
- Size limits: manifests/configs read fully only up to 4 MiB.

### Low-level client (`client`) – distribution spec 1:1

`ping`, `catalog` (paginated), `tags` (paginated via `Link`), manifest `head/get/put/delete`, blob `head/get/range/delete`, cross-repo `mount`, upload sessions (monolithic, streamed PATCH with unknown length, chunked with `Content-Range` + 416 resume; relative `Location` handling), `referrers` with tag-schema fallback and `OCI-Subject`.

### Auth (`auth`)

- `Credentials` (sealed, masked `toString`): `Anonymous`, `Basic`, `IdentityToken` (refresh token), `RegistryToken` (bearer).
- `CredentialProvider` (`(host) -> Credentials`): static, `DockerConfigCredentialProvider`, `CredentialHelper`, `chain`.
- `Authorizer`, one per client:
  - pings `/v2/` once per host, caches the challenge; parses `WWW-Authenticate` per RFC 7235 (multiple challenges).
  - token cache keyed by `(realm, service, sorted scopes)`; `expires_in` at least 60 s; `access_token` preferred over `token`.
  - token fetch: GET with repeated `scope`, `service`, `account` (anonymous allowed); with an identity token, OAuth POST `grant_type=refresh_token`, falling back to GET on 404.
  - scopes derived from the operation (pull, push, mount adds `<from>:pull`), merged with the challenge scope.
  - on 401: invalidate, retry exactly once. Concurrent fetches for the same key are coalesced.

### Docker helpers (`docker`)

- `DockerConfig` model, reader and writer (canonical keys; Hub key `https://index.docker.io/v1/`), usable for Kubernetes `dockerconfigjson` and Kaniko.
- Lookup order like Docker: `DOCKER_AUTH_CONFIG` → `$DOCKER_CONFIG/config.json` / `~/.docker/config.json` → (optional) podman `auth.json`; per host `credHelpers[key]` → `credsStore` → `auths`; exact key first, then hostname-normalized key.
- `auth` field: base64, split at the first `:`; `identitytoken`, `registrytoken`.
- Credential helper: run `docker-credential-<name>` via `ProcessBuilder` (no shell), JSON over stdin/stdout, timeout; "credentials not found" → anonymous; username `<token>` → identity token.
- Decided in phase 4: `DOCKER_AUTH_CONFIG` is searched first and the `config.json` file is the fallback for registries not in it (Docker CLI 28+ semantics); a credential helper that is missing, fails or times out is ignored and the `auths` entry used, like the Docker CLI (logged; `failOnHelperError` makes it throw); a malformed config always throws `CredentialsException`. Hub lookups also accept `docker.io` / `registry-1.docker.io` keys (podman). Helper output is read by polling on the calling thread (no reader threads, no temp files), killed with its descendants on timeout or interrupt. `DockerConfigCredentialProvider` re-reads on every lookup unless a cache TTL is set (the `Authorizer` already caches per registry). A helper answer with a secret but no user name is a password with an empty user name, like Docker. `DockerConfig.load()` returns the first source found (`DOCKER_AUTH_CONFIG` or the file), not merged: lookups go through the provider, rewrites through `load(configFile(env, home))`. `write` replaces a symlink's target and keeps an existing file's permissions (0600 for new files), like Docker's `Save`.
- `RegistryHosts` (in `transport`, phase 2): endpoint resolution (Hub → `registry-1.docker.io`, localhost/127.0.0.1/::1 and configured hosts are insecure: https without certificate verification via `JdkHttpTransport.Builder.insecureRegistries`, then http fallback, like the Docker daemon). Mirrors come with the pull path.

### High-level operations (`image`)

- `resolve(ref, platform)` → digest, manifest, config; follows nested indexes, skips attestation manifests, falls back to config os/arch.
- `pull(ref, target)`, `push(ref, source)`, `copy(src, dst)`: layer parallelism like Docker (3 down / 5 up, configurable), HEAD-before-upload, cross-repo mount, digest verification always on, progress listener.
- `exists`, `deleteManifest` (resolves tag → digest), `manifestDigest` (HEAD, fallback GET + sha256).
- Decided in phase 5: entry point `RegistryClient.images()` → `ImageOperations`. Platforms are chosen with a
  `PlatformFilter`: `all()` (original index bytes and digest), `single(platform|matcher)` (one image manifest, like
  `docker pull --platform` / `crane copy --platform`), `matching(...)` (a subset becomes a **new index** encoded by the
  model, with the attestations of the kept images, so its digest changes), `current()` (pull default; a single-manifest
  image is accepted whatever its platform, like `docker pull` without `--platform`). Reusable streaming pieces for
  phase 6: `ImageSource` (root descriptor, manifest bytes, `BlobSource` per blob) feeds `push`, `ImageSink`
  (`contains`/`writeBlob` from the verifying download stream/`writeManifest`/`finish`) receives `pull`; both have OCI
  layout implementations (`ImageSource.ociLayout`, `ImageSink.ociLayout`). Results are one `TransferResult` type;
  progress is a `ProgressListener` with per-blob `STARTED`/`PROGRESS`/`COMPLETED`/`EXISTED`/`MOUNTED` events. Blob
  transfers run one virtual thread each behind a `Semaphore`; the first failure interrupts the rest, upload sessions
  they leave are cancelled afterwards (unless the caller itself was interrupted). `copy` takes an optional destination
  client for other credentials; a failed mount (401/403) falls back to an upload. `JdkHttpTransport` checks the
  caller's interrupt while reading request bodies, because the JDK client may pull an always-readable body on the
  calling thread before it waits for the response (found by the cancellation tests). Blob sources stay seekable through
  the push (`BlobSource.ranged`, internal): a chunked upload or retry opens a file at its offset and a copy requests
  each chunk from the source with `Range` (the destination verifies the whole digest on completion). The referrers
  tag follows the spec's truncation (`<alg:32>-<hex:64>`) in reader and writer. `ImageSink.ociLayout` touches the disk
  only on the first write; concurrent pulls into one layout directory share an in-JVM `index.json` lock (other
  processes are not coordinated). `deleteManifest` stays on `ImageOperations` as listed above.

### Archives (`archive`)

Read:
- compression sniffed by magic bytes: none, gzip (JDK), zstd (aircompressor 2.x, pure Java). Applies to the archive itself (`docker save | zstd`) and to each layer blob.
- format detection: `manifest.json` (legacy `docker save` and Docker 25+ OCI-in-save), OCI layout (`oci-layout` + `index.json`).
- `Path` input: two passes over the file (small JSON entries first, then streamed blobs), no extraction to disk. `InputStream` input: spooled to a temp file once.
- `ImageArchive.open(path).metadata(platform)` → index, resolved manifest, config, repo tags (offline, used by backend).
- diff_ids verified.

Import (archive → registry):
- config pushed unchanged; already-compressed layers (gzip or zstd) pushed as is with the matching media type (`…tar+gzip` / `…tar+zstd`); uncompressed layers compressed on the fly (gzip by default, zstd via `PushOptions.layerCompression`) through a streamed upload, digest computed while streaming, manifest descriptors rebuilt; children pushed by digest, index/manifest by tag.

Export (registry → archive):
- formats `DOCKER_25` (default: OCI layout + `manifest.json` + `repositories`), `OCI`, `LEGACY`; optional gzip or zstd wrapper (gzip mtime 0); zstd layers exported unchanged with correct media types; platform filter; multiple images with layer dedup.
- streams straight to the `OutputStream`, no temp files; original manifest/index bytes; `io.containerd.image.name` and `org.opencontainers.image.ref.name` annotations.

### Errors

`KircException` (sealed): `NotFound`, `Unauthorized`, `Denied`, `RateLimited`, `Network`, `Timeout`, `DigestMismatch`, `CorruptArchive`, `PlatformNotFound`, `UnexpectedStatus`, `Credentials` (phase 4: malformed Docker config, failing credential helper). Each carries HTTP status and OCI `ErrorCode`s where available. `InterruptedException` is never wrapped.

### Resource usage

- gzip and zstd (de)compression stream with bounded windows; zstd decoding respects the frame window size and rejects windows above a configurable limit (default 128 MiB, like zstd's default max) so a hostile layer cannot exhaust memory.
- Blobs always stream through a fixed buffer (64 KiB) per transfer: HTTP → digest check → destination.
- Peak memory ≈ parallel transfers × (buffer + compression window) + manifests (≤ 4 MiB each). zstd windows are typically a few MiB (level 3 ≈ 8 MiB), so `resourceTest` sets its heap limit with that in mind.
- No temp files for pull, export or push from a `Path`; one spooled copy for `InputStream` sources.

### GraalVM

- No reflection anywhere: kotlinx serializers referenced explicitly, JDK HttpClient.
- Ship `META-INF/native-image/de.cmdjulian/kirc/native-image.properties` only if needed (e.g. resource includes).
- Proven by tests (below), not by metadata.

## Test strategy

| Layer | What | JVM | Native |
|---|---|---|---|
| Reference | port `distribution/reference` normalize + reference test tables | ✓ | ✓ |
| Platform | port `containerd/platforms` tests (arm variants, amd64 levels, ordering) | ✓ | ✓ |
| Model | byte-identical round trips: Docker v2, manifest list, OCI manifest/index, Windows foreign layers, cosign/SBOM artifacts, buildx attestation index, unknown fields | ✓ | ✓ |
| Auth parsing | `WWW-Authenticate` variants, scopes, token JSON (`access_token` priority, `expires_in`) | ✓ | ✓ |
| Docker config | all `auths` variants, `credHelpers` > `credsStore`, hostname normalization, `DOCKER_AUTH_CONFIG`, writer keys; fake `docker-credential-test` script on `PATH` | ✓ | ✓ (Linux) |
| Transport contract | abstract suite any `HttpTransport` must pass: streaming both ways, unknown length, abort on close/interrupt, TLS, proxy, no redirect following | ✓ | ✓ |
| Protocol (mock HTTP, `com.sun.net.httpserver`) | Accept lists, HEAD→GET by digest, 401 → token → single retry, anonymous token, refresh POST → 404 → GET, cross-host redirect without `Authorization`, streamed/chunked/monolithic upload, 416 resume, relative `Location`, mount 201/202, `Link` pagination, referrers + fallback, every OCI error code, `Retry-After`, digest mismatch | ✓ | ✓ |
| Archive | read plain/gz/zstd archives and gzip/zstd layers, OCI/Docker 25/legacy, any entry order, nested index + attestations, corrupt input, diff_id mismatch; write golden structures, deterministic gzip and zstd; fixtures generated by an in-test `ImageBuilder` | ✓ | ✓ |
| Integration | auth {none, basic, token} × registry {`registry:2`, `registry:3`, zot} × all operations, against `integration/compose.yaml` started by Gradle (no Testcontainers, so the same tests run natively) | ✓ | ✓ |
| Docker parity | `docker save` (tar, tar.gz, tar.zst) → kirc import → digests equal `docker push`; kirc export → `docker load` gives same image ID; `docker push` → kirc pull byte-equal; kirc push → `docker pull` + run; zstd image built with buildx (`compression=zstd`) → kirc pull/export/import round trip; kirc zstd push → `docker pull` + run | ✓ | – |
| **Resources** (`resourceTest`) | `-Xmx48m`, synthetic 2–3 GB layer generated on the fly: push → pull → export tar.gz and tar.zst → import (gzip and zstd layers), digests checked, peak heap (MemoryPoolMXBean) below a fixed limit; 8 parallel layers to show memory scales with transfers, not size; temp dir empty afterwards; no leaked files/threads after cancel | ✓ | ✓ |
| Concurrency / Java | Java tests (`src/test/java`): 100 concurrent resolves on virtual threads; interrupt mid-upload/export → `InterruptedException`; JFR `VirtualThreadPinned` must be empty; no platform threads blocked in facades; coroutine cancel and Reactor dispose abort the request; facade parity test | ✓ | partial |
| Reflection guard | JVM test run under `native-image-agent` must record no `de.cmdjulian.kirc` reflection; sample native CLI built in CI | ✓ | ✓ |

CI: unit + protocol → integration → Docker parity → GraalVM `nativeTest` + `resourceTest` + sample CLI. Kover for coverage.

## Phases

| Phase | Scope | Exit criteria |
|---|---|---|
| 0 Scaffold + benchmark | New build (one `libs.versions.toml`, JDK 21 toolchain, kotlinx-serialization, native-build-tools, JitPack), CI incl. `setup-graalvm`. Benchmark: pull/push 1–2 GB, 8 layers, blocking-on-VT vs coroutine facade on VT dispatcher vs minimal Ktor CIO prototype; measure throughput, CPU, peak heap, platform threads | empty `nativeTest` green; benchmark confirms the design (or we revisit) |
| 1 Model | references, digests, media types, descriptors, manifests, index, config, platform, exceptions | ported tables + byte-identical fixtures, JVM + native |
| 2 Transport + auth | `HttpTransport`, `JdkHttpTransport`, redirects, retry, idle timeout, `Authorizer`, `Credentials`, `RegistryHosts` | contract + protocol suites green, JVM + native |
| 3 Low-level client | full distribution 1.1 surface | integration matrix green |
| 4 Docker helpers | `DockerConfig` reader/writer, credential helpers, provider chain | fake-helper tests; replaces etadeploy's `RegistryAuthLocatorImpl` and scripts-engine's config writer |
| 5 High-level ops | resolve, pull, push, copy with parallelism, mount, verification | Docker parity for push/pull; `resourceTest` green |
| 6 Archives | `ImageArchive`, import, export (all formats, gzip + zstd, multi-image) | `docker save` → import digests match; export → `docker load` same image ID; `resourceTest` green |
| 7 Facades + Java | `kirc-coroutines`, `kirc-reactor`, Java test source set | VT/interrupt/pinning/parity tests green |
| 8 Native + release | reflection guard, sample native CLI, docs, v1 → v2 migration guide | `2.0.0-RC1` on JitPack |
| 9 Consumer migration | backend, then scripts-engine (drop `@RegisterReflectionForBinding`, own `Platform.current`, config walker), then etadeploy (drop auth locator, export code, kirc agent traces) | all consumers green on 2.0.0 |

## Consumer needs to keep in mind

- backend: push of uploaded `docker save` archives (tar/tar.gz, `Path` or `InputStream`), export of one image, `exists`, offline `ImageArchive.metadata`, interrupt semantics. Its `DockerImageManagerTest` relies on unverified digests and must be adapted.
- scripts-engine: `exists`, `tags`, `manifest`, `config`, `manifestDigest`, `deleteManifest`, heavy `ImageReference` usage incl. Spring binding (public `(String)` constructor / static `parse`), docker config writer for Kaniko/Kubernetes. Uses Jackson 3, so kirc must not pull in Jackson.
- etadeploy (native CLI, suspending): tag listing, `resolve` with platform, multi-image export with dedup, progress, retry, auth from `config.json` + credential helpers incl. identity tokens. Deserializes image references from its own config via Jackson → provide a tiny serializer snippet or optional module.
