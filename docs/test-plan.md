# kirc v2 – Test plan

Status: describes the state of `2.0.0-RC1` (2026-12-04). This document explains how kirc v2 is verified: what has
to be proven, the decisions behind the test setup, the test levels and their infrastructure, which feature is covered
where, and what is not covered. The design itself is in [v2-plan.md](v2-plan.md).

## Goals

The tests must prove, not just exercise, the promises of [v2-plan.md](v2-plan.md#goals):

| # | Claim | Proven by |
|---|---|---|
| G1 | **OCI protocol:** the distribution API 1.1 and the OCI / Docker schema 2 formats are implemented faithfully, including the corner cases real registries produce (relative `Location`, `Link` pagination, 416 resume, mount 201/202, referrers fallback, OCI error bodies, `Retry-After`) | protocol tests against mock registries, the integration matrix against `registry:2`, `registry:3` and zot |
| G2 | **Docker parity:** kirc behaves like the Docker daemon: reference normalization, platform matching, `docker push` digests for imported `docker save` archives, archives that `docker load` accepts with the same image ID, images Docker pulls and runs | tables ported from `distribution/reference` and `containerd/platforms`, Docker parity tests against a real Docker in Testcontainers (both image stores) |
| G3 | **Auth:** Basic, Bearer tokens (anonymous included), refresh tokens (`identitytoken`), registry tokens, `config.json` with `credHelpers` / `credsStore` / `DOCKER_AUTH_CONFIG`, single retry on 401, no secrets in messages | `AuthorizerTest`, Docker config tests with a fake credential helper, the integration matrix (anonymous / basic / token per registry) |
| G4 | **Resource usage without RAM buffering:** layers stream, memory depends on parallel transfers and not on image size, no files, file descriptors or threads are left behind | `resourceTest` / `nativeResourceTest` with a 48 MiB heap and multi-GiB images |
| G5 | **GraalVM native image** works without any reachability metadata | the test suites of `kirc`, `kirc-kotlin`, `kirc-coroutines` and `kirc-reactor` run as native images (`nativeTest`), plus `nativeResourceTest` and the native sample CLI |
| G6 | **No reflection** in kirc's main code | `reflectionGuard`: the JVM tests under the native-image tracing agent record no metadata for kirc |
| G7 | **No blocking platform threads:** the core blocks only virtual threads; facades never block `Dispatchers.Default/IO` or Reactor schedulers; no virtual thread is pinned by kirc | Java virtual-thread and JFR pinning tests, recording transports in the facade tests, thread leak checks |
| G8 | **Usability from Java, Kotlin, coroutines and Reactor:** every API style compiles and works as documented; the facades stay in sync with the core | Java API tests (`src/test/java`), `kirc-kotlin` DSL and extension tests, facade tests and facade parity tests, the sample CLI |

## Decisions

Each decision is recorded ADR style: context, decision, consequences.

### D1 – JUnit 5 runner, kotest assertions for Kotlin, AssertJ for Java

- **Context:** most tests are Kotlin; a few tests exist to prove that the API is pleasant and correct from Java.
- **Decision:** JUnit 5 (Jupiter) runs everything, also natively (GraalVM native build tools' JUnit support). Kotlin
  tests assert with kotest (`io.kotest:kotest-assertions-core`: `shouldBe`, `shouldThrow`, …) and no other
  assertion library. Java tests use AssertJ and are kept few and broad: one per API area, not one per class.
- **Consequences:** kotest-assertions works without its runner, so `nativeTest` and the IDE run the same tests.
  kotest's data class check uses `kotlin-reflect` when present, which would show up in the reflection guard; the
  guard removes `kotlin-reflect` from the classpath of `agentTest` (D7).

### D2 – Mock registries on `com.sun.net.httpserver`

- **Context:** protocol corner cases (broken downloads, 416, missing headers, rate limits, slow bodies, wrong digests)
  cannot be provoked reliably in real registries.
- **Decision:** protocol and transfer tests run against in-process servers built on the JDK's
  `com.sun.net.httpserver` (`TestServer`, `FakeRegistry`, `ConnectProxy`), no mocking framework. A fake
  `HttpTransport` is used only where a test records what the client sends.
- **Consequences:** no dependency, works in native images, fast (no Docker). The mock behaviour is checked against
  real registries by the integration tests (D3).

### D3 – Real registries: `registry:2`, `registry:3`, zot × anonymous / basic / token

- **Context:** real registries differ (zot's mount needs dedupe, distribution v3 finds token keys by JWK thumbprint,
  zot asks for `repository::pull` on the catalog, …).
- **Decision:** `integration/compose.yaml` runs nine registries (three implementations × three auth modes) plus two
  `cesanta/docker_auth` token services, all pinned by digest, on random loopback ports. Gradle starts them right before
  `test`, `nativeTest`, `agentTest` and the resource tests (`integration/registries.sh up`) and stops them afterwards;
  tests find them through `kirc.it.endpoints`. No Testcontainers here, so the same tests run natively.
- **Consequences:** integration tests are parameterized over `IntegrationRegistries.Target`. Without Docker they are
  skipped with the reason; `KIRC_IT_REQUIRED=true` (CI) turns a missing registry into a failure;
  `-Pkirc.integration=false` neither starts nor uses them.

### D4 – Docker parity in Testcontainers DinD, both image stores

- **Context:** what `docker save` writes and `docker load` accepts depends on the image store (graphdriver vs
  containerd snapshotter) and the Docker version; a developer's daemon and CI's differ.
- **Decision:** `DockerParityTest` and `ArchiveDockerParityTest` start, via Testcontainers, a registry, one
  `docker:29.10.1-dind` daemon per `DockerImageStore` (`GRAPHDRIVER`, `CONTAINERD`), crane and zstd in one network and
  run each test once per store. The tests use the Docker CLI, buildx, crane and zstd inside those containers. Tagged
  `docker-parity` (and `integration`), JVM only; `-Pkirc.dockerParity=false` leaves them out.
- **Consequences:** nothing but a Docker daemon is needed on the host, and the result is the same locally and in CI.
  The host's iptables and daemon configuration are never touched.

### D5 – Pinned images

- **Decision:** every image a test starts is pinned by digest, with the tag in a comment: the compose registries and
  token services, DinD, the parity registry, crane, zstd (`fedora:43`), BuildKit and `busybox:1.37.0` (pulled by each
  daemon). `kirc-testing`'s defaults are fixed tags (`registry:3.1.2`, `cesanta/docker_auth:1.14.0`).
- **Consequences:** reproducible digests and behaviour; updates are explicit. Exception: Testcontainers pulls its
  Ryuk reaper by tag (it only cleans up).

### D6 – Resource tests with `-Xmx48m`

- **Context:** "never buffered in RAM" has to be measured, not asserted by code review.
- **Decision:** a separate source set `resourceTest` (`ResourceTest`, tags `resource` and `integration`) runs with a
  48 MiB heap on the JVM (`resourceTest`) and natively (`nativeResourceTest`, `-Xmx48m`). It generates a ~2.75 GiB
  synthetic image on the fly (one 2 GiB and three 256 MiB layers), pushes, pulls, copies, exports and imports it, and
  compares old-generation peaks (`MemoryPoolMXBean`) for one vs eight parallel 384 MiB layers. After every test it
  checks `/proc/self/fd`, temporary files and kirc's platform threads. The registries are restarted fresh first, since
  they keep data in memory. `-Pkirc.resource.divisor=N` divides the layer sizes (CI: 4, largest layer 512 MiB, still
  ten times the heap).
- **Consequences:** a memory regression fails a test, not a production system. The test reads kirc's internal transfer
  thread counter, so the source set is associated with `main`.

### D7 – `nativeTest` and the reflection guard

- **Decision:** `nativeTest` runs each native module's whole test source set (Kotlin and Java tests, integration tests
  included) as a native image. `reflectionGuard` runs the JVM tests (`agentTest`, without `docker-parity`) on a GraalVM
  JDK 21 under `native-image-agent` with a caller filter that drops accesses by JUnit, AssertJ, kotest, Gradle and the
  test classes; it fails on any recorded `de.cmdjulian.kirc` class that is not a test class. Two library behaviours are
  excluded on purpose (kotlinx.coroutines' stack-trace recovery, JUnit's `@EnumSource`).
- **Consequences:** two independent proofs of G5/G6: native execution catches what fails at run time, the guard catches
  metadata needs on paths that native execution might handle by accident (e.g. caught exceptions). Tests that need
  `java.lang.reflect` themselves (facade parity, DSL coverage) and JFR (pinning) are `@DisabledInNativeImage`.

### D8 – ktlint and KDoc checks

- **Decision:** `ktlintCheck` (ktlint 2.0 CLI, `.editorconfig`) checks all Kotlin sources including tests and build
  scripts; `ktlintFormat` fixes them. `kdocCheck` (part of `check`) fails on public declarations of published modules
  without KDoc. CI runs ktlint first, before the long build.

## Test levels

```mermaid
flowchart LR
    U["Unit<br/>model, parsing, options,<br/>Docker config, credential helper"] --> P["Protocol / mock<br/>com.sun.net.httpserver:<br/>client, auth, transfers, archives"]
    P --> I["Integration<br/>9 real registries<br/>(compose, started by Gradle)"]
    I --> D["Docker parity<br/>Testcontainers DinD,<br/>graphdriver + containerd"]
    D --> R["Resource<br/>-Xmx48m, multi-GiB images"]
    R --> N["Native<br/>nativeTest, nativeResourceTest,<br/>reflectionGuard"]
    N --> C["CLI smoke<br/>samples/native-cli,<br/>JVM + native binary"]
```

| Level | Where | Needs | Runs in |
|---|---|---|---|
| Unit | `kirc/src/test` (`model`, `auth` parsing, `docker`, `image/OptionsTest`, archive formats), `kirc-testing`, `benchmarks` | JDK | `test`, `nativeTest` |
| Protocol / mock | `RegistryClientTest`, `AuthorizerTest`, `HttpExecutorTest`, `JdkHttpTransportTest`, `TransferTest`, `ArchiveTransferTest`, facade and `kirc-kotlin` tests, Java API tests | JDK | `test`, `nativeTest` |
| Integration | `*IntegrationTest` (tag `integration`), `VirtualThreadJavaTest` (100 resolves), `PinningJavaTest`, `kirc-testing`'s `RegistryContainerTest` (Testcontainers) | Docker | `test`, `nativeTest` (not `kirc-testing`) |
| Docker parity | `DockerParityTest`, `ArchiveDockerParityTest` (tag `docker-parity`) | Docker | `test` (JVM only) |
| Resource | `kirc/src/resourceTest` | Docker, RAM for the registries | `resourceTest`, `nativeResourceTest` |
| Native | all of the above except parity, `@DisabledInNativeImage` and `kirc-testing`; plus `reflectionGuard` | GraalVM for JDK 21 | `nativeTest`, `nativeResourceTest`, `reflectionGuard` |
| CLI smoke | `samples/native-cli/smoke-test.sh`: every command (resolve, pull, push, export, import, copy, tags, login, usage errors) against the integration registries, Basic and token logins from a generated Docker config | Docker (+ GraalVM) | `smokeTest`, `nativeSmokeTest` |

## Infrastructure

```mermaid
flowchart TB
    subgraph Gradle
        T[":kirc:test"]
        NT[":kirc:nativeTest"]
        AT[":kirc:agentTest"] --> RG[":kirc:reflectionGuard"]
        RT[":kirc:resourceTest"]
        NRT[":kirc:nativeResourceTest"]
        SM[":samples:native-cli:smokeTest / nativeSmokeTest"]
        SR[":kirc:stopRegistries"]
    end
    RS["integration/registries.sh up / down"]
    subgraph Compose["integration/compose.yaml (loopback, random ports, tmpfs)"]
        A["auth: docker_auth 1.14<br/>(libtrust key id)"]
        A3["auth3: docker_auth 1.14<br/>(JWK thumbprint)"]
        R2["registry:2.8.3<br/>anonymous / basic / token"]
        R3["registry:3.1.2<br/>anonymous / basic / token"]
        Z["zot v2.1.23<br/>anonymous / basic / token"]
    end
    EP[("build/integration/<br/>endpoints.properties")]
    subgraph TC["Testcontainers network (Docker parity, JVM only)"]
        PR["parity-registry<br/>registry:2.8.3"]
        DG["docker:29.10.1-dind<br/>graphdriver"]
        DC["docker:29.10.1-dind<br/>containerd snapshotter"]
        CR["crane v0.22.1"]
        ZS["zstd (fedora:43)"]
        BK["BuildKit v0.35.1"]
    end
    subgraph KT["kirc-testing (Testcontainers)"]
        RC["RegistryContainer<br/>registry:3 / registry:2<br/>+ docker_auth"]
    end
    T & NT & AT & RT & NRT -->|doFirst| RS
    SM -->|own state dir| RS
    RS --> Compose
    RS --> EP
    EP -->|kirc.it.endpoints| T & NT & AT & RT & NRT
    T -->|"@Tag docker-parity"| TC
    T & NT & AT & RT & NRT -.->|finalizedBy| SR
    A -.-> R2 & Z
    A3 -.-> R3
    DG & DC --> PR
    CR --> PR
```

- **Compose registries** (`integration/README.md`): users `kirc` (all rights) and `reader` (pull only); anonymous
  token requests may pull `public/*`. One self-signed RSA certificate per state directory signs the tokens of both
  token services. The resource tasks restart them so their in-memory storage does not add up.
- **DinD** (`DockerParityEnvironment`): started once per JVM on first use, privileged, unix socket only, with
  `--insecure-registry parity-registry:5000`; files go in and out by copying; Ryuk removes everything afterwards.
- **Shared test helpers** in `kirc/src/test` (`FakeRegistry`, `ImageBuilder`, `ArchiveBuilder`, `TestServer`,
  `FakeCredentialHelper`, `TestThreads`, `FacadeTestSupport`, `IntegrationRegistries`) are on the test classpath of
  `kirc-kotlin`, `kirc-coroutines` and `kirc-reactor` (also of their native test images).
- **Temporary directories:** facade test tasks get a `java.io.tmpdir` of their own (set at image build time for native
  tests), so leak checks see only their own files.

## Coverage matrix

Rows are features, columns test levels; cells name the test classes. "Native" means the class also runs in
`nativeTest` (or `nativeResourceTest`).

| Feature | Unit | Protocol / mock | Integration | Docker parity | Resource | Native | Java API | CLI smoke |
|---|---|---|---|---|---|---|---|---|
| Image references, repository refs | `ImageReferenceTest` (ported `distribution/reference` tables), `RepositoryRefTest` | – | all integration tests | `DockerParityTest` (same refs for every tool) | – | ✓ | `KircJavaLowLevelApiTest` | ✓ |
| Platforms, matching | `PlatformTest` (ported `containerd/platforms`) | `ResolveTest` | `ImageOperationsIntegrationTest` | `ArchiveDockerParityTest` | – | ✓ | `KircJavaLowLevelApiTest` | ✓ (`--platform`, `--all`) |
| Manifests, configs, digests, serialization | `ManifestTest`, `ImageConfigTest`, `DigestTest`, `SerializationTest`, `ErrorsTest` | `RegistryClientTest` (verification) | `RegistryClientIntegrationTest` | `DockerParityTest` (byte-equal) | ✓ (digests) | ✓ | `KircJavaLowLevelApiTest` | ✓ |
| Transport: TLS, proxy, redirects, retry, timeouts, interrupt | `RegistryHostsTest` | `JdkHttpTransportTest` (+ `HttpTransportContract`), `HttpExecutorTest` | – | – | – | ✓ | `KircJavaLowLevelApiTest` (a Java `HttpTransport`) | – |
| Low-level distribution API (manifests, blobs, uploads, mount, tags, catalog, referrers) | – | `RegistryClientTest` | `RegistryClientIntegrationTest` (9 registries) | – | – | ✓ | `KircJavaLowLevelApiTest` | ✓ (tags) |
| Auth: Basic, Bearer, anonymous, registry token | `AuthChallengeTest`, `ScopeTest` | `AuthorizerTest` | `RegistryClientIntegrationTest` (`unauthorized and denied`), all matrix tests, `RegistryContainerTest` | – | – | ✓ | `KircJavaLowLevelApiTest` | ✓ (login) |
| Auth: identity (refresh) token | – | `AuthorizerTest` (OAuth2 POST, GET fallback) | `DockerConfigIntegrationTest` (stand-in OAuth2 service, see gaps) | – | – | ✓ | – | – |
| Docker config, credential helpers, `DOCKER_AUTH_CONFIG`, podman | `DockerConfigTest`, `DockerConfigCredentialProviderTest`, `CredentialHelperTest` (fake helper) | – | `DockerConfigIntegrationTest` | – | – | ✓ (Linux) | `KircJavaLowLevelApiTest` | ✓ (generated config) |
| Resolve, exists, manifestDigest, deleteManifest | – | `ResolveTest` | `ImageOperationsIntegrationTest` | – | – | ✓ | `KircJavaApiTest` | ✓ |
| Pull, push, copy (parallelism, mount, resume, cancellation) | – | `TransferTest` | `ImageOperationsIntegrationTest` | `DockerParityTest` (docker push → kirc pull, kirc push → docker run, kirc copy = crane copy) | `ResourceTest` | ✓ | `KircJavaApiTest`, `VirtualThreadJavaTest` | ✓ |
| Referrers (API and tag fallback) | – | `RegistryClientTest`, `TransferTest` | `ImageOperationsIntegrationTest` (copy with referrers) | – | – | ✓ | – | – |
| Archive reading (formats, compressions, partial indexes, limits) | `ImageArchiveTest` | – | – | `ArchiveDockerParityTest` (`docker save` input) | ✓ (import) | ✓ | `KircJavaLowLevelApiTest` | ✓ (import) |
| Archive import (push of archives) | – | `ArchiveTransferTest` | `ArchiveIntegrationTest` | `ArchiveDockerParityTest` (digest = `docker push`) | `ResourceTest` | ✓ | – | ✓ |
| Export (`DOCKER_25`, `OCI`, `LEGACY`; none / gzip / zstd) | – | `ArchiveTransferTest` | `ArchiveIntegrationTest` | `ArchiveDockerParityTest` (`docker load`, same image ID) | `ResourceTest` | ✓ | `KircJavaApiTest`, `VirtualThreadJavaTest` | ✓ |
| zstd (layers, archives, window guard, skippable frames) | `ImageArchiveTest` | `ArchiveTransferTest` | `ArchiveIntegrationTest` | `ArchiveDockerParityTest` (buildx `compression=zstd`) | `ResourceTest` | ✓ | – | ✓ (`--zstd`) |
| Operation options (varargs, duplicates, factories) | `OptionsTest` | `TransferTest`, `ArchiveTransferTest` | – | – | – | ✓ | `KircJavaApiTest`, `ReactiveJavaApiTest` | – |
| Kotlin DSL and named arguments (`kirc-kotlin`) | `DslCoverageTest` (JVM only) | `RegistryClientDslTest`, `ImageOperationsExtensionsTest` | – | – | – | ✓ | – | – |
| Coroutines facade | – | `SuspendingRegistryClientTest` (incl. 100 concurrent resolves), `SuspendingProgressTest`, `FacadeParityTest` (JVM only) | – | – | – | ✓ | – | ✓ (the CLI uses it) |
| Reactor facade | – | `ReactiveRegistryClientTest`, `FacadeParityTest` (JVM only) | – | – | – | ✓ | `ReactiveJavaApiTest` | – |
| Virtual threads, no blocking platform threads, pinning | – | facade tests (recording transport: core never on a dispatcher / scheduler thread), `TransferTest` (interrupts) | `VirtualThreadJavaTest`, `PinningJavaTest` (JFR, JVM only) | – | `ResourceTest` (thread checks) | ✓ (not pinning) | `VirtualThreadJavaTest`, `PinningJavaTest` | – |
| Bounded memory, no leaked files / fds / threads | `DigestTest` (streams), `ImageArchiveTest` (limits, spool file) | `TransferTest`, `ArchiveTransferTest` (no partial files) | – | – | `ResourceTest` | `nativeResourceTest` | – | – |
| No reflection | – | – | – | – | – | `nativeTest` + `reflectionGuard` (agentTest) | – | `nativeSmokeTest` |
| `kirc-testing` | `BcryptTest`, `TokenKeyTest`, `ImageFixtureTest` | – | `RegistryContainerTest` | – | – | – (JVM only) | `RegistryContainerJavaApiTest` | – |

## Known gaps

- **Identity-token stand-in:** `docker_auth` does not issue refresh tokens, so the end-to-end identity-token test
  (`DockerConfigIntegrationTest`) puts a stand-in OAuth2 service in front of it that accepts
  `grant_type=refresh_token`, rotates the refresh token and hands out real `docker_auth` tokens. The registry side is
  real, the OAuth2 exchange is ours; no real OAuth2 token service (Docker Hub, ACR, …) is tested.
- **The reflection guard only sees exercised paths:** code paths no test reaches are not traced. Native execution
  (`nativeTest`) has the same limit. Coverage (Kover) is reported but not enforced by a threshold.
- **No public registries:** kirc itself never talks to Docker Hub, GHCR, ECR, … in the tests (the DinD daemons pull
  `busybox` from Docker Hub). Their quirks (catalog denied, rate limits) are covered by mock tests only.
- **One Docker version:** parity is proven against `docker:29.10.1-dind`, both image stores, not against the host's
  daemon or older versions. With the graphdriver store `docker push` digests cannot match for uncompressed
  `docker save` layers; the tests check the weaker properties there (same config / image ID and diff ids, same result
  for tar, tar.gz and tar.zst).
- **Registry mirrors** (Docker's `registry-mirrors` with Hub fallback) are not implemented, so not tested.
- **No API to verify credentials** without a resource (`docker login` semantics); the CLI's `login` uses an
  authenticated `tags` call, which the smoke test covers.
- **Platforms:** CI runs on Linux x86-64 only. Windows-specific behaviour (`PATHEXT`, helper lookup) is tested by
  simulating the environment; `CredentialHelperTest` and the Docker config provider tests are disabled on Windows.
- **Pinning** is checked on the JVM only (JFR is not available in the native test image); events inside the JDK
  `HttpClient`'s own tasks are excluded (JDK 21 behaviour, fixed by JEP 491 in JDK 24).
- **Mock gaps:** `FakeRegistry` has no catalog and no manifest DELETE, so `KircJavaLowLevelApiTest` checks only that
  those calls compile and throw `KircException`; both are covered by the integration and protocol tests.
- **Resource sizes in CI** are divided by 4 (`-Pkirc.resource.divisor=4`); the full ~2.75 GiB run is local only.
- **`kirc-testing`** is JVM only (Testcontainers), not covered by `nativeTest`; zot is not supported there.
- **Flakiness seen once:** "cancelling an export aborts it and leaves no file" (coroutines) under the tracing agent
  with parallel test JVMs; 12 isolated runs passed.
- **Ryuk** (Testcontainers' reaper) is pulled by tag, not digest.

## Test inventory

Counts are test methods in the source and test cases executed on the JVM (parameterized and nested tests expanded,
integration and parity tests included), from the last full run.

### `kirc` (39 classes, 1,041 executed cases; 34 Kotlin + 4 Java test classes in `src/test`, 1 in `src/resourceTest`)

| Class | Methods / cases | Covers |
|---|---|---|
| `model.ImageReferenceTest` (+ 5 nested) | 27 / 221 | `distribution/reference` tables: validation, normalization, familiar names, `withTag`/`withDigest`, limits, pathological input |
| `model.PlatformTest` | 24 / 183 | `containerd/platforms` tables: parsing, normalization, host detection, matching, ordering, Windows compat |
| `model.ManifestTest` | 24 / 35 | byte-identical fixtures (Docker v2, manifest list, OCI, buildx attestations, Windows foreign layers, cosign, referrers), decoding precedence, limits |
| `model.DigestTest` | 13 / 23 | parsing, sha256/sha512, verifying input/output streams |
| `model.ImageConfigTest` | 7 / 7 | Docker, OCI, Windows configs, canonical encoding |
| `model.RepositoryRefTest` | 3 / 3 | repository references |
| `SerializationTest`, `ErrorsTest`, `KircVersionTest` | 2 + 4 + 1 | explicit serializers, OCI error bodies, exception hierarchy, user agent |
| `auth.AuthChallengeTest` (+ `ScopeTest`) | 8 / 50 | `WWW-Authenticate` parsing (RFC 7235), scopes |
| `auth.AuthorizerTest` | 23 / 23 | Basic, Bearer, anonymous, identity and registry tokens, caching, expiry, single retry, coalescing, no secrets |
| `transport.JdkHttpTransportTest` (+ `HttpTransportContract`) | 11 / 31 | contract: streaming, unknown length, abort on close/interrupt; client pool, proxy, CONNECT, trusted certificates |
| `transport.HttpExecutorTest` | 26 / 26 | user agent, redirects, retries, `Retry-After`, OCI error mapping, idle and response timeouts, interrupts |
| `transport.RegistryHostsTest` | 11 / 22 | Hub endpoint, insecure registries, http fallback, endpoint overrides |
| `docker.DockerConfigTest` | 26 / 58 | `auths` variants, key normalization, writer, permissions, symlinks, locations |
| `docker.DockerConfigCredentialProviderTest` | 16 / 16 | lookup order like the Docker CLI, helpers, podman, caching |
| `docker.CredentialHelperTest` | 16 / 16 | helper protocol, errors, timeouts, interrupts, output limits |
| `docker.DockerConfigIntegrationTest` | 4 / 9 | config, `DOCKER_AUTH_CONFIG`, helper and identity-token credentials against real registries |
| `client.RegistryClientTest` | 53 / 53 | the distribution API against mock registries (see D2) |
| `client.RegistryClientIntegrationTest` | 9 / 78 | manifests, tags, uploads, blobs, mount, auth errors across the nine registries |
| `image.ResolveTest` | 10 / 10 | resolve, nested indexes, attestations, arm variants, HEAD fallback, delete |
| `image.TransferTest` | 30 / 30 | pull / push / copy: layouts, parallelism, resume, mount fallback, digest mismatch, interrupts, referrers |
| `image.OptionsTest` | 5 / 5 | vararg options: defaults, mapping to settings, duplicates, factory validation |
| `image.ImageOperationsIntegrationTest` | 5 / 21 | multi-platform push/resolve/pull/copy, Docker lists, cross-registry copy, referrers |
| `image.DockerParityTest` | 3 / 6 | docker push → kirc pull, kirc push → docker run, kirc copy = crane copy (× 2 image stores) |
| `archive.ImageArchiveTest` | 23 / 35 | reading every format and compression, partial indexes, corruption, limits, zstd guards |
| `archive.ArchiveTransferTest` | 20 / 30 | import and export against the mock registry, determinism, interrupts, PAX |
| `archive.ArchiveIntegrationTest` | 2 / 18 | export/import round trips and gzip-on-push against the registries |
| `archive.ArchiveDockerParityTest` | 4 / 8 | `docker save` → kirc import = `docker push`, kirc export → `docker load`, zstd round trips (× 2 stores) |
| `KircJavaApiTest` (Java) | 5 / 5 | builders, static factories, every option factory and constant, varargs operations, `ProgressListener` lambdas, duplicate rejection, checked exceptions |
| `KircJavaLowLevelApiTest` (Java) | 7 / 7 | `RegistryClient` from Java, a Java `HttpTransport`, request bodies, Docker config, credentials, digests, model, archives |
| `image.VirtualThreadJavaTest` (Java) | 4 / 4 | 100 concurrent resolves on virtual threads (token `registry:3`), interrupting pull, export, push |
| `image.PinningJavaTest` (Java) | 1 / 1 | JFR `jdk.VirtualThreadPinned` during concurrent transfers: none (JVM only) |
| `image.ResourceTest` (`src/resourceTest`) | 4 / 4 | push/pull/copy larger than the heap, export/import, 8 parallel layers, cancelled transfers leave nothing |

### `kirc-kotlin` (3 classes, 15 cases)

| Class | Cases | Covers |
|---|---|---|
| `RegistryClientDslTest` | 6 | DSL client = builder client on the wire, credential precedence, every credentials kind, transport, timeouts, validation, empty block = defaults |
| `ImageOperationsExtensionsTest` | 8 | every call shape (no options, named, trailing lambda) of pull, push, copy, export and `ImageArchive.open` reaches the core |
| `DslCoverageTest` | 1 | every public `RegistryClient.Builder` method has a DSL counterpart (JVM only) |

### `kirc-coroutines` (3 classes, 24 cases)

| Class | Cases | Covers |
|---|---|---|
| `SuspendingRegistryClientTest` | 12 | results and exceptions unchanged, never on a dispatcher thread, 100 resolves, cancellation of calls, pulls, pushes, exports and archive opening, flows, closed facade, DSL and named options |
| `SuspendingProgressTest` | 6 | suspending progress: conflated but complete and ordered, caller's dispatcher, failures and timeouts cancel the transfer, cancellation, no bridge without lambda |
| `FacadeParityTest` | 6 | every core method has a suspending twin (JVM only) |

### `kirc-reactor` (3 classes, 20 cases)

| Class | Cases | Covers |
|---|---|---|
| `ReactiveRegistryClientTest` | 13 | lazy `Mono`s, errors, never on a Reactor scheduler, 100 resolves, dispose aborts calls, pulls, pushes, exports, `Flux` pages, archives, closed facade |
| `FacadeParityTest` | 6 | every core method has a `Mono` twin (JVM only) |
| `ReactiveJavaApiTest` (Java) | 1 | the facade from Java with vararg options |

### `kirc-testing` (5 classes, 23 cases) and `benchmarks` (1 class, 3 cases)

| Class | Cases | Covers |
|---|---|---|
| `RegistryContainerTest` | 12 | push/resolve/pull with each auth mode and registry version, users, token service lifecycle, key id formats, Docker lists |
| `ImageFixtureTest` | 5 | layers and diff ids, seeds, indexes, long paths, validation |
| `BcryptTest`, `TokenKeyTest` | 3 + 1 | own bcrypt (htpasswd), self-signed DER certificate |
| `RegistryContainerJavaApiTest` (Java) | 2 | fluent configuration and fixtures from Java |
| `benchmarks.LayerTest` | 3 | the benchmark's synthetic layer generator |

Native runs: `kirc-kotlin` 14 (1 JVM-only skipped), `kirc-coroutines` 18 (last native run before the final progress
test fix); `kirc` and `kirc-reactor` run the same suites minus the `@DisabledInNativeImage` and parity classes.

## CI pipeline

From [.github/workflows/build.yml](../.github/workflows/build.yml): two jobs in parallel on `ubuntu-latest`, both
with `KIRC_IT_REQUIRED=true`, so missing registries or Docker fail the build instead of skipping tests.

```mermaid
flowchart TB
    trigger(["push to main / pull request"]) --> jvm & native
    subgraph jvm["Job jvm – JDK 21 Temurin, 75 min"]
        direction TB
        j1["checkout (full history), setup-java 21, setup-gradle"] --> j2["ktlintCheck --continue"]
        j2 --> j3["build koverXmlReport :koverHtmlReport<br/>unit, protocol, integration, Docker parity,<br/>kirc-testing, kdocCheck"]
        j3 --> j4["resourceTest -Pkirc.resource.divisor=4"]
        j4 --> j5[":samples:native-cli:smokeTest"]
        j5 --> j6["JitPack build: publishToMavenLocal<br/>JITPACK=true -Pkirc.integration=false"]
        j6 -.->|always| j7["test results: check 'JVM test results',<br/>annotations, job summary"]
        j7 -.->|always| j8["coverage: job summary, sticky PR comment,<br/>HTML report artifact"]
        j8 -.->|build passed, SONAR_TOKEN set| j9["sonar: SonarQube Cloud analysis,<br/>waits for the quality gate"]
        j9 -.->|on failure| j10["upload test reports"]
    end
    subgraph native["Job native – GraalVM CE 21, 120 min"]
        direction TB
        n1["checkout, setup-graalvm 21, setup-gradle"] --> n2["nativeTest -Pkirc.dockerParity=false"]
        n2 --> n3["reflectionGuard"]
        n3 --> n4[":samples:native-cli:nativeSmokeTest"]
        n4 --> n5["nativeResourceTest -Pkirc.resource.divisor=4"]
        n5 -.->|always| n6["test results: check 'Native test results',<br/>annotations, job summary"]
        n6 -.->|on failure| n7["upload test reports + agent output"]
    end
```

`nativeTest` runs the JVM tests first (to list the tests for the native image); the parity tests are left out there
because the JVM job already runs them (`-Pkirc.dockerParity=false`, so `kirc:test` in the native job has a separate
cache key from the JVM job). Concurrent runs of the same ref are cancelled except on `main`.

Build caching in CI (`gradle/actions/setup-gradle` with `cache-read-only: false`):
- `BuildNativeImageTask` (`nativeCompile`, `nativeTestCompile`, `nativeResourceTestCompile`), `nativeTest`,
  `nativeResourceTest`, and `agentTest` opt into the Gradle build cache (`outputs.cacheIf { true }`, with the
  `*-native` JUnit XML directory declared as an output on `nativeTest`/`nativeResourceTest`).
- `kirc.it.endpoints` is passed as a relative path (`build/integration/endpoints.properties`), and `usesRegistries()`
  declares `integration/compose.yaml` and `integration/registries.sh` as inputs so registry changes still invalidate
  cached test runs.
- `smokeTest` and `nativeSmokeTest` stay uncached (`outputs.upToDateWhen { false }`) so the CLI is always exercised
  against fresh registries.

Reporting, also when tests fail (unless the run is cancelled):

- **Test results:** each job publishes its JUnit XML with `mikepenz/action-junit-report` as a check run (`JVM test
  results`: `test` and `resourceTest` of all modules; `Native test results`: the `*-native` test binaries) with an
  annotation per failed test, and as a job summary grouped by module.
- **Coverage:** the aggregated Kover report of the root project (kirc, kirc-kotlin, kirc-coroutines, kirc-reactor,
  kirc-testing; JaCoCo XML) goes to the job summary and to a sticky pull request comment with total and changed-files
  coverage (`madrapps/jacoco-report`); the HTML report is the `coverage-report` artifact.
- **SonarQube Cloud:** `./gradlew sonar` (`org.sonarqube` plugin, configured in the root `build.gradle.kts`) analyses
  the published modules with the Kover coverage and the JUnit results (`resourceTest` counts as test code; benchmarks
  and samples are not analysed) and waits for the quality gate (`sonar.qualitygate.wait`): a failed gate fails the JVM
  job, which makes it the pull request gate. It needs the `SONAR_TOKEN` secret; without it (pull requests from forks,
  which get no secrets) the step is skipped with a warning in the job summary.

Pull requests from forks get a read-only token: test results are then only annotations and the job summary, coverage
only the job summary.

## Running locally

Prerequisites: JDK 21 and Docker (with the compose plugin) for everything; a GraalVM for JDK 21 (`GRAALVM_HOME`, or a
toolchain Gradle finds, e.g. SDKMAN) for the native tasks and the reflection guard. The registry script also calls
`bash`, `curl` and `openssl`, the CLI smoke test GNU `tar` and `sha256sum`. Nothing else: crane, zstd, buildx and the
Docker daemons of the parity tests run in containers.

```shell
# everything the JVM job runs (starts and stops the registries itself)
./gradlew ktlintCheck build
./gradlew resourceTest -Pkirc.resource.divisor=4   # full size without the divisor: ~25 GiB of registry tmpfs
./gradlew :samples:native-cli:smokeTest

# fast loop without Docker: unit and protocol tests, integration tests skipped
./gradlew test -Pkirc.integration=false
./gradlew :kirc:test -Pkirc.integration=false --tests '*TransferTest*'

# integration tests must not be skipped (fail if Docker or a registry is missing), without Docker parity
KIRC_IT_REQUIRED=true ./gradlew :kirc:test -Pkirc.dockerParity=false
./gradlew :kirc:test --tests '*DockerParityTest*'   # only the parity tests (Testcontainers DinD)

# registries by hand (endpoints in kirc/build/integration/endpoints.properties)
./gradlew :kirc:startRegistries
./gradlew :kirc:stopRegistries

# native (GraalVM for JDK 21)
./gradlew nativeTest -Pkirc.dockerParity=false
./gradlew reflectionGuard
./gradlew :samples:native-cli:nativeSmokeTest
./gradlew nativeResourceTest -Pkirc.resource.divisor=4

# style, KDoc, coverage
./gradlew ktlintFormat
./gradlew kdocCheck
./gradlew koverHtmlReport                         # build/reports/kover/html
```

Integration tests use random loopback ports, but every Gradle invocation that starts the registries stops them at the
end: do not run two builds that use the registries of the same checkout at once.
