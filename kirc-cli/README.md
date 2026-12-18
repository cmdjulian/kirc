# kirc CLI

**One fast binary for everything you do with container images and registries:** inspect, copy, mirror, tag, mutate,
and explore images, across registries, OCI layouts, `docker save` archives, and the Docker daemon. Skopeo's
transports, crane's ergonomics, and a `dive`-style layer explorer, in a single ~48 MB GraalVM native executable with
no JVM, no daemon, and no runtime dependencies.

![kirc dive: interactive layer explorer](../docs/images/kirc-dive.gif)

<sub>`kirc dive postgres:17`: layers, per-layer file tree diff, live filtering, image efficiency, and wasted space.</sub>

## Install

```shell
brew install cmdjulian/tap/kirc                                                             # macOS / Linux (Homebrew)
scoop bucket add cmdjulian https://github.com/cmdjulian/scoop-bucket && scoop install kirc  # Windows (Scoop)
mise use -g ubi:cmdjulian/kirc                                                              # Linux / macOS / Windows (mise)
docker run --rm cmdjulian/kirc inspect docker.io/library/alpine                             # container image (Docker Hub)
curl -fsSL https://raw.githubusercontent.com/cmdjulian/kirc/main/scripts/install.sh | sh            # → ~/.local/bin/kirc (| sudo sh: /usr/local/bin/kirc)
kirc update                                                                                 # self-update later (sudo if needed)
```

