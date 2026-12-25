# Changelog

All notable changes to this project are documented in this file.

<!-- site:skip -->
The rendered changelog is part of the documentation site:
[cmdjulian.github.io/kirc](https://cmdjulian.github.io/kirc/).
<!-- /site:skip -->

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/). The library modules (`kirc`,
`kirc-kotlin`, `kirc-coroutines`, `kirc-reactor`, `kirc-testing`) follow
[Semantic Versioning](https://semver.org/spec/v2.0.0.html), and their public ABI is checked in CI since 2.1.0
(`api/*.api`). The CLI (`kirc-cli`) is not covered by that guarantee: its commands, flags and output can change in a
minor release. Every breaking change, in the library or the CLI, is marked **Breaking**.

## [Unreleased]

### Added

- **Documentation site** at [cmdjulian.github.io/kirc](https://cmdjulian.github.io/kirc/), built with Zensical from
  the READMEs (including the library quick start), this changelog, the migration guide and new library guides under
  `docs/library/`.
  - It documents the latest release: each release publishes it, pull requests only build it.
  - The CLI README now describes `kirc system cache` and `kirc system config` (with the `scan.*` and `cache.*` keys)
    instead of the `kirc cache` commands and environment variables that 2.3.0 replaced.
- **Keyless cosign signatures for release assets:** every CLI asset on a GitHub Release carries a cosign signature
  bundle (`<asset>.sigstore.json`), with a Sigstore Fulcio certificate and a Rekor transparency log entry issued for
  this repository's release workflow.
  - The release workflow verifies every asset against its bundle again after upload.
  - The CLI README shows the `cosign verify-blob` command.
- `PlatformFilter.host(platform)` selects the image for a machine running `platform` the way `current()` does for this
  machine, e.g. Linux images on a Mac. Unlike `single`, it accepts a single-platform image whatever its platform.

### Changed

- `kirc mcp` updated the MCP Kotlin SDK to 0.17.0: calling a tool the server does not have (e.g. a write tool under
  `--read-only`) now answers with a JSON-RPC protocol error (`INVALID_PARAMS`, "Tool not found: …") instead of an
  error result. Tool execution failures still come back as error results, unchanged.
- The native CLI binaries are built with Oracle GraalVM 25.6 (JDK 25.0.5.1) instead of 25.0.4. They include the JDK
  security updates since July 2026, among them the trust store update that distrusts the compromised eMudhra
  certificates, and are about 6% smaller (measured on macOS arm64).

### Fixed

- The `kirc scan` note about NVD's rate limit no longer names the removed `NVD_API_KEY` variable; it points to
  `kirc system config set scan.nvdApiKey <KEY>`.
- On macOS and Windows, the CLI without `--platform` (and without a configured `platform`) selects Linux images for
  the machine's architecture, like Docker Desktop, instead of failing with `no manifest for platform darwin/arm64`.

## [2.3.0] - 2026-12-17

kirc 2.3 turns the CLI into an image analysis tool: `analyze`, `diff`, `scan`, `verify`, `artifact`, `mcp`, `skill`
and `system` are new, and a local blob cache means a layer is downloaded only once. The library gains a `BlobCache`
extension point, descriptor-based blob reads and `deleteTag`. Two CLI changes are breaking (`mutate --attach` and
`inspect` of artifacts).

### Added

#### Library

- **`BlobCache` extension point** for caching blob contents. Set one with `RegistryClient.Builder.blobCache`
  (`blobCache = …` in the Kotlin DSL); see the [blob cache guide](docs/library/blob-cache.md).
  - Every blob the client reads goes through it: `blob`, `blobRange`, the configs read while resolving a platform, and
    the blobs of pulls, exports, copies (referrers included) and Docker daemon loads from a registry. Manifests are
    never cached.
  - A hit (`open`) is read instead of downloaded and verified like a download. A mismatch fails that read and is
    reported to `invalidate`; a corrupt cached config read while resolving a platform is invalidated and downloaded
    again.
  - A download is handed to a `BlobCache.Writer` as it streams in and committed only after the whole blob matched its
    digest. It is aborted on a partial read, a mismatch, an error or a cancellation; a `null` writer stores nothing.
    A writer is committed or aborted on the reading thread, never on a thread that closes the stream.
  - Every method gets the repository the blob is read from (`open(repository, descriptor)`,
    `writer(repository, descriptor)`, `invalidate(repository, descriptor)`). A hit skips the registry's existence and
    authorization checks, so a cache shared by several users or tenants should key its entries by repository.
  - Nothing the cache throws fails a read. A closed client throws `IllegalStateException` for cached blobs too, and a
    cached read stops with `InterruptedException` when its thread is interrupted.
  - The library ships no implementation; the CLI brings a disk cache (below).
- **Descriptor-based blob reads**: `RegistryClient.blob(repository, descriptor)` and
  `blob(repository, descriptor, listener)` open a blob bounded by the descriptor's size (the listener variant reports
  its read like a transfer does). `blobRange(repository, descriptor, offset, length)` reads a range of a blob whose size
  is known (cached content of another size is a miss).
- `ProgressEvent.isCached` marks the events of a blob served by the cache.
- `RegistryClient.deleteTag(repository, tag)` (also on the coroutines and Reactor clients) deletes only a tag
  (`DELETE /v2/<name>/manifests/<tag>`, OCI distribution 1.1): the manifest and its other tags stay. A registry that
  deletes by digest only answers with `UnexpectedStatusException` (400, 405 or `UNSUPPORTED`).
- A registry-less export (`ImageOperations.export` of an `ImageSource`, and `DockerDaemon.load` of one) honours an
  explicit `TransferOption.parallelism` and prefetches further blobs like a registry export. Without it, blobs are
  still read one at a time.

#### CLI: new commands

- **`kirc analyze packages|files|file`** shows what is actually in an image's layers, from registries, layouts,
  archives, `dir:` and the Docker daemon. Each subcommand takes only its own options.
  - `packages IMAGE [NAME]` detects the installed packages (apk, dpkg, rpm sqlite, Java archives, npm, Python, Go build
    info) with live progress on a terminal, and never reads an attached SBOM. `NAME` filters, `--layer` shows what one
    layer installed. `--format table` (default) shows counts per ecosystem and a package table, `--format cyclonedx` a
    CycloneDX document, and `--format plain` (or `--plain`) one line per package.
  - Java runtimes copied into an image are detected from their `release` file: Temurin's `/opt/java/openjdk`,
    Corretto, Zulu, Liberica, Microsoft, SapMachine, Red Hat, Oracle, GraalVM and distroless `/usr/lib/jvm/...`. Each
    becomes a package of type `jdk` named `openjdk` with the runtime version (`21.0.4+7`), the vendor, JDK or JRE
    (`IMAGE_TYPE`, else `bin/javac`), the location, the purl `pkg:generic/openjdk@21.0.4%2B7` and the CPEs NVD files
    Java vulnerabilities under (`oracle:openjdk` and `oracle:jdk`/`oracle:jre`, plus `redhat:build_of_openjdk` and
    `amazon:corretto` for those builds).
  - Runtimes installed by an apk, dpkg or rpm package are not reported twice, and a runtime without a `release` file is
    named in a note. A JDK's own `jrt-fs.jar` is not reported as a separate Maven package. Plain lines name the
    vendor and variant (`jdk openjdk 21.0.4+7 (Eclipse Adoptium JDK) /opt/java/openjdk`), and `jdk`/`jre`/`java` find
    runtimes by name. CycloneDX output carries the runtime as a `platform` component with `cpe` and `supplier`;
    `--json` lists the CPEs.
  - `files IMAGE [PATH]` lists a directory (default `/`) as a tree with mode, uid:gid and sizes (a directory's size is
    the total below it), `--depth N` levels deep, or the paths matching a glob, as a table or with `--plain`.
    `--layer N|digest` lists what one layer adds, `--sort name|size` orders, and `--limit` caps the entries of each
    directory (0 = all, the default): a cut directory ends in `… N more` with their size, and `--json` reports
    `total`, `totalSize` and `omitted` per directory.
  - `file IMAGE PATH` prints one file byte for byte, or with `--json` its mode, size, layer and content.
  - Layers are read from the top and only as far as needed; a registry download stops once the file is found.
    Symlinks (also in parent directories) are followed and whiteouts respected. A missing path is a `not_found` error
    with a hint to list the directory.
- **`kirc diff IMAGE_A IMAGE_B`** compares two images like container-diff, as a report colored with `+`/`−`/`~`
  markers or `--json`.
  - `-t/--type` picks `size`, `metadata` (config), `history`, `layers` (shared, only in A or B), `packages` and
    `files` (added, removed, modified, with size changes), or `all`; it is repeatable and defaults to size, metadata and
    packages. `-t file=PATH` (repeatable) adds the unified diff of one file.
  - File changes are drawn as a tree with a legend and column headers: sizes and the delta of a modified path
    right-aligned in front, directories in bold with a trailing `/` and the totals of their changes, and what else
    changed (mode, owner, link target, content, `empty`) behind the names. A changed symlink shows the part of its
    targets that differs (`link …/16/bin/psql → …/17/bin/psql`).
  - `--sort name|size` orders siblings, `--depth N` caps the levels (deeper changes summed into the directory at the
    cap), and `--limit N` lists at most N entries per directory (default 30, 0 = all), each cut directory ending with
    `… K more`. `--json` keeps the flat list, each entry with its `owner`; group counts add up, `truncated` says what
    was left out, and `history` gives `addedCount`/`removedCount`.
  - The uncompressed size is exact when the layers are read anyway (`packages`, `files`), else estimated from a few
    bytes of each layer blob. A layer whose size cannot be told is left out and named
    (`~6.1 MiB (1 layer of A unknown: range request failed)`, JSON `unknownLayersA`/`unknownLayersB`/`unknownReason`).
  - Size, metadata, history and layers read only manifests and configs; packages and files download each layer once,
    also when both images share it.
- **`kirc scan`** reports the known vulnerabilities of an image's packages: those of its attached SBOM, else those
  detected from the layers (`--generate` forces the layers).
  - Findings come from [OSV](https://osv.dev) and, for packages with a CPE that OSV does not track (Java runtimes), from
    the NVD CVE API 2.0. `--source osv|nvd|all` (default all) picks the databases, and each finding names its
    `source`.
  - NVD queries are one per CPE product. The CVEs' CPE match ranges are evaluated against the package version (Java
    versions compare as feature.interim.update.patch, the build ignored; an exact Oracle version is the last affected
    release of its feature release). Severity and score come from CVSS v3.1, v4.0 or v2, the fixed version from the
    range's end.
  - OSV records without a severity (the Go vulnerability database's `GO-*` records) are rated by their GitHub, CVE or
    Bitnami aliases (`severityFrom` names the one).
  - `--severity`, `--fixable`, `--package` and `--fail-on` (for CI) cover both databases, and `--cve` checks one CVE,
    also NVD-only ones. A severity filter that hides findings of unknown severity says how many (`hiddenUnknown`), and
    `--fail-on` counts them: an unknown severity may reach any threshold. `--json --fail-on` carries the verdict as
    `failOn` (`threshold`, `failing`, `passed`).
  - On a terminal it shows its steps live, then a table colored by severity with each finding's summary in the last
    column and the ids linked to OSV; a terminal too narrow for the summary leaves it out and says so. `--cve` links
    the advisories (OSV, GitHub, NVD). `--plain` prints plain lines.
  - NVD allows 5 requests per 30 seconds without an API key; `kirc system config set scan.nvdApiKey <KEY>` raises
    the limit. kirc keeps below it, backs off on HTTP 403/429/503 and then leaves a note instead of failing. NVD
    answers are cached for 24 hours in `nvd` under the platform cache directory (`scan.nvdCacheDir` changes it);
    `scan.osvUrl` and `scan.nvdUrl` point at mirrors.
  - A request whose connection dropped is retried instead of failing the scan.
- **`kirc verify`** verifies cosign signatures and attestations (tag scheme, and Sigstore bundles as referrers),
  keyless against Fulcio and Rekor (SET, inclusion proof, RFC 3161 timestamps; embedded Sigstore trusted root) or with
  `--key`.
  - It shows who signed: the tag and digest verified, the verdict, signer, issuer, and the repository, commit and run
    of a GitHub workflow, plus the exact flags to pin it. `--certificate-identity[-regexp]` and
    `--certificate-oidc-issuer[-regexp]` pin the signer, and `--plain` prints one line per signature.
  - Sigstore bundles that log a DSSE envelope in Rekor v2 as a `hashedrekord` 0.0.2 entry (Chainguard's `cgr.dev`
    referrer bundles) verify: the entry records the digest of the DSSE pre-authentication encoding, not of the payload.
    A `dsse` or `intoto` entry only records a DSSE envelope, and a Rekor v1 `hashedrekord` never does.
  - It exits 1 unless verified.
- **`kirc artifact`** reads and writes what is attached to an image, and any other OCI artifact, without pulling it.
  - `artifact list IMAGE` lists BuildKit attestations, OCI referrers (also through the `sha256-<digest>` tag scheme of
    registries without the referrers API), cosign `.sig`/`.att` tags and a BuildKit inline cache, each with its kind,
    type, place, size and reference.
  - `artifact show REFERENCE` names an artifact's kind (SBOM, provenance, signature, BuildKit cache, Helm chart, Docker
    Compose project, Docker model, WebAssembly module or generic), its files (also those inside a small archive layer),
    config fields, annotations and subject. `--json` keeps a config's arrays (a chart's `maintainers`, `keywords`) as
    arrays.
  - `artifact cat REFERENCE [FILE]` prints one file by title, position or digest prefix, or a file inside a tar layer
    such as a Helm chart by its path (`podinfo/values.yaml`) or a unique end of it (`values.yaml`). A missing or
    ambiguous name exits 1 and lists the layers and files to pick from.
  - `artifact pull REFERENCE [DEST]` writes an artifact's files into a directory (`-`: a tar on stdout), with digests
    verified, titles that leave the directory refused, `--overwrite`, and permissions from the umask. A Helm chart
    pushed with `helm push` is named as Helm does (`<name>-<version>.tgz` and `.tgz.prov`), so
    `helm install ./podinfo-6.7.1.tgz` works.
  - `artifact push REFERENCE FILE[:TYPE]...` pushes files as one artifact (`--artifact-type`, `--config`,
    `--annotation`). `--subject IMAGE [--platform]` attaches it as an OCI 1.1 referrer and keeps the
    `sha256-<digest>` tag of registries without the referrers API up to date.
  - `artifact rm REFERENCE` deletes an artifact and its referrers tag entry; images (it hints at `kirc delete`) and
    BuildKit attestations are refused.
  - `artifact cache REFERENCE` shows a BuildKit cache: a registry cache (`--cache-to type=registry`, as an index or a
    manifest) or the inline cache in an image's config (`--cache-to type=inline`), with records, layers with size and
    creation time, total size and the bytes an inline cache adds to the config.
  - `artifact sbom IMAGE [NAME]` shows the attached SBOM (SPDX or CycloneDX, from a BuildKit attestation, an OCI
    referrer or a verified cosign attestation; `--format table|plain|cyclonedx`, or `--plain`), counting a package listed twice
    once. Without one it points to `kirc analyze packages`.
  - `artifact provenance IMAGE` shows the SLSA provenance (v0.2 and v1) in sections: build, build args, and a
    Materials table with a role per material (`base-image`, `build-stage` and `image`, which are checked against their
    tag; `frontend`, `build-tool`, `source` and `file`), plus notes. The base image is the one BuildKit names in its
    build args or the image's `org.opencontainers.image.base.name`; a moved base image says to rebuild, a moved build
    stage that it is build-time only.
  - SBOMs and provenance prefer verified sources: BuildKit attestations first, then signed attestations whose signature
    verifies (Sigstore bundle referrers are used like cosign's `.att` tag), then unsigned OCI referrers. A signed
    attestation that does not verify is the last resort and flagged: `verification` is `unverified` with a `warning`
    in the JSON (`source.verification`/`source.warning` for SBOMs and scans), a `signature:`/`warning:` line in the
    provenance view, and "attached, signature NOT verified" as the SBOM source; `verified` and `unsigned` name the
    other cases.
- **`kirc mcp`** serves the CLI operations as [Model Context Protocol](https://modelcontextprotocol.io) tools over
  stdio, using the official MCP Kotlin SDK (works in the native binary).
  - Tools: `inspect`, `list`, `dive`, `diff`, `analyze_packages`, `analyze_files`, `analyze_file`, `scan`, `verify`,
    `artifact_list`, `artifact_show`, `artifact_cat`, `artifact_cache`, `artifact_sbom`, `artifact_provenance` and
    `version` (read-only), and `copy`, `sync`, `tag`, `delete`, `mutate`, `index_create`, `artifact_push` and
    `artifact_rm`. `--read-only` serves only the read-only tools, and the server instructions name the write tools only
    when they are served.
  - Each tool has a JSON Schema and read-only/destructive annotations, and returns structured results equal to the
    `--json` receipts, with cancellation and structured error results. Every tool reports progress
    (`notifications/progress`) when the client sends a progress token, at most once a second per step.
  - Results are compact: `inspect` returns a summary (platforms, compressed sizes, user, entrypoint, env, labels, base
    image, attestation kinds; history, tags and size estimates on request), `list` caps the names it returns, `dive`
    shortens commands and returns the largest wasted paths, `copy` dry runs report what they would move without
    downloading a blob, and `diff` leaves files out unless asked (`path` narrows them, `depth` caps them).
  - Every result is at most 64 KiB of JSON: a larger one keeps the first entries of its largest lists and the beginning
    of long texts, names the cuts in `resultTruncated` (`files: 120 of 4000 entries kept`) and adds a `hint`.
    `artifact_cat` returns text or base64 capped by `maxBytes`, the file list of a tar layer asked for as a whole
    (`raw` for its bytes), and only the size and digest of a binary file unless `maxBytes` asks for its content.
  - A `limit` of 0 means all for `list`, `scan`, `artifact_sbom` and `diff`. Enum arguments accept any case (`SIZE`);
    unknown arguments are a `usage_error` naming the arguments the tool takes, and errors and hints name tools and
    their arguments (`artifact_show`, `tagRegex`) instead of CLI commands and options.
  - Credentials come from the Docker config and credential helpers; there are no login tools. stdout carries only
    JSON-RPC, logs go to stderr. `kirc mcp --help` lists the tools from the server's registry.
- **`kirc skill install|uninstall|show`** manages the kirc agent skill (`SKILL.md`, built into the binary and stamped
  with its version).
  - `install` targets the coding agents it detects: Claude Code, OpenAI Codex, Cursor, Gemini CLI, GitHub Copilot,
    OpenCode and the shared `.agents/skills`. It asks which agents, user or project scope, and whether to symlink each
    agent to one shared copy in `.agents/skills/kirc` or copy the skill per agent, in keyboard menus (arrow keys or
    j/k, space to toggle, `a` for all or none, enter; typed answers where the terminal has no raw mode), then shows
    the plan and asks for confirmation.
  - Without a terminal it takes `--agent <id>` / `--all-detected`, `--scope user|project`, `--mode symlink|copy`,
    `--yes`, `--dry-run` and `--json`. Running it again updates the kirc skill and never touches other skills.
  - `uninstall` removes the kirc skill entries (never other skills or files); `show` prints the skill.
- **`kirc system`** manages kirc's local state.
  - `kirc system config show|get|set|unset|init` keeps persistent settings in a JSON file
    (`$XDG_CONFIG_HOME/kirc/config.json`, else `~/.config/kirc/config.json` on Linux,
    `~/Library/Application Support/kirc/config.json` on macOS, `%APPDATA%\kirc\config.json` on Windows). Keys:
    `platform`, `parallelism`, `authfile`, `insecureRegistries`, `cache.enabled`, `cache.max`, `cache.dir`,
    `cache.registryCopy`, `dive.maxEntries`, `dive.maxPathLength`, `scan.nvdApiKey`, `scan.osvUrl`, `scan.nvdUrl` and
    `scan.nvdCacheDir`. The file is only created by `set` or `init`; command-line flags override configured values.
  - `KIRC_CONFIG` points to another config file or holds inline JSON (`{...}`).
  - `kirc system cache ls` shows the cached blobs, their size against the limit as a bar, the path, when blobs were
    last used and the largest ones. `kirc system cache prune [--all]` removes the least recently used blobs until the
    cache fits its limit, keeping the newest blobs that fit (a large blob used last is removed alone), and shows what
    it removed and the usage before and after. Both take `--json` (`blobsBefore` and `bytesBefore` in the prune
    receipt).

#### CLI: blob cache and existing commands

- **Local blob cache.** The layers and configs kirc reads from registries are kept in `blobs` under the platform cache
  directory (`$XDG_CACHE_HOME/kirc` when set, else `~/.cache/kirc` on Linux, `~/Library/Caches/kirc` on macOS,
  `%LOCALAPPDATA%\kirc\cache` on Windows) and read from there instead of downloaded again.
  - Used by `analyze`, `diff`, `dive`, `scan`, `inspect`, `ls`, `verify`, `artifact sbom`/`provenance`/`list`/`show`/
    `cache`/`cat`/`pull`, the MCP tools, `copy`/`sync` from a registry (referrers included) and the sources of
    `mutate` and `index create`, including configs read while resolving a platform.
  - It is the disk store behind the library's `BlobCache`: a blob is written to a temporary file while it streams,
    checked against its SHA-256 and moved into place atomically, so a partial read or a mismatch never lands in the
    cache and several kirc processes can share it. Manifests always come from the registry, and local sources are never
    cached.
  - `copy` and `sync` always read the cache and add to it for a local destination (archive, `oci:`, `dir:`,
    `docker-daemon:`); registry-to-registry copies add to it only with `kirc system config set cache.registryCopy true`.
    `mutate` and `index create` only read it.
  - The cache keeps at most 10 GiB, evicting the least recently used blobs first; its size is scanned once per process
    and kept as a running total. `kirc system config set cache.max 20G` sets another limit (`500M`, `20G`; `0` adds
    nothing, and `diff` then keeps the layers it reads twice in its own temporary directory). `cache.dir` moves it,
    `cache.enabled false` turns it off, and `--no-cache` on a command neither reads nor adds blobs.
  - A layer read from the cache shows `✔ Cached` in the progress bars, and the finished line counts them
    (`✔ Reading 6 layers · 12.2 MiB (4 cached, 0.3s)`). Cache I/O errors never fail a command.
- `-j/--parallelism` is the same option on every command that downloads blobs concurrently: `copy`, `sync`, `ls`,
  `diff` and `dive` (which had only `--parallelism`).
- `kirc inspect` reads OCI layouts (`oci:`), `dir:` and the Docker daemon (`docker-daemon:`), not only registries and
  archives; the other read commands (`analyze`, `scan`, `diff`, `artifact list`, …) take `dir:` images too.
- `kirc inspect --uncompressed-size` estimates each layer's unpacked size from a few bytes of it (the gzip ISIZE
  trailer, the zstd frame header) with a range request, without downloading layers; eStargz and zstd:chunked layers
  stay unknown.
- `kirc mutate` removes what it can set and what changes the image digest: `--remove-label`, `--remove-env`,
  `--remove-annotation`, `--strip-inline-cache` (the BuildKit inline cache in the config), `--strip-attestations` (the
  BuildKit attestations of every platform of an index; `=sbom` or `=provenance` keeps the other kind) and
  `--remove-platform` (a platform image and its attestations).
  - The receipt names `strippedAttestations` and `removedPlatforms`; MCP `mutate` takes `removeLabels`, `removeEnv`,
    `removeAnnotations`, `stripInlineCache`, `stripAttestations` and `removePlatforms`.
  - Like the other image changes, the config and annotation removals change one platform of an index (this machine's
    or `--platform`) and drop that platform's BuildKit attestations, which describe the image before the change.
- `kirc mutate` records its changes in the config history (`kirc mutate --label a --env X`, one entry per appended
  layer) when the history pairs with the layers, so `inspect -t history` and `dive` show them.
- `kirc mutate --entrypoint` and `--cmd` take a JSON array (`'["sh", "-c", "echo a,b"]'`) besides comma-separated
  words.
- `kirc ls --tag-regex` and `--digest` narrow the tags of a repository, e.g. `kirc ls nginx --digest <digest of latest>`
  names the version tags of `latest`. `--digest` checks the newest 250 tags (`--all` checks every tag) and says when
  it stopped early; a tag deleted meanwhile is skipped, and a rate limit ends the search with the error.
- `kirc ls --attached-tags` lists the `sha256-<hex>.sig`/`.att`/`.sbom` and referrers fallback tags tools attach to
  images; they are hidden by default (and `inspect` counts them instead of showing them). MCP `list` takes
  `attachedTags` and `maxChecks` and reports `hiddenTags`, `checkedTags`, `candidateTags` and `complete`.
- `kirc delete --all-tags` (MCP `allTags`): on a registry that deletes manifests by digest only, deleting a tag deletes
  the manifest and every tag pointing to it, so kirc refuses that unless asked and names the other tags.

### Changed

- **Breaking:** `kirc inspect` (and the MCP `inspect` tool) shows images only, in every mode (`--json`, `--raw`,
  `--config`, `--digest`, `--referrers`, `--plain`). The digest of an attestation, a cosign signature, a Sigstore
  bundle or any other artifact (e.g. a Helm chart) fails with exit code 1 and names what it is: attestations point to
  `kirc artifact sbom` / `kirc artifact provenance`, signatures to `kirc verify`, other artifacts to
  `kirc artifact show` with their kind and type. Before, it printed the attestation's JSON. An image's index still
  lists its attestation entries, tagged with their kinds.
- **Terminal output**
  - Reports use the whole terminal width (or `COLUMNS` in a pipe) instead of at most 120 columns. Table cells wrap at
    spaces, `/` and `-` instead of inside a word, sizes are right-aligned, and timestamps in `ls` read
    `2026-12-07 09:24:50Z`.
  - `kirc inspect` on a narrow terminal leaves out the Distribution, Created, Share and Stage columns of the layers
    table (in that order); a command is cut after three lines with `…`, and `--wide` prints it in full.
  - `kirc inspect` always lists the runtime config (`User` shows `root (default)` when unset, working dir, entrypoint,
    cmd, ports, volumes, stop signal, health check), in `--plain` too, and names Windows platforms with their OS
    version, so the `windows/amd64` entries of an index are told apart.
  - The per-layer rows of a transfer mark every finished blob alike: `✔ Done`, `✔ Cached` (dimmed), `✔ Already exists`
    and `✔ Mounted`, the statuses in one column; MCP progress says `cached` for a blob read from the cache.
  - Views, one-line summaries, `--json` receipts and MCP results name the `latest` tag when a registry or
    `docker-daemon:` reference had no tag (`cmdjulian/mopy` shows as `cmdjulian/mopy:latest`). A digest stays a digest
    (`repo@sha256:…`); `oci:` layouts and archives, which have no default tag, are shown as given.
  - The root `kirc --help` lists every command with a one-sentence description and shows shorter examples. The help of
    every command that takes images lists the locations in one table, and examples are laid out for the terminal width.
  - `--plain` is the same flag everywhere (`scan`, `verify`, `ls`, `analyze`, `artifact sbom`/`provenance`).
- **Receipts and errors**
  - `kirc copy` and `sync` print a one-line receipt on stdout when stdout is not a terminal (or no progress was shown):
    `Copied SRC -> DEST (1 manifest, 3 blobs, 3.2 MiB transferred)`, `Synced 2 tags from SRC to DEST (...)`; an
    archive written to stdout gets none.
  - `kirc delete` always prints `Deleted REF (sha256:…)` plus the tags a digest delete took along; its dry run resolves
    the target and names those tags, and the `--json` receipt adds `digest`, `method` (`tag` or `digest`),
    `deletedTags` and `otherTags`.
  - `-q` suppresses these receipts and those of `tag` and `mutate`, and `-q`/`--quiet` is accepted after every command
    (`kirc inspect -q`), like the global `kirc -q <cmd>`.
  - `kirc tag --dry-run` and `kirc mutate --dry-run` resolve the source (a missing image fails like the real run); the
    receipts name its digest (`digest`, `sourceDigest`).
  - `kirc mutate` without any change is a usage error that points to `kirc tag` and `kirc copy`; a change that leaves
    the image as it was (a label set to its value, an env var removed that it lacks) pushes nothing and reports
    `unchanged`.
  - `kirc ls --details --json` leaves `labels`, `annotations` and `env` out unless `--wide`, and takes `created` from
    the `org.opencontainers.image.created` annotation of a chart or artifact without a config date.
  - A local archive or path that does not exist exits 1 (not a usage error) with a hint to use `docker://` for a
    registry reference.
  - A registry rate limit (HTTP 429) is the error `rate_limited` with a hint (log in to Docker Hub, or retry later and
    how long the registry asks to wait); an archive of several images hints at `archive:<path>:<name>`.
  - A usage error a command raises while it runs (such as an invalid reference) shows that command's usage line, not
    kirc's.

### Removed

- **Breaking:** `kirc mutate --attach` and `--artifact-type` are removed: `mutate` only changes the image. Attach a
  file with `kirc artifact push --subject IMAGE REPOSITORY FILE[:TYPE]` (MCP `artifact_push`); the receipt fields
  `attachedDigest` and `subjectDigest` are gone from `mutate --json`.

### Fixed

- Counts read in the singular for one everywhere (`1 manifest`, `1 layer`, `1 package`, `1 vulnerability`, progress
  steps, receipts and MCP summaries).
- A transfer step that fails shows what it was doing (`✘ Pulling layers`) instead of a bare verb.
- `kirc inspect`: the manifest tree uses short digests and leaves out media types when the full lines would run past
  the terminal's edge, and a label with line breaks (an image description) reads as one paragraph instead of `\x0a`.
- Styled values in key-value blocks (gray digests, links) wrap at word boundaries instead of mid-token.
- `kirc ls` names a Windows index entry with its OS version (`windows/amd64 (10.0.20348.3207)`) like `inspect`, so the
  entries are no longer listed as duplicates.
- `kirc ls` shows the kind of a tag that is no image (`helm` for a Helm chart, `sbom`, `artifact`, ...) in the
  Platforms column instead of an empty `/`, and a tag whose metadata cannot be read with the error in its row; cosign's
  zero creation time is shown as no time.
- `kirc ls nginx` lists the tags of Docker Hub's `library/nginx`; a single name used to be taken as a registry host.
  Listing Docker Hub's repositories explains that it has no catalog API instead of failing with a raw 400.
- `kirc mutate` keeps the config fields it does not change; it used to rewrite the config through its model and drop
  every field the model does not know, such as BuildKit's build info and inline cache or vendor extensions.
- Images whose index entry names the config media type as `artifactType` (Chainguard's `cgr.dev` images) resolve as
  images; they used to be skipped as artifacts ("available: none").
- `kirc dive` reports layer sizes uncompressed, like dive (the files each layer adds), and the compressed blob sizes
  separately (`compressedSizeBytes`); it used to mix compressed layer sizes with an uncompressed total.
- A `kirc copy` that fails or is cancelled removes the OCI layout or `dir:` it created instead of leaving it half
  written.
- `kirc --help` lists the commands alphabetically.
- CLI `--json` errors leave `hint` out when there is none, `mutate --json` leaves unset fields out, and a verdict exit
  (`scan --fail-on`, an unverified `verify`) with `--json` writes no empty `cli_error` object to stderr.

## [2.2.0] - 2026-12-15

A performance release: gzip runs on all cores, compressed archives are decompressed once, opening a plain `.tar`
reads only headers, and uploads go out in 64 KiB chunks (registry-to-registry copies are ~30 % faster).

### Changed

- **Breaking:** Pushing an image archive no longer checks each compressed layer against the diff ID in its config by
  default, matching skopeo. That check decompressed every layer, one after another, before the upload started, and
  took 65-80 % of a push's CPU time.
  - To keep it, pass `ArchiveOption.VERIFY_DIFF_IDS` (`verifyDiffIds = true` in `kirc-kotlin`/`kirc-coroutines`,
    `kirc copy --verify-diff-ids` in the CLI). It replaces `ArchiveOption.NO_DIFF_ID_VERIFICATION`.
  - Uncompressed layers are still checked while they are read, and every blob against its digest.
- **Compressed archives are decompressed once.** A `.tar.gz` or `.tar.zst` archive is decompressed into a temporary
  tar file in `java.io.tmpdir`, as skopeo does, and read from there; it used to be decompressed again for every read
  (index, verify, push), with one blob uploaded at a time.
  - Its blobs are now pushed, copied and exported in parallel, like those of a plain tar. The temporary file is deleted
    when the archive is closed.
  - Layers that a push compresses itself go one at a time with gzip (each already uses every core) and two at a time
    with zstd (one when the archive itself was zstd-compressed), so the heap stays as small as before.
  - `ImageArchive.compression` of an archive opened from an `InputStream` reports the stream's compression instead of
    `NONE`, and `ArchiveOption.maxMetadata` limits how much JSON is read from the temporary file.
- Opening a plain `.tar` archive reads only the tar headers instead of the whole file.
- Closing an `ImageArchive` aborts running blob reads with `IllegalStateException`, also for plain tar files.
- gzip compresses on all cores, like `pigz` (128 KiB blocks, each primed with the 32 KiB before it): exporting a
  `.tar.gz` and pushing an uncompressed layer as gzip are 2.5-4x faster. The gzip output of layers kirc compresses
  itself changes once; image IDs and pass-through copies are unaffected.
- `JdkHttpTransport` sends streamed request bodies (blob uploads) in 64 KiB chunks instead of the JDK `HttpClient`'s
  16 KiB `jdk.httpclient.bufsize`, without changing that JVM-wide setting: pushing a 512 MiB layer takes ~20 % less
  time and CPU in applications that keep the JDK default. The CLI also sets a 64 KiB `HttpClient` buffer.
- Custom `HttpTransport`s never see the caller's thread locals in `execute`: it always runs on a kirc thread, also
  without a response timeout.

### Fixed

- `kirc copy`, `inspect` and `dive` recognise `app.tar.zstd` and `app.tzst` as zstd archives; they used to be parsed as
  Docker Hub references (`library/app.tar.zstd`) and failed with 401.
- `kirc copy` accepts the documented `docker-archive:` and `oci-archive:` transports (including `-`) as `archive:` with
  a fixed format; they used to be parsed as registry references, so `docker-archive:out.tar` pushed to Docker Hub.
- `kirc inspect --raw` of a multi-platform image prints the index, whose digest `--digest` prints, like
  `skopeo inspect --raw`; with `--platform` it prints that platform's manifest. It used to print the manifest of the
  current platform.
- `kirc inspect --referrers --platform <p>` lists the referrers of that platform's manifest; it used to ignore
  `--platform` and always list those of the index.
- `kirc inspect` (rich and `--plain`) shows SBOMs and attestations attached as OCI 1.1 referrers to the image or the
  selected platform manifest, as the README says; it used to show only BuildKit attestations.
- `kirc inspect` of a multi-platform archive reports the index like for the registry image: `--digest`, `--json`
  `Digest` and the view's digest are the index digest, `--raw` prints the index, and the view shows
  `Kind: Multi-platform Index` with its entries. It used to report the selected platform manifest as a single image.
- The `kirc ls` tables fit the width: short columns (digest, size, layers, counts) keep their full text and long ones
  (tags, repositories, platforms) wrap, so a narrow terminal or a pipe no longer drops the Size and Layers columns or
  cuts names until they are ambiguous; output that is no terminal follows `COLUMNS`.
- `kirc ls`, `inspect` and `dive` name platforms with their variant (`linux/arm/v6`, `linux/arm/v7`), as `--platform`
  takes them; both used to print as `linux/arm`.
- `kirc copy` and `dive` accept a full image name after `oci:path:` (`oci:./layout:ghcr.io/org/app:v1`), so an image
  can be picked from a layout that holds the same tag for several repositories; a tag alone is ambiguous there.
- `kirc copy` out of an OCI layout keeps the name the layout records (`io.containerd.image.name`, else its
  `org.opencontainers.image.ref.name` as tag) for an archive or layout destination, instead of `localhost/local:latest`.
- `kirc copy archive:x.tar:NAME` to a layout or archive names the copy NAME, not the selected image's first tag.
- `kirc copy` and `kirc sync` refuse `--include-referrers` unless both sides are registries; layouts and archives
  silently got no attestations, SBOMs or signatures.
- `kirc copy --json` of an archive into the daemon under its own name reports the manifest and blob counts of the image
  for this machine and the archive size, not zeros; an archive with no image for this machine still loads unchanged.
- `kirc mutate` and `kirc index create` use `--dest-authfile` for the destination even with `--authfile`, and
  `--src-authfile` for a source on the destination registry.

## [2.1.5] - 2026-12-14

### Changed

- `install.sh` needs no sudo: without root it installs into `/usr/local/bin` when writable, otherwise `~/.local/bin`
  (it prints the `PATH` line when that directory is missing from `PATH`); `| sudo sh` still installs system-wide. With
  `gh` installed and logged in it also verifies the binary's build provenance, and it warns when it cannot check the
  SHA-256 checksum.
- Release assets and the container image carry a signed build provenance
  (`gh attestation verify <asset> --repo cmdjulian/kirc`); the image also carries an SBOM and full BuildKit
  provenance.

### Fixed

- The CLI binaries, JARs and container image report the release tag's version (the 2.1.4 assets reported 2.1.3).

## [2.1.4] - 2026-12-14

Released from the same commit as 2.1.3; no code changes. Its CLI assets report version 2.1.3 (fixed in 2.1.5).

## [2.1.3] - 2026-12-14

Release pipeline only (JReleaser downloads only the CLI artifacts and gets an absolute base directory); no code
changes.

## [2.1.2] - 2026-12-14

2.1.2 is not on Maven Central; 2.1.3 contains the same library code.

### Changed

- The install script moved to `scripts/install.sh`: install with
  `curl -fsSL https://raw.githubusercontent.com/cmdjulian/kirc/main/scripts/install.sh | sh` (the old
  `main/install.sh` URL no longer exists).
- Release assets: only the unversioned `kirc.jar` and `kirc-jvm` (the identical `kirc-<version>.jar` and
  `kirc-<version>-jvm` copies are gone). `kirc.jar` and `kirc-jvm` get a `.sha256` and an entry in
  `checksums_sha256.txt`, so `kirc update` verifies them too; one GPG signature `checksums_sha256.txt.asc` replaces
  the `.asc` per asset.
- JitPack builds with JDK 25 (`jitpack.yml`), the project's baseline.

### Fixed

- `kirc dive`, `inspect` and `copy` read an archive from a pipe or device path, e.g. a process substitution
  `kirc dive <(docker save alpine)`, instead of failing with `local archive or path not found: /dev/fd/63`.

## [2.1.1] - 2026-12-14

### Added

- Container image `ghcr.io/cmdjulian/kirc` and `docker.io/cmdjulian/kirc` (linux/amd64 and linux/arm64), published
  on every release.

### Changed

- `kirc-linux-amd64` is fully static (musl): no libc dependency, so it runs on Alpine, distroless and older glibc
  distributions.
- Interactive `kirc dive` handles raw mode and the terminal size natively and needs `stty` only when the archive is
  piped into stdin; Ctrl/Shift+arrow keys navigate.

### Fixed

- Prereleases skip the Homebrew and Scoop packagers.

## [2.1.0] - 2026-12-13

### Added

- The CLI is built for scripts and AI agents:
  - `--json` on every command, including structured receipts for `copy`, `sync`, `tag`, `mutate`, `index create`,
    `delete`, `login` and `logout`; a global `kirc --json <cmd>` applies to the subcommand.
  - With `--json`, errors go to stderr as structured JSON (`error`, `message`, `hint`, `exitCode`).
  - `--dry-run` on `delete`, `mutate`, `tag`, `copy` and `index create` (besides `sync`).
  - Global `-q`/`--quiet` and `--no-input` (never block on a prompt, e.g. in `login` or the `dive` TUI).
  - An agent skill (`SKILL.md`) that documents the commands, receipts, exit codes and recipes for agents.
- Releases are published to Maven Central (`de.cmdjulian.kirc:<module>`), GitHub Packages, Homebrew
  (`brew install cmdjulian/tap/kirc`) and Scoop through JReleaser.
- The public ABI of the library modules is checked in CI (`api/*.api`).

### Changed

- `kirc login` works like `docker login`: without `--username`/`--password` it tries the stored credentials first and
  only asks when the registry rejects them. It prompts for a missing user name (stored one as default) and password
  (without echo), reads the password from stdin when stdin is not a terminal, warns about `--password`, defaults to
  Docker Hub, and prints `Login Succeeded`.
- Network failures name the cause (`unknown host registry.example`, `cannot connect to host:443: Connection refused`)
  instead of a bare `ConnectException`.

## [2.0.0] - 2026-12-10

First stable 2.x release. It contains everything from the release candidates below; see the
[migration guide](docs/migration-v1-to-v2.md) when coming from 1.x.

### Added

- `ProgressEvent.Kind.QUEUED` and `ProgressEvent.totalBlobs`: a transfer announces all planned blobs up front, and
  archive exports pull them largest first.
- The CLI transfer progress shows a fixed row per blob with Docker-style labels (`Waiting`, `Downloading`,
  `Already exists`, `Mounted`) and a live footer with the blob count, bytes and the finalizing phase (writing the
  archive or layout, loading into the daemon); the cursor is restored on Ctrl+C.

### Changed

- **Breaking (CLI):** `copy` and `sync` default to the current platform instead of all platforms (like
  `skopeo copy`); `-a/--all` copies every platform.
- **Breaking (CLI):** `oci-archive:` and `docker-archive:` are unified into one archive location (detected from
  `.tar`, `.tar.gz`, `.tgz`, `.tar.zst`, `-` or an explicit `archive:` prefix), and `--format` takes `docker`
  (default, Docker 25+), `oci` and `legacy` instead of `v2s2`/`v2s1`.
- The CLI moved from `samples/native-cli` to `kirc-cli` (Gradle project `:kirc-cli`, package `de.cmdjulian.kirc.cli`)
  and has its own [README](kirc-cli/README.md); the release assets are unchanged.
- The migration guide describes general 1.x → 2.0 recipes instead of individual applications.

### Fixed

- `kirc dive`: the left pane fits the layer count, Layer Details no longer jumps while scrolling, Image Details
  scrolls (`Tab` cycles the panes), and resizing keeps the focus and scroll position valid.

## [2.0.0-RC7] - 2026-12-07

### Fixed

- **`kirc dive`**
  - A registry image pulls only the platform `resolve` picks; an explicit `--platform` missing from a local image or
    archive fails instead of analysing another platform; a multi-image OCI layout needs a name.
  - Local layout blobs are digest- and size-checked; the temporary download (Ctrl+C, SIGTERM) and the `docker-daemon:`
    spool tar are deleted.
  - Untrusted names, link targets, commands and platform fields are escaped in the TUI and `--ci` output.
  - File-replaces-directory, re-listed directories and tar backslashes are diffed correctly.
  - Many layers, whiteouts, entries or deep paths no longer exhaust memory or hang (`--max-entries`,
    `--max-path-length`).
  - Short terminals, non-terminal stdout and UTF-8 input are handled; full UID:GID values are shown; layout and limit
    errors print as `kirc:` messages.
- **Local locations**
  - Unprefixed locations are local only with explicit path syntax (`./`, `../`, `/` or an archive extension), so a
    same-named file or directory no longer hijacks an image reference, and an existing non-layout directory or
    non-archive file is never overwritten as a destination.
  - Windows paths such as `C:\out\a.tar` or `.\layout` are detected as local locations instead of being parsed as
    registry references.
  - An unprefixed `.tar.bz2` / `.tbz2` destination is rejected instead of being written as an uncompressed tar.
  - Archive export to stdout (`oci-archive:-`, `docker-archive:-`) fails on write errors instead of reporting a
    truncated archive as success.
- `kirc mutate` on a multi-platform tag keeps the index and replaces only the mutated platform's manifest.
- `kirc mutate --append` streams the layer instead of loading it (and its gzip copy) into memory.
- `kirc logout --all` also erases credentials kept by `credsStore` / `credHelpers`.
- `kirc sync` renders each tag's progress fresh instead of overwriting the previous summary.
- Console progress stays within the terminal height when a copy has more blobs than rows.
- Byte sizes just below a unit boundary show as `1.0 MiB` instead of `1024.0 KiB`.
- Ctrl+C or SIGTERM cancels the running command so temporary files are deleted.
- `kirc update` supports the `kirc-jvm` executable.
- `kirc inspect --plain` escapes terminal control characters in image metadata.
- A bearer token with characters no HTTP header can carry fails with `UnauthorizedException` (without the token in the
  message) and is not cached.

## [2.0.0-RC6] - 2026-12-07

### Changed

- Unprefixed local files and directories are detected: an existing file is opened as an archive (OCI or Docker; tar,
  tar.gz, tar.zst), a directory with `oci-layout` or `manifest.json` as `oci:` or `dir:`, and `copy` detects
  unprefixed local destinations.

### Fixed

- A missing `.tar`, `./` or `/` path fails with `local archive or path not found: ...` instead of being looked up on
  Docker Hub, and common transport typos (`docker-archieve:`, `docker-deamon:`) suggest the right prefix.
- File errors read `file or directory not found: ...` and `permission denied: ...`.

## [2.0.0-RC5] - 2026-12-07

### Added

- `kirc dive` (alias `explore`): an interactive, dive-style image explorer with layers, a file tree, image details and
  wasted space, live resize handling, a stacked layout for narrow terminals and a `?` keybindings popup.
- `kirc-jvm`, a single-file executable JVM build of the CLI, as a release asset.
- Parallel blob prefetch for registry-to-archive `export`: the largest blob streams directly into the archive while up
  to `parallelism - 1` further blobs are prefetched into owner-only temporary spool files (verified before appending,
  capped at 512 MiB). `TransferOption.parallelism` / `ExportOption.parallelism` now also apply to `export`;
  `parallelism(1)` keeps direct streaming with no temporary files and deterministic entry order.
- `RelativeReference` (`de.cmdjulian.kirc.model`) for registry-less references (`foo:1`, `team/app@sha256:…`) without
  Docker Hub / `library/` normalization, plus `RelativeReference.withRegistry(Registry)` and
  `ImageReference.relative`.
- `ExportOption.savedAs(ImageReference)` and `ExportOption.savedAs(RelativeReference)` (plus `savedAs` named
  parameters in `kirc-kotlin` and `kirc-coroutines`) override `manifest.json` `RepoTags`, `repositories` and
  `index.json` annotations during a single-image export.
- `ImageFixture.Builder.config { ContainerConfig -> ContainerConfig }` hook in `kirc-testing`.

### Changed

- Kotlin 2.4 API and language floor (`apiVersion = 2.4`, `languageVersion = 2.4`, `coreLibrariesVersion = "2.4.21"`)
  across all published modules.
- `ImageArchive.image()` and `ImageArchive.image(name)` throw `ArchiveException` (a `KircException` subtype) instead
  of `IllegalArgumentException`.
- **Breaking (Kotlin named arguments):** `SuspendingDockerDaemon.load`'s `layerCompression` parameter is renamed to
  `compression`, matching `export` and its actual tar-stream behavior.
- `ExportOption.savedAs(RelativeReference)` names the image like `docker save` of a local image: the `index.json`
  `io.containerd.image.name` is Docker Hub qualified (`docker.io/team/app:1`, `docker.io/library/app:1`), `RepoTags`
  keep the familiar name, and without tag and digest the tag is `latest`. The unqualified annotation made Docker's
  containerd image store load the image under a name `docker run` could not find.
- CLI release binaries for linux-amd64 and windows-amd64 are built for `haswell` (x86-64-v3 plus AES-NI and
  PCLMULQDQ) instead of plain `x86-64-v3`, so TLS decryption runs in hardware: a registry copy uses about 8x fewer CPU
  instructions on the same machines. Local builds default to `-march=native` (`-PnativeMarch`).
- The transfer summary shows bytes with a human-readable unit and the raw count.

### Fixed

- **Downloads and uploads**
  - Blob downloads for layers and copies are bounded by the descriptor size even when the registry sends a
    `Content-Length`; a differing `Content-Length` fails with `DigestMismatchException` before the body is read.
  - A negative blob size (descriptor size `-1` without `Content-Length`) is treated as unknown instead of throwing
    `IllegalArgumentException` and leaking the opened GET.
  - Resuming a blob download from a registry that ignores `Range` skips the already-read prefix buffer by buffer, so
    the idle timeout no longer aborts the resume while data is still arriving.
  - Size mismatches on monolithic and chunked uploads are reported as `DigestMismatchException`.
  - An already-committed `completeUpload` `PUT` answered with `404 BLOB_UPLOAD_UNKNOWN` is handled as success.
  - Zero-length `RequestBody.Stream` bodies work in `JdkHttpTransport`, and a zero-length `RegistryClient.blobRange`
    returns an empty stream without sending an invalid `Range` header.
  - Blob digests are verified on registry-less `ImageOperations.copy` and `ImageOperations.export`.
- **Retries**
  - Requests without post-send retries (`DELETE`) are still retried on 429, so deletes on a rate-limited registry no
    longer fail at once; `DELETE` is not retried on 5xx or post-send I/O errors.
  - An `IOException` from a request body's source (open or read) is thrown as is and not retried, instead of being
    reported as `NetworkException`.
- **Cancellation, interrupts and close**
  - A cancel (interrupt) of a call waiting for response headers is never swallowed by a response timeout: the exchange
    runs on a virtual thread of its own that the watchdog interrupts, so the caller's interrupt flag only carries the
    caller's own cancel. A response that arrives after the caller was cancelled is closed, and custom
    `HttpTransport`s no longer see the caller's thread locals in `execute` while a response timeout is set.
  - `RegistryClient.close()` fails running calls with `IllegalStateException` instead of interrupting the caller's
    thread (which the coroutine facade reported as a silent cancellation), rejects new calls, and also aborts response
    body reads and pauses before retries with a caller-supplied transport, so a download on a stalled connection no
    longer hangs.
  - Stalled request bodies are aborted without blocking, interrupted blob-push workers skip their synchronous `DELETE`,
    and compression and archive blob reads are aborted on an early failure instead of drained.
  - Interrupting a chunked `pushBlob(BlobSource.of(path))` during the digest pre-pass throws `InterruptedException`
    instead of `ClosedByInterruptException`.
  - `ImageArchive.verify()` and the diff-ID check before a push report a concurrent close as `IllegalStateException`,
    not `CorruptArchiveException`.
  - The internal watchdog thread survives a check that throws, and credential helpers get their stdin within the
    process timeout.
  - Parallel `export` stops before downloading the next direct blob when a prefetch fails while an entry header is
    being written, keeps a caller's interrupt status on its failure and success exits, and caps an explicit
    parallelism at `maxParallelTransfers`, like pull and `copy`. `TransferOption.parallelism` is clamped to
    `maxParallelTransfers` everywhere.
- **Docker daemon**
  - `DockerDaemon.load`: an interrupt while waiting for export data throws `InterruptedException` (previously
    `NetworkException`, losing the interrupt flag), and the real cause (caller interrupt or the daemon's early error)
    is reported instead of the follow-on error of the aborted export.
  - `DockerDaemon.load` never ends the upload cleanly when the export failed: the export error is recorded before the
    pipe closes, and EOF waits for the exporter. Early daemon error responses are read on a write failure, and stream
    timeouts are `NetworkException`.
  - A negative or signed chunk size, or a malformed status or chunk header, in a Docker daemon response is rejected as
    malformed instead of escaping as a raw `IndexOutOfBoundsException`.
- **Archives**
  - Uncompressed archives compute entry offsets from the raw file bytes; sparse tar entries, which made every later
    offset wrong, are refused.
  - An archive whose tar repeats an entry name no longer returns the earlier entry's cached JSON for the later entry.
  - `ArchiveOption.maxEntries` is enforced while streaming tar headers instead of after parsing all of them.
  - `ImageArchive.verify()` checks every (layer, diff ID) pair, and the compressed stream trailer is drained.
  - `LEGACY` archives whose `manifest.json` lists foreign layers not present in the tar can be opened.
  - Platform-subset `PlatformFilter.matching` works for archive export and archive push.
  - Compressed archives are copied in one archive-ordered pass; OCI layout locks are keyed by real path and cleaned
    up, and atomic writes honor the umask and keep existing file permissions.
- **Reactor and coroutines**
  - `ReactiveImageArchive.open`: an archive opened as its subscription is cancelled, before emission, is always closed,
    and the scheduler stays alive after emission when downstream cancels on receipt (`next()`, `blockFirst()`).
  - Spooled Docker daemon sources and unemitted reactive archives are closed on cancellation.
  - `ReactiveRegistryClient.pages` no longer races on dispose, and progress delivery stops immediately on coroutine
    cancellation.
- **Errors and configuration**
  - zstd `MalformedInputException`, lazily parsed manifests and configs, `ClosedByInterruptException` and
    non-interrupt `InterruptedIOException` timeouts map to their documented exception types.
  - A registry name that is valid but has a host `java.net.URI` cannot parse (`foo.123:5000`, `300.1.1.1`) fails with
    `InvalidReferenceException` instead of a raw `NullPointerException`.
  - `DockerConfigCredentialProvider.reload()` is no longer undone by a lookup racing on an empty cache, and a very
    large `cacheTtl` (such as `ChronoUnit.FOREVER.duration`) caches for good instead of making every lookup throw
    `ArithmeticException` / `DateTimeException`.
- `kirc update` no longer leaves a partial `.kirc-update-*.tmp` download next to the binary when it is interrupted
  (Ctrl+C, SIGTERM), and removes leftovers of killed updates before downloading.

## [2.0.0-RC4] - 2026-12-06

### Changed

- The release fat JAR is named `kirc.jar`, and an `install.sh` script installs the CLI.

### Fixed

- The CLI embeds its version (`git.properties`) reliably and fails the build when it is missing.

## [2.0.0-RC3] - 2026-12-06

### Added

- `kirc update` updates the CLI in place from GitHub Releases: it picks the native asset for the OS and CPU (or the
  fat JAR), compares versions (`--pre` for prereleases), verifies the `.sha256` before atomically replacing the
  binary, and supports `--check`, `--force` and `--quiet`.

### Changed

- TLS setup (`SSLContext`, trust managers, PEM loading) uses the ayza library.

## [2.0.0-RC2] - 2026-12-06

### Added

- `kirc inspect` shows the `org.opencontainers.image.*` metadata (title, description, version, revision, source, url,
  documentation, licenses, vendor) and the maintainer, full copyable digests in the manifest tree, and classified
  attestations (`sbom`, `provenance`, `cache`, `signature`).

### Fixed

- `kirc-reactor` shuts down the archive scheduler gracefully when opening an archive fails.

## [2.0.0-RC1] - 2026-12-05

kirc 2 is a rewrite and not compatible with 1.x: see the [migration guide](docs/migration-v1-to-v2.md). The 1.x line
is maintained on release branches; the design is described in [docs/v2-plan.md](docs/v2-plan.md).

### Highlights

- One blocking client for Java (virtual threads) and Kotlin, with facades of the same methods for coroutines
  (`kirc-coroutines`, `RegistryClient.suspending()`) and Project Reactor (`kirc-reactor`, `RegistryClient.reactive()`)
  that run the core on virtual threads they own; cancellation and interrupts abort the HTTP exchanges.
- Behaves like the Docker daemon: reference normalization, Basic / Bearer / anonymous / refresh-token auth,
  `config.json` with credential helpers, insecure registries, push and pull digests equal to `docker push`/`pull`.
- High-level operations: resolve (nested indexes, attestations, containerd platform matching), pull into OCI layouts,
  push, registry-to-registry copy with cross-repository mount and referrers, export and import of `docker save`
  archives (Docker 25+, OCI, legacy; tar, tar.gz, tar.zst; zstd layers), parallel transfers, progress events.
- Java-friendly API: the client is built with `RegistryClient.builder()`, and operation options are typed trailing
  varargs (`pull(ref, dir, PlatformFilter.all(), TransferOption.parallelism(4))`).
  - Sealed `PullOption`, `PushOption`, `CopyOption`, `ExportOption`, `TransferOption` and `ArchiveOption` with static
    factories and constants (`CopyOption.INCLUDE_REFERRERS`, `CopyOption.destinationClient(client)`,
    `ArchiveOption.maxEntries(n)`, …).
  - Two options of one kind are an `IllegalArgumentException`.
- `kirc-kotlin` (opt-in, blocking Kotlin): `RegistryClient { … }` configuration DSL and named arguments for the
  operations' options; `kirc-coroutines` builds on it (`SuspendingRegistryClient { … }`, named options and a suspending
  progress lambda run in the caller's coroutine context).
- Digests are always verified; layers are never held in memory, proven with multi-GiB images and a 48 MiB heap.
- GraalVM native image without any reachability metadata, proven by running the test suite natively and by a
  reflection guard (`reflectionGuard`) over the JVM tests under the tracing agent.
- `kirc-testing`: Testcontainers `RegistryContainer` (anonymous, Basic with generated htpasswd, token auth with
  `docker_auth` and a generated key, for `registry:2` and `registry:3`) and `ImageFixture` (small random images,
  multi-platform indexes).
- Sample native CLI (`samples/native-cli`, not published) with resolve, pull, push, export, import, copy, tags and
  login, built with `nativeCompile` and smoke-tested in CI.

### Changed

- New modules `kirc`, `kirc-kotlin`, `kirc-coroutines`, `kirc-reactor` and `kirc-testing` replace `kirc-core`,
  `kirc-image`, `kirc-suspending`, `kirc-blocking` and `kirc-reactive`; published on JitPack as
  `com.github.cmdjulian.kirc:<module>`.
- JDK 25 baseline; the JDK `HttpClient` (a small pool of clients for parallel transfers) replaces Ktor, and kotlinx
  serialization replaces Jackson. Dependencies are kotlinx-serialization-json, commons-compress, aircompressor,
  kotlin-logging and slf4j-api.
- Logging through kotlin-logging over SLF4J 2 (any SLF4J provider: Logback, Log4j2, …): HTTP exchanges at DEBUG on
  `de.cmdjulian.kirc.http`, ignored credential helpers at WARN on `de.cmdjulian.kirc.docker`.
- New model in `de.cmdjulian.kirc.model`: `ImageReference` with the Docker CLI's normalization, `Digest` with
  verifying streams, `Platform` with containerd's normalization and `PlatformMatcher`, `ImageManifest`, `ImageIndex`,
  `ManifestResponse` (original bytes, lazy parsing), `ImageConfig`; one sealed `KircException` hierarchy.
- References, tags, digests and platforms are passed typed, with one way to create each from a `String`:
  `ImageReference.parse`, `RepositoryRef.parse`, `Tag(…)`, `Digest.parse`, `Platform.parse`. No operation, facade,
  `kirc-kotlin` extension or `kirc-testing` helper has a `String` overload for them (`withTag(String)`,
  `images().pull(String, …)`, `PushOption.mountFrom(String)`, `ImageFixture.multiPlatform(String…)` are gone).
- High-level image operations in `de.cmdjulian.kirc.image` (`RegistryClient.images()`): `resolve`, `resolveAll`,
  `exists`, `manifestDigest`, `config`, `deleteManifest`, `pull`, `push`, `copy`, `export`; archives in
  `de.cmdjulian.kirc.archive` (`ImageArchive`).
- Uncompressed `docker save` layers are compressed with gzip while they are pushed (like `docker push`), zstd on
  request.
- An archive push compresses at most two layers with zstd at once (each encoder buffers 8 MiB).
- Tests: Kotlin tests use kotest assertions on JUnit 5; the Java API is covered by a few Java tests
  (`KircJavaApiTest`, `KircJavaLowLevelApiTest`, virtual threads, pinning, Reactor and Testcontainers from Java)
  instead of one per area; Docker parity runs in Testcontainers (`docker:dind`, both image stores); ktlint checks the
  Kotlin sources (`ktlintCheck`, in CI). See [docs/test-plan.md](docs/test-plan.md).

### Removed

- `ContainerImageClient` / `toImageClient`, `ImageExtractor`, `RegistryCredentials`, `UploadMode`, the
  `RegistryException.ClientException` hierarchy and the bundled GraalVM reflection hints (none are needed).

## [1.7.0] - 2026-11-05

### Added

- `ImageExtractor.metadata(platform)` resolves the index, the manifest for a platform, its config and `manifest.json`
  in a single read of the archive, independent of the tar entry order; the other `ImageExtractor` methods read the
  archive from the start on every call.

## [1.6.1] - 2026-10-29

### Added

- `ImageExtractor.index(digest)` reads a nested image index from an image archive.

### Changed

- `ImageExtractor.manifest(index, platform)` resolves the manifest matching a platform (default: current platform),
  following nested image indexes and skipping attestation manifests; it throws `KircException.PlatformNotMatching` if
  none matches.

### Fixed

- `ImageExtractor.blob(digest)` returns the raw blob bytes instead of failing to deserialize them as JSON.

## [1.6.0] - 2026-10-02

### Changed

- Dependency updates, including Ktor 3; 1.6.0 requires kotlinx-coroutines 1.11.

### Fixed

- The POM declares the MIT license, matching the `LICENSE` file.

## [1.5.2] - 2026-10-30

### Fixed

- Backport of the 1.6.1 `ImageExtractor` fixes (nested image indexes, raw blob bytes) for consumers that cannot move
  to 1.6.x yet.

## [1.5.1] - 2026-04-07

### Fixed

- Gradle module metadata is disabled on JitPack, so transitive dependencies resolve.

## [1.5.0] - 2026-03-26

### Fixed

- Blob stream downloads handle content longer than ~2 GB.

## [1.4.0] - 2026-01-28

Preceded by the prereleases 1.4.0-alpha (2025-12-17) to 1.4.0-alpha.4 (2026-01-23).

### Added

- Switching between streamed and chunked upload modes for image upload.

### Changed

- Replaced the Fuel HTTP library with the Ktor HTTP client.
- Error handling improvements.
- Improved logging.
- Improved Basic / Bearer authentication handling.

### Fixed

- Problems related to the Fuel library.
- The config can be retrieved with either a single manifest or a manifest list reference (matches the current
  platform).

## [1.3.5] - 2025-12-11

### Changed

- Parallel blob uploads are limited with a semaphore; dependency updates.

## [1.3.4] - 2025-12-10

### Added

- Support for nested manifests, e.g. an index containing another index (aka list image).

### Fixed

- Chunked image upload.

## [1.3.3] - 2025-10-17

### Fixed

- Chunked image upload is faster.

## [1.3.2] - 2025-10-01

### Fixed

- Build integration.

## [1.3.1] - 2025-10-01

### Changed

- At most 3 blobs are uploaded at the same time.

### Fixed

- Image extractor.

## [1.3.0] - 2025-08-21

### Added

- Image upload.
- Image download.

[Unreleased]: https://github.com/cmdjulian/kirc/compare/v2.3.0...HEAD
[2.3.0]: https://github.com/cmdjulian/kirc/compare/v2.2.0...v2.3.0
[2.2.0]: https://github.com/cmdjulian/kirc/compare/v2.1.5...v2.2.0
[2.1.5]: https://github.com/cmdjulian/kirc/compare/v2.1.4...v2.1.5
[2.1.4]: https://github.com/cmdjulian/kirc/compare/v2.1.3...v2.1.4
[2.1.3]: https://github.com/cmdjulian/kirc/compare/v2.1.2...v2.1.3
[2.1.2]: https://github.com/cmdjulian/kirc/compare/v2.1.1...v2.1.2
[2.1.1]: https://github.com/cmdjulian/kirc/compare/v2.1.0...v2.1.1
[2.1.0]: https://github.com/cmdjulian/kirc/compare/v2.0.0...v2.1.0
[2.0.0]: https://github.com/cmdjulian/kirc/compare/v2.0.0-RC7...v2.0.0
[2.0.0-RC7]: https://github.com/cmdjulian/kirc/compare/v2.0.0-RC6...v2.0.0-RC7
[2.0.0-RC6]: https://github.com/cmdjulian/kirc/compare/v2.0.0-RC5...v2.0.0-RC6
[2.0.0-RC5]: https://github.com/cmdjulian/kirc/compare/v2.0.0-RC4...v2.0.0-RC5
[2.0.0-RC4]: https://github.com/cmdjulian/kirc/compare/v2.0.0-RC3...v2.0.0-RC4
[2.0.0-RC3]: https://github.com/cmdjulian/kirc/compare/v2.0.0-RC2...v2.0.0-RC3
[2.0.0-RC2]: https://github.com/cmdjulian/kirc/compare/v2.0.0-RC1...v2.0.0-RC2
[2.0.0-RC1]: https://github.com/cmdjulian/kirc/compare/v1.7.0...v2.0.0-RC1
[1.7.0]: https://github.com/cmdjulian/kirc/compare/v1.6.1...v1.7.0
[1.6.1]: https://github.com/cmdjulian/kirc/compare/v1.6.0...v1.6.1
[1.6.0]: https://github.com/cmdjulian/kirc/compare/v1.5.1...v1.6.0
[1.5.2]: https://github.com/cmdjulian/kirc/compare/v1.5.1...v1.5.2
[1.5.1]: https://github.com/cmdjulian/kirc/compare/v1.5.0...v1.5.1
[1.5.0]: https://github.com/cmdjulian/kirc/compare/v1.4.0...v1.5.0
[1.4.0]: https://github.com/cmdjulian/kirc/compare/v1.3.5...v1.4.0
[1.3.5]: https://github.com/cmdjulian/kirc/compare/v1.3.4...v1.3.5
[1.3.4]: https://github.com/cmdjulian/kirc/compare/v1.3.3...v1.3.4
[1.3.3]: https://github.com/cmdjulian/kirc/compare/v1.3.2...v1.3.3
[1.3.2]: https://github.com/cmdjulian/kirc/compare/v1.3.1...v1.3.2
[1.3.1]: https://github.com/cmdjulian/kirc/compare/v1.3.0...v1.3.1
[1.3.0]: https://github.com/cmdjulian/kirc/releases/tag/v1.3.0
