#!/usr/bin/env bash
# Smoke test of the sample CLI: runs Skopeo-style commands against the integration registries.
#
#   smoke-test.sh <kirc binary> <integration/registries.sh> <state-dir>
set -euo pipefail

kirc=${1:?usage: smoke-test.sh <kirc binary> <registries.sh> <state-dir>}
registries=${2:?registries.sh missing}
state=${3:?state dir missing}
work=$state/work

dind_cid=""
cleanup() {
  [ -n "$dind_cid" ] && docker rm -f "$dind_cid" > /dev/null 2>&1 || true
  bash "$registries" down "$state"
}
KIRC_IT_REQUIRED=true bash "$registries" up "$state"
trap cleanup EXIT
rm -rf "$work"
mkdir -p "$work"
endpoint() { grep "^$1=" "$state/endpoints.properties" | cut -d= -f2; }
R2=$(endpoint registry2.anonymous)
R3=$(endpoint registry3.anonymous)
BASIC=$(endpoint registry2.basic)
TOKEN=$(endpoint registry3.token)

export DOCKER_CONFIG=$work/docker-anonymous
mkdir -p "$DOCKER_CONFIG"
echo '{}' > "$DOCKER_CONFIG/config.json"
unset DOCKER_AUTH_CONFIG

step() { echo; echo "==> $*"; }
fail() { echo "SMOKE TEST FAILED: $*" >&2; exit 1; }
expect() { grep -q -- "$1" "$2" || { cat "$2" >&2; fail "expected '$1' in $2"; }; }
no_jdk_warnings() {
  local label=$1; shift
  if grep -qE 'WARNING: (A terminally deprecated method|A restricted method)' "$@"; then
    grep -E 'WARNING: ' "$@" >&2
    fail "unexpected JDK Unsafe/native-access warning during $label"
  fi
}
sha() { sha256sum "$1" | cut -d' ' -f1; }
code() { local c=0; "$@" > /dev/null 2>&1 || c=$?; echo "$c"; }
expect_code() { local expected=$1; shift; local c; c=$(code "$@"); [ "$c" = "$expected" ] || fail "expected exit code $expected, got $c: $*"; }

step "help and version"
"$kirc" --help > "$work/help.txt"
expect "Commands:" "$work/help.txt"
expect "copy" "$work/help.txt"
expect "inspect" "$work/help.txt"
expect "ls" "$work/help.txt"
expect "tag" "$work/help.txt"
expect "mutate" "$work/help.txt"
expect "index" "$work/help.txt"
expect "login" "$work/help.txt"
expect "logout" "$work/help.txt"
expect "sync" "$work/help.txt"
expect "completion" "$work/help.txt"
"$kirc" completion zsh | grep -q '_kirc' || fail "completion zsh"
"$kirc" version | grep -q '^kirc version ' || fail "version"
"$kirc" version --output-format json | grep -q '"version"' || fail "version json"
"$kirc" version --json > "$work/version.json" 2> "$work/version.err"
grep -q '"kircVersion"' "$work/version.json" || fail "version --json"
no_jdk_warnings "version --json" "$work/version.err"
expect_code 2 "$kirc" frobnicate
expect_code 2 "$kirc" copy
"$kirc" frobnicate --json 2> "$work/err.json" && fail "expected frobnicate --json to fail" || true
expect '"error": "usage_error"' "$work/err.json"
expect '"exitCode": 2' "$work/err.json"

