# kirc v2 – Plan

Status: agreed design, 2026-12-03. Phases 0–8 done (2026-12-04), then the API rework (client builder, vararg
operation options, `kirc-kotlin`, Kotlin-native `kirc-coroutines`), `2.0.0-RC1` ready for JitPack; next is phase 9
(application migration, see [migration-v1-to-v2.md](migration-v1-to-v2.md)). v2 is a breaking rewrite; v1 stays on the
`1.x` line.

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
| Logging | kotlin-logging (`io.github.oshai:kotlin-logging-jvm`) over the SLF4J 2 API, both runtime dependencies of `kirc` (kotlin-logging declares `slf4j-api` compileOnly); explicit logger names `de.cmdjulian.kirc.http` (DEBUG, every exchange) and `de.cmdjulian.kirc.docker` (WARN, ignored credential helpers), lazy messages. Replaced the JDK's `System.Logger` before RC1 | applications configure SLF4J (Logback, Log4j2), not `System.Logger`'s JUL bridge; `-Dkotlin-logging-to-jul=true` remains for those without SLF4J. Native: SLF4J finds its provider through the `ServiceLoader` (handled by native-image), kotlin-logging ships its own GraalVM substitution; no metadata, checked by `nativeTest` and `reflectionGuard` |
| Publishing | JitPack | owner's choice |
| Errors | one sealed `KircException` hierarchy | v1 had three error systems + Result monad |

Validated in phase 0 by a benchmark (`benchmarks/README.md`): coroutine facade has no measurable overhead; JDK push ≥ Ktor at ~⅓ less CPU; a single JDK client pulls ~35% slower than Ktor CIO, a client pool closes that to ~6%. Decision: keep the design, with the client pool.

## Modules

| Artifact | Contents | Dependencies |
|---|---|---|
| `kirc` | `model`, `transport`, `auth`, `docker` (config + credential helpers), `client` (low level), `image` (high-level ops), `archive` | kotlin-stdlib, kotlinx-serialization-json, commons-compress (tar; brings commons-io/-lang3/-codec), aircompressor 2.x (pure-Java zstd), kotlin-logging + slf4j-api |
| `kirc-kotlin` | opt-in Kotlin API: `RegistryClient { … }` configuration DSL, named-argument extensions of the operations and `ImageArchive.open` | kirc |
| `kirc-coroutines` | `SuspendingRegistryClient`, `SuspendingImageOperations` | kirc-kotlin, kotlinx-coroutines-core |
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
- No MDC copying (phase 7, see below): callbacks run on new virtual threads without the caller's thread locals.
- Locks are `ReentrantLock`, never `synchronized` (JDK 21 pinning).
- Java ergonomics: overloads instead of default args, a builder for the client, operation options as NIO-style typed varargs (`pull(ref, dir, PlatformFilter.all(), TransferOption.parallelism(4))`, each kind at most once), `@JvmStatic` factories. No `String` overloads: references, tags, digests and platforms are passed typed, parsed once at the edge (`ImageReference.parse`, `Tag(…)`, `Digest.parse`, `Platform.parse`); one way per concern.

Decided in phase 7:
- Entry points: `RegistryClient.suspending()` → `SuspendingRegistryClient`, `RegistryClient.reactive()` →
  `ReactiveRegistryClient` (`KircReactor.reactive(client)` in Java); `images()` on a facade gives
  `SuspendingImageOperations` / `ReactiveImageOperations` sharing its threads; `blocking` exposes the wrapped core.
  Each call creates a facade with its own virtual-thread-per-task executor (threads `kirc-coroutines-N` /
  `kirc-reactor-N`); closing the facade closes it and the client. Archives: `SuspendingImageArchive.open(…)`
  (suspend) / `ReactiveImageArchive.open(…)` (`Mono`), each archive owning its executor; what reads the archive
  (`metadata`, `blob`, `verify`) suspends or returns a `Mono`, index lookups (`images`, `image`, `repoTags`, `source`)
  stay plain; `ArchiveImage.metadata` has twins `metadata(image[, platform|matcher])`.