Or grab a build from the [GitHub Releases page](https://github.com/cmdjulian/kirc/releases):

| Asset | Runs on |
|---|---|
| `kirc-linux-amd64` | native binary, fully static (musl): any Linux, including Alpine and distroless |
| `kirc-linux-arm64` | native binary, any Linux with glibc 2.34+ (not Alpine) |
| `kirc-darwin-arm64`, `kirc-windows-amd64.exe` | native binaries, nothing else needed |
| `kirc-jvm` | single-file executable for Linux/macOS, Java 25+ |
| `kirc.jar` | `java -jar kirc.jar …`, Java 25+ |

Every asset has a `.sha256` checksum, and `checksums_sha256.txt` lists them all; its GPG signature
`checksums_sha256.txt.asc` covers every asset:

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

`install.sh` runs this check itself when `gh` is installed and logged in. It always checks the `.sha256` and stops
when it cannot (no `sha256sum`/`shasum`, checksum not downloadable) unless `KIRC_INSECURE_SKIP_VERIFY=1` is set.

`kirc update` replaces whichever variant you run (native, `kirc-jvm` or the JAR) and checks the download against its
`.sha256`; it refuses a release without one unless you pass `--insecure-skip-verify`.

### Container image

The `cmdjulian/kirc` image on Docker Hub (linux/amd64 and linux/arm64, tags `<version>` and `latest`) runs the native
binary on a distroless base as a non-root user (`/home/nonroot`); `ghcr.io/cmdjulian/kirc` is the same image. Update by
pulling a newer tag instead of `kirc update`.

From 2.1.5 on, the image carries a signed build provenance in both registries, plus BuildKit provenance and an SBOM
(listed on Docker Hub and by Docker Scout):

```shell
# Docker Hub
gh attestation verify oci://docker.io/cmdjulian/kirc:2.1.5 --repo cmdjulian/kirc
docker buildx imagetools inspect cmdjulian/kirc:2.1.5 --format '{{json .Provenance}}'
docker buildx imagetools inspect cmdjulian/kirc:2.1.5 --format '{{json .SBOM}}'
docker scout sbom cmdjulian/kirc:2.1.5

# ghcr.io
gh attestation verify oci://ghcr.io/cmdjulian/kirc:2.1.5 --repo cmdjulian/kirc
```

```shell
docker run --rm -it cmdjulian/kirc inspect docker.io/library/alpine             # -t: colored output, -i: prompts and dive
docker run --rm -v ~/.docker/config.json:/home/nonroot/.docker/config.json:ro \
  cmdjulian/kirc ls registry.example.com/team/app                               # reuse your registry logins
docker run --rm --user "$(id -u):$(id -g)" -v "$PWD:/work" -w /work \
  cmdjulian/kirc copy docker.io/library/alpine alpine.tar                       # read/write files in the current directory
docker run --rm --user root -v /var/run/docker.sock:/var/run/docker.sock \
  cmdjulian/kirc copy docker.io/library/alpine docker-daemon:alpine:latest       # docker-daemon transport
```

Credential helpers (`credsStore`, for example Docker Desktop's keychain) are not in the image; in CI, pass credentials
with `-e DOCKER_AUTH_CONFIG` (a `--rm` container forgets a `kirc login`). Colors default to 256 (`TERM=xterm-256color`); add
`-e COLORTERM=truecolor` for full color, and leave out `-t` (or use `--json`) for plain output.

## Quick tour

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
kirc artifact rm ghcr.io/org/app@sha256:...          # delete an attached artifact (not BuildKit attestations)
kirc artifact cache ghcr.io/org/app:buildcache       # a BuildKit cache, or the inline cache of an image
kirc mutate --strip-inline-cache ghcr.io/org/app:1.0  # drop the inline cache from the config
kirc mutate --strip-attestations=sbom ghcr.io/org/app:1.0   # drop BuildKit SBOMs (all: no value)
kirc mutate --remove-platform linux/arm64 --remove-label org.example ghcr.io/org/app:1.0
kirc artifact sbom ghcr.io/org/app:1.0 openssl       # the attached SBOM (fails if none: use analyze packages)
kirc artifact sbom ghcr.io/org/app:1.0 --format cyclonedx > sbom.json
kirc scan alpine:3.21 --severity high --fail-on critical   # known vulnerabilities (OSV; NVD for Java runtimes)
kirc scan alpine:3.21 --cve CVE-2024-6119            # is this image affected by one CVE?
kirc artifact provenance ghcr.io/org/app:1.0         # SLSA provenance, base images and whether they are current
kirc verify ghcr.io/org/app:1.0                      # cosign signatures (keyless), shows who signed
kirc verify ghcr.io/org/app:1.0 \
  --certificate-identity-regexp '^https://github.com/org/app/' \
  --certificate-oidc-issuer https://token.actions.githubusercontent.com

# Move images around
kirc copy alpine:3.21 registry.example.com/mirror/alpine:3.21
kirc copy alpine:3.21 oci:./alpine-layout --platform linux/amd64,linux/arm64
kirc copy alpine:3.21 alpine.tar.zst                 # docker load-able archive, zstd compressed
kirc copy docker-daemon:myapp:dev registry.example.com/team/myapp:dev
kirc sync --src docker --dest docker ghcr.io/org/app mirror.example.com/app --tag-regex '^v5\.'

# Change images in place
kirc tag registry.example.com/team/app:1.0 latest
kirc mutate --label org.example=yes --env FOO=bar registry.example.com/team/app:1.0
kirc artifact push --subject registry.example.com/team/app:1.0 registry.example.com/team/app sbom.json:application/spdx+json
kirc index create registry.example.com/team/app:multi \
  registry.example.com/team/app:amd64 registry.example.com/team/app:arm64
kirc delete registry.example.com/team/app:old

# Housekeeping
kirc login registry.example.com          # reuses stored credentials, prompts if needed
echo "$TOKEN" | kirc login -u ci registry.example.com
kirc system cache ls                     # the local blob cache: usage bar against the limit, largest blobs, path
kirc system cache prune --all            # empty it (without --all: down to the limit)
kirc system config show                  # persistent defaults (platform, cache.max, parallelism, ...)
kirc system config set platform linux/amd64
kirc update --check
kirc skill install                       # agent skill for Claude Code, Codex, Cursor, ...
kirc completion zsh
```

Run `kirc --help` or `kirc <command> --help` for every option.

`--creds`, `--username` and `--password` are sent only to the registry the command works on (for `mutate -t` and
`index create`, the destination). Every other registry gets the credentials of the auth file (`--authfile` or the
Docker config) or none. For a source on another registry, `mutate` and `index create` take `--src-creds`
(`--src-username`/`--src-password`) like `copy` and `sync`; `--dest-creds` overrides `--creds` for the destination.

<details>
<summary>CLI demos: <code>help &amp; version</code>, <code>inspect</code>, <code>ls --wide</code>, and <code>copy</code></summary>

#### `kirc version` & `kirc --help` — version banner, live runtime info & command overview

![kirc help and version demo](../docs/images/kirc-help.gif)

#### `kirc inspect` — manifest tree, layer waterfall, labels & annotations

![kirc inspect demo](../docs/images/kirc-inspect.gif)

#### `kirc ls --wide` — tags, platforms, digests & per-tag metadata

![kirc ls --wide demo](../docs/images/kirc-ls.gif)

#### `kirc copy` — parallel multi-blob transfer with live progress

![kirc copy demo](../docs/images/kirc-copy.gif)

<sub>Recorded with <a href="https://github.com/charmbracelet/vhs">VHS</a> from <code>docs/demos/*.tape</code> via <code>./docs/demos/record.sh</code>.</sub>

</details>

## Commands

| Command | What it does |
|---|---|
| `dive` | Interactive layer explorer: per-layer file tree with added/modified/removed files, image efficiency and wasted space; `--json` for tooling |
| `inspect` | Images only (attestations, signatures and other artifacts are rejected with a pointer to `artifact sbom`, `artifact provenance`, `artifact show` or `verify`): manifest tree with full digests and tagged attestation kinds, OCI labels, and a layer size waterfall next to the build commands, using the whole terminal width (narrow terminals drop the waterfall, created, share and stage columns first; commands are cut after three lines unless `--wide`; `--uncompressed-size` estimates unpacked sizes); registries, archives, `oci:` and `docker-daemon:`; `--json` is Skopeo `inspect` compatible |
| `diff` | Compares two images like container-diff: `-t size|metadata|history|layers|packages|files|all`, repeatable (default size, metadata and packages; packages always from the layers), `-t file=PATH` adds the unified diff of one file; file changes as a tree under a legend and column headers (size, Δ, path, then mode/owner/link changes), `--sort name\|size`, `--depth N`, `--limit` (default 30 rows per section, in the tree 30 entries per directory, 0 = all); uncompressed sizes exact when the layers are read, else estimated (layers that fail are named). A static report, `--json` for tooling (a flat list) |
| `analyze` | What is in an image's layers, one subcommand per output: `packages IMAGE [NAME]` (detected from apk, dpkg, rpm, Java archives, Java runtimes (JDK/JRE `release` files, with vendor, CPE and a `pkg:generic/openjdk` purl; runtimes an OS package installed are left to that package), npm, Python and Go binaries, never an attached SBOM; `--layer N\|digest`, `--format table\|plain\|cyclonedx` or `--plain`, `--json`), `files IMAGE [PATH]` (a directory as a tree with mode, uid:gid and sizes, `--depth N`, or a glob; `--layer`, `--sort name\|size`, `--limit` entries per directory, `--plain`, `--json`), `file IMAGE PATH` (byte for byte, or `--json` with mode, size and layer; `--layer`, `--max-bytes`). Layers are read from the top and only as far as needed |
| `artifact` | What is attached to an image and any other OCI artifact, without pulling it: `list IMAGE` (BuildKit attestations, OCI referrers, cosign `.sig`/`.att` tags, inline cache), `show REFERENCE` (kind such as SBOM, provenance, Helm chart, Docker model or BuildKit cache; files, config fields, annotations, subject), `cat REFERENCE [FILE]` (one file by title, position or digest prefix, or a file inside a tar layer such as a Helm chart by its path or a unique end of it: `values.yaml`), `pull REFERENCE [DEST]` (the files into a directory, `-` for a tar on stdout; digests verified, `--overwrite`; a Helm chart's files are named `<name>-<version>.tgz`/`.tgz.prov` like `helm package` does), `push REFERENCE FILE[:TYPE]...` (one artifact of the files, `--artifact-type`, `--config`, `--annotation`; `--subject IMAGE [--platform]` attaches it as an OCI 1.1 referrer, with the `sha256-<digest>` tag on registries without the referrers API), `rm REFERENCE` (deletes an artifact and its referrers tag entry; images and BuildKit attestations are refused), `sbom IMAGE [NAME]` (the attached SPDX or CycloneDX SBOM: BuildKit attestation, then verified cosign attestation or Sigstore bundle, then OCI referrer; a signed one whose signature does not verify only as the last resort, flagged; fails with a hint to `analyze packages` without one; `--format table\|plain\|cyclonedx`), `cache REFERENCE` (a BuildKit registry cache or the inline cache in an image config: records, layers with size and creation time, total size), `provenance IMAGE` (SLSA builder, source, build args, and the materials with their role (`base-image`, `build-stage`, `image`, `frontend`, `build-tool`, `source`, `file`) and whether the base image and build stages still match their tag; `--plain` for lines; found like `sbom`, with its `signature` state: `verified`, `unsigned` or `unverified` with a warning); `--json` |
| `ls` | Lists a registry catalog or a repository's tags with sizes, platforms (the kind, e.g. `helm`, for a tag that is no image) and layer counts; `--tag-regex`, `--digest` (the tags pointing to an image; the newest 250 tags are checked unless `--all`); the `sha256-*` tags cosign and the referrers fallback attach to images are hidden unless `--attached-tags`; `--json` / `--plain` / `-1` for scripts |
| `scan` | Known vulnerabilities of the image's packages from [OSV](https://osv.dev), and from the [NVD](https://nvd.nist.gov) by CPE for the packages OSV does not track (Java runtimes): severity counts and findings with fixed versions, each labelled with its source; `--source osv\|nvd\|all` (default all), `--cve` checks one CVE, `--severity`, `--fixable`, `--fail-on` for CI across both (findings of unknown severity count towards every threshold, and a `--severity` filter says how many it hid; OSV records without a severity are rated by their GitHub, CVE or Bitnami aliases), live progress on a terminal, `--plain`, `--json`. NVD allows 5 requests per 30 seconds, 50 with an API key in `NVD_API_KEY`; its answers are cached for a day under `$XDG_CACHE_HOME/kirc/nvd` (`~/.cache/kirc/nvd`), and a refused request leaves a note instead of failing the scan. `KIRC_OSV_URL` and `KIRC_NVD_URL` point at mirrors |
| `verify` | Verifies cosign signatures and attestations (tag scheme and Sigstore bundles v0.1 to v0.3 as referrers; Rekor v1 entries with SET or inclusion proof, Rekor v2 entries with a checkpoint and an RFC 3161 timestamp): keyless against Fulcio and Rekor, or `--key`; pin the signer with `--certificate-identity[-regexp]` and `--certificate-oidc-issuer[-regexp]`. Exits 1 unless verified (`--plain`, `--json`) |
| `copy` | Copies images between any two transports (below), with platform selection, `--dry-run`, `--json` receipt, and parallel blob transfers; without a terminal it prints one receipt line (`Copied SRC -> DEST (1 manifest, 3 blobs, 3.2 MiB transferred)`) |
| `sync` | Mirrors all tags of a repository, optionally filtered by tag regex (`--dry-run`, `--json`; a `Synced N tags ...` line without a terminal) |
| `tag` | Adds a tag to an existing image without pulling it (`--dry-run`, `--json`) |
| `mutate` | Sets labels, env, annotations, entrypoint and cmd, appends layers; removes labels, env, annotations (`--remove-label/-env/-annotation`), the BuildKit inline cache (`--strip-inline-cache`), BuildKit attestations (`--strip-attestations[=sbom|provenance]`) and platforms (`--remove-platform`); keeps every other config field and records the change in the config history; `--entrypoint`/`--cmd` take a JSON array or comma separated words; pushes a new image digest, or nothing when the image already had these settings (`--dry-run`, `--json`) |
| `index create` | Builds a multi-platform OCI index from images and indexes; multi-platform sources contribute all their manifests, `--platform` selects some, a platform may come from one source only (`--dry-run`, `--json`) |
| `delete` | Deletes an image from a registry (by tag or digest) or from the Docker daemon (`--dry-run`, `--json`). A tag is deleted alone where the registry supports it (OCI distribution 1.1); a registry that deletes by digest only would take every tag of the digest along, so kirc refuses that unless `--all-tags`, and `--dry-run` names those tags |
| `login` / `logout` | Like `docker login`: tries stored credentials first, otherwise prompts or reads the password from piped stdin; `--json` receipts and `--no-input` guard |
| `system` | Local housekeeping: `cache ls` / `cache prune [--all]` for the blob cache, and `config show|get|set|unset|init` for persistent JSON settings (`platform`, `parallelism`, `authfile`, `insecureRegistries`, `cache.*`, `dive.*`, `scan.*`) in the OS config directory; `--json` |
| `update` | Self-update from GitHub Releases (`--check`, `--json`) |
| `skill` | `install` the built-in agent skill for the detected coding agents (asks which, user or project scope, symlink or copy; `--agent`, `--all-detected`, `--scope`, `--mode`, `--yes`, `--dry-run`, `--json`), `uninstall` it, or `show` it |
| `version`, `completion` | Version info (`--json`) and shell completion (bash, zsh, fish) |

## Transports

| Transport | Example |
|---|---|
| Registry | `alpine:3.21`, `docker://ghcr.io/org/app:1.0` |
| OCI layout | `oci:./layout`, `oci:./layout:v1`, `oci:./layout:ghcr.io/org/app:v1` (full name: picks one of several images sharing a tag) |
| Directory | `dir:./image` |
| Archive (`docker save` / `docker load` / OCI archive) | `docker-archive:app.tar`, `oci-archive:app.tar`, or just `./app.tar`, `app.tar.gz` / `app.tgz`, `app.tar.zst` / `app.tar.zstd` / `app.tzst` |
| Docker daemon | `docker-daemon:myapp:dev` (`unix://`, `tcp://`, `http://`, `https://` via `DOCKER_HOST`) |
| Stdin / stdout | `-`, `docker-archive:-`, `oci-archive:-` |

Unprefixed locations are local only with explicit path syntax (`./`, `../`, `/` or an archive extension), so a
same-named file never hijacks an image reference.
An archive destination is compressed as its name says (`.tar.gz` / `.tgz`: gzip, `.tar.zst` / `.tar.zstd` / `.tzst`:
zstd, `.tar`: none) unless `--dest-compress-format` picks one, or `--dest-compress` picks gzip for the whole archive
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

## Good to know

- **Credentials** come from the Docker config (`~/.docker/config.json`, `$DOCKER_CONFIG`, `DOCKER_AUTH_CONFIG`) and
  Docker credential helpers (`docker-credential-*`), exactly like the Docker CLI.
- **Platform**: commands default to `platform` in `kirc system config` (else the current machine's platform); `--platform` picks others (comma separated where
  several make sense).
- **Parallelism**: `parallelism` in `kirc system config` defaults to the number of CPUs, at least 2 and at most 8 (on an 8 × 16 MiB image against
  local registries: 0.62 s at `1`, 0.32 s at `8`, flat beyond `12`). Tar archive outputs are written as one sequential stream.
- **Configuration (`config.json`)**: `kirc system config` manages persistent defaults in `$XDG_CONFIG_HOME/kirc/config.json`
  (else `~/.config/kirc/config.json` on Linux, `~/Library/Application Support/kirc/config.json` on macOS, `%APPDATA%\kirc\config.json` on Windows).
  The file is created lazily only on `kirc system config set` or `init` (never on normal commands), and `KIRC_CONFIG`
  overrides it with inline JSON (`{...}`) or a file path. Supported keys: `platform`,
  `parallelism`, `authfile`, `insecureRegistries`, `cache.{enabled,max,dir,registryCopy}`, `dive.{maxEntries,maxPathLength}`, and
  `scan.{nvdApiKey,osvUrl,nvdUrl,nvdCacheDir}`.
- **Bounded memory**: blobs stream through fixed buffers and are digest-verified on the fly, also for multi-GiB images.
- **Blob cache**: the layers and configs kirc reads from registries are kept in `$XDG_CACHE_HOME/kirc/blobs`
  (`blobs` in `$XDG_CACHE_HOME/kirc`, else `~/.cache/kirc` on Linux, `~/Library/Caches/kirc` on macOS, `%LOCALAPPDATA%\kirc\cache` on Windows) and read from there the next time instead of downloaded: by `analyze`, `diff`, `dive`,
  `scan`, `inspect`, `ls`, `verify`, `artifact sbom`/`provenance`/`list`/`show`/`cache`/`cat`/`pull` and the MCP
  tools, by `copy` and `sync` from a registry, and for the sources of
  `mutate` and `index create`; configs read while resolving a platform too. A blob is added only after
  it was read to its end and its SHA-256 matched, atomically, so several kirc processes can share the cache; manifests
  always come from the registry, local sources (`oci:`, `dir:`, archives, the Docker daemon) are never cached. `copy`
  and `sync` add blobs for a local destination, registry to registry only when `cache.registryCopy` is `true` (they always read the cache,
  referrers included); `mutate` and `index create` only read it. The cache holds at most 10 GiB: `kirc system config set cache.max <SIZE>` sets another limit
  (`500M`, `20G`; `0` adds nothing), the least recently used blobs go first. `--no-cache` on a command neither reads nor
  adds blobs; `kirc system cache ls` and `kirc system cache prune [--all]` show and shrink it. A layer served from the cache shows
  `✔ Cached` and is counted on the finished line (`✔ Reading 6 layers · 12.2 MiB (4 cached, 0.3s)`). An unwritable
  cache never fails a command.
- **Multi-platform `mutate`** changes one platform (this machine's, or `--platform`) and pushes a new index in which
  only that entry is replaced; BuildKit attestations of the replaced image are dropped.
- **Progress**: on a terminal every command shows its steps on stderr as a checklist (`✔ Resolving alpine:3.21 (0.4s)`);
  a step that moves layers (copy, sync, dive, diff, analyze, artifact pull/push) shows a bar per layer while it runs and
  collapses to one line (`✔ Copying 6 layers · 12.2 MiB (2.1s)`). Nothing is shown without a terminal, with `-q`,
  `--json` or a machine format such as `--format plain`. Reports are at most 120 columns wide.
- **Output, automation & exit codes**: results on stdout, progress and warnings on stderr; `0` success, `1` error, `2` usage, `130` interrupted
  by `SIGINT`, `143` stopped by `SIGTERM` (with `--json` both write an `interrupted` error).
  - `--json` (global `kirc --json <cmd>` or per-command) emits structured JSON receipts on stdout and structured JSON error objects (`error`, `message`, `hint`, `exitCode`) on stderr.
  - `-q` / `--quiet` (global `kirc -q <cmd>` or on every command) suppresses progress output and the one-line receipts of `copy`, `sync`, `tag`, `delete` and `mutate` (`copy` and `sync` print theirs when stdout is not a terminal); `--no-input` (global) fails fast instead of blocking on interactive prompts; `--dry-run` previews mutating/destructive operations.
  - `kirc skill install` installs the [agent skill](../.agents/skills/kirc/SKILL.md) for your coding agents.
  `JAVA_OPTS=-Dorg.slf4j.simpleLogger.defaultLogLevel=debug` shows every HTTP exchange of the JVM build.

## Build from source

The CLI lives in this module (`kirc-cli`) and is built on `kirc`, `kirc-kotlin`, `kirc-coroutines` and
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