step "build an OCI layout with shell tools"
layout=$work/layout
mkdir -p "$layout/blobs/sha256" "$work/rootfs"
echo "hello from the kirc smoke test" > "$work/rootfs/hello.txt"
tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -C "$work/rootfs" -cf "$work/layer.tar" hello.txt
diff_id=$(sha "$work/layer.tar")
gzip -n -c "$work/layer.tar" > "$work/layer.tar.gz"
layer=$(sha "$work/layer.tar.gz")
cp "$work/layer.tar.gz" "$layout/blobs/sha256/$layer"
printf '{"architecture":"amd64","os":"linux","config":{"Cmd":["/hello.txt"]},"rootfs":{"type":"layers","diff_ids":["sha256:%s"]}}' "$diff_id" > "$work/config.json"
config=$(sha "$work/config.json")
cp "$work/config.json" "$layout/blobs/sha256/$config"
printf '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json","config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"sha256:%s","size":%d},"layers":[{"mediaType":"application/vnd.oci.image.layer.v1.tar+gzip","digest":"sha256:%s","size":%d}]}' \
  "$config" "$(stat -c %s "$work/config.json")" "$layer" "$(stat -c %s "$work/layer.tar.gz")" > "$work/manifest.json"
manifest=$(sha "$work/manifest.json")
cp "$work/manifest.json" "$layout/blobs/sha256/$manifest"
echo '{"imageLayoutVersion":"1.0.0"}' > "$layout/oci-layout"
printf '{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:%s","size":%d,"annotations":{"org.opencontainers.image.ref.name":"1"}}]}' \
  "$manifest" "$(stat -c %s "$work/manifest.json")" > "$layout/index.json"

step "copy oci -> registry (default-to-registry convention)"
"$kirc" copy "oci:$layout" "$R2/smoke/app:1" 2> "$work/copy-push.txt"
expect "1 manifests, 2 blobs" "$work/copy-push.txt"

step "ls, tag, and inspect (--digest, --raw, --config, table)"
"$kirc" ls --plain "$R2/smoke/app" > "$work/ls-tags.txt"
expect "^1$" "$work/ls-tags.txt"
"$kirc" list-tags "$R2/smoke/app" > "$work/tags.json"
expect '"Repository":' "$work/tags.json"
expect '"1"' "$work/tags.json"
"$kirc" tag "$R2/smoke/app:1" v2 --json > "$work/tag.json"
expect '"destination":' "$work/tag.json"
expect '"digest": "sha256:' "$work/tag.json"
"$kirc" tag --dry-run --json "$R2/smoke/app:1" v3 > "$work/tag-dry.json"
expect '"dryRun": true' "$work/tag-dry.json"
"$kirc" ls --plain "$R2/smoke/app" > "$work/ls-tags2.txt"
expect "^v2$" "$work/ls-tags2.txt"
"$kirc" ls --wide "$R2/smoke/app" > "$work/ls-table.txt"
expect "linux/amd64" "$work/ls-table.txt"
"$kirc" inspect --digest "$R2/smoke/app:1" | grep -q "^sha256:$manifest$" || fail "inspect --digest"

step "mutate (label, env, and attach referrer on registry:3) and index create"
"$kirc" mutate --label org.example=yes --env FOO=bar -t "$R3/smoke/app:mutated" "$R2/smoke/app:1" --json > "$work/mutate.json"
expect '"digest": "sha256:' "$work/mutate.json"
"$kirc" mutate --dry-run --json --label a=b "$R2/smoke/app:1" > "$work/mutate-dry.json"
expect '"dryRun": true' "$work/mutate-dry.json"
"$kirc" inspect --config "$R3/smoke/app:mutated" > "$work/mutated-cfg.json"
expect '"org.example":"yes"' "$work/mutated-cfg.json"
expect '"FOO=bar"' "$work/mutated-cfg.json"
echo "sbom-data" > "$work/sbom.json"
"$kirc" mutate --attach "$work/sbom.json" --artifact-type application/spdx+json "$R3/smoke/app:mutated" > /dev/null
"$kirc" inspect --referrers "$R3/smoke/app:mutated" > "$work/referrers.json"
expect "application/spdx+json" "$work/referrers.json"
# an arm64 variant of the same layer, so the index gets two platforms
arm_layout=$work/layout-arm64
mkdir -p "$arm_layout/blobs/sha256"
cp "$work/layer.tar.gz" "$arm_layout/blobs/sha256/$layer"
printf '{"architecture":"arm64","os":"linux","config":{"Cmd":["/hello.txt"]},"rootfs":{"type":"layers","diff_ids":["sha256:%s"]}}' "$diff_id" > "$work/config-arm64.json"
arm_config=$(sha "$work/config-arm64.json")
cp "$work/config-arm64.json" "$arm_layout/blobs/sha256/$arm_config"
printf '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json","config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"sha256:%s","size":%d},"layers":[{"mediaType":"application/vnd.oci.image.layer.v1.tar+gzip","digest":"sha256:%s","size":%d}]}' \
  "$arm_config" "$(stat -c %s "$work/config-arm64.json")" "$layer" "$(stat -c %s "$work/layer.tar.gz")" > "$work/manifest-arm64.json"