- Coroutines: `runInterruptible(dispatcher) { core.x(…) }` with the facade's `ExecutorCoroutineDispatcher`; a
  cancelled call throws `CancellationException`. Reactor: `Mono.fromCallable { core.x(…) }.subscribeOn(scheduler)`
  with `Schedulers.fromExecutorService(virtual-thread executor)`, lazy (every subscription calls again), `Mono<Void>`
  for methods without result, empty for `null`; what an interrupted (disposed) call throws is swallowed, so Reactor
  does not log it as a dropped error. Pages: `tagPages` / `catalogPages` as `Flow<Page>` / `Flux<Page>`, fetched on
  demand.
- No MDC copying (kirc's own logging does not use the MDC): every call runs on a new virtual thread, so callbacks do not see
  the caller's `ThreadLocal`s or the coroutine / Reactor context; documented on the facades.

Kotlin API (`kirc-kotlin`, after phase 8):
- Configuration DSL `RegistryClient { credentials { … }; hosts { … }; transfers { maxParallel = 8 }; timeouts { … } }`
  (`operator fun RegistryClient.Companion.invoke`, not a top-level function; a member `create(…)` would shadow an
  extension of that name). It only drives `RegistryClient.Builder`, which keeps the defaults and validation; a test
  fails when a builder method has no DSL counterpart. `kotlin.time.Duration`, `Duration.INFINITE` disables a timeout.
- Named-argument extensions for pull, push, copy, export and `ImageArchive.open`, translated to the core's vararg
  options (`null` adds none). A call without named options resolves to the member; the trailing progress lambda is a
  `ProgressListener` (transfer threads).
- `kirc-coroutines` builds on it: `SuspendingRegistryClient { … }` (same DSL), the transfers take the same named
  arguments instead of varargs, and progress is a suspending lambda run in the caller's coroutine context, one event at
  a time. The core listener only enqueues (never waits for the lambda); per blob only the latest pending `PROGRESS`
  is kept, `STARTED` and final events are never dropped; the call returns after every event was delivered, a failing
  lambda cancels the transfer.
- No twins for the methods returning a raw `InputStream` (`blob(repository, digest)`, `blobRange`); the parity
  tests (JVM only, `java.lang.reflect`) list them as the only exclusions besides the client's static factories.
- Tests: the facades' tests use kirc's test helpers (mock registry), check that the core runs only on the facade's
  virtual threads (a recording transport), never on `Dispatchers.Default/IO` or Reactor's `parallel` /
  `boundedElastic` / `single`, and that cancel / dispose / timeout closes the connection the registry sees. Java
  tests run 100 concurrent resolves on virtual threads against the token-auth `registry:3`, interrupt pull, export
  and push (plain `InterruptedException`, all transfers aborted, no threads left) and record JFR
  `jdk.VirtualThreadPinned` (any duration) during concurrent push, pull, copy, export and import: none (JVM only, with
  a deliberately pinned control thread; events inside the JDK `HttpClient`'s own tasks, whose complete stack has no
  kirc frame, are left out: JDK 21's HttpClient holds monitors in its internal schedulers and rarely pins its executor's
  virtual thread for microseconds, which JEP 491 fixes in JDK 24). Leak checks compare the identities of the platform
  threads kirc causes (the `HttpClient` selector threads and any new non-daemon thread, `TestThreads`), not counts of
  all threads, which runtime threads started lazily on first use (pollers, carriers, cleaners, also in native images)
  made flaky. Facade tests check the facade's behaviour after `close()` (`IllegalStateException` in both facades,
  never a `CancellationException`), closing a Reactor archive on its own thread (`Mono.usingWhen`), on-demand pages
  and cancelled exports and archive openings; they use a `java.io.tmpdir` of their own per test task (set at image
  build time for native tests, where `Files.createTempFile` reads it then).
- Integration: `registry3.basic` and `registry3.token`. Distribution v3 looks a token's signing key up by its RFC 7638
  JWK thumbprint (or an `x5c` chain), not the libtrust key ID `cesanta/docker_auth` writes by default, so a second
  `docker_auth` 1.14 (`auth3`) runs the same configuration with `token.disable_legacy_key_id: true` and the same key.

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
- `ImageArchive.open(path).metadata(platform)` → index, resolved manifest, config, repo tags (offline).
- diff_ids verified.

