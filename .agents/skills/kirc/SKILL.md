---
name: kirc
description: Inspect, copy, mirror, tag, mutate, index, delete, and analyze OCI/Docker container images across registries, OCI layouts, archives, and the Docker daemon using the kirc CLI.
---

# kirc CLI Skill

Use `kirc` for all container image and OCI registry operations without needing a local Docker daemon.

## Agent-First Flags

Always prefer non-interactive, machine-readable flags:

- `--json` (global `kirc --json <cmd>` or per-subcommand `kirc <cmd> --json`): emits structured JSON on `stdout` and structured JSON error objects on `stderr`. Suppresses progress output.
- `-q` / `--quiet` (global `kirc -q <cmd>` or after any command): suppresses progress bars and informational output, including the one-line receipts of `copy`, `sync` (printed when stdout is not a terminal: `Copied SRC -> DEST (...)`), `delete`, `tag` and `mutate`.
- `--no-input` (global `kirc --no-input <cmd>`): fails fast instead of blocking on interactive prompts (e.g. `login` password/username, `dive` TUI).
- `--dry-run` (on `copy`, `sync`, `tag`, `mutate`, `index create`, `delete`, `artifact push`, `artifact rm`, `skill install`, `skill uninstall`): validates inputs and prints what would happen without modifying registries or files. Combines cleanly with `--json`.

## Exit Codes

- `0`: Success.
- `1`: Execution error (registry 401/403/404, I/O error, `--no-input` prompt guard, `scan --fail-on` or `verify` failure).
- `2`: Usage / argument / flag error.
- `130`: Interrupted by `SIGINT` (Ctrl+C); `143`: stopped by `SIGTERM` (`docker stop`, `timeout`, Kubernetes). With
  `--json`, both write an `interrupted` error (its `exitCode` is always `130`).

## Structured JSON Errors

When `--json` is active, errors are written to `stderr` as a single JSON object:

```json
{
  "error": "not_found",
  "message": "GET https://registry.example.com/v2/org/app/manifests/missing: 404 Not Found",
  "hint": "image, tag, or manifest does not exist (verify the repository and tag name)",
  "exitCode": 1
}
```

Error types (`error`): `usage_error`, `unauthorized`, `denied`, `not_found`, `registry_error`, `file_not_found`, `permission_denied`, `io_error`, `execution_error`, `cli_error`, `interrupted`.

## Commands & JSON Outputs