arm_manifest=$(sha "$work/manifest-arm64.json")
cp "$work/manifest-arm64.json" "$arm_layout/blobs/sha256/$arm_manifest"
echo '{"imageLayoutVersion":"1.0.0"}' > "$arm_layout/oci-layout"
printf '{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:%s","size":%d,"annotations":{"org.opencontainers.image.ref.name":"arm64"}}]}' \
  "$arm_manifest" "$(stat -c %s "$work/manifest-arm64.json")" > "$arm_layout/index.json"
"$kirc" copy -q "oci:$arm_layout" "$R2/smoke/app:arm64"
"$kirc" index create "$R2/smoke/app:idx" "$R2/smoke/app:1" "$R2/smoke/app:arm64" --json > "$work/index.json"
expect '"manifestsCount": 2' "$work/index.json"
# app:v2 is another tag of app:1: the shared manifest is kept once
"$kirc" index create "$R2/smoke/app:idx-dedup" "$R2/smoke/app:1" "$R2/smoke/app:v2" --json > "$work/index-dedup.json"
expect '"manifestsCount": 1' "$work/index-dedup.json"
"$kirc" index create --dry-run --json "$R2/smoke/app:idx2" "$R2/smoke/app:1" > "$work/index-dry.json"
expect '"dryRun": true' "$work/index-dry.json"

step "diff (plain, --json, registry & oci layout)"
"$kirc" diff --quiet "$R2/smoke/app:1" "$R3/smoke/app:mutated" > "$work/diff.txt"
expect "-----Metadata-----" "$work/diff.txt"
expect "labels.org.example" "$work/diff.txt"
expect "env.FOO" "$work/diff.txt"
expect "Shared layers: 1" "$work/diff.txt"
"$kirc" diff --json --type metadata,files "oci:$layout" "$R3/smoke/app:mutated" > "$work/diff.json"
expect '"identical": false' "$work/diff.json"
expect '"files": {' "$work/diff.json"
"$kirc" diff --json "$R2/smoke/app:1" "oci:$work/pulled" > "$work/diff-same.json"
expect '"identical": true' "$work/diff-same.json"

step "inspect (table, --json, --raw, --config)"
if command -v script > /dev/null; then
  script -q -e -c "\"$kirc\" inspect \"$R2/smoke/app:1\"" /dev/null > "$work/inspect-tty.txt"
  expect "Image Details" "$work/inspect-tty.txt"
fi
"$kirc" inspect "$R2/smoke/app:1" > "$work/inspect-table.txt"
expect "Image Details" "$work/inspect-table.txt"
expect "Single Image Manifest" "$work/inspect-table.txt"
expect "Manifest Tree" "$work/inspect-table.txt"
expect "linux/amd64" "$work/inspect-table.txt"
expect "auto-selected" "$work/inspect-table.txt"
"$kirc" inspect "$R2/smoke/app:idx" > "$work/inspect-idx.txt"
expect "Multi-platform Index" "$work/inspect-idx.txt"
expect "\\[inspecting\\]" "$work/inspect-idx.txt"
"$kirc" inspect --json "$R2/smoke/app:1" > "$work/inspect.json"
expect "\"Digest\": \"sha256:$manifest\"" "$work/inspect.json"
expect '"Architecture": "amd64"' "$work/inspect.json"
expect '"Os": "linux"' "$work/inspect.json"
expect "\"sha256:$layer\"" "$work/inspect.json"
"$kirc" inspect --raw "docker://$R2/smoke/app:1" > "$work/raw.json"
expect "application/vnd.oci.image.manifest.v1+json" "$work/raw.json"
"$kirc" inspect --config "$R2/smoke/app:1" > "$work/cfg.json"
expect "/hello.txt" "$work/cfg.json"