Import (archive → registry):
- config pushed unchanged; already-compressed layers (gzip or zstd) pushed as is with the matching media type (`…tar+gzip` / `…tar+zstd`); uncompressed layers compressed on the fly (gzip by default, zstd via a `Compression.ZSTD` push option) through a streamed upload, digest computed while streaming, manifest descriptors rebuilt; children pushed by digest, index/manifest by tag.

Export (registry → archive):
- formats `DOCKER_25` (default: OCI layout + `manifest.json` + `repositories`), `OCI`, `LEGACY`; optional gzip or zstd wrapper (gzip mtime 0); zstd layers exported unchanged with correct media types; platform filter; multiple images with layer dedup.
- streams straight to the `OutputStream`, no temp files; original manifest/index bytes; `io.containerd.image.name` and `org.opencontainers.image.ref.name` annotations.

Decided in phase 6:
- API: `ImageArchive.open(Path | InputStream, ArchiveOption...)` (`AutoCloseable`) → `format` (`ArchiveFormat`: `DOCKER_25`, `OCI`, `LEGACY`), `compression` (public enum `Compression`: `NONE`, `GZIP`, `ZSTD`, codecs internal), `images()` / `image()` / `image(name)` (repo tag, normalized, or OCI ref name) → `ArchiveImage` (`root`, `repoTags`, `refName`, `reference`, `metadata(…)`, `source()`), `metadata(…)` → `ArchiveMetadata` (index, manifest, config, platform, repo tags), `blob(digest, BlobReader)`, `verify()`. `ArchiveOption`s: `VERIFY_DIFF_IDS` (diff ids are not verified by default, like skopeo), `maxZstdWindow(bytes)` (128 MiB), `maxMetadata(bytes)` (64 MiB of JSON read from the decompressed spool of a compressed archive), `maxEntries(count)` (100,000 file and link entries, so a tar of countless tiny entries cannot fill the heap with its index). Import is `images().push(ref, archive.image().source(), Compression.ZSTD)` (layer compression, gzip by default); `push(ref, Path)` takes archive files and layout directories, `push(Path)` uses the saved name. Export is `images().export(ref | refs, OutputStream | Path, ExportOption...)` (an `ArchiveFormat`, a `Compression`, a `PlatformFilter` (default `current()`), `TransferOption.progress`) → one `TransferResult` per reference (a single one for the single-reference overloads).
- Packages: the option markers (`PullOption`, `PushOption`, `CopyOption`, `ExportOption`, `TransferOption`) are sealed interfaces in `image`; `Compression` and `ArchiveFormat` live there too because Kotlin requires the direct implementations of a sealed interface in its package (the codec streams stay internal in `archive`, `model` does not depend on aircompressor). `ArchiveOption` is sealed in `archive`. `image` and `archive` depend on each other (`ImageOperations` exports and imports archives, `archive` builds on the image graph and pusher), accepted to keep one entry point.
- `ImageOperations.push` recognizes the source of `ArchiveImage.source()` by type (layer compression and diff id checks are push-time work); a wrapped archive source is pushed like any `ImageSource` (documented on `source()`).
- Reading: an uncompressed tar is indexed with commons-compress `TarFile` (headers only) and blobs are read at their offsets (parallel push). A compressed tar is decompressed once on open (JSON entries ≤ 4 MiB that look like JSON are kept, up to `maxMetadata`) and once more for the blobs: a push from it runs one blob at a time in archive order through a reusable cursor that remembers its position in the current entry (a chunked upload or a retry from a later offset continues it; only data behind the cursor starts a new pass). The JDK transport closes request bodies when the exchange ends (a body of known length is never read to its end, so the `HttpClient` does not close it), which hands the cursor back. An `InputStream` is spooled **decompressed** to one temp file (`kirc-archive-*.tar`, deleted on close), so it gets the random-access path. Hard and symbolic links between entries are followed.
- Partial indexes: `docker save` with the containerd image store keeps the index of a multi-platform image pulled for one platform but writes only the blobs it has (containerd `WithSkipMissing`: other platforms and attestations are missing). Such an image is reduced to what the archive has, like `docker push` does ("Not all multiplatform-content is present and only the available single-platform image was pushed"): the manifest of the one platform it has (attestations dropped), or a new index of the platforms it has (with their attestations). `repoTags`, `metadata`, `verify` and the push see that reduced image; a platform that is not there is a `PlatformNotFoundException`.
- `LEGACY` archives have no manifests: kirc generates a Docker schema 2 manifest from `manifest.json` + config (OCI if a layer is zstd); layer digests come from `LayerSources` (written by Docker 25+ and kirc), else the diff id for uncompressed files, else the `blobs/sha256/<hex>` path, else hashing the file.
- Diff ids: uncompressed layers are checked while they are read (their digest is the diff id); compressed layers are decompressed and hashed in a pre-pass before a push (`verifyDiffIds`, archive order) and by `verify()`.
- Import of uncompressed layers: the push streams `CompressingInputStream` (deterministic gzip level 6, mtime 0, no name; or zstd level 3) with unknown size and digest; the `Pusher` takes the digests of `BlobProvider.conversion` blobs from the upload and `ManifestRewriter` rebuilds the manifests children first (Docker manifest + zstd layer → OCI manifest, Docker list with an OCI child → OCI index, attestation `vnd.docker.reference.digest` follows). Rebuilt manifests are encoded by the model (unknown fields dropped). Progress of such a layer counts the uncompressed layer read (its descriptor is the archive's), the `TransferResult` lists the compressed one. An exception of the source stream (e.g. `DigestMismatchException` of a tampered `layer.tar`) is reported as such, not as the network error the transport makes of the failed body. `CompressingInputStream` queues the compressor's output in 64 KiB chunks (zstd emits several MiB at once), so no buffer grows into G1's humongous (old generation) arrays. `Transfers` now starts tasks in list order (the caller takes the permit), so a parallelism of 1 is strictly sequential.
- `docker save` and `docker push` parity: with the containerd image store `docker save` contains the pulled (compressed) blobs and kirc's import gives `docker push`'s digest. Verified on 2026-12-04 with Docker 29.10.1 (`docker:29-dind`, containerd snapshotter, the default of a fresh Docker 29): `docker save busybox:1.37.0` (index with only linux/amd64 and its attestation) imported by kirc from tar, tar.gz and `| zstd` pushed `sha256:66a6306d…`, the digest `docker push` printed for the same image; kirc exports of it (`DOCKER_25`, `OCI`, `LEGACY`, each none/gzip/zstd) all `docker load` and run there, with image ID = manifest digest, and for `LEGACY` (no manifest in the archive) containerd's ID is the Docker schema 2 manifest kirc generates for it (`sha256:76df673d…`). The parity tests on this host run against the graphdriver; `ArchiveDockerParityTest` asserts the containerd digests when the daemon uses the containerd store. With the graphdriver (Docker 29 here, overlay2) `docker save` writes Docker 25 format with uncompressed `…layer.v1.tar` layers; `docker push` reuses its cached compressed blobs, which the archive does not have, so the digest cannot match: kirc's result has Docker's config (image ID) and diff ids and is the same for tar, tar.gz and tar.zst. The graphdriver store loads only archives with `manifest.json` (`DOCKER_25`, `LEGACY`, any compression), not plain `OCI`. With the containerd image store `docker build` + `docker push` give an index (the image and its provenance attestation) and BuildKit does not add the `FROM` image to the image store, so the parity tests resolve the platform manifest and `docker pull busybox:1.37.0` themselves; the layer `Compression` push option leaves the gzip layers of a containerd `docker save` as they are. CI (GitHub `ubuntu-26.04`, Docker 29.4.2, containerd store) is reproduced with `docker:29.4.3-dind` and the containerd snapshotter: all `:kirc:test` tests, the parity tests included, pass there and against the local overlay2 daemon (2026-12-04).
- Export writes the JSON files first (`oci-layout`, `index.json`, `manifest.json`, `repositories`), then `blobs/` (manifests, configs, layers, each once), mtime 0, owner 0:0, PAX for long names and big sizes; `LEGACY` writes `<config hex>.json` and `<layer digest hex>/layer.tar` with the layers as the registry stores them (Docker loads compressed layer files) plus `LayerSources`; `manifest.json` puts a reference's tag on its platform image for this machine. Foreign (non-distributable) layers are not exported. A failed blob leaves the `OutputStream` incomplete; a `Path` export writes a sibling `.part` file and moves it into place.
- zstd: aircompressor does not limit windows (up to 2 GiB) and does not support skippable frames, so `ZstdWindowGuard` parses the frame structure in front of the decoder, rejects frames whose window exceeds `maxZstdWindow` before they reach it and drops skippable frames (`zstd:chunked`). Sniffing treats a leading skippable frame (`0x184D2A5?`, `pzstd`, seekable format) as zstd too.
- A failed export frees the compressor (gzip's native deflater) without writing more to the caller's stream.

### Errors

`KircException` (sealed): `NotFound`, `Unauthorized`, `Denied`, `RateLimited`, `Network`, `Timeout`, `DigestMismatch`, `CorruptArchive`, `PlatformNotFound`, `UnexpectedStatus`, `Credentials` (phase 4: malformed Docker config, failing credential helper). Each carries HTTP status and OCI `ErrorCode`s where available. `InterruptedException` is never wrapped.

### Resource usage

- gzip and zstd (de)compression stream with bounded windows; zstd decoding respects the frame window size and rejects windows above a configurable limit (default 128 MiB, like zstd's default max) so a hostile layer cannot exhaust memory.
- Blobs always stream through a fixed buffer (64 KiB) per transfer: HTTP → digest check → destination.
- Peak memory ≈ parallel transfers × (buffer + compression window) + manifests (≤ 4 MiB each). zstd windows are typically a few MiB (level 3 ≈ 8 MiB), so `resourceTest` sets its heap limit with that in mind. (Phase 6: the archive resource test checks every step on its own; steps that run aircompressor's zstd encoder or decoder get 10 MiB more old generation than the 32 MiB used for everything else (measured peaks: 33 MiB importing with zstd, 22 MiB exporting tar.zst, 24 MiB verifying zstd layers, 10–13 MiB for the others), for the encoder's input buffer of 4 windows (8 MiB, grown in humongous doubling steps) and the decoder's window.) (Phase 7: a push compresses at most two layers with zstd at once, `MAX_ZSTD_ENCODERS` in `ArchiveImageSource.kt`, because each running encoder costs about 15 MiB of old generation until a collection; more would not fit a 48 MiB heap. The cap is per push: concurrent zstd pushes need about 30 MiB of heap each. `resourceTest` compares one 384 MiB layer with eight at once (parallelism 8): the old generation's peak may grow by at most 1 MiB per additional transfer; it also checks `/proc/self/fd` and new platform threads (`HttpClient` threads and any non-daemon thread) after every test, and that no transfer thread outlives an interrupted pull of eight layers (all eight running) or push of four. `resourceTest` and `nativeResourceTest` restart the integration registries first, so their in-memory storage does not add up.)
- No temp files for pull, export or push from a `Path`; one spooled copy for `InputStream` sources.

### GraalVM

- No reflection anywhere: kotlinx serializers referenced explicitly, JDK HttpClient.
- Ship `META-INF/native-image/de.cmdjulian/kirc/native-image.properties` only if needed (e.g. resource includes).
- Proven by tests (below), not by metadata.

### Native, release (phase 8)

Decided in phase 8:
- Reflection guard: `agentTest` (in `kirc`, `kirc-kotlin`, `kirc-coroutines`, `kirc-reactor`; root `build.gradle.kts`) runs the
  module's tests without the Docker parity tests on a GraalVM JDK 21 (toolchain with `nativeImageCapable`) under
  `native-image-agent` with a caller filter that drops accesses made by the tests themselves (JUnit, AssertJ, kotest,
  the test classes, e.g. the parity tests' `java.lang.reflect`; `kotlin-reflect`, which only kotest brings in, is
  removed from its classpath, because kotest's data class check parses annotations through JDK frames no caller filter
  can name); `reflectionGuard` parses the generated metadata (reflection,
  JNI, proxies, serialization, predefined classes) and fails on any recorded `de.cmdjulian.kirc` class that is not a
  test class. Two library behaviours are excluded on purpose: kotlinx.coroutines' stack-trace recovery (it copies
  exceptions reflectively only when assertions are on, as in tests; `-Dkotlinx.coroutines.stacktrace.recovery=false`)
  and JUnit's `@EnumSource` (`values()` through `Class.getEnumConstants`, which native images support for every enum).
  The first run found exactly these, nothing in kirc. CI runs it in the native job.
- Sample CLI `kirc-cli` (`kirc` binary, kirc + kirc-coroutines, not published): resolve, pull, push, export,
  import, copy, tags, login (Docker config check: ping, then an authenticated call; a 404 counts as authenticated).
  `nativeSmokeTest` / `smokeTest` run `smoke-test.sh` with the native binary / JVM distribution: it starts the
  integration registries itself (own state dir), builds an OCI layout with shell tools and runs every command,
  including Basic and token logins from a generated Docker config.
- `kirc-testing`: `RegistryContainer` (Testcontainers `GenericContainer`, `registry:3.1.2` by default) with `Auth`
  `ANONYMOUS`, `BASIC` (htpasswd written at start with an own bcrypt implementation; Blowfish's tables are computed as
  the hex digits of pi) and `TOKEN` (a second `cesanta/docker_auth:1.14.0` container, RSA key + self-signed X.509
  certificate written as DER by hand, legacy key ID for `registry` images tagged `2…`, JWK thumbprint otherwise);
  `client()`, `clientBuilder()`, `registryHosts()` (plain http endpoint), `reference(name)`, `credentials()`.
  `ImageFixture`: in-memory `ImageSource` with gzip tar layers of random files (commons-compress, already a runtime
  dependency of kirc), config with diff ids, `index`/`multiPlatform`, Docker media types, `seed` for reproducible
  digests. Dependencies: kirc and testcontainers only (plus kirc's commons-compress).
- Resources in CI: `-Pkirc.resource.divisor=4` divides the resource tests' layer sizes (at least 64 MiB each; largest
  512 MiB, ten times the heap), so the registries' tmpfs holds about 6 GiB instead of about 25 GiB on 16 GiB runners.
- Release: version `2.0.0-RC1`; on JitPack (`JITPACK=true`) the group is `com.github.cmdjulian.kirc`, so the POMs'
  dependencies between modules are the coordinates JitPack serves; `jitpack.yml` runs only `publishToMavenLocal` with
  `-Pkirc.integration=false` (no Docker there). `kdocCheck` (part of `check`) fails on public declarations without
  KDoc (a KDoc above, or `@property` in the class KDoc); Dokka is not set up.

Known gaps (after phase 8):
- No API to verify credentials without a resource (`docker login` semantics): `ping` does not authenticate; use an
  authenticated call such as `tags` (the sample CLI's `login` does that).
- Registry mirrors (Docker's `registry-mirrors` with fallback to Docker Hub) are not implemented; `RegistryHosts`
  endpoint overrides replace a registry's endpoint without fallback.
- Docker parity runs against one Docker version (`docker:29.10.1-dind`, Testcontainers) with both image stores, not
  against the host's daemon; with the graphdriver store the parity tests check the weaker properties described in
  phase 6 (no `docker push` digest equality for uncompressed `docker save` layers).
- The identity-token (refresh token) flow is tested end to end against a stand-in OAuth2 service in front of
  `docker_auth`, which issues no refresh tokens; no real registry's OAuth service (Docker Hub, ACR) is in the tests.
- The reflection guard sees what the tests exercise; code paths without tests are not traced.
- `kirc-testing` is JVM only; `RegistryContainer` picks the token key ID format from the image tag (override with
  `withLegacyTokenKeyId`), zot is not supported there.
- The coroutine test "cancelling an export aborts it and leaves no file" failed once under the tracing agent while
  other test JVMs ran in parallel (registry did not see the connection closed within 10 s); 12 isolated runs passed.
- Kotlin Multiplatform is not built (the model keeps it possible), no Dokka site.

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
| Concurrency / Java | Java tests (`src/test/java`, AssertJ): `KircJavaApiTest` (builders, static factories, every option factory and constant, varargs operations, `ProgressListener` lambdas, checked exceptions), `KircJavaLowLevelApiTest` (`RegistryClient`, a Java `HttpTransport`, Docker config, digests, model), 100 concurrent resolves on virtual threads; interrupt mid-pull/push/export → `InterruptedException`; JFR `VirtualThreadPinned` must be empty; Reactor and `kirc-testing` from Java; no platform threads blocked in facades; coroutine cancel and Reactor dispose abort the request; facade parity test | ✓ | partial |
| Kotlin API | `kirc-kotlin`: a DSL client sends exactly what a builder client sends, every builder method has a DSL counterpart (`DslCoverageTest`), every named argument reaches the core option; `kirc-coroutines`: suspending progress (conflated, ordered, caller's context, failures cancel) | ✓ | ✓ (coverage check JVM only) |
| Reflection guard | JVM test run under `native-image-agent` must record no `de.cmdjulian.kirc` reflection; sample native CLI built in CI | ✓ | ✓ |

Assertions: kotest (`io.kotest:kotest-assertions-core`) in Kotlin tests, AssertJ only in the few Java tests; JUnit 5
runs both. ktlint (`ktlintCheck`) checks the Kotlin sources. Docker parity runs in Testcontainers (`docker:dind` for
both image stores, crane and zstd in containers, all pinned by digest).

CI: ktlint → unit + protocol → integration → Docker parity → `resourceTest` → sample CLI (JVM job); GraalVM
`nativeTest` → `reflectionGuard` → native sample CLI → `nativeResourceTest` (native job). Kover for coverage. The
verification strategy in detail, with the coverage matrix and test inventory: [test-plan.md](test-plan.md).

## Phases

| Phase | Scope | Exit criteria |
|---|---|---|
| 0 Scaffold + benchmark | New build (one `libs.versions.toml`, JDK 21 toolchain, kotlinx-serialization, native-build-tools, JitPack), CI incl. `setup-graalvm`. Benchmark: pull/push 1–2 GB, 8 layers, blocking-on-VT vs coroutine facade on VT dispatcher vs minimal Ktor CIO prototype; measure throughput, CPU, peak heap, platform threads | empty `nativeTest` green; benchmark confirms the design (or we revisit) |
| 1 Model | references, digests, media types, descriptors, manifests, index, config, platform, exceptions | ported tables + byte-identical fixtures, JVM + native |
| 2 Transport + auth | `HttpTransport`, `JdkHttpTransport`, redirects, retry, idle timeout, `Authorizer`, `Credentials`, `RegistryHosts` | contract + protocol suites green, JVM + native |
| 3 Low-level client | full distribution 1.1 surface | integration matrix green |
| 4 Docker helpers | `DockerConfig` reader/writer, credential helpers, provider chain | fake-helper tests; replaces hand-written `config.json` lookups and writers in applications |
| 5 High-level ops | resolve, pull, push, copy with parallelism, mount, verification | Docker parity for push/pull; `resourceTest` green |
| 6 Archives | `ImageArchive`, import, export (all formats, gzip + zstd, multi-image) | `docker save` → import digests match; export → `docker load` same image ID; `resourceTest` green |
| 7 Facades + Java | `kirc-coroutines`, `kirc-reactor`, Java test source set | VT/interrupt/pinning/parity tests green |
| 8 Native + release | reflection guard, sample native CLI, kirc-testing, docs, v1 → v2 migration guide | `2.0.0-RC1` on JitPack (done: build ready, tag pending) |
| 9 Application migration | migrate 1.x applications (drop `@RegisterReflectionForBinding`, own `Platform.current`, manifest/config walkers, auth locators, hand-written export code, kirc agent traces) | applications green on 2.0.0 |

## Typical 1.x use cases to keep in mind

- Server applications: push of uploaded `docker save` archives (tar/tar.gz, `Path` or `InputStream`), export of one image, `exists`, offline `ImageArchive.metadata`, interrupt semantics. Tests that serve content under made-up digests must be adapted (verification is always on).
- Orchestration services: `exists`, `tags`, `manifest`, `config`, `manifestDigest`, `deleteManifest`, heavy `ImageReference` usage incl. Spring binding (public `(String)` constructor / static `parse`), Docker config writer for Kaniko/Kubernetes. Some use Jackson 3, so kirc must not pull in Jackson.
- Native CLIs (suspending): tag listing, `resolve` with platform, multi-image export with dedup, progress, retry, auth from `config.json` + credential helpers incl. identity tokens. Image references deserialized from their own config files via Jackson → provide a tiny serializer snippet or optional module.
