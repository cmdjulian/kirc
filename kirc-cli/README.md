# kirc CLI

**One fast binary for everything you do with container images and registries:** inspect, explore, copy, mirror,
tag, mutate, diff, analyze, scan and verify images, across registries, OCI layouts, `docker save` archives, and the
Docker daemon.

- It replaces `skopeo`, `crane`, `dive`, most of `oras`, and the inspection parts of `cosign`, `syft`, `grype` and
  `container-diff`.
- It ships as a single ~48 MB GraalVM native executable with no JVM, no daemon, and no runtime dependencies.

<!-- site:skip -->
**Full documentation:** **[cmdjulian.github.io/kirc](https://cmdjulian.github.io/kirc/)**
<!-- /site:skip -->

![kirc dive: interactive layer explorer](../docs/images/kirc-dive.gif)

<sub>`kirc dive postgres:17`: layers, per-layer file tree diff, live filtering, image efficiency, and wasted space.</sub>

## Install

Pick a package manager, the install script, the container image, or a binary from the releases page.

### Package managers

```shell
brew install cmdjulian/tap/kirc                                         # macOS / Linux (Homebrew)
scoop bucket add cmdjulian https://github.com/cmdjulian/scoop-bucket    # Windows (Scoop)
scoop install kirc
mise use -g ubi:cmdjulian/kirc                                          # Linux / macOS / Windows (mise)
```

### Install script

```shell
curl -fsSL https://raw.githubusercontent.com/cmdjulian/kirc/main/scripts/install.sh | sh
```

The script installs to `~/.local/bin/kirc`; pipe it to `sudo sh` instead to install to `/usr/local/bin/kirc`.

- It always checks the download against its `.sha256` and stops when it cannot (no `sha256sum`/`shasum`, checksum not
  downloadable), unless `KIRC_INSECURE_SKIP_VERIFY=1` is set.
- It also verifies the build provenance (see [Verifying downloads](#verifying-downloads)) when `gh` is installed and
  logged in.

### Container image

The `cmdjulian/kirc` image on Docker Hub runs the native binary on a distroless base as a non-root user.

- Platforms: linux/amd64 and linux/arm64; tags `<version>` and `latest`.
- `ghcr.io/cmdjulian/kirc` is the same image.
- The user's home is `/home/nonroot`.

```shell
docker run --rm -it cmdjulian/kirc inspect docker.io/library/alpine             # -t: colored output, -i: prompts and dive
docker run --rm -v ~/.docker/config.json:/home/nonroot/.docker/config.json:ro \
  cmdjulian/kirc ls registry.example.com/team/app                               # reuse your registry logins
docker run --rm --user "$(id -u):$(id -g)" -v "$PWD:/work" -w /work \
  cmdjulian/kirc copy docker.io/library/alpine alpine.tar                       # read/write files in the current directory
docker run --rm --user root -v /var/run/docker.sock:/var/run/docker.sock \
  cmdjulian/kirc copy docker.io/library/alpine docker-daemon:alpine:latest       # docker-daemon transport
```

- **Credentials**: credential helpers (`credsStore`, for example Docker Desktop's keychain) are not in the image. In
  CI, pass credentials with `-e DOCKER_AUTH_CONFIG`; a `--rm` container forgets a `kirc login`.
- **Colors** default to 256 (`TERM=xterm-256color`). Add `-e COLORTERM=truecolor` for full color, and leave out `-t`
  (or use `--json`) for plain output.

From 2.1.5 on, the image carries a signed build provenance in both registries, plus BuildKit provenance and an SBOM
(listed on Docker Hub and by Docker Scout):

```shell
# Docker Hub
gh attestation verify oci://docker.io/cmdjulian/kirc:2.3.0 --repo cmdjulian/kirc
docker buildx imagetools inspect cmdjulian/kirc:2.3.0 --format '{{json .Provenance}}'
docker buildx imagetools inspect cmdjulian/kirc:2.3.0 --format '{{json .SBOM}}'
docker scout sbom cmdjulian/kirc:2.3.0

# ghcr.io
gh attestation verify oci://ghcr.io/cmdjulian/kirc:2.3.0 --repo cmdjulian/kirc
```

### Manual download

Grab a build from the [GitHub Releases page](https://github.com/cmdjulian/kirc/releases):

| Asset | Runs on |
|---|---|
| `kirc-linux-amd64` | native binary, fully static (musl): any Linux, including Alpine and distroless |
| `kirc-linux-arm64` | native binary, any Linux with glibc 2.34+ (not Alpine) |
| `kirc-darwin-arm64`, `kirc-windows-amd64.exe` | native binaries, nothing else needed |
| `kirc-jvm` | single-file executable for Linux/macOS, Java 25+ |
| `kirc.jar` | `java -jar kirc.jar …`, Java 25+ |

### Verifying downloads

Every release asset can be checked against a signed checksum list, a signed build provenance and a cosign signature.

- Every asset has a `.sha256` checksum, and `checksums_sha256.txt` lists them all.
- The GPG signature `checksums_sha256.txt.asc` covers every asset:

```shell
gpg --verify checksums_sha256.txt.asc checksums_sha256.txt
sha256sum --check --ignore-missing checksums_sha256.txt
```

From 2.1.5 on, every asset also carries a signed build provenance: it proves the file was built by kirc's release
workflow from the tagged commit ([GitHub CLI](https://cli.github.com) needed):

```shell
gh attestation verify kirc-linux-amd64 --repo cmdjulian/kirc
```

Every asset also carries a keyless [cosign](https://github.com/sigstore/cosign) signature bundle
(`<asset>.sigstore.json`): a Sigstore Fulcio certificate and Rekor transparency log entry, issued for this
repository's release workflow (`release.yml`, run from a release tag or, for the monthly release, from `main`).
Verify one with:

```shell
cosign verify-blob kirc-linux-amd64 \
  --bundle kirc-linux-amd64.sigstore.json \
  --certificate-identity-regexp '^https://github\.com/cmdjulian/kirc/\.github/workflows/release\.yml@refs/(tags/v.+|heads/main)$' \
  --certificate-oidc-issuer 'https://token.actions.githubusercontent.com'
```

### Updating

`kirc update` replaces whichever variant you run (native, `kirc-jvm` or the JAR). When the installed file is not
writable, it tells you to re-run it with `sudo`.

```shell
kirc update --check     # is a newer release available?
kirc update             # install it
```

- It checks the download against its `.sha256` and refuses a release without one unless you pass
  `--insecure-skip-verify`.
- The container image is updated by pulling a newer tag instead.

## Quick tour

The most common commands at a glance, grouped like the [Commands](#commands) reference.

```shell
# Explore
kirc dive alpine:3.21                                # interactive layer explorer (TUI)
kirc inspect alpine:3.21                             # manifest tree, layer waterfall, config, labels, env, attestations
kirc inspect --platform linux/arm64 nginx:1.27       # one platform of a multi-arch index
kirc ls docker.io/library/alpine --limit 10          # newest SemVer tags with sizes, platforms and layer counts
kirc ls registry.example.com --wide                  # catalog with tag counts, latest digest, platforms, size, created
kirc ls nginx --digest sha256:...                    # which version tags point to the same image as latest
kirc inspect --uncompressed-size nginx:1.27          # unpacked layer sizes, estimated without downloading layers
kirc diff nginx:1.26 nginx:1.27                      # size, metadata and package changes (-t all for everything)
kirc diff -t files --sort size nginx:1.26 nginx:1.27 # file changes as a tree, largest first (--depth N, --limit N per dir)
kirc diff -t file=/etc/nginx/nginx.conf nginx:1.26 nginx:1.27  # unified diff of one file (repeatable, combinable)
kirc analyze packages alpine:3.21 [NAME]             # packages detected from the layers (--layer N, --format)
kirc analyze files alpine:3.21 /etc                  # a directory as a tree with owners and sizes (--depth N); or a glob: '**/*.conf'
kirc analyze file alpine:3.21 /etc/passwd            # print one file (symlinks followed; --layer N, --json)

# Supply chain
kirc artifact list ghcr.io/org/app:1.0              # attestations, referrers, cosign tags, inline cache
kirc artifact show ghcr.io/org/charts:1.0.0          # what an artifact is: kind, files, config, annotations
kirc artifact cat ghcr.io/org/app@sha256:... [FILE]  # print one file of an artifact
kirc artifact pull ghcr.io/org/charts:1.0.0 out/     # its files into a directory (- = a tar on stdout)
kirc artifact pull ghcr.io/stefanprodan/charts/podinfo:6.7.1 .   # a Helm chart: ./podinfo-6.7.1.tgz
kirc artifact push ghcr.io/org/bundle:1 a.yaml:application/yaml b.txt   # files as one artifact
kirc artifact push --subject registry.example.com/team/app:1.0 registry.example.com/team/app sbom.json:application/spdx+json
kirc artifact rm ghcr.io/org/app@sha256:...          # delete an attached artifact (not BuildKit attestations)
kirc artifact cache ghcr.io/org/app:buildcache       # a BuildKit cache, or the inline cache of an image
kirc artifact sbom ghcr.io/org/app:1.0 openssl       # the attached SBOM (fails if none: use analyze packages)
kirc artifact sbom ghcr.io/org/app:1.0 --format cyclonedx > sbom.json
kirc scan alpine:3.21 --severity high --fail-on critical   # known vulnerabilities (OSV; NVD for Java runtimes)
kirc scan alpine:3.21 --cve CVE-2024-6119            # is this image affected by one CVE?
kirc artifact provenance ghcr.io/org/app:1.0         # SLSA provenance, base images and whether they are current
kirc verify ghcr.io/org/app:1.0                      # cosign signatures (keyless), shows who signed
kirc verify ghcr.io/org/app:1.0 \
  --certificate-identity-regexp '^https://github.com/org/app/' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com

# Move & change
kirc copy alpine:3.21 registry.example.com/mirror/alpine:3.21
kirc copy alpine:3.21 oci:./alpine-layout --platform linux/amd64,linux/arm64
kirc copy alpine:3.21 alpine.tar.zst                 # docker load-able archive, zstd compressed
kirc copy docker-daemon:myapp:dev registry.example.com/team/myapp:dev
kirc sync --src docker --dest docker ghcr.io/org/app mirror.example.com/app --tag-regex '^v5\.'
kirc tag registry.example.com/team/app:1.0 latest
kirc mutate --label org.example=yes --env FOO=bar registry.example.com/team/app:1.0
kirc mutate --strip-inline-cache ghcr.io/org/app:1.0  # drop the inline cache from the config
kirc mutate --strip-attestations=sbom ghcr.io/org/app:1.0   # drop BuildKit SBOMs (all: no value)
kirc mutate --remove-platform linux/arm64 --remove-label org.example ghcr.io/org/app:1.0
kirc index create registry.example.com/team/app:multi \
  registry.example.com/team/app:amd64 registry.example.com/team/app:arm64
kirc delete registry.example.com/team/app:old

# Housekeeping & integration
kirc login registry.example.com          # reuses stored credentials, prompts if needed
echo "$TOKEN" | kirc login -u ci registry.example.com
kirc system cache ls                     # the local blob cache: usage bar against the limit, largest blobs, path
kirc system cache prune --all            # empty it (without --all: down to the limit)
kirc system config show                  # persistent defaults (platform, cache.max, parallelism, ...)
kirc system config set platform linux/amd64
kirc mcp --read-only                     # serve kirc to AI agents as an MCP server over stdio
kirc update --check
kirc skill install                       # agent skill for Claude Code, Codex, Cursor, ...
kirc completion zsh
```

Run `kirc --help` or `kirc <command> --help` for every option. Which registry gets which credentials is explained
under [Credentials](#credentials).

<details>
<summary>CLI demos: <code>help &amp; version</code>, <code>inspect</code>, <code>ls --wide</code>, and <code>copy</code></summary>

**`kirc version` & `kirc --help`: version banner, live runtime info & command overview**

![kirc help and version demo](../docs/images/kirc-help.gif)

**`kirc inspect`: manifest tree, layer waterfall, labels & annotations**

![kirc inspect demo](../docs/images/kirc-inspect.gif)

**`kirc ls --wide`: tags, platforms, digests & per-tag metadata**

![kirc ls --wide demo](../docs/images/kirc-ls.gif)

**`kirc copy`: parallel multi-blob transfer with live progress**

![kirc copy demo](../docs/images/kirc-copy.gif)

<sub>Recorded with <a href="https://github.com/charmbracelet/vhs">VHS</a> from <code>docs/demos/*.tape</code> via <code>./docs/demos/record.sh</code>.</sub>

</details>

## Commands

Every command at a glance; the sections below give the subcommands, the main options and an example.

| Command | Purpose |
|---|---|
| [`dive`](#dive) | Interactive layer explorer with efficiency and wasted space |
| [`inspect`](#inspect) | Manifest tree, layer waterfall, labels and config of an image |
| [`ls`](#ls) | List a registry catalog or a repository's tags |
| [`diff`](#diff) | Compare two images: sizes, metadata, packages, files |
| [`analyze`](#analyze) | Packages, directories and files inside an image's layers |
| [`artifact`](#artifact) | Discover, read, push and remove attached artifacts |
| [`scan`](#scan) | Known vulnerabilities of an image's packages (OSV, NVD) |
| [`verify`](#verify) | Verify cosign signatures and attestations |
| [`copy`](#copy) | Copy images between any two transports |
| [`sync`](#sync) | Mirror all tags of a repository |
| [`tag`](#tag) | Add a tag to an existing image without pulling it |
| [`mutate`](#mutate) | Change config, labels, layers or platforms of an image |
| [`index create`](#index-create) | Build a multi-platform index from images |
| [`delete`](#delete) | Delete an image from a registry or the Docker daemon |
| [`login`, `logout`](#login-logout) | Store or remove registry credentials, like `docker login` |
| [`system`](#system) | Manage the local blob cache and the config file |
| [`mcp`](#mcp) | Serve kirc to AI agents as an MCP server |
| [`skill`](#skill) | Install the kirc agent skill for coding agents |
| [`update`](#update) | Self-update from GitHub Releases |
| [`version`](#version) | Version and runtime info |
| [`completion`](#completion) | Shell completion for bash, zsh and fish |

Most commands accept `--json` for tooling, `-q` to silence progress, and `--dry-run` where they change something;
see [Output, progress & exit codes](#output-progress--exit-codes) for the details.

### Explore

Read images without pulling them: metadata first, layers only when a command needs them.

#### `dive`

Interactive layer explorer: a per-layer file tree with added, modified and removed files, image efficiency and
wasted space.

- `--json` prints the layer and efficiency analysis for tooling.
- Alias: `kirc explore`.

```shell
kirc dive postgres:17
```

#### `inspect`

Shows an image: manifest tree with full digests and tagged attestation kinds, OCI labels, and a layer size waterfall
next to the build commands.

- Works on registries, archives, `oci:` and `docker-daemon:`. Attestations, signatures and other artifacts are
  rejected with a pointer to `artifact sbom`, `artifact provenance`, `artifact show` or `verify`.
- Uses the whole terminal width; narrow terminals drop the waterfall, created, share and stage columns first.
- Layer commands are cut after three lines unless `--wide`.
- `--uncompressed-size` estimates unpacked sizes without downloading layers.
- `--platform` picks one platform of a multi-arch index.
- `--json` is Skopeo `inspect` compatible; `--plain`, `--raw`, `--config`, `--digest` and `--referrers` print other
  views.

```shell
kirc inspect --platform linux/arm64 nginx:1.27
```

#### `ls`

Lists a registry catalog or a repository's tags with sizes, platforms and layer counts.

- A tag that is no image shows its kind instead of a platform, e.g. `helm`.
- `--tag-regex` filters tags; `--limit` caps how many tags get metadata; `--wide` adds labels, annotations and env.
- `--digest` finds the tags pointing to an image; the newest 250 tags are checked unless `--all`.
- The `sha256-*` tags that cosign and the referrers fallback attach to images are hidden unless `--attached-tags`.
- `--json`, `--plain` or `-1` for scripts. `kirc list-tags` is an alias for `ls --json`.

```shell
kirc ls docker.io/library/alpine --limit 10
```

#### `diff`

Compares two images like container-diff and prints a static report.

- `-t` picks what to compare, repeatable: `size`, `metadata`, `history`, `layers`, `packages`, `files` or `all`.
  The default is size, metadata and packages; packages always come from the layers.
- `-t file=PATH` adds the unified diff of one file.
- File changes are drawn as a tree under a legend and column headers: size, Δ, path, then mode, owner and link
  changes.
- `--sort name` (default) or `--sort size`; `--depth N` caps the tree depth.
- `--limit N`: rows per section, and entries per directory in the tree (default 30, `0` = all).
- Uncompressed sizes are exact when the layers are read, else estimated; layers that fail are named.
- `--json` prints a flat list for tooling.

```shell
kirc diff -t files --sort size nginx:1.26 nginx:1.27
```

#### `analyze`

Shows what is in an image's layers, one subcommand per output. Layers are read from the top and only as far as
needed.

- `packages IMAGE [NAME]`: packages detected from apk, dpkg, rpm, Java archives, npm, Python and Go binaries, never
  from an attached SBOM.
  - Java runtimes are found by their JDK/JRE `release` files, with vendor, CPE and a `pkg:generic/openjdk` purl;
    runtimes that an OS package installed are left to that package.
  - Options: `--layer` (number or digest), `--format` (`table`, `plain` or `cyclonedx`), `--plain`, `--json`.
- `files IMAGE [PATH]`: a directory as a tree with mode, uid:gid and sizes, or a glob.
  - Options: `--depth N`, `--layer`, `--sort name` or `--sort size`, `--limit` (entries per directory), `--plain`,
    `--json`.
- `file IMAGE PATH`: one file byte for byte (symlinks followed), or `--json` with mode, size and layer.
  - Options: `--layer`, `--max-bytes`.

```shell
kirc analyze files alpine:3.21 '**/*.conf'
```

### Supply chain

Attestations, SBOMs, provenance, vulnerabilities and signatures, read straight from the registry.

#### `artifact`

Shows what is attached to an image, and any other OCI artifact, without pulling it.

- Every subcommand takes `--json`; `push` and `rm` also take `--dry-run`.

- `list IMAGE`: BuildKit attestations, OCI referrers, cosign `.sig`/`.att` tags and the inline cache.
- `show REFERENCE`: the kind (SBOM, provenance, Helm chart, Docker model, BuildKit cache, ...), files, config fields,
  annotations and subject.
- `cat REFERENCE [FILE]`: one file by title, position or digest prefix. A file inside a tar layer, such as a Helm
  chart's, is found by its path or a unique end of it (`values.yaml`).
- `pull REFERENCE [DEST]`: the files into a directory, or `-` for a tar on stdout.
  - Digests are verified; `--overwrite` replaces existing files.
  - A Helm chart's files are named `<name>-<version>.tgz` and `.tgz.prov`, like `helm package` does.
- `push REFERENCE FILE[:TYPE]...`: one artifact of the files, with `--artifact-type`, `--config` and `--annotation`.
  - `--subject IMAGE` (with `--platform`) attaches it as an OCI 1.1 referrer, using the `sha256-<digest>` tag on
    registries without the referrers API.
- `rm REFERENCE`: deletes an artifact and its referrers tag entry; images and BuildKit attestations are refused.
- `sbom IMAGE [NAME]`: the attached SPDX or CycloneDX SBOM.
  - Looked up in this order: BuildKit attestation, verified cosign attestation or Sigstore bundle, OCI referrer. A
    signed one whose signature does not verify is used only as the last resort, and flagged.
  - Without one, it fails with a hint to `analyze packages`.
  - `--format` is `table`, `plain` or `cyclonedx`.
- `cache REFERENCE`: a BuildKit registry cache, or the inline cache in an image config: records, layers with size and
  creation time, total size.
- `provenance IMAGE`: the SLSA builder, source, build args, and the materials.
  - Each material has a role (`base-image`, `build-stage`, `image`, `frontend`, `build-tool`, `source`, `file`), and
    kirc checks whether the base image and build stages still match their tag.
  - Found like `sbom`, with its `signature` state: `verified`, `unsigned`, or `unverified` with a warning.
  - `--plain` prints lines.

```shell
kirc artifact provenance ghcr.io/org/app:1.0
```

#### `scan`

Finds known vulnerabilities of the image's packages and prints severity counts and findings with fixed versions,
each labelled with its source.

- Packages come from the attached SBOM, else from the layers; `--generate` always reads the layers.
- Sources: [OSV](https://osv.dev), and the [NVD](https://nvd.nist.gov) by CPE for packages OSV does not track (Java
  runtimes). `--source` is `osv`, `nvd` or `all` (default).
- Filters: `--cve` checks one CVE, `--severity`, `--fixable`, `--package`.
- `--fail-on` gates CI across both sources. Findings of unknown severity count towards every threshold, and a
  `--severity` filter says how many it hid. OSV records without a severity are rated by their GitHub, CVE or Bitnami
  aliases.
- NVD allows 5 requests per 30 seconds, 50 with an API key in the `scan.nvdApiKey` config key. A refused request
  leaves a note instead of failing the scan.
- NVD answers are cached for a day in the `nvd` folder next to the blob cache (see [Location](#location)), or in
  `scan.nvdCacheDir`.
- `scan.osvUrl` and `scan.nvdUrl` point at mirrors (see [Config file](#config-file)).
- Live progress on a terminal; `--plain` and `--json` for scripts.

```shell
kirc scan alpine:3.21 --severity high --fail-on critical
```

#### `verify`

Verifies cosign signatures and attestations, keyless against Fulcio and Rekor, or with `--key`. Exits 1 unless
verified.

- Formats: the cosign tag scheme, and Sigstore bundles v0.1 to v0.3 as referrers.
- Transparency log: Rekor v1 entries with SET or inclusion proof, Rekor v2 entries with a checkpoint and an RFC 3161
  timestamp.
- Pin the signer with `--certificate-identity` or `--certificate-identity-regexp`, and `--certificate-oidc-issuer` or
  `--certificate-oidc-issuer-regexp`.
- `--trusted-root` replaces the embedded Sigstore public-good root.
- `--plain` and `--json` for scripts.

```shell
kirc verify ghcr.io/org/app:1.0 --certificate-oidc-issuer https://token.actions.githubusercontent.com
```

### Move & change

Copy, mirror and rewrite images. Every command here takes `--dry-run` and `--json`.

#### `copy`

Copies images between any two transports (see [Transports & piping](#transports--piping)), with platform selection
and parallel blob transfers.

- `--platform` selects platforms; `-a`/`--all` copies every platform of an index.
- `--include-referrers` copies OCI 1.1 referrers (attestations, SBOMs, signatures), registry to registry only.
- Archive options: `--format`, `--dest-compress`, `--dest-compress-format` (see [Piping](#piping)).
- Without a terminal it prints one receipt line: `Copied SRC -> DEST (1 manifest, 3 blobs, 3.2 MiB transferred)`.

```shell
kirc copy alpine:3.21 oci:./alpine-layout --platform linux/amd64,linux/arm64
```

#### `sync`

Mirrors all tags of a repository.

- `--tag-regex` filters the tags.
- Without a terminal it prints a `Synced N tags ...` line.

```shell
kirc sync --src docker --dest docker ghcr.io/org/app mirror.example.com/app --tag-regex '^v5\.'
```

#### `tag`

Adds a tag to an existing image without pulling it.

```shell
kirc tag registry.example.com/team/app:1.0 latest
```

#### `mutate`

Changes an image's config and layers and pushes a new image digest, or nothing when the image already had these
settings.

- Set: `--label`, `--env`, `--annotation`, `--entrypoint`, `--cmd`; `--append` adds a layer.
  `--entrypoint` and `--cmd` take a JSON array or comma separated words.
- Remove: `--remove-label`, `--remove-env`, `--remove-annotation`, `--remove-platform`.
- Strip: `--strip-inline-cache` (the BuildKit inline cache), `--strip-attestations` (all BuildKit attestations, or
  `=sbom` / `=provenance`).
- `-t` writes to another reference instead of overwriting the image.
- Every other config field is kept, and the change is recorded in the config history.
- On a multi-platform image it changes one platform (this machine's, or `--platform`) and pushes a new index in which
  only that entry is replaced; BuildKit attestations of the replaced image are dropped.

```shell
kirc mutate --label org.example=yes --env FOO=bar registry.example.com/team/app:1.0
```

#### `index create`

Builds a multi-platform OCI index from images and indexes.

- Multi-platform sources contribute all their manifests; `--platform` selects some.
- A platform may come from one source only.

```shell
kirc index create registry.example.com/team/app:multi registry.example.com/team/app:amd64 registry.example.com/team/app:arm64
```

#### `delete`

Deletes an image from a registry (by tag or digest) or from the Docker daemon.

- A tag is deleted alone where the registry supports it (OCI distribution 1.1).
- A registry that deletes by digest only would take every tag of that digest along, so kirc refuses unless
  `--all-tags`; `--dry-run` names those tags.

```shell
kirc delete registry.example.com/team/app:old
```

### Housekeeping & integration

Credentials, local state, agents, updates and the shell.

#### `login`, `logout`

Work like `docker login` and `docker logout`.

- `login` tries stored credentials first, otherwise prompts or reads the password from piped stdin
  (`--password-stdin`).
- `logout --all` removes the credentials of every registry.
- `--json` receipts; the global `--no-input` fails instead of prompting.

```shell
echo "$TOKEN" | kirc login -u ci registry.example.com
```

#### `system`

Local housekeeping; every subcommand takes `--json`.

- `cache ls`: the blob cache's usage against the limit, the largest blobs and the path.
- `cache prune`: shrinks the cache down to the limit; `--all` empties it.
- `config show`, `get KEY`, `set KEY VALUE`, `unset KEY`, `init`: the persistent settings in `config.json`
  (see [Config file](#config-file)).

```shell
kirc system config set cache.max 20G
```

#### `mcp`

Serves kirc's operations to AI agents as MCP tools over stdio.

- `--read-only` exposes only the read-only tools: no copy, sync, tag, delete, mutate or push.
- The write tools each accept `dryRun`.
- Credentials come from the Docker config and credential helpers, as for the other commands; logs go to stderr.
- Claude Code: `claude mcp add kirc -- kirc mcp`. Claude Desktop, Cursor and others:
  `{ "mcpServers": { "kirc": { "command": "kirc", "args": ["mcp"] } } }`.

```shell
claude mcp add kirc -- kirc mcp --read-only
```

#### `skill`

Manages the built-in [agent skill](../.agents/skills/kirc/SKILL.md) for coding agents.

- `install`: for the detected coding agents; asks which agents, user or project scope, symlink or copy.
  Options: `--agent`, `--all-detected`, `--scope`, `--mode`, `--yes`, `--dry-run`, `--json`.
- `uninstall` removes it (`--dry-run` prints the plan); `show` prints it.

```shell
kirc skill install
```

#### `update`

Self-update from GitHub Releases; see [Updating](#updating).

- `--check` only reports whether a newer version exists; `--json` for scripts.

```shell
kirc update --check
```

#### `version`

Prints version and runtime info; `--json` for scripts.

```shell
kirc version
```

#### `completion`

Prints a shell completion script for bash, zsh or fish.

```shell
kirc completion zsh
```

## Transports & piping

Every command that reads or writes an image accepts these locations.

| Transport | Example |
|---|---|
| Registry | `alpine:3.21`, `docker://ghcr.io/org/app:1.0` |
| OCI layout | `oci:./layout`, `oci:./layout:v1`, `oci:./layout:ghcr.io/org/app:v1` (full name: picks one of several images sharing a tag) |
| Directory | `dir:./image` |
| Archive (`docker save` / `docker load` / OCI archive) | `docker-archive:app.tar`, `oci-archive:app.tar`, or just `./app.tar`, `app.tar.gz` / `app.tgz`, `app.tar.zst` / `app.tar.zstd` / `app.tzst` |
| Docker daemon | `docker-daemon:myapp:dev` (`unix://`, `tcp://`, `http://`, `https://` via `DOCKER_HOST`) |
| Stdin / stdout | `-`, `docker-archive:-`, `oci-archive:-` |

- Unprefixed locations are local only with explicit path syntax (`./`, `../`, `/` or an archive extension), so a
  same-named file never hijacks an image reference.
- An archive destination is compressed as its name says: `.tar.gz` / `.tgz` gzip, `.tar.zst` / `.tar.zstd` / `.tzst`
  zstd, `.tar` none.
- `--dest-compress-format` picks the compression explicitly, and `--dest-compress` picks gzip for the whole archive
  (unlike skopeo, it does not compress the layers inside the archive).

### Piping

Archive streams go to `stdout` while progress stays on `stderr`, so kirc composes with Unix tools:

```shell
kirc copy alpine:3.21 - | kirc copy - mirror.example.com/alpine:3.21       # registry → registry through a pipe
kirc copy alpine:3.21 --format oci - | zstd > alpine.tar.zst                # compress in the pipeline
kirc copy alpine:3.21 - | gzip | docker load                                # straight into Docker
kirc copy alpine:3.21 --format oci - | tar -xf - -C ./alpine-layout         # unpack an OCI layout
```

- **Format**: `-f/--format docker|oci|legacy` (`docker` = Docker 25+ OCI layout + `manifest.json`, the default;
  `oci` = plain OCI layout; `legacy` = pre-Docker 25).
- **Stdout** always streams an uncompressed tar; **stdin** compression (tar, gzip, zstd) is detected from magic bytes.

## Configuration & behavior

How kirc finds credentials, where it keeps its settings and cache, and how it reports results.

### Credentials

Credentials come from the Docker config (`~/.docker/config.json`, `$DOCKER_CONFIG`, `DOCKER_AUTH_CONFIG`) and Docker
credential helpers (`docker-credential-*`), exactly like the Docker CLI.

Explicit credential flags are sent only to the registry they are meant for:

| Flags | Sent to |
|---|---|
| `--creds`, `--username`, `--password` | the registry the command works on; for `mutate -t` and `index create`, the destination |
| `--src-creds` (`--src-username`, `--src-password`) | the source registry of `copy`, `sync`, `mutate` and `index create` |
| `--dest-creds` (`--dest-username`, `--dest-password`) | the destination of `copy` and `sync`; overrides `--creds` for `mutate` and `index create` |
| none | every other registry gets the credentials of the auth file (`--authfile` or the Docker config), or none |

### Platform, parallelism & memory

- **Platform**: commands default to `platform` in `kirc system config`, else the current machine's platform: on
  macOS and Windows, Linux on the machine's architecture (e.g. `linux/arm64` on Apple Silicon), like Docker Desktop.
  Without `--platform`, an image that is not multi-platform is taken whatever its platform.
  `--platform` picks others (comma separated where several make sense).
- **Parallelism**: `parallelism` in `kirc system config` defaults to the number of CPUs, at least 2 and at most 8.
  On an 8 × 16 MiB image against local registries: 0.62 s at `1`, 0.32 s at `8`, flat beyond `12`.
- Tar archive outputs are written as one sequential stream.
- **Bounded memory**: blobs stream through fixed buffers and are digest-verified on the fly, also for multi-GiB images.

### Config file

`kirc system config` manages persistent defaults in `config.json`.

| Platform | Path |
|---|---|
| Any, when `XDG_CONFIG_HOME` is set | `$XDG_CONFIG_HOME/kirc/config.json` |
| Linux | `~/.config/kirc/config.json` |
| macOS | `~/Library/Application Support/kirc/config.json` |
| Windows | `%APPDATA%\kirc\config.json` |

- The file is created only by `kirc system config set` or `init`, never by normal commands.
- `KIRC_CONFIG` overrides it with inline JSON (`{...}`) or a file path.
- Supported keys:
  - `platform`, `parallelism`, `authfile`, `insecureRegistries`
  - `cache.enabled`, `cache.max`, `cache.dir`, `cache.registryCopy` (see [Blob cache](#blob-cache))
  - `dive.maxEntries`, `dive.maxPathLength`
  - `scan.nvdApiKey`, `scan.osvUrl`, `scan.nvdUrl`, `scan.nvdCacheDir` (see [`scan`](#scan))

```shell
kirc system config set scan.nvdApiKey <KEY>
kirc system config get cache.max
```

### Blob cache

kirc keeps the layers and configs it reads from registries on disk and reads them from there the next time instead
of downloading them again.

#### Location

The blob cache is the `blobs` folder of the user cache directory, unless `cache.dir` points elsewhere:

| Platform | Blob cache path |
|---|---|
| Any, when `XDG_CACHE_HOME` is set | `$XDG_CACHE_HOME/kirc/blobs` |
| Linux | `~/.cache/kirc/blobs` |
| macOS | `~/Library/Caches/kirc/blobs` |
| Windows | `%LOCALAPPDATA%\kirc\cache\blobs` |

`kirc system cache ls` prints the path in use. The [`scan`](#scan) NVD cache sits next to it, in the `nvd` folder of
the same directory (`~/.cache/kirc/nvd` on Linux), unless `scan.nvdCacheDir` points elsewhere.

#### What is cached

- Read from and added to by `analyze`, `diff`, `dive`, `scan`, `inspect`, `ls`, `verify`, the `artifact`
  subcommands `sbom`, `provenance`, `list`, `show`, `cache`, `cat` and `pull`, and the MCP tools. Configs read while
  resolving a platform are cached too.
- `copy` and `sync` always read the cache (referrers included) when the source is a registry. They add blobs for a
  local destination, and registry to registry only when `cache.registryCopy` is `true`.
- `mutate` and `index create` only read it, for their sources.
- Manifests always come from the registry; local sources (`oci:`, `dir:`, archives, the Docker daemon) are never
  cached.
- A layer served from the cache shows `✔ Cached` and is counted on the finished line:
  `✔ Reading 6 layers · 12.2 MiB (4 cached, 0.3s)`.

#### Size & eviction

- The cache holds at most 10 GiB; `kirc system config set cache.max <SIZE>` sets another limit (`500M`, `20G`; `0`
  adds nothing).
- The least recently used blobs go first.
- `--no-cache` on a command neither reads nor adds blobs; `cache.enabled` set to `false` turns the cache off.
- `kirc system cache ls` shows the usage, and `kirc system cache prune [--all]` shrinks it.

#### Safety

- A blob is added only after it was read to its end and its SHA-256 matched, and it is added atomically.
- Several kirc processes can therefore share the cache.
- An unwritable cache never fails a command.

### Output, progress & exit codes

Results go to stdout; progress and warnings go to stderr.

- **Progress**: on a terminal every command shows its steps on stderr as a checklist (`✔ Resolving alpine:3.21 (0.4s)`).
  A step that moves layers (copy, sync, dive, diff, analyze, artifact pull/push) shows a bar per layer while it runs
  and collapses to one line (`✔ Copying 6 layers · 12.2 MiB (2.1s)`).
- Nothing is shown without a terminal, with `-q`, `--json` or a machine format such as `--format plain`.
- Reports use the whole terminal width.
- **`--json`** (global `kirc --json <cmd>` or per command) emits structured JSON receipts on stdout and structured
  JSON error objects (`error`, `message`, `hint`, `exitCode`) on stderr.
- **`-q` / `--quiet`** (global `kirc -q <cmd>` or on every command) suppresses progress output and the one-line
  receipts of `copy`, `sync`, `tag`, `delete` and `mutate` (`copy` and `sync` print theirs when stdout is not a
  terminal).
- **`--no-input`** (global) fails fast instead of blocking on interactive prompts.
- **`--dry-run`** previews mutating and destructive operations.

| Exit code | Meaning |
|---|---|
| `0` | success |
| `1` | error |
| `2` | usage error |
| `130` | interrupted by `SIGINT` (with `--json`, an `interrupted` error is written) |
| `143` | stopped by `SIGTERM` (with `--json`, an `interrupted` error is written) |

### Debugging

- `kirc --debug <cmd>` enables HTTP debug logging.
- `JAVA_OPTS=-Dorg.slf4j.simpleLogger.defaultLogLevel=debug` shows every HTTP exchange of the JVM build.

## Build from source

The CLI lives in the `kirc-cli` module and is built on `kirc`, `kirc-kotlin`, `kirc-coroutines` and
[Clikt](https://ajalt.github.io/clikt/). It compiles to a native image without any reachability metadata.

```shell
./gradlew :kirc-cli:nativeCompile     # build/native/nativeCompile/kirc (GRAALVM_HOME = GraalVM for JDK 25)
./gradlew :kirc-cli:installDist       # JVM variant: build/install/kirc/bin/kirc
./gradlew :kirc-cli:fatJar            # fat JAR: build/libs/kirc-cli-*-all.jar
./gradlew :kirc-cli:executableJar     # single-file JVM executable: build/libs/kirc-<version>
```

`./gradlew :kirc-cli:nativeSmokeTest` (or `smokeTest` for the JVM build) runs [`smoke-test.sh`](smoke-test.sh): it
starts the integration registries (`integration/registries.sh`, needs Docker), builds a tiny OCI layout with shell
tools and runs every command against them, including Basic and token logins and the `docker-daemon:` transport.