step "copy across registries (--json and --dry-run)"
"$kirc" copy --dry-run --json "docker://$R2/smoke/app:1" "$R3/smoke/app:copied" > "$work/copy-dry.json"
expect '"dryRun": true' "$work/copy-dry.json"
"$kirc" -q copy --json "docker://$R2/smoke/app:1" "$R3/smoke/app:copied" > "$work/copy-receipt.json" 2> "$work/copy.txt"
expect '"action": "transferred"' "$work/copy-receipt.json"
[ ! -s "$work/copy.txt" ] || fail "expected -q to suppress stderr progress"

step "copy registry -> oci layout"
"$kirc" copy "$R3/smoke/app:copied" "oci:$work/pulled" 2> "$work/pull.txt"

step "dive (--ci, --json, registry & oci layout)"
"$kirc" dive --ci --quiet "$R2/smoke/app:1" > "$work/dive-ci.txt"
expect "Image Efficiency:" "$work/dive-ci.txt"
"$kirc" dive --json "oci:$work/pulled" > "$work/dive.json"
expect '"efficiencyPercent":' "$work/dive.json"
expect "1 manifests, 2 blobs" "$work/pull.txt"
[ "$(sha "$work/pulled/blobs/sha256/$layer")" = "$layer" ] || fail "pulled layer differs"

step "copy local-to-local (oci -> dir -> archive -> oci)"
"$kirc" copy "oci:$work/pulled" "dir:$work/dir-out" 2> "$work/local-dir.txt"
expect "1 manifests, 2 blobs" "$work/local-dir.txt"
[ -f "$work/dir-out/manifest.json" ] && [ -f "$work/dir-out/$layer" ] || fail "dir transport missing files"
"$kirc" copy "dir:$work/dir-out" --format oci "$work/local.tar.gz" 2> "$work/local-arc.txt"
expect "1 manifests, 2 blobs" "$work/local-arc.txt"
"$kirc" copy "$work/local.tar.gz" "oci:$work/local-oci" 2> "$work/local-oci.txt"
expect "1 manifests, 2 blobs" "$work/local-oci.txt"
[ "$(sha "$work/local-oci/blobs/sha256/$layer")" = "$layer" ] || fail "local-to-local layer differs"

step "copy registry -> archives (tar, tar.gz, tar.zst) -> registry & inspect archive"
for archive in image.tar image.tar.gz image.tar.zst; do
  "$kirc" copy "$R3/smoke/app:copied" "$work/$archive" 2> "$work/export.txt"
  expect "1 manifests, 2 blobs" "$work/export.txt"
  no_jdk_warnings "copy $archive export" "$work/export.txt"
  "$kirc" inspect --json "$work/$archive" > "$work/inspect-arc.json" 2> "$work/inspect-arc.err"
  expect '"Architecture": "amd64"' "$work/inspect-arc.json"
  no_jdk_warnings "inspect $archive" "$work/inspect-arc.err"
  name=$(echo "$archive" | tr . -)
  "$kirc" copy "$work/$archive" "$R2/smoke/imported:$name" 2> "$work/import.txt"
  expect "1 manifests, 2 blobs" "$work/import.txt"
  no_jdk_warnings "copy $archive import" "$work/import.txt"
  "$kirc" copy -q --verify-diff-ids "$work/$archive" "$R2/smoke/verified:$name"
done
case "$(head -c 4 "$work/image.tar.zst" | od -An -tx1 | tr -d ' ')" in 28b52ffd) ;; *) fail "image.tar.zst is not zstd" ;; esac

