<!-- site:skip -->
[![](https://jitpack.io/v/cmdjulian/kirc.svg)](https://jitpack.io/#cmdjulian/kirc)
[![Maven Central](https://img.shields.io/maven-central/v/de.cmdjulian.kirc/kirc)](https://central.sonatype.com/artifact/de.cmdjulian.kirc/kirc)
[![Build](https://github.com/cmdjulian/kirc/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/cmdjulian/kirc/actions/workflows/build.yml)
[![Quality Gate Status](https://sonarcloud.io/api/project_badges/measure?project=cmdjulian_kirc&metric=alert_status)](https://sonarcloud.io/summary/new_code?id=cmdjulian_kirc)
[![Coverage](https://sonarcloud.io/api/project_badges/measure?project=cmdjulian_kirc&metric=coverage)](https://sonarcloud.io/component_measures?id=cmdjulian_kirc&metric=coverage)
[![Docs](https://img.shields.io/badge/docs-cmdjulian.github.io%2Fkirc-blue)](https://cmdjulian.github.io/kirc/)
<!-- /site:skip -->

# kirc – (k)container image registry client

<img align="left" src="./docs/assets/logo.png" alt="kirc" width="170" />

**kirc** is a **fast, standalone container image CLI** (built for both humans and AI agents) and an **OCI / Docker registry client library** for the JVM (Kotlin & Java 25+ via blocking, DSL, coroutines, or Project Reactor). It speaks the [OCI Distribution Spec 1.1](https://github.com/opencontainers/distribution-spec), supports both OCI and Docker schema 2 images, and matches Docker CLI behavior for reference normalization, authentication (`config.json` and credential helpers), transfers, and `docker save` / `docker load` archives.

<br clear="left" />

<!-- site:skip -->
**[Documentation: cmdjulian.github.io/kirc](https://cmdjulian.github.io/kirc/)**
<!-- /site:skip -->

[CLI](kirc-cli/README.md) · [Library guide](#library-guide) · [Examples](examples/README.md) · [Migration v1 → v2](docs/migration-v1-to-v2.md) · [Changelog](CHANGELOG.md)

```shell
curl -fsSL https://raw.githubusercontent.com/cmdjulian/kirc/main/scripts/install.sh | sh
kirc dive postgres:17
```

![kirc dive: interactive layer explorer](docs/images/kirc-dive.gif)

- **One binary for the whole image toolbox:** `kirc` replaces `skopeo`, `crane`, `dive`, most of `oras`, and the inspection parts of `cosign`, `syft`, `grype` and `container-diff` — inspect, copy, sync, tag, mutate, diff, analyze, scan, and verify images in a ~48 MB native executable (no JVM, no daemon).
- **One core, four ways to call it:** blocking Kotlin/Java (virtual threads), Kotlin DSL (`kirc-kotlin`), Kotlin coroutines (`kirc-coroutines`), and Project Reactor (`kirc-reactor`).
- **Built for humans & AI agents:** interactive TUI (`kirc dive`) and rich tables for humans; global `--json` receipts and structured errors, `--dry-run`, `--no-input`, `--quiet`, and an agent skill (`kirc skill install`) for LLMs and CI pipelines.
- **Bounded memory:** blobs stream through fixed 64 KiB buffers and are never buffered in memory — proven with multi-GiB images on a 48 MiB heap.
- **GraalVM native-image ready:** the library modules need zero reflection or reachability metadata.
- **Small footprint:** JDK `HttpClient`, `kotlinx-serialization`, `commons-compress`, `aircompressor` (pure Java zstd), `ayza` (TLS & PEM), and `kotlin-logging` over SLF4J.

> Coming from kirc 1.x? See the [migration guide](docs/migration-v1-to-v2.md). For architecture details, see [docs/v2-plan.md](docs/v2-plan.md).

## Everything supported at a glance

What kirc covers, from specs and transports to APIs and CLI commands:

| Area | Supported |
|---|---|
| **Specs & images** | OCI Distribution 1.1, OCI Image 1.0 (multi-platform indexes, referrers, SBOMs, BuildKit attestations), Docker Schema 2 |
| **Transports** | Registries (`docker://`), OCI layouts (`oci:`), directories (`dir:`), archives (`docker-archive:`, `oci-archive:` in `.tar`, `.tar.gz`, `.tar.zst`), Docker daemon (`docker-daemon:`), pipes (`-`) |
| **Auth & network** | `~/.docker/config.json`, `$DOCKER_CONFIG`, `DOCKER_AUTH_CONFIG`, `docker-credential-*` helpers, Anonymous / Basic / Bearer / OAuth `IdentityToken`, mTLS, custom CA, proxies, insecure/HTTP registries |
| **JVM / Kotlin APIs** | Blocking Kotlin & Java 25+ (`kirc`), Kotlin DSL (`kirc-kotlin`), Kotlin coroutines (`kirc-coroutines`), Project Reactor (`kirc-reactor`), Testcontainers (`kirc-testing`) |
| **CLI: explore** | Interactive `dive` TUI (`--json`), `inspect`, `ls`, `diff`, `analyze packages`/`files`/`file` |
| **CLI: supply chain** | `artifact push`/`pull`/`list`/`show`/`cat`/`rm`/`cache`/`sbom`/`provenance`, `scan` (OSV, NVD), `verify` (cosign) |
| **CLI: move & change** | `copy`, `sync`, `tag`, `mutate`, `index create`, `delete` |
| **CLI: setup & agents** | `login`/`logout`, `system config`/`cache`, `update`, `skill install`, `mcp` (MCP server); `--json`, `--dry-run`, `--no-input` |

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

How kirc maps to the tools you may already use:

| Instead of | `kirc` gives you |
|---|---|
| **`skopeo`** | `copy` across `docker://`, `oci:`, `dir:`, `oci-archive:`, `docker-archive:`, and `docker-daemon:`; `sync` (registry to registry or OCI layouts), `inspect` (registry images and archives), `delete` (registry and Docker daemon), and `login`/`logout`; with Skopeo-compatible `--json` |
| **`crane`** | `ls` (catalog & tags), `tag`, `mutate` (labels, env, annotations), and `index create` for multi-platform indexes |
| **`dive`** | `kirc dive`: layer-by-layer file tree diff, image efficiency and wasted space, interactive or `--json`, straight from a registry, archive, OCI layout, or the Docker daemon |
| **`oras`** | OCI 1.1 artifacts and referrers (`kirc artifact push`/`pull`/`list`/`show`/`cat`/`rm`), shown in `kirc inspect` with SBOM/provenance summaries |
| **`container-diff`** | `kirc diff` (size, metadata, history, layers, packages and file changes of two images, or the unified diff of one file; a report or `--json`) and `kirc analyze` (the packages and files of one image) |
| **`cosign`, `syft`, `grype`** | `kirc verify` (cosign signatures and attestations, keyless with Fulcio/Rekor or with a key), `kirc artifact sbom` (attached SBOMs), `kirc analyze` (packages detected from apk, dpkg, rpm, Java archives and runtimes, npm, Python and Go), `kirc scan` (known vulnerabilities via OSV, and NVD for Java runtimes) and `kirc artifact provenance` (SLSA) |
| **`docker` CLI** | `docker save`/`load` compatible archives (`.tar`, `.tar.gz`, `.tar.zst`) and direct `docker-daemon:` streaming, without a daemon for registry work |

Under the hood:

- **Credentials:** your Docker config and credential helpers, like `docker`.
- **Fast repeats:** layers read from registries are cached on disk (10 GiB by default), so analyzing, diffing or diving into the same image again downloads only its manifests.
- **Bounded memory:** parallel transfers stream through fixed buffers with on-the-fly digest checks.

Details such as cache location, size and config keys: [Configuration & behavior](kirc-cli/README.md#configuration--behavior). The cache is the CLI's disk store behind the library's [`BlobCache`](https://cmdjulian.github.io/kirc/library/blob-cache/) extension point, which any application can implement.

### Built for AI agents & CI automation

`kirc` is designed to be safe and predictable for LLM agents and scripts:

- **Scriptable output:** `--json` receipts and error objects, `--dry-run` previews (`copy`, `sync`, `tag`, `mutate`, `index create`, `delete`, `artifact push`, `artifact rm`, `skill install`, `skill uninstall`), `--no-input` and `-q`. Details and exit codes: [Output, progress & exit codes](kirc-cli/README.md#output-progress--exit-codes).
- **Agent skill:** `kirc skill install` installs the [kirc skill](.agents/skills/kirc/SKILL.md) of this kirc version for the coding agents it detects: Claude Code, Codex, Cursor, Gemini CLI, GitHub Copilot, OpenCode and `.agents/skills`.
  - Scope and mode: for your user or one project, as one shared copy with symlinks or as copies.
  - Non-interactive: `kirc skill install --all-detected --yes` (or `--agent claude --scope project --mode copy`); `kirc skill uninstall` removes it again.
- **MCP server:** `kirc mcp` serves the same operations as tools over the Model Context Protocol, see below.

### Use with AI agents (MCP)

`kirc mcp` is an [MCP](https://modelcontextprotocol.io) server over stdio that gives AI agents one tool per kirc operation.

#### Setup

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

- **`--read-only`** exposes only the read-only tools. `kirc mcp --help` lists every tool with what it does.
- **Credentials** come from the Docker config and credential helpers, as for every other command (`kirc login` first). There are no login tools, and tools never take passwords.
- **stdout carries only the protocol**. Logs go to stderr. Archives cannot be read from stdin or written to stdout (`-`) while serving.

#### Tools

24 tools: 16 read-only and 8 that write (left out by `--read-only`).

| Read-only | Write |
|---|---|
| `inspect`, `list`, `dive`, `diff`, `analyze_packages`, `analyze_files`, `analyze_file`, `artifact_list`, `artifact_show`, `artifact_cat`, `artifact_cache`, `artifact_sbom`, `artifact_provenance`, `scan`, `verify`, `version` | `copy`, `sync`, `tag`, `delete`, `mutate`, `index_create`, `artifact_push`, `artifact_rm` |

Each tool takes a JSON Schema-described input, returns a compact structured result plus a one-line text summary, and is annotated as read-only or destructive.

#### Behavior

- **Minimal downloads:** `inspect` reads manifests and configs only, `analyze` with a `file` stops at the layer that holds the file, and only `dive` (and `diff` with files) reads every layer. Questions like "which users exist", "which Java version", "is it signed" or "is it affected by CVE-X" take one or two calls.
- **Dry runs:** write tools accept `dryRun`.
- **Errors:** failures come back as error results with the structured error (`error`, `message`, `hint`). Unknown arguments are an error.
- **Progress & cancellation:** every tool reports progress when the client sends a progress token, and a cancelled call stops the transfer.
- **Text content:** the summary followed by the structured result as compact JSON. A `limit` of 0 means all.
- **64 KiB cap:** no result is larger than 64 KiB of JSON. A bigger one keeps the first entries of its largest lists (and the beginning of a long text) and says what it cut in `resultTruncated` and `hint`.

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

## Getting started with the modules

The library requires **Java 25+** and is published to **Maven Central** as `de.cmdjulian.kirc:<module>:2.3.0`; no extra repository is needed.

| Module | Artifact (`de.cmdjulian.kirc:…`) | Entry point & style | Notable dependencies |
|---|---|---|---|
| **`kirc`** | `kirc` | `RegistryClient`, `ImageOperations`, `ImageArchive`, `DockerConfig` — blocking Kotlin & Java 25+ (virtual threads) | `kotlinx-serialization-json`, `commons-compress`, `aircompressor`, `ayza` / `ayza-for-pem` (TLS & PEM), `kotlin-logging`, `slf4j-api` |
| **`kirc-kotlin`** | `kirc-kotlin` | `RegistryClient { … }` — idiomatic Kotlin DSL & named-argument extensions on top of `kirc` | `kirc` |
| **`kirc-coroutines`** | `kirc-coroutines` | `SuspendingRegistryClient` — `suspend` API, `Flow` pagination, suspending progress callbacks | `kirc-kotlin`, `kotlinx-coroutines-core` |
| **`kirc-reactor`** | `kirc-reactor` | `ReactiveRegistryClient` / `KircReactor` — lazy Project Reactor `Mono` / `Flux` wrappers | `kirc`, `reactor-core` |
| **`kirc-testing`** | `kirc-testing` | `RegistryContainer` (no auth / Basic / Bearer) & `ImageFixture` builders for integration tests | `kirc`, `testcontainers` |

### Adding the dependency

Pick **one** client module — each facade (`kirc-kotlin`, `kirc-coroutines`, `kirc-reactor`) pulls in `kirc` transitively, so you never need to declare both.

**Gradle (Kotlin DSL):**

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    // Pick one: kirc, kirc-kotlin, kirc-coroutines, or kirc-reactor
    implementation("de.cmdjulian.kirc:kirc-kotlin:2.3.0")

    // Optional Testcontainers helpers for JVM tests:
    testImplementation("de.cmdjulian.kirc:kirc-testing:2.3.0")
}
```

<details>
<summary>Gradle Version Catalog (<code>libs.versions.toml</code>) &amp; Maven</summary>

**`gradle/libs.versions.toml`:**

```toml
[versions]
kirc = "2.3.0"

[libraries]
kirc = { module = "de.cmdjulian.kirc:kirc", version.ref = "kirc" }
kirc-kotlin = { module = "de.cmdjulian.kirc:kirc-kotlin", version.ref = "kirc" }
kirc-coroutines = { module = "de.cmdjulian.kirc:kirc-coroutines", version.ref = "kirc" }
kirc-reactor = { module = "de.cmdjulian.kirc:kirc-reactor", version.ref = "kirc" }
kirc-testing = { module = "de.cmdjulian.kirc:kirc-testing", version.ref = "kirc" }
```

**Maven (`pom.xml`):**

```xml
<dependencies>
    <dependency>
        <groupId>de.cmdjulian.kirc</groupId>
        <artifactId>kirc-coroutines</artifactId> <!-- or kirc, kirc-kotlin, kirc-reactor -->
        <version>2.3.0</version>
    </dependency>
</dependencies>
```

</details>

<details>
<summary>Alternative: JitPack</summary>

Every release tag is also built by [JitPack](https://jitpack.io/#cmdjulian/kirc) under the group `com.github.cmdjulian.kirc` and the tag as version (`v2.3.0`):

```kotlin
repositories {
    mavenCentral()
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.cmdjulian.kirc:kirc-kotlin:v2.3.0")
}
```

</details>

---

## Quick start

These examples resolve, pull, copy and export images with each module. Add the module first (see [Modules](docs/library/modules.md)); `RegistryClient` is thread-safe, so create one per application (or credential set) and close it on shutdown. For standalone **Kotlin** and **Java** Gradle projects covering all CLI use cases (`inspect`, `ls`, `copy`, `sync`, `tag`, `delete`, `mutate`, `index create`, `artifact`, archives, `analyze`/`diff`, auth, coroutines, and Reactor), see **[examples/](examples/README.md)**.

### `kirc` — blocking Kotlin

```kotlin
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.model.Platform
import java.nio.file.Path

fun main() {
    RegistryClient.builder().dockerCredentials().build().use { client ->
        val ref = ImageReference.parse("alpine:3.21") // -> docker.io/library/alpine:3.21
        val image = client.images().resolve(ref, Platform.LINUX_ARM64)
        println("${image.digest} ${image.platform} ${image.config.parsed.config?.cmd}")

        client.tags(ref.repositoryRef).forEach(::println)
        client.images().pull(ref, Path.of("alpine-layout"))
        client.images().copy(ref, ImageReference.parse("registry.example.com/mirror/alpine:3.21"))
    }
}
```

### `kirc-kotlin` — Kotlin DSL & named arguments

```kotlin
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.image.PlatformFilter
import de.cmdjulian.kirc.kotlin.invoke
import de.cmdjulian.kirc.kotlin.pull
import de.cmdjulian.kirc.model.ImageReference
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

fun main() {
    val token = System.getenv("GHCR_TOKEN")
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
}
```

> Note: the trailing progress lambda runs concurrently on transfer virtual threads.

### `kirc` — Java (virtual threads)

Blocking calls are cheap on Java 25 virtual threads, and interrupting a thread aborts its HTTP exchange with `InterruptedException`. Options (`PullOption`, `PushOption`, `CopyOption`, `ExportOption`, `ArchiveOption`) are sealed types passed as varargs.

```java
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.PlatformFilter;
import de.cmdjulian.kirc.image.TransferOption;
import de.cmdjulian.kirc.model.ImageReference;
import java.nio.file.Path;
import java.util.concurrent.Executors;

public class QuickStart {
    public static void main(String[] args) throws Exception {
        ImageReference nginx = ImageReference.parse("nginx:1.27");
        try (RegistryClient client = RegistryClient.builder().dockerCredentials().build();
             var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var digest = executor.submit(() -> client.images().manifestDigest(nginx));
            var pulled = executor.submit(() -> client.images().pull(
                nginx, Path.of("nginx"), PlatformFilter.all(), TransferOption.parallelism(4)));
            System.out.println(digest.get() + " " + pulled.get().getTransferredBytes());
        }
    }
}
```

Cross-registry copy and compressed archive export in Java:

```java
import de.cmdjulian.kirc.auth.Credentials;
import de.cmdjulian.kirc.client.RegistryClient;
import de.cmdjulian.kirc.image.Compression;
import de.cmdjulian.kirc.image.CopyOption;
import de.cmdjulian.kirc.image.ExportOption;
import de.cmdjulian.kirc.image.PlatformFilter;
import de.cmdjulian.kirc.image.TransferOption;
import de.cmdjulian.kirc.model.ImageReference;
import java.nio.file.Path;

public class MirrorAndExport {
    public static void main(String[] args) throws Exception {
        try (RegistryClient client = RegistryClient.builder().dockerCredentials().build();
             RegistryClient mirror = RegistryClient.builder()
                 .credentials("registry.example.com", Credentials.basic("user", "secret"))
                 .build()) {
            ImageReference alpine = ImageReference.parse("alpine:3.21");

            client.images().copy(alpine, ImageReference.parse("registry.example.com/mirror/alpine:3.21"),
                CopyOption.destinationClient(mirror), CopyOption.INCLUDE_REFERRERS, TransferOption.parallelism(4));

            client.images().export(alpine, Path.of("alpine.tar.zst"),
                Compression.ZSTD, PlatformFilter.all(), ExportOption.progress(System.out::println));
        }
    }
}
```

### `kirc-coroutines` — Kotlin coroutines

Each suspending call runs on a virtual thread owned by the facade (never blocking `Dispatchers.Default` or `Dispatchers.IO`). Cancelling the coroutine aborts all underlying HTTP exchanges, and progress callbacks run sequentially in the caller's coroutine context.

```kotlin
import de.cmdjulian.kirc.coroutines.SuspendingRegistryClient
import de.cmdjulian.kirc.model.ImageReference
import java.nio.file.Path
import kotlinx.coroutines.runBlocking

fun main(): Unit = runBlocking {
    SuspendingRegistryClient { credentials { dockerConfig() } }.use { client ->
        val image = client.images().resolve(ImageReference.parse("ghcr.io/cmdjulian/kirc:latest"))
        client.tagPages(image.reference.repositoryRef, 100).collect { page -> println(page.items) }
        client.images().pull(image.reference, Path.of("kirc"), parallelism = 4) { event -> println(event) }
    }
}
```

### `kirc-reactor` — Project Reactor

Lazy `Mono` and `Flux` wrappers running on virtual threads; disposing a subscription aborts the underlying transfer.

```kotlin
import de.cmdjulian.kirc.client.RegistryClient
import de.cmdjulian.kirc.model.ImageReference
import de.cmdjulian.kirc.reactor.reactive

fun main() {
    RegistryClient.builder().dockerCredentials().build().reactive().use { client ->
        client.images().resolve(ImageReference.parse("nginx:1.27"))
            .map { it.digest }
            .doOnNext(::println)
            .block()
    }
}
```

In Java: `ReactiveRegistryClient client = KircReactor.reactive(RegistryClient.create());`.

> For JVM integration tests, `kirc-testing` also provides `RegistryContainer` (Testcontainers `distribution` with no/Basic/Token auth) and `ImageFixture`.

---

## Library guide

The full library documentation lives on the [documentation site](https://cmdjulian.github.io/kirc/). It covers every module and API in depth, with Kotlin and Java examples. Start with the topic you need:

| Topic | What it covers |
|---|---|
| [Modules & dependencies](https://cmdjulian.github.io/kirc/library/modules/) | Choosing a module, Gradle and Maven coordinates |
| [Client & transport](https://cmdjulian.github.io/kirc/library/client/) | `RegistryClient` builder, TLS, mTLS, proxies, plain HTTP, timeouts, parallelism |
| [Authentication & Docker config](https://cmdjulian.github.io/kirc/library/authentication/) | Credential types and chains, `/v2/` challenges, `DockerConfig` and credential helpers |
| [References, platforms & digests](https://cmdjulian.github.io/kirc/library/references/) | `ImageReference` normalization, `Platform`, `PlatformFilter`, `Digest` |
| [Image operations](https://cmdjulian.github.io/kirc/library/image-operations/) | `client.images()`: resolve, pull, push, copy, export |
| [Low-level OCI registry API](https://cmdjulian.github.io/kirc/library/registry-api/) | 1:1 OCI Distribution calls: `ping`, `catalog`, `tags`, manifests, blobs, `referrers` |
| [Progress & cancellation](https://cmdjulian.github.io/kirc/library/progress/) | `ProgressEvent`, listeners, interrupting and cancelling transfers |
| [Blob cache](https://cmdjulian.github.io/kirc/library/blob-cache/) | The `BlobCache` extension point for layers and configs |
| [Image archives](https://cmdjulian.github.io/kirc/library/archives/) | `docker save` / OCI archives, gzip and zstd, multi-image archives |
| [Kotlin DSL, coroutines & Reactor](https://cmdjulian.github.io/kirc/library/facades/) | `kirc-kotlin`, `kirc-coroutines`, `kirc-reactor` |
| [Testing](https://cmdjulian.github.io/kirc/library/testing/) | `kirc-testing`: `RegistryContainer` and `ImageFixture` |
| [GraalVM, resources & errors](https://cmdjulian.github.io/kirc/library/runtime/) | Native image, bounded memory, `KircException` hierarchy, retries, logging |

---

## Building from source

Build and test the library and CLI locally. Requires **JDK 25** and **Docker** (plus **GraalVM 25** for native tasks):

```shell
./gradlew build                               # unit, integration (docker compose), and Docker parity tests
./gradlew nativeTest                          # run tests as GraalVM native images (GRAALVM_HOME = GraalVM 25)
./gradlew resourceTest                        # bounded-memory tests (-Pkirc.resource.divisor=4 for lower RAM)
./gradlew reflectionGuard                     # verify zero reflection metadata needed
./gradlew :kirc-cli:nativeSmokeTest           # end-to-end CLI smoke test against local registries
./gradlew ktlintCheck                         # code style check (ktlintFormat to auto-fix)
```

Pass `-Pkirc.integration=false` to skip Docker integration tests, or `-Pkirc.dockerParity=false` to skip Docker parity tests. See [Integration registries](integration/README.md) and [docs/test-plan.md](docs/test-plan.md) for details.

### Documentation site

The [documentation site](https://cmdjulian.github.io/kirc/) is built with [Zensical](https://zensical.org) from the Markdown files in this repository. To preview it locally (needs Python 3.10+):

```shell
pip install zensical==0.1.7
python3 scripts/build-site.py && zensical serve
```

- `scripts/build-site.py` stages the pages from `README.md`, `kirc-cli/README.md`, `docs/library/*.md`, `CHANGELOG.md`, `docs/migration-v1-to-v2.md`, `integration/README.md` and `benchmarks/README.md` into `build/zensical-src`.
- Edit those sources, never `build/`. `zensical serve` watches only the staged copies, so rerun `python3 scripts/build-site.py` after editing a source.
- [`.github/workflows/docs.yml`](.github/workflows/docs.yml) builds the site on pull requests (strict, no deploy). The site documents the latest release: `release.yml` publishes it to GitHub Pages after each release, so changes merged to `main` go live with the next release. To republish a release (for example after a docs fix on its tag), run the Docs workflow manually with that tag.

## License

[MIT](LICENSE)
