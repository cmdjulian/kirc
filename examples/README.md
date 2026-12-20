# kirc single-file examples (Kotlin & Java 25)

Minimal, self-contained single-file examples showing how to use **`kirc`** in **Kotlin** (`.main.kts`) and **Java 25** (compact source files with **JBang**). No Gradle or Maven project files needed — each script declares its own `de.cmdjulian.kirc` dependency inline.

## Running

### Kotlin (`.main.kts` + `@file:DependsOn`)

Requires the `kotlinr` CLI (Kotlin 2.5+, e.g. `brew install kotlin`) and Java 25+:

```shell
kotlinr examples/kotlin/inspect.main.kts alpine:3.21
# or directly:
./examples/kotlin/inspect.main.kts alpine:3.21
```

> **Note:** On the very first run, `kotlinr` downloads `de.cmdjulian.kirc` and its transitive dependencies via Eclipse Aether, which prints resolver log lines once. Subsequent runs use the local cache and are silent. To suppress them on a cold cache, pass `-J-Dorg.slf4j.simpleLogger.defaultLogLevel=warn` to `kotlinr`.

### Java 25 (compact source files + JBang `//DEPS`)

Requires [JBang](https://www.jbang.dev/) (e.g. `brew install jbang`) — JBang automatically downloads Java 25 and resolves Maven dependencies:

```shell
jbang examples/java/inspect.java alpine:3.21
# or directly:
./examples/java/inspect.java alpine:3.21
```

## CLI use cases

| CLI command / feature | Kotlin (`.main.kts`) | Java 25 (`.java`) |
|---|---|---|
| `kirc inspect` (manifest, config, labels, layers) | [`inspect.main.kts`](kotlin/inspect.main.kts) | [`inspect.java`](java/inspect.java) |
| `kirc ls` (catalog & tags) | [`ls.main.kts`](kotlin/ls.main.kts) | [`ls.java`](java/ls.java) |
| `kirc copy` (registry, OCI layout, archive, `docker-daemon:`) | [`copy.main.kts`](kotlin/copy.main.kts) | [`copy.java`](java/copy.java) |
| `kirc sync` (mirror tags with regex) | [`sync.main.kts`](kotlin/sync.main.kts) | [`sync.java`](java/sync.java) |
| `kirc tag` (retag without pulling blobs) | [`tag.main.kts`](kotlin/tag.main.kts) | [`tag.java`](java/tag.java) |
| `kirc delete` (OCI 1.1 tag, digest, `docker-daemon:`) | [`delete.main.kts`](kotlin/delete.main.kts) | [`delete.java`](java/delete.java) |
| `kirc mutate` (labels, env, config blob) | [`mutate.main.kts`](kotlin/mutate.main.kts) | [`mutate.java`](java/mutate.java) |
| `kirc index create` (multi-platform OCI index) | [`index-create.main.kts`](kotlin/index-create.main.kts) | [`index_create.java`](java/index_create.java) |
| `kirc artifact` (push & list OCI 1.1 referrers) | [`artifact.main.kts`](kotlin/artifact.main.kts) | [`artifact.java`](java/artifact.java) |
| `docker save` / OCI / gzip / zstd archives | [`archive.main.kts`](kotlin/archive.main.kts) | [`archive.java`](java/archive.java) |
| `kirc analyze file` (stream a file from layers) | [`analyze.main.kts`](kotlin/analyze.main.kts) | [`analyze.java`](java/analyze.java) |
| `kirc diff` (compare sizes and layers) | [`diff.main.kts`](kotlin/diff.main.kts) | [`diff.java`](java/diff.java) |
| `kirc login` / registry checks (`ping`, `verifyCredentials`) | [`auth.main.kts`](kotlin/auth.main.kts) | [`auth.java`](java/auth.java) |
| `kirc-coroutines` (`SuspendingRegistryClient`, `Flow`) | [`coroutines.main.kts`](kotlin/coroutines.main.kts) | — |
| `kirc-reactor` (`ReactiveRegistryClient`, `Mono` / `Flux`) | [`reactor.main.kts`](kotlin/reactor.main.kts) | [`reactor.java`](java/reactor.java) |

## CLI-only features

These live in `kirc-cli` rather than the published library modules:

- **`kirc scan`** (OSV / NVD vulnerability scanning)
- **`kirc verify`** (Sigstore / cosign signature verification)
- **`kirc dive`** interactive TUI (layer tar streaming is shown in `analyze.*`)
- **`kirc mcp`**, **`kirc skill`**, **`kirc update`**, **`kirc completion`**, **`kirc system config`** / **`cache`**

For full API documentation, see the [Library guide](https://cmdjulian.github.io/kirc/library/modules/).