step "sync and delete (--json and --dry-run)"
"$kirc" sync --dry-run --json --src docker --dest docker "$R2/smoke/app" "$R3/smoke/synced" > "$work/sync-dry.json"
expect '"dryRun": true' "$work/sync-dry.json"
"$kirc" sync --json --src docker --dest docker "$R2/smoke/app" "$R3/smoke/synced" > "$work/sync.json"
expect '"dryRun": false' "$work/sync.json"
"$kirc" list-tags "$R3/smoke/synced" > "$work/synced-tags.json"
expect '"1"' "$work/synced-tags.json"
"$kirc" delete --dry-run --json "$R3/smoke/synced:1" > "$work/delete-dry.json"
expect '"dryRun": true' "$work/delete-dry.json"
"$kirc" delete --json "$R3/smoke/synced:1" > "$work/delete.json"
expect '"deleted": true' "$work/delete.json"

step "login and logout with authfile"
authfile=$work/auth.json
echo '{}' > "$authfile"
printf 'kirc-secret\n' | "$kirc" login --username kirc --authfile "$authfile" "$BASIC" | grep -q 'Login Succeeded' || fail "basic login (password from stdin)"
"$kirc" login --authfile "$authfile" "$BASIC" < /dev/null > "$work/relogin.txt" || fail "login with stored credentials"
expect "Authenticating with existing credentials" "$work/relogin.txt"
"$kirc" login --get-login --authfile "$authfile" "$BASIC" | grep -q '^kirc$' || fail "get-login"
"$kirc" copy --dest-authfile "$authfile" "$R2/smoke/app:1" "$BASIC/smoke/auth:1" > /dev/null
"$kirc" list-tags --authfile "$authfile" "$BASIC/smoke/auth" > "$work/basic-tags.json"
expect '"1"' "$work/basic-tags.json"
"$kirc" logout --authfile "$authfile" "$BASIC" > /dev/null

"$kirc" login --username kirc --password kirc-secret --authfile "$authfile" "$TOKEN" | grep -q 'Login Succeeded' || fail "token login"
"$kirc" copy --dest-authfile "$authfile" "$R2/smoke/app:1" "$TOKEN/smoke/auth:1" > /dev/null
"$kirc" logout --all --authfile "$authfile" > /dev/null

step "pipe archives via stdout/stdin (-)"
"$kirc" copy "$R3/smoke/app:copied" - 2> "$work/pipe-out.txt" | "$kirc" copy - "$R2/smoke/piped:1" 2> "$work/pipe-in.txt"
expect "1 manifests, 2 blobs" "$work/pipe-out.txt"
expect "1 manifests, 2 blobs" "$work/pipe-in.txt"
"$kirc" copy "$R3/smoke/app:copied" --format oci - 2> /dev/null | "$kirc" inspect --json - > "$work/pipe-inspect.json"
expect '"Architecture": "amd64"' "$work/pipe-inspect.json"

step "docker-daemon via dind (tcp:// and http://)"
# pinned by digest like every test container; Renovate updates it (customManagers in .github/renovate.json)
dind_cid=$(docker run -d --rm --privileged -e DOCKER_TLS_CERTDIR="" -p 127.0.0.1::2375 docker:29.10.2-dind@sha256:ff6bd2b68a433ad63bb88db1db2087d0e6d1a5a913b3ca42dfe3cb3bd6475881)
dind_port=$(docker port "$dind_cid" 2375/tcp | tail -n 1 | sed 's/.*://')
dind_ready=false
for _ in $(seq 1 60); do
  if [ "$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$dind_port/_ping" || true)" = "200" ]; then
    dind_ready=true
    break
  fi
  sleep 0.5
