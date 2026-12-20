# kirc library examples (Kotlin & Java)

Standalone Gradle projects showing how to implement the **`kirc` CLI** use cases in **Kotlin** (`examples/kotlin`) and **Java 25+** (`examples/java`) using the published `de.cmdjulian.kirc` library modules (`2.3.0`).

Both projects are self-contained and pull dependencies straight from Maven Central — copy either directory to get started quickly.

## Running an example

Requires **Java 25+** and Gradle (you can use the repository's `./gradlew` or a local `gradle` installation):

```shell
# Kotlin
cd examples/kotlin
gradle run -Pexample=InspectExample --args="alpine:3.21 linux/amd64"

# Java
cd examples/java
gradle run -Pexample=InspectExample --args="alpine:3.21 linux/amd64"
```

Replace `InspectExample` with any example class name from the table below.

## CLI use cases mapped to examples

| CLI command / feature | Kotlin example | Java example |
|---|---|---|
| `kirc inspect` (manifest, config, labels, env, layers, referrers) | [`InspectExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/InspectExample.kt) | [`InspectExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/InspectExample.java) |
| `kirc ls` (catalog & paginated tags) | [`ListExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/ListExample.kt) | [`ListExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/ListExample.java) |
| `kirc copy` (registry ↔ registry + referrers, OCI layout, archives, `docker-daemon:`) | [`CopyExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/CopyExample.kt) | [`CopyExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/CopyExample.java) |
| `kirc sync` (mirror repository tags with regex filter) | [`SyncExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/SyncExample.kt) | [`SyncExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/SyncExample.java) |
| `kirc tag` (retag without pulling blobs) | [`TagExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/TagExample.kt) | [`TagExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/TagExample.java) |
| `kirc delete` (OCI 1.1 tag delete, digest delete, `docker-daemon:`) | [`DeleteExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/DeleteExample.kt) | [`DeleteExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/DeleteExample.java) |
| `kirc mutate` (update labels, env, annotations, history) | [`MutateExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/MutateExample.kt) | [`MutateExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/MutateExample.java) |
| `kirc index create` (build multi-platform OCI index) | [`IndexCreateExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/IndexCreateExample.kt) | [`IndexCreateExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/IndexCreateExample.java) |
| `kirc artifact list` / `push --subject` / `pull` (OCI 1.1 referrers) | [`ArtifactExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/ArtifactExample.kt) | [`ArtifactExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/ArtifactExample.java) |
| `docker save` / OCI / gzip / zstd archives (inspect, verify, push) | [`ArchiveExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/ArchiveExample.kt) | [`ArchiveExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/ArchiveExample.java) |
| `kirc analyze file` / `kirc diff` (stream layer tars, compare images) | [`AnalyzeAndDiffExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/AnalyzeAndDiffExample.kt) | [`AnalyzeAndDiffExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/AnalyzeAndDiffExample.java) |
| `kirc login` / registry checks (`ping`, `verifyCredentials`, Docker config & Basic auth) | [`AuthExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/AuthExample.kt) | [`AuthExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/AuthExample.java) |
| `kirc-coroutines` (`SuspendingRegistryClient`, `Flow<Page>`, progress) | [`CoroutinesExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/CoroutinesExample.kt) | — |
| `kirc-reactor` (`ReactiveRegistryClient`, `Mono` / `Flux`) | [`ReactorExample.kt`](kotlin/src/main/kotlin/de/cmdjulian/kirc/examples/ReactorExample.kt) | [`ReactorExample.java`](java/src/main/java/de/cmdjulian/kirc/examples/ReactorExample.java) |

## CLI-only features

A few commands live in the `kirc-cli` application rather than the published library modules:

- **`kirc scan`** (OSV / NVD vulnerability scanning)
- **`kirc verify`** (Sigstore / cosign signature verification)
- **`kirc dive`** interactive TUI (the underlying layer tar streaming is shown in `AnalyzeAndDiffExample`)
- **`kirc mcp`**, **`kirc skill`**, **`kirc update`**, **`kirc completion`**, **`kirc system config`** / **`cache`** (CLI tooling)

For full API documentation, see the [Library guide](https://cmdjulian.github.io/kirc/library/modules/).