| Command | Purpose | Key `--json` Fields |
|---|---|---|
| `kirc inspect <image> --json` | Image metadata (Skopeo-compatible); images only, an attestation or signature digest exits 1 with a hint to `artifact sbom`, `artifact provenance`, `artifact show` or `verify` | `Name`, `Digest`, `RepoTags`, `Architecture`, `Os`, `Layers`, `Labels`, `Env` |
| `kirc inspect <image> --referrers` | OCI 1.1 referrers (signatures, SBOMs, attached artifacts) | `subject`, `referrers[]` |
| `kirc ls <registry\|repo> --json` | Catalog repositories or list tags (`--tag-regex`; `--digest <d>` finds the tags of a digest, checking the newest 250 unless `--all`; cosign `sha256-*` tags hidden unless `--attached-tags`) | `Registry`/`Repositories[]` or `Repository`/`Tags[]` |
| `kirc dive <image> --json` | Layer tree & efficiency analysis | `efficiencyPercent`, `wastedBytes`, `layers[]` |
| `kirc copy <src> <dest> --json` | Copy between any two transports | `source`, `destination`, `action`, `manifests`, `blobs`, `transferredBytes`, `dryRun` |
| `kirc sync <src> <dest> --json` | Mirror repository tags (`--tag-regex`) | `source`, `destination`, `dryRun`, `tags[]` |
| `kirc tag <image> <new-tag> --json` | Add tag without re-uploading blobs | `source`, `destination`, `digest`, `dryRun` |
| `kirc mutate <image> ... --json` | Mutate labels/env/annotations/entrypoint/cmd/layers (`--cmd '["sh","-c","echo a,b"]'` takes a JSON array, else comma separated words; no change at all is a usage error, use `kirc tag` to add a tag); remove with `--remove-label/-env/-annotation`, `--strip-inline-cache`, `--strip-attestations[=sbom\|provenance]`, `--remove-platform` (new image digest) | `source`, `destination`, `digest`, `platform`, `sourceDigest`, `unchanged`, `strippedAttestations`, `removedPlatforms`, `dryRun` |
| `kirc artifact push <repo[:tag]> <file[:type]>... --json` / `kirc artifact pull <ref> [dir\|-]` / `kirc artifact rm <ref>` | Push files as an artifact (`--subject <image>` attaches it, `--artifact-type`, `--annotation`) / download its files (a Helm chart as `<name>-<version>.tgz`) / delete one | `digest`, `subject`, `files[]`, `referrersTag` |
| `kirc index create <dest> <src...> --json` | Build multi-platform OCI index | `destination`, `sources[]`, `digest`, `manifestsCount`, `dryRun` |
| `kirc delete <image> --json` | Delete from registry or `docker-daemon:`; a tag alone where the registry can, else by digest, which takes every tag of the digest along: refused unless `--all-tags` (`--dry-run` names them) | `target`, `transport`, `deleted`, `dryRun`, `digest`, `method`, `deletedTags`, `otherTags` |
| `kirc login <registry> --json` | Authenticate (`--username`, `--password-stdin`) | `registry`, `username`, `authenticated`, `method` |
| `kirc logout <registry\|--all> --json` | Remove stored credentials | `registry`, `all`, `loggedOut` |
| `kirc update [--check] --json` | Check or install CLI updates | `currentVersion`, `latestVersion`, `updateAvailable`, `updated` |
| `kirc version --json` | CLI and library versions | `version`, `kircVersion` |
| `kirc skill install --agent <id> --json` | Install this skill for coding agents (`--all-detected`, `--scope user\|project`, `--mode symlink\|copy`, `--dry-run`) | `operation`, `scope`, `mode`, `ok`, `detectedAgents[]`, `steps[]` |
| `kirc skill uninstall --json` / `kirc skill show` | Remove the installed skill / print it | `steps[]` (`path`, `action`, `kind`, `error`) |
| `kirc diff <a> <b> --json` | Compare two images (`-t size\|metadata\|history\|layers\|packages\|files\|all`, repeatable, default size, metadata, packages; `-t file=<path>` adds a unified diff of one file; files print as a tree, `--sort name\|size`, `--depth N` levels, `--limit N` entries per directory (rows per section elsewhere), 0 = all) | one field per type: `size` (`unknownLayersA/B` > 0: a partial sum), `metadata[]`, `history`, `layers`, `packages`, `files` (flat `entries[]`) |
| `kirc analyze packages <image> [name] --json` | Packages detected from the layers, Java runtimes (type `jdk`, with vendor and CPEs) included, never an attached SBOM (`--layer N`, `--format table\|plain\|cyclonedx`) | `source`, `os`, `packageCount`, `packages[]` |
| `kirc analyze files <image> [dir or glob] --json` / `kirc analyze file <image> <path>` | List files, a directory as a tree (`--depth N`, `--layer N\|digest`, `--sort name\|size`, `--limit N` entries per directory, 0 = all) / print one file (symlinks followed, `--json` for mode, size, layer); reads layers top-down and stops early | entries with `path`, `mode`, `uid`, `gid`, `size`, `linkTarget`, `layer`; `total`, `totalSize`, `omitted[]` (per cut directory); a missing path is `not_found` |
| `kirc artifact list <image> --json` | What is attached: BuildKit attestations, referrers, cosign tags, inline cache (manifests only) | `entries[]` with `kind`, `type`, `origin`, `reference`, `digest`, `size` |
| `kirc artifact show <ref> --json` / `kirc artifact cat <ref> [file]` | One artifact: kind, files, config, annotations, subject / print one file (title, position or digest prefix, or a file inside a tar layer such as a Helm chart: `podinfo/values.yaml` or `values.yaml`) | `kind`, `artifactType`, `files[]`, `config` (flattened `a.b` keys, arrays kept as arrays), `annotations` |
| `kirc artifact cache <ref> --json` | A BuildKit registry cache or an image's inline cache: records, layers, size | `kind`, `records`, `layers[]`, `size`, `configBytes` |
| `kirc artifact sbom <image> [name] --json` | The SBOM attached to the image (BuildKit, verified cosign/Sigstore bundle, referrer); exit 1 if none (`--format table\|plain\|cyclonedx`); `verification` `unverified` + `warning` when only a signed SBOM whose signature does not verify exists | `source` (`kind`, `description`, `verification`, `warning`), `os`, `packageCount`, `packages[]` |
| `kirc scan <image> --json` | Known vulnerabilities via OSV, Java runtimes (JDK/JRE) via NVD (`--source osv\|nvd\|all`, `--cve`, `--severity`, `--fixable`, `--fail-on`, which also fails on findings of unknown severity; `scan.nvdApiKey` in config raises NVD's rate limit of 5 requests per 30 s) | `counts`, `findings[]` (with `source`, `severityFrom` when rated by an alias), `hiddenUnknown`, `sources`, `scannedPackages`, `unscannedPackages`, `failOn` (with `--fail-on`: `threshold`, `failing` (unknown severities included), `passed`) |
| `kirc artifact provenance <image> --json` | SLSA provenance and whether base images are current; `verification` is `verified`, `unsigned` or `unverified` (then trust nothing in it, see `warning`) | `builderId`, `sourceRepository`, `sourceCommit`, `materials[]` (each with `role`: `base-image`, `build-stage`, `image`, `frontend`, `build-tool`, `source`, `file`; only the first three are checked), `verification` |
| `kirc verify <image> --json` | cosign signatures: keyless or `--key`, pin with `--certificate-identity` + `--certificate-oidc-issuer`; exit 1 if not verified | `status`, `verified`, `identityPinned`, `summary`, `signatures[]` |
| `kirc system cache ls --json` / `kirc system cache prune [--all] --json` | The local blob cache (layers and configs read from registries, `blobs` in `~/.cache/kirc`, `~/Library/Caches/kirc` (macOS) or `%LOCALAPPDATA%\kirc\cache` (Windows), `$XDG_CACHE_HOME/kirc` when set; 10 GiB unless `cache.max` is set, e.g. `20G`) / evict least recently used blobs down to the limit (`--all`: everything) | `path`, `blobs`, `bytes`, `limit` / `removed`, `freedBytes`, `blobs`, `bytes` |
| `kirc system config show\|get\|set\|unset\|init [--json]` | Persistent JSON settings (`platform`, `parallelism`, `authfile`, `insecureRegistries`, `cache.*`, `dive.*`, `scan.*`) stored lazily in `$XDG_CONFIG_HOME/kirc/config.json` (else `~/.config/kirc/config.json` on Linux, `~/Library/Application Support/kirc/config.json` on macOS, `%APPDATA%\kirc\config.json` on Windows); `KIRC_CONFIG` overrides with inline JSON or path | `path`, `exists`, `entries[]` / `key`, `value`, `source` / `path`, `action`, `key`, `value` |
| `kirc mcp [--read-only]` | Serve these operations as MCP tools over stdio (see below) | JSON-RPC on stdout, logs on stderr |

## MCP Server

If kirc is connected as an MCP server (`kirc mcp`), prefer its tools over shelling out (never `crane export | tar` to read a file): `inspect`, `list`, `dive`, `diff`, `analyze_packages`, `analyze_files`, `analyze_file`, `artifact_list`, `artifact_show`, `artifact_cat`, `artifact_cache`, `artifact_sbom`, `scan`, `artifact_provenance`, `verify`, `version` are read-only; `copy`, `sync`, `tag`, `delete`, `mutate`, `index_create`, `artifact_push`, `artifact_rm` change registries or files and accept `dryRun`. The MCP `diff` defaults to the cheap types (size, metadata, history, layers: no layer download); ask for `packages` or `files` explicitly. `limit: 0` means all in every tool, but no result exceeds 64 KiB of JSON: then `resultTruncated.cuts` says which lists were cut (narrow the request). Every tool sends progress when the request carries a progress token; unknown arguments are an error. `artifact_cat` of a chart lists its files, `file: values.yaml` reads one. Results carry the same fields as the `--json` receipts above; failures are error results with `error`, `message`, `hint`. Credentials come from the Docker config (run `kirc login` in a shell; there is no login tool). Archives cannot use stdin/stdout (`-`) through MCP. Setup: `claude mcp add kirc -- kirc mcp`, or `{"mcpServers": {"kirc": {"command": "kirc", "args": ["mcp"]}}}`.

## Common Agent Recipes

Answer image questions with the cheapest command: metadata and sizes `inspect` (`--uncompressed-size`), what is in the layers `analyze` (installed packages and versions `analyze packages <image> <name>`, files `analyze files <image> <dir>`, one file `analyze file <image> <path>`; users: `inspect` user + `analyze file <image> /etc/passwd`), what is attached `artifact list` (then `artifact show`/`cat`), the declared SBOM `artifact sbom`, vulnerabilities `scan` (`--cve`), build origin `artifact provenance`, signatures `verify`, changes `diff`. `dive` downloads every layer: use it only for wasted space. Layers read once are kept in the blob cache, so a second `analyze`, `diff`, `scan`, `dive` or `copy` of the same image downloads only its manifests (the MCP tools use the cache too); `--no-cache` skips it, `copy`/`sync` add to it for local destinations (registry to registry only when `cache.registryCopy` is enabled in `kirc system config`), `mutate` and `index create` only read it.

```shell
# Non-interactive login from env/stdin
printf '%s\n' "$REGISTRY_TOKEN" | kirc --no-input --json login -u "$USER" --password-stdin ghcr.io

# Inspect image config and digest without pulling layers
kirc inspect --json alpine:3.21
kirc inspect --digest alpine:3.21

# Dry-run before mutating or deleting
kirc delete --dry-run --json ghcr.io/org/app:old
kirc sync --dry-run --json --tag-regex '^v2\.' ghcr.io/org/app mirror.example.com/app

# Copy image and parse transfer receipt
kirc --no-input copy --json alpine:3.21 oci:./alpine-layout

# Attach SBOM as OCI 1.1 referrer
kirc artifact push --json --subject ghcr.io/org/app:1.0 ghcr.io/org/app sbom.json:application/spdx+json

# Check image efficiency in CI/automation
kirc dive --json alpine:3.21

# Install or update this skill for every detected coding agent (one shared copy, symlinked)
kirc skill install --all-detected --yes
```
