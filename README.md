[![](https://jitpack.io/v/cmdjulian/kirc.svg)](https://jitpack.io/#cmdjulian/kirc)
[![Maven Central](https://img.shields.io/maven-central/v/de.cmdjulian.kirc/kirc)](https://central.sonatype.com/artifact/de.cmdjulian.kirc/kirc)
[![Build](https://github.com/cmdjulian/kirc/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/cmdjulian/kirc/actions/workflows/build.yml)
[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=cmdjulian_kirc&metric=alert_status)](https://sonarcloud.io/summary/new_code?id=cmdjulian_kirc)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=cmdjulian_kirc&metric=coverage)](https://sonarcloud.io/component_measures?id=cmdjulian_kirc&metric=coverage)

# kirc – (k)container image registry client

<img align="left" src="./docs/assets/logo.png" alt="kirc" width="170" />

**kirc** is a **fast, standalone container image CLI** (built for both humans and AI agents) and an **OCI / Docker registry client library** for the JVM (Kotlin & Java 25+ via blocking, DSL, coroutines, or Project Reactor). It speaks the [OCI Distribution Spec 1.1](https://github.com/opencontainers/distribution-spec), supports both OCI and Docker schema 2 images, and matches Docker CLI behavior for reference normalization, authentication (`config.json` and credential helpers), transfers, and `docker save` / `docker load` archives.

<br clear="left" />

```shell
curl -fsSL https://raw.githubusercontent.com/cmdjulian/kirc/main/scripts/install.sh | sh
kirc dive postgres:17
```

![kirc dive: interactive layer explorer](docs/images/kirc-dive.gif)

- **One binary instead of four:** `kirc` replaces `skopeo`, `crane`, `dive`, and most of `oras` — inspect, copy, sync, tag, mutate, and explore images in a ~48 MB native executable (no JVM, no daemon).
- **One core, four ways to call it:** blocking Kotlin/Java (virtual threads), Kotlin DSL (`kirc-kotlin`), Kotlin coroutines (`kirc-coroutines`), and Project Reactor (`kirc-reactor`).
- **Built for humans & AI agents:** interactive TUI (`kirc dive`) and rich tables for humans; global `--json` receipts and structured errors, `--dry-run`, `--no-input`, `--quiet`, and an agent skill (`kirc skill install`) for LLMs and CI pipelines.
- **Bounded memory:** blobs stream through fixed 64 KiB buffers and are never buffered in memory — proven with multi-GiB images on a 48 MiB heap.
- **GraalVM native-image ready:** the library modules need zero reflection or reachability metadata.
- **Small footprint:** JDK `HttpClient`, `kotlinx-serialization`, `commons-compress`, `aircompressor` (pure Java zstd), and `kotlin-logging` over SLF4J.

> Coming from kirc 1.x? See the [migration guide](docs/migration-v1-to-v2.md). For architecture details, see [docs/v2-plan.md](docs/v2-plan.md).

### Everything Supported at a Glance

| Area | Supported |
|---|---|
| **Specs & Images** | OCI Distribution 1.1, OCI Image 1.0 (multi-platform indexes, referrers, SBOMs, BuildKit attestations), Docker Schema 2 |
| **Transports** | Registries (`docker://`), OCI layouts (`oci:`), directories (`dir:`), archives (`docker-archive:`, `oci-archive:` in `.tar`, `.tar.gz`, `.tar.zst`), Docker daemon (`docker-daemon:`), pipes (`-`) |
| **Auth & Network** | `~/.docker/config.json`, `$DOCKER_CONFIG`, `DOCKER_AUTH_CONFIG`, `docker-credential-*` helpers, Anonymous / Basic / Bearer / OAuth `IdentityToken`, mTLS, custom CA, proxies, insecure/HTTP registries |
| **JVM / Kotlin APIs** | Blocking Kotlin & Java 25+ (`kirc`), Kotlin DSL (`kirc-kotlin`), Kotlin Coroutines (`kirc-coroutines`), Project Reactor (`kirc-reactor`), Testcontainers (`kirc-testing`) |
| **CLI & Agents** | Interactive `dive` TUI (`--json`), `inspect`, `ls`, `copy`, `sync`, `tag`, `mutate`, `index create`, `delete`, `login`/`logout`, `system config`/`cache`, `update`; `--json`, `--dry-run`, `--no-input`, `skill install` |

---

## The `kirc` CLI

Full documentation: **[kirc-cli/README.md](kirc-cli/README.md)**.

```shell
kirc dive alpine:3.21                                    # interactive layer explorer (--json for structured output)
kirc inspect alpine:3.21                                 # manifest tree, layer waterfall, labels, attestation kinds
kirc ls ghcr.io/org/app --wide                           # tags with sizes, platforms and digests
kirc copy alpine:3.21 registry.example.com/alpine:3.21   # registry ↔ registry, OCI layout, archive, Docker daemon
kirc copy alpine:3.21 - | gzip | docker load             # Unix pipes, progress stays on stderr
kirc sync --src docker --dest docker ghcr.io/org/app mirror.example.com/app
kirc mutate --label team=core registry.example.com/app:1.0
kirc artifact push --subject registry.example.com/app:1.0 registry.example.com/app sbom.json:application/spdx+json
kirc diff app:1.0 app:1.1                                # what changed: size, metadata and packages; -t files (a tree, --depth), -t file=PATH
kirc analyze packages alpine:3.21 openssl               # packages detected from the layers
kirc analyze files alpine:3.21 /etc                     # files in the layers as a tree (--depth N, --sort size, --layer N)
kirc analyze file alpine:3.21 /etc/os-release           # one file, read top-down; stops downloading once found
kirc artifact list ghcr.io/org/app:1.0                   # what is attached: attestations, referrers, signatures, cache
kirc artifact cache ghcr.io/org/app:buildcache           # a BuildKit cache: records, layers, size (also inline caches)
kirc artifact sbom alpine:3.21                           # the SBOM attached to the image (BuildKit, referrers, cosign)
kirc scan alpine:3.21 --fail-on high                     # known vulnerabilities via OSV (+ NVD for JDKs); --cve for one
kirc artifact provenance ghcr.io/org/app:1.0             # SLSA provenance: builder, source, base images and if current
kirc verify ghcr.io/org/app:1.0                          # cosign signatures, keyless (Fulcio/Rekor) or --key
```

<details>
<summary>More CLI demos: <code>help &amp; version</code>, <code>inspect</code>, <code>ls --wide</code>, and <code>copy</code></summary>

**`kirc version` & `kirc --help` — version banner, live runtime info, and command overview:**

![kirc help and version demo](docs/images/kirc-help.gif)

**`kirc inspect` — manifest tree, layer waterfall, labels & annotations:**

![kirc inspect demo](docs/images/kirc-inspect.gif)

**`kirc ls --wide` — tags, platforms, digests & per-tag metadata:**

![kirc ls --wide demo](docs/images/kirc-ls.gif)

**`kirc copy` — parallel multi-blob transfer with live progress:**

![kirc copy demo](docs/images/kirc-copy.gif)

</details>

### Why kirc?

| Instead of | `kirc` gives you |
|---|---|
| **`skopeo`** | `copy` across `docker://`, `oci:`, `dir:`, `oci-archive:`, `docker-archive:`, and `docker-daemon:`; `sync` (registry to registry or OCI layouts), `inspect` (registry images and archives), `delete` (registry and Docker daemon), and `login`/`logout`; with Skopeo-compatible `--json` |
| **`crane`** | `ls` (catalog & tags), `tag`, `mutate` (labels, env, annotations), and `index create` for multi-platform indexes |
| **`dive`** | `kirc dive`: layer-by-layer file tree diff, image efficiency and wasted space, interactive or `--json`, straight from a registry, archive, OCI layout, or the Docker daemon |
| **`oras`** | OCI 1.1 artifacts and referrers (`kirc artifact push|pull|list|show|cat|rm`), shown in `kirc inspect` with SBOM/provenance summaries |
| **`container-diff`** | `kirc diff` (size, metadata, history, layers, packages and file changes of two images, or the unified diff of one file; a report or `--json`) and `kirc analyze` (the packages and files of one image) |
| **`cosign`, `syft`, `grype`** | `kirc verify` (cosign signatures and attestations, keyless with Fulcio/Rekor or with a key), `kirc artifact sbom` (attached SBOMs), `kirc analyze` (packages detected from apk, dpkg, rpm, Java archives and runtimes, npm, Python and Go), `kirc scan` (known vulnerabilities via OSV, and NVD for Java runtimes) and `kirc artifact provenance` (SLSA) |
| **`docker` CLI** | `docker save`/`load` compatible archives (`.tar`, `.tar.gz`, `.tar.zst`) and direct `docker-daemon:` streaming, without a daemon for registry work |

Credentials come from `~/.docker/config.json`, `$DOCKER_CONFIG`, `DOCKER_AUTH_CONFIG`, and Docker credential helpers, just like `docker`. Transfers run in parallel (configurable via `parallelism` in `kirc system config`, by default the number of CPUs, 2 to 8) with bounded memory and on-the-fly digest verification. Layers read from registries are kept in a digest-verified blob cache (`blobs` in the platform cache directory: `~/.cache/kirc`, `~/Library/Caches/kirc` on macOS, `%LOCALAPPDATA%\kirc\cache` on Windows, or `$XDG_CACHE_HOME/kirc`; 10 GiB by default, configurable via `cache.max`), so analyzing, diffing or copying the same image again downloads nothing but its manifests; `kirc system cache ls|prune` manage it, `kirc system config` manages persistent settings (default `platform`, `cache.max`, `parallelism`, `insecureRegistries`, `scan.nvdApiKey`, …), and `--no-cache` skips the cache. The cache is the CLI's disk store behind the library's `BlobCache` extension point (`RegistryClient.builder().blobCache(...)`), which any application can implement.

### Built for AI Agents & CI Automation

`kirc` is designed to be safe and predictable for LLM agents and scripts:
- **`--json`** (global `kirc --json <cmd>` or per-command) emits structured JSON receipts on `stdout` and structured error objects (`error`, `message`, `hint`, `exitCode`) on `stderr`.
- **`--dry-run`** previews mutating or destructive commands (`copy`, `sync`, `tag`, `mutate`, `index create`, `delete`) without touching any registry.
- **`--no-input`** and **`-q` / `--quiet`** prevent interactive prompts and suppress progress bars, with clean exit codes (`0` ok, `1` error, `2` usage, `130` on `SIGINT`, `143` on `SIGTERM`).
- **Agent skill**: `kirc skill install` detects your coding agents (Claude Code, Codex, Cursor, Gemini CLI, GitHub Copilot, OpenCode, `.agents/skills`) and installs the [kirc skill](.agents/skills/kirc/SKILL.md) of this kirc version for them, for your user or one project, as one shared copy with symlinks or as copies. Non-interactive: `kirc skill install --all-detected --yes` (or `--agent claude --scope project --mode copy`); `kirc skill uninstall` removes it again.
- **MCP server**: `kirc mcp` serves the same operations as tools over the Model Context Protocol, see below.

### Use with AI Agents (MCP)

`kirc mcp` is an [MCP](https://modelcontextprotocol.io) server over stdio. It offers one tool per operation: `inspect`, `list`, `dive`, `diff`, `analyze_packages`, `analyze_files`, `analyze_file`, `artifact_list`, `artifact_show`, `artifact_cat`, `artifact_cache`, `artifact_sbom`, `scan`, `artifact_provenance`, `verify`, `version` (read-only) and `copy`, `sync`, `tag`, `delete`, `mutate`, `index_create`, `artifact_push`, `artifact_rm`. Each tool takes a JSON Schema-described input, returns a compact structured result plus a one-line text summary, and is annotated as read-only or destructive. The tools download as little as possible: `inspect` reads manifests and configs only, `analyze` with a `file` stops at the layer that holds the file, and only `dive` (and `diff` with files) reads every layer, so questions like "which users exist", "which Java version", "is it signed" or "is it affected by CVE-X" take one or two calls. Write tools accept `dryRun`. Failures come back as error results with the structured error (`error`, `message`, `hint`). Every tool reports progress when the client sends a progress token, and a cancelled call stops the transfer. The text content is the summary followed by the structured result as compact JSON; a `limit` of 0 means all, and unknown arguments are an error. No result is larger than 64 KiB of JSON: a bigger one keeps the first entries of its largest lists (and the beginning of a long text) and says what it cut in `resultTruncated` and `hint`.

- **`--read-only`** exposes only the tools that never change anything. `kirc mcp --help` lists every tool with what it does.
- **Credentials** come from the Docker config and credential helpers, as for every other command (`kirc login` first). There are no login tools, and tools never take passwords.
- **stdout carries only the protocol**. Logs go to stderr. Archives cannot be read from stdin or written to stdout (`-`) while serving.

```shell
claude mcp add kirc -- kirc mcp                     # Claude Code
claude mcp add kirc-ro -- kirc mcp --read-only      # Claude Code, read-only tools only
```

Claude Desktop (`claude_desktop_config.json`), Cursor (`~/.cursor/mcp.json`) and other clients that use `mcpServers`:

```json
{
  "mcpServers": {
    "kirc": { "command": "kirc", "args": ["mcp"] }
  }
}
```

OpenAI Codex (`~/.codex/config.toml`):

```toml
[mcp_servers.kirc]
command = "kirc"
args = ["mcp"]
```

### Install

```shell
brew install cmdjulian/tap/kirc                                                         # macOS / Linux (Homebrew)
scoop bucket add cmdjulian https://github.com/cmdjulian/scoop-bucket && scoop install kirc  # Windows (Scoop)
mise use -g ubi:cmdjulian/kirc                                                          # Linux / macOS / Windows (mise)
docker run --rm cmdjulian/kirc inspect docker.io/library/alpine                         # container image (Docker Hub)
curl -fsSL https://raw.githubusercontent.com/cmdjulian/kirc/main/scripts/install.sh | sh   # native binary → ~/.local/bin (sudo sh: /usr/local/bin)
kirc update                                                                             # self-update from GitHub Releases (sudo if installed system-wide)
```

Prebuilt native binaries (`kirc-linux-amd64`, `kirc-linux-arm64`, `kirc-darwin-arm64`, `kirc-windows-amd64.exe`), the single-file JVM executable (`kirc-jvm`), and the fat JAR (`kirc.jar`, Java 25+) are on the **[GitHub Releases page](https://github.com/cmdjulian/kirc/releases)**. Every asset carries a `.sha256` checksum, signed build provenance (`gh attestation verify`) and a keyless [cosign](https://github.com/sigstore/cosign) signature bundle — verification commands are in the [CLI README](kirc-cli/README.md). To build from source: `./gradlew :kirc-cli:nativeCompile` (GraalVM 25) or `./gradlew :kirc-cli:fatJar`.

---

## Getting Started with the Modules

Requires **Java 25+**. Artifacts are published on [JitPack](https://jitpack.io/#cmdjulian/kirc) under `com.github.cmdjulian.kirc:<module>:<version>`.

| Module | Artifact (`com.github.cmdjulian.kirc:…`) | Entry Point & Style | Key Dependencies |
|---|---|---|---|
| **`kirc`** | `kirc` | `RegistryClient`, `ImageOperations`, `ImageArchive`, `DockerConfig` — blocking Kotlin & Java 25+ (virtual threads) | `kotlinx-serialization-json`, `commons-compress`, `aircompressor`, `slf4j-api` |
| **`kirc-kotlin`** | `kirc-kotlin` | `RegistryClient { … }` — idiomatic Kotlin DSL & named-argument extensions on top of `kirc` | `kirc` |
| **`kirc-coroutines`** | `kirc-coroutines` | `SuspendingRegistryClient` — `suspend` API, `Flow` pagination, suspending progress callbacks | `kirc-kotlin`, `kotlinx-coroutines-core` |
| **`kirc-reactor`** | `kirc-reactor` | `ReactiveRegistryClient` / `KircReactor` — lazy Project Reactor `Mono` / `Flux` wrappers | `kirc`, `reactor-core` |
| **`kirc-testing`** | `kirc-testing` | `RegistryContainer` (no auth / Basic / Bearer) & `ImageFixture` builders for integration tests | `kirc`, `testcontainers` |

### Adding the Dependency

Pick **one** client module — each facade (`kirc-kotlin`, `kirc-coroutines`, `kirc-reactor`) pulls in `kirc` transitively, so you never need to declare both.

**Gradle (Kotlin DSL):**

```kotlin
repositories {
    mavenCentral()
    maven("https://jitpack.io")
}

dependencies {
    // Pick one: kirc, kirc-kotlin, kirc-coroutines, or kirc-reactor
    implementation("com.github.cmdjulian.kirc:kirc-kotlin:<version>")

    // Optional Testcontainers helpers for JVM tests:
    testImplementation("com.github.cmdjulian.kirc:kirc-testing:<version>")
}
```

<details>
<summary>Gradle Version Catalog (<code>libs.versions.toml</code>) &amp; Maven</summary>

**`gradle/libs.versions.toml`:**

```toml
[versions]
kirc = "<version>"

[libraries]
kirc = { module = "com.github.cmdjulian.kirc:kirc", version.ref = "kirc" }
kirc-kotlin = { module = "com.github.cmdjulian.kirc:kirc-kotlin", version.ref = "kirc" }
kirc-coroutines = { module = "com.github.cmdjulian.kirc:kirc-coroutines", version.ref = "kirc" }
kirc-reactor = { module = "com.github.cmdjulian.kirc:kirc-reactor", version.ref = "kirc" }
kirc-testing = { module = "com.github.cmdjulian.kirc:kirc-testing", version.ref = "kirc" }
```

**Maven (`pom.xml`):**

```xml
<repositories>
    <repository>
        <id>jitpack.io</id>
        <url>https://jitpack.io</url>
    </repository>
</repositories>

<dependency>
    <groupId>com.github.cmdjulian.kirc</groupId>
    <artifactId>kirc-coroutines</artifactId> <!-- or kirc, kirc-kotlin, kirc-reactor -->
    <version>VERSION</version>
</dependency>
```

</details>

---

## Quick Start

`RegistryClient` is thread-safe — create one per application (or credential set) and close it on shutdown.

### `kirc` — Blocking Kotlin

```kotlin
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import java.nio.file.Path

RegistryClient.builder().dockerCredentials().build().use { client ->
    val ref = ImageReference.parse("alpine:3.21") // -> docker.io/library/alpine:3.21
    val image = client.images().resolve(ref, Platform.LINUX_ARM64)
    println("${image.digest} ${image.platform} ${image.config.parsed.config?.cmd}")

    client.tags(ref.repositoryRef).forEach(::println)
    client.images().pull(ref, Path.of("alpine-layout"))
    client.images().copy(ref, ImageReference.parse("registry.example.com/mirror/alpine:3.21"))
}
```

### `kirc-kotlin` — Kotlin DSL & Named Arguments

```kotlin
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.kotlin.pull
import de.cmdjulian.kirc.model.ImageReference
import java.nio.file.Path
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
    client.images().pull(alpine, Path.of("alpine"), platforms = PlatformFilter.all()) { event ->
        println(event)
    }
}
```

> Note: the trailing progress lambda runs concurrently on transfer virtual threads.

### `kirc` — Java (Virtual Threads)

Blocking calls are cheap on Java 25 virtual threads, and interrupting a thread aborts its HTTP exchange with `InterruptedException`. Options (`PullOption`, `PushOption`, `CopyOption`, `ExportOption`, `ArchiveOption`) are sealed types passed as varargs.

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
    var pulled = executor.submit(() -> client.images().pull(
        nginx, Path.of("nginx"), PlatformFilter.all(), TransferOption.parallelism(4)));
    System.out.println(digest.get() + " " + pulled.get().getTransferredBytes());
}
```

Cross-registry copy and compressed archive export in Java:

```java
RegistryClient mirror = RegistryClient.builder()
    .credentials("registry.example.com", Credentials.basic("user", "secret"))
    .maxParallelTransfers(8)
    .build();
ImageReference alpine = ImageReference.parse("alpine:3.21");

client.images().copy(alpine, ImageReference.parse("registry.example.com/mirror/alpine:3.21"),
    CopyOption.destinationClient(mirror), CopyOption.INCLUDE_REFERRERS, TransferOption.parallelism(8));

client.images().export(alpine, Path.of("alpine.tar.zst"),
    Compression.ZSTD, PlatformFilter.all(), ExportOption.progress(System.out::println));
```

### `kirc-coroutines` — Kotlin Coroutines

Each suspending call runs on a virtual thread owned by the facade (never blocking `Dispatchers.Default` or `Dispatchers.IO`). Cancelling the coroutine aborts all underlying HTTP exchanges, and progress callbacks run sequentially in the caller's coroutine context.

```kotlin
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.ImageReference
import java.nio.file.Path

SuspendingRegistryClient { credentials { dockerConfig() } }.use { client ->
    val image = client.images().resolve(ImageReference.parse("ghcr.io/cmdjulian/kirc:latest"))
    client.tagPages(image.reference.repositoryRef, 100).collect { page -> println(page.items) }
    client.images().pull(image.reference, Path.of("kirc"), parallelism = 4) { event -> updateUi(event) }
}
```

### `kirc-reactor` — Project Reactor

Lazy `Mono` and `Flux` wrappers running on virtual threads; disposing a subscription aborts the underlying transfer.

```kotlin
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.reactor.reactive

val client = RegistryClient.builder().dockerCredentials().build().reactive()
client.images().resolve(ImageReference.parse("nginx:1.27"))
    .map { it.digest }
    .subscribe(::println)
```

In Java: `ReactiveRegistryClient client = KircReactor.reactive(RegistryClient.create());`.

> For JVM integration tests, `kirc-testing` also provides `RegistryContainer` (Testcontainers `distribution` with no/Basic/Token auth) and `ImageFixture`.

---

## Core Concepts

### Authentication & Docker Config

Credentials are resolved per registry via one `CredentialProvider`. Each `credentials(...)` / `dockerCredentials()` call
on the builder replaces the one before, so combine several sources into one provider:

```kotlin
RegistryClient.builder()
    .credentials(
        CredentialProvider.chain(
            CredentialProvider.of(mapOf(Registry("registry.example.com") to Credentials.basic("user", "secret"))),
            myProvider,
            CredentialProvider.dockerConfig(),
        ),
    )
    .build()
```

With `kirc-kotlin`, `RegistryClient { credentials { registry(...); dockerConfig() } }` combines them the same way.

- Supports `Anonymous`, `Basic`, `IdentityToken` (OAuth refresh token), and `RegistryToken` (Bearer). `toString()` masks secrets.
- Automatically handles `/v2/` challenges (`Basic` / `Bearer` per RFC 7235), caches tokens per scope, refreshes expired tokens, and retries a `401` once.
- `dockerCredentials()` checks `DOCKER_AUTH_CONFIG`, `$DOCKER_CONFIG/config.json`, or `~/.docker/config.json` (`credHelpers`, `credsStore`, `auths`), executing `docker-credential-<name>` without a shell.
- `DockerConfig` can also generate or edit `config.json` files (e.g. for Kubernetes `dockerconfigjson` secrets):

```kotlin
val json = DockerConfig.of("registry.example.com", Credentials.basic("user", "secret")).toJson()
DockerConfig.load(path).toBuilder().auth("ghcr.io", "user", "token").build().write(path)
```

### TLS, Proxies & Plain HTTP

Configured per client via `JdkHttpTransport` (never via JVM-wide system properties):

```kotlin
val hosts = RegistryHosts.builder().insecure("registry.internal:5000").build()
val transport = JdkHttpTransport.builder()
    .trustedCertificates(listOf(myCaCertificate)) // or trustStore(...), keyStore(...) for mTLS
    .proxy(ProxySelector.of(InetSocketAddress("proxy", 3128)))
    .proxyCredentials("user", "secret".toCharArray())
    .connectTimeout(Duration.ofSeconds(10))
    .insecureRegistries(hosts)
    .build()
val client = RegistryClient.builder()
    .transport(transport)
    .registryHosts(hosts)
    .build()
// the client does not close a transport passed to it: close `transport` after the client
```

Like Docker, `localhost`, `127.0.0.0/8`, `::1`, and insecure registries try HTTPS without certificate verification first, then fall back to plain HTTP. `docker.io` routes to `registry-1.docker.io`.

### Image References

`ImageReference.parse` (and `ImageReference(String)`) follows Docker CLI normalization:
- `alpine` → `docker.io/library/alpine:latest`
- `index.docker.io/...` → `docker.io/...`
- `familiarString` returns the short Docker-style form (`alpine:latest`); `toString()` returns the full canonical reference.
- Helpers: `withTag`, `withDigest`, `withRegistry`, `repositoryRef`, `ImageReference.isValid`, `ImageReference.parseOrNull`.

### High-level Operations (`client.images()`)

| Method | Description |
|---|---|
| `resolve(ref[, platform \| matcher])` | Resolves the manifest, index, config, and platform (defaults to current machine; follows nested indexes, skips attestations) |
| `resolveAll(ref)` | Resolves every platform image of a manifest index |
| `exists(ref)`, `manifestDigest(ref)`, `config(ref[, platform])`, `deleteManifest(ref)` | Lightweight metadata checks and manifest deletion |
| `pull(ref, layoutDir \| ImageSink, PullOption...)` | Pulls to an OCI image layout directory or custom sink, verifying every blob digest while streaming |
| `push(ref, layoutDir \| archive \| ImageSource, PushOption...)` | Pushes from an OCI layout, archive (`push(archive)` uses its saved tag), or custom source |
| `copy(src, dst, CopyOption...)` | Streams registry-to-registry with cross-repo blob mounting (`destinationClient`, `INCLUDE_REFERRERS`, `NO_MOUNT`) |
| `export(ref(s), OutputStream \| Path, ExportOption...)` | Exports one or more deduplicated images to an archive (`DOCKER_25`, `OCI`, `LEGACY`) |

Every transfer verifies digests (`DigestMismatchException` on mismatch), cleans up partial downloads, and aborts all parallel transfers on failure or cancellation. Upload sessions of a failed push are cancelled; those of a cancelled (interrupted) push are left to the registry's upload expiry.

For 1:1 OCI Distribution API calls (`ping`, `catalog`, `tags`, `headManifest`, `manifest`, `putManifest`, `deleteManifest`, `blob`, `blobRange`, `mountBlob`, `pushBlob`, `referrers`), call methods directly on `RegistryClient`.

### Blob Cache (`BlobCache`)

kirc keeps no state, but a client can read every blob (layers and configs, never manifests) through a cache the application provides:

```kotlin
val client = RegistryClient.builder().blobCache(myCache).build() // Kotlin DSL: RegistryClient { blobCache = myCache }
```

`BlobCache.open(repository, descriptor)` returns the cached content or `null`; `writer(repository, descriptor)` returns a `BlobCache.Writer` that receives a download as it streams in (or `null` to store nothing, e.g. for a read-only cache). Every read of the client goes through it: `blob`, `blobRange`, the configs read while resolving a platform, and the blobs of `pull`, `export`, `copy` (referrers included) and Docker daemon loads. kirc still verifies: a cached blob is checked against its digest like a download (a mismatch fails the read and calls `invalidate`; a config read while resolving a platform is downloaded again instead), and a writer is committed only after the whole blob matched its digest, aborted otherwise, always on the reading thread. Nothing the cache throws fails a read; a closed client and an interrupted thread stop cached reads like downloads.

A hit skips the registry, including its checks that the blob exists in that repository and that the credentials may read it. A cache shared by several users or tenants should therefore key its entries by the repository it is given (or at least the registry). `ProgressEvent.isCached` marks blobs served by the cache. The `kirc` CLI's disk cache (`kirc system cache ls`) is such an implementation: a single user's, keyed by digest alone.

### Image Archives (`ImageArchive`)

```kotlin
ImageArchive.open(Path.of("app.tar.gz")).use { archive -> // auto-sniffs tar, tar.gz, tar.zst
    println("${archive.format} ${archive.compression} ${archive.repoTags()}")
    val metadata = archive.metadata(Platform.LINUX_AMD64) // offline inspection
    client.images().push(ImageReference.parse("registry.example.com/app:1"), archive.image().source())
}

client.images().export(listOf(app, sidecar), Path.of("bundle.tar.zst"), Compression.ZSTD, PlatformFilter.all())
```

- Reads `docker save` archives (Docker 25+ OCI-in-save and legacy), plain OCI tar archives, gzip/zstd compressed archives, and partial multi-platform containerd archives without extracting to disk.
- Compresses uncompressed layers on the fly during push (gzip on all cores, or zstd) with deterministic digests: the same input always gives the same blob. Digests match `docker push` for blobs that are already compressed and passed through.
- Exports `DOCKER_25` (default, compatible with `docker load`), `OCI`, or `LEGACY` archives.

---

## GraalVM, Resource Usage & Error Handling

### GraalVM Native Image
The kirc library modules require **no reachability metadata** (explicit `kotlinx-serialization` serializers, no reflection, no proxies). A single `native-image.properties` ships `--initialize-at-build-time=kotlin.DeprecationLevel`. Enforced in CI via `nativeTest`, `reflectionGuard` (`native-image-agent`), and `:kirc-cli:nativeSmokeTest`. Only the CLI ships metadata, for the `Companion` serializer lookups of the MCP Kotlin SDK behind `kirc mcp`; the build generates it from the SDK jars (`mcpSerializerMetadata`), so an SDK update cannot miss a class.

### Resource Usage
- Blobs stream through a 64 KiB buffer per transfer (`Http` → digest check → destination); manifests and configs are capped at 4 MiB.
- Bounded zstd decoder window (`ArchiveOption.maxZstdWindow`, default 128 MiB; frames announcing a window above
  8 MiB, as `zstd --long` writes them, are not supported) and at most 2 concurrent zstd encoders on push.
- Transfers run on virtual threads; the HTTP transport uses a small on-demand `HttpClient` pool.
- Verified by `resourceTest` / `nativeResourceTest` (2.75 GiB image in a 48 MiB heap with zero leaked files, descriptors, or threads).

### Error Handling & Retries
All exceptions extend sealed `KircException` (unchecked), except `InterruptedException` (never wrapped), `IllegalArgumentException` / `IllegalStateException`, and `IOException` for local file, archive and request-body I/O where an operation declares it (`@Throws(IOException::class)` on `pull`, `push`, `export`, `copy`; checked for Java callers):

- **Registry errors (`RegistryException`):** `NotFoundException`, `UnauthorizedException`, `DeniedException`, `RateLimitedException` (`retryAfter`), `UnexpectedStatusException`
- **Transport:** `NetworkException`, `RequestTimeoutException` (idempotent requests retry network errors, 502, 503, 504, and 429 honoring `Retry-After`; other 5xx are not retried)
- **Integrity & parsing:** `DigestMismatchException`, `CorruptArchiveException`, `InvalidManifestException`, `PlatformNotFoundException`, `InvalidReferenceException`, `CredentialsException`

### Logging
Uses [kotlin-logging](https://github.com/oshai/kotlin-logging) over SLF4J 2 (`de.cmdjulian.kirc.http` at `DEBUG` for HTTP exchanges; `de.cmdjulian.kirc.docker` at `WARN` for credential helper issues). Set `-Dkotlin-logging-to-jul=true` to route straight to `java.util.logging` without an SLF4J provider.

---

## Building from Source

Requires **JDK 25** and **Docker** (plus **GraalVM 25** for native tasks):

```shell
./gradlew build                               # unit, integration (docker compose), and Docker parity tests
./gradlew nativeTest                          # run tests as GraalVM native images (GRAALVM_HOME = GraalVM 25)
./gradlew resourceTest                        # bounded-memory tests (-Pkirc.resource.divisor=4 for lower RAM)
./gradlew reflectionGuard                     # verify zero reflection metadata needed
./gradlew :kirc-cli:nativeSmokeTest # end-to-end CLI smoke test against local registries
./gradlew ktlintCheck                         # code style check (ktlintFormat to auto-fix)
```

Pass `-Pkirc.integration=false` to skip Docker integration tests, or `-Pkirc.dockerParity=false` to skip Docker parity tests. See [integration/README.md](integration/README.md) and [docs/test-plan.md](docs/test-plan.md) for details.

## License

[MIT](LICENSE)