done
[ "$dind_ready" = "true" ] || fail "dind daemon did not become ready on port $dind_port"
# loaded under a name other than the source's: the daemon must tag it with the destination name
DOCKER_HOST="tcp://127.0.0.1:$dind_port" "$kirc" copy "$R3/smoke/app:copied" "docker-daemon:smoke/renamed:1" 2> "$work/dind-push.txt"
expect "1 manifests, 2 blobs" "$work/dind-push.txt"
DOCKER_HOST="http://127.0.0.1:$dind_port" "$kirc" copy "docker-daemon:smoke/renamed:1" "$R2/smoke/from-dind:1" 2> "$work/dind-pull.txt"
expect "1 manifests, 2 blobs" "$work/dind-pull.txt"
"$kirc" inspect --json "$R2/smoke/from-dind:1" > "$work/dind-inspect.json"
expect '"Architecture": "amd64"' "$work/dind-inspect.json"
# an archive is loaded under the destination name too, not under the name stored in it
DOCKER_HOST="tcp://127.0.0.1:$dind_port" "$kirc" copy "$work/image.tar" "docker-daemon:smoke/from-archive:1" 2> "$work/dind-archive.txt"
expect "1 manifests, 2 blobs" "$work/dind-archive.txt"
DOCKER_HOST="tcp://127.0.0.1:$dind_port" "$kirc" copy "docker-daemon:smoke/from-archive:1" "$R2/smoke/from-dind-archive:1" 2> "$work/dind-archive-pull.txt"
expect "1 manifests, 2 blobs" "$work/dind-archive-pull.txt"

step "completion"
"$kirc" completion zsh | grep -q '_kirc' || fail "zsh completion output missing"

step "update help"
"$kirc" update --help | grep -q -- '--check' || fail "update --help missing --check"

step "skill"
expect "skill" "$work/help.txt"
"$kirc" skill show > "$work/skill.md"
expect '^name: kirc$' "$work/skill.md"
expect '^  version: "' "$work/skill.md"
skill_home=$work/skill-home
mkdir -p "$skill_home/.claude" "$skill_home/.cursor"
# a fake HOME with Claude Code and Cursor, without the variables that move an agent's directory out of it
skill() { env -u CLAUDE_CONFIG_DIR -u CODEX_HOME -u COPILOT_HOME -u GEMINI_CLI_HOME -u XDG_CONFIG_HOME HOME="$skill_home" "$kirc" "$@"; }
expect_code 2 skill --no-input skill install
skill --no-input skill install --all-detected --scope user --mode symlink --json > "$work/skill-install.json"
expect '"ok": true' "$work/skill-install.json"
[ -L "$skill_home/.claude/skills/kirc" ] || fail "skill install did not link ~/.claude/skills/kirc"
[ -L "$skill_home/.cursor/skills/kirc" ] || fail "skill install did not link ~/.cursor/skills/kirc"
cmp -s "$skill_home/.claude/skills/kirc/SKILL.md" "$work/skill.md" || fail "installed skill differs from 'kirc skill show'"
skill --no-input skill install --all-detected --json > "$work/skill-again.json"
grep -q '"action": "create"' "$work/skill-again.json" && fail "second skill install was not idempotent"
skill --no-input skill install --agent copilot --mode copy --dry-run > "$work/skill-dry.txt"
expect "Dry run" "$work/skill-dry.txt"
[ -e "$skill_home/.copilot/skills/kirc" ] && fail "skill install --dry-run wrote files"
skill --no-input skill uninstall --json > "$work/skill-uninstall.json"
expect '"action": "remove"' "$work/skill-uninstall.json"
[ -e "$skill_home/.claude/skills/kirc" ] && fail "skill uninstall left ~/.claude/skills/kirc"
[ -e "$skill_home/.agents/skills/kirc" ] && fail "skill uninstall left ~/.agents/skills/kirc"

step "mcp (stdio JSON-RPC round trip, --read-only)"
expect "mcp" "$work/help.txt"
# waits until the server answered request $2 in $1, so stdin stays open until then: EOF ends the session
mcp_wait() {
  local _
  for _ in $(seq 1 600); do grep -q "\"id\":$2[,}]" "$1" 2> /dev/null && return 0; sleep 0.1; done
  cat "$1" "$1.err" >&2
  fail "no MCP response to request $2 in $1"
}
# mcp_session <out> <tools/call params, one per line, ids 3, 4, ...> <kirc mcp options...>:
# initialize, initialized, tools/list and the calls
mcp_session() {
  local out=$1 calls=$2; shift 2
  : > "$out"
  {
    echo '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"smoke","version":"1"}}}'
    mcp_wait "$out" 1
    echo '{"jsonrpc":"2.0","method":"notifications/initialized"}'
    echo '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'
    local id=2 call
    while IFS= read -r call; do
      [ -n "$call" ] || continue
      id=$((id + 1))
      echo '{"jsonrpc":"2.0","id":'"$id"',"method":"tools/call","params":'"$call"'}'
    done <<< "$calls"
    # calls may run concurrently: wait for every answer, closing stdin earlier would cancel the rest
    local each
    for each in $(seq 2 "$id"); do mcp_wait "$out" "$each"; done
  } | "$kirc" mcp "$@" > "$out" 2> "$out.err"
  # stdout is the protocol channel: every line is a JSON-RPC message, nothing else
  if grep -qvE '^\{.*"jsonrpc":"2\.0".*\}$' "$out"; then
    grep -vE '^\{.*"jsonrpc":"2\.0".*\}$' "$out" >&2
    fail "kirc mcp wrote a line to stdout that is not JSON-RPC"
  fi
  no_jdk_warnings "kirc mcp" "$out.err"
}
# a read-only call, a transfer with progress notifications, and a failing call (error result)
mcp_session "$work/mcp.jsonl" "$(printf '%s\n' \
  '{"name":"inspect","arguments":{"image":"'"$R2"'/smoke/app:1","mode":"digest"}}' \
  '{"name":"copy","arguments":{"source":"'"$R2"'/smoke/app:1","destination":"oci:'"$work"'/mcp-layout:1"},"_meta":{"progressToken":"smoke"}}' \
  '{"name":"inspect","arguments":{"image":"'"$R2"'/smoke/app:nope"}}' \
  '{"name":"diff","arguments":{"imageA":"'"$R2"'/smoke/app:1","imageB":"'"$R3"'/smoke/app:mutated"}}')"
expect '"serverInfo":{"name":"kirc"' "$work/mcp.jsonl"
expect '"name":"copy"' "$work/mcp.jsonl"
expect '"name":"delete"' "$work/mcp.jsonl"
expect '"readOnlyHint":true' "$work/mcp.jsonl"
expect "\"digest\":\"sha256:$manifest\"" "$work/mcp.jsonl"
grep '"id":3[,}]' "$work/mcp.jsonl" | grep -q '"isError":true' && fail "kirc mcp inspect returned an error result"
grep '"notifications/progress"' "$work/mcp.jsonl" | grep -q '"progressToken":"smoke"' || fail "kirc mcp sent no progress notifications"
grep '"id":4[,}]' "$work/mcp.jsonl" | grep -q '"action":"pulled"' || fail "kirc mcp copy did not pull the image"
[ -f "$work/mcp-layout/index.json" ] || fail "kirc mcp copy wrote no OCI layout"
grep '"id":5[,}]' "$work/mcp.jsonl" | grep -q '"isError":true' || fail "kirc mcp inspect of a missing tag did not fail"
grep '"id":5[,}]' "$work/mcp.jsonl" | grep -q '"error":"not_found"' || fail "kirc mcp error result lacks the structured error"
grep '"id":6[,}]' "$work/mcp.jsonl" | grep -q '"field":"env.FOO"' || fail "kirc mcp diff did not report the env change"
grep -q '"name":"login"' "$work/mcp.jsonl" && fail "kirc mcp exposes login"
mcp_session "$work/mcp-ro.jsonl" "" --read-only
expect '"name":"inspect"' "$work/mcp-ro.jsonl"
expect '"name":"dive"' "$work/mcp-ro.jsonl"
expect '"name":"diff"' "$work/mcp-ro.jsonl"
for destructive in copy sync tag delete mutate index_create; do
  grep -q "\"name\":\"$destructive\"" "$work/mcp-ro.jsonl" && fail "kirc mcp --read-only exposes $destructive"
done

echo
echo "smoke test passed: $kirc"
