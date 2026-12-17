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
fake_osv_pid=""
cleanup() {
  [ -n "$dind_cid" ] && docker rm -f "$dind_cid" > /dev/null 2>&1 || true
  [ -n "$fake_osv_pid" ] && kill "$fake_osv_pid" > /dev/null 2>&1 || true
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
# the blob cache (and the NVD answers) and config of this run stay out of the user's home
export XDG_CACHE_HOME=$work/cache
export XDG_CONFIG_HOME=$work/config
unset KIRC_CONFIG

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
# progress is shown on a terminal only: a redirected stderr stays empty
no_progress() { [ ! -s "$1" ] || { cat "$1" >&2; fail "expected no progress on a redirected stderr in $1"; }; }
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
for command in analyze artifact scan verify; do expect "^  $command " "$work/help.txt"; done
grep -q "^  fs " "$work/help.txt" && fail "kirc --help still lists fs"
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
"$kirc" copy --json "oci:$layout" "$R2/smoke/app:1" > "$work/copy-push.json" 2> "$work/copy-push.txt"
no_progress "$work/copy-push.txt"
expect '"manifests": 1' "$work/copy-push.json"
expect '"blobs": 2' "$work/copy-push.json"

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
COLUMNS=200 "$kirc" inspect -n "$R2/smoke/app:1" > "$work/inspect-wide-terminal.txt"
expect "Step .*Layer .*Digest .*Size .*Command" "$work/inspect-wide-terminal.txt"
COLUMNS=80 "$kirc" inspect -n --wide "$R2/smoke/app:1" > "$work/inspect-narrow.txt"
grep -q "Distribution" "$work/inspect-narrow.txt" && fail "inspect at 80 columns kept the Distribution column"

step "mutate (label, env), artifact push --subject (referrers on registry:3) and index create"
"$kirc" mutate --label org.example=yes --env FOO=bar -t "$R3/smoke/app:mutated" "$R2/smoke/app:1" --json > "$work/mutate.json"
expect '"digest": "sha256:' "$work/mutate.json"
"$kirc" mutate --dry-run --json --label a=b "$R2/smoke/app:1" > "$work/mutate-dry.json"
expect '"dryRun": true' "$work/mutate-dry.json"
"$kirc" inspect --config "$R3/smoke/app:mutated" > "$work/mutated-cfg.json"
expect '"org.example":"yes"' "$work/mutated-cfg.json"
expect '"FOO=bar"' "$work/mutated-cfg.json"
# --cmd takes a JSON array (a comma inside an argument), the change lands in the history; a no-op is refused
"$kirc" mutate --cmd '["sh","-c","echo a,b"]' -t "$R3/smoke/app:cmd" "$R2/smoke/app:1" > /dev/null
"$kirc" inspect --config "$R3/smoke/app:cmd" > "$work/cmd-cfg.json"
expect '"Cmd":\["sh","-c","echo a,b"\]' "$work/cmd-cfg.json"
expect_code 2 "$kirc" mutate -t "$R3/smoke/app:same" "$R2/smoke/app:1"
"$kirc" mutate --json --label org.example=yes "$R3/smoke/app:mutated" > "$work/mutate-same.json"
expect '"unchanged": true' "$work/mutate-same.json"
echo "sbom-data" > "$work/sbom.json"
"$kirc" artifact push --artifact-type application/spdx+json --subject "$R3/smoke/app:mutated" "$R3/smoke/app" "$work/sbom.json" > /dev/null
"$kirc" inspect --referrers "$R3/smoke/app:mutated" > "$work/referrers.json"
expect "application/spdx+json" "$work/referrers.json"
# inspect shows images only: an attached SBOM or signature is rejected with a pointer to its command
sbom_referrer=$(grep -o '"digest": *"sha256:[0-9a-f]*"' "$work/referrers.json" | head -n 1 | grep -o 'sha256:[0-9a-f]*')
[ -n "$sbom_referrer" ] || fail "no referrer digest in inspect --referrers"
expect_code 1 "$kirc" inspect "$R3/smoke/app@$sbom_referrer"
"$kirc" inspect "$R3/smoke/app@$sbom_referrer" 2> "$work/inspect-sbom.err" > /dev/null || true
expect "not an image: this is an attestation (sbom)" "$work/inspect-sbom.err"
expect "hint: kirc artifact sbom $R3/smoke/app@sha256:" "$work/inspect-sbom.err"
"$kirc" inspect --json "$R3/smoke/app@$sbom_referrer" 2> "$work/inspect-sbom-json.err" > /dev/null || true
expect '"hint": "kirc artifact sbom ' "$work/inspect-sbom-json.err"
echo '{"mediaType":"application/vnd.dev.sigstore.bundle.v0.3+json"}' > "$work/bundle.json"
"$kirc" artifact push --artifact-type application/vnd.dev.sigstore.bundle.v0.3+json --subject "$R3/smoke/app:mutated" "$R3/smoke/app" "$work/bundle.json" > /dev/null
"$kirc" inspect --referrers "$R3/smoke/app:mutated" > "$work/referrers-bundle.json"
bundle_referrer=$(grep -B 3 -A 3 'sigstore.bundle' "$work/referrers-bundle.json" | grep -o '"digest": *"sha256:[0-9a-f]*"' | head -n 1 | grep -o 'sha256:[0-9a-f]*')
[ -n "$bundle_referrer" ] || fail "no Sigstore bundle referrer in inspect --referrers"
expect_code 1 "$kirc" inspect --raw "$R3/smoke/app@$bundle_referrer"
"$kirc" inspect "$R3/smoke/app@$bundle_referrer" 2> "$work/inspect-bundle.err" > /dev/null || true
expect "hint: kirc verify" "$work/inspect-bundle.err"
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
"$kirc" mutate --json --remove-platform linux/arm64 -t "$R2/smoke/app:idx-amd64" "$R2/smoke/app:idx" > "$work/remove-platform.json"
expect '"linux/arm64"' "$work/remove-platform.json"
"$kirc" inspect --raw "$R2/smoke/app:idx-amd64" > "$work/idx-amd64.json"
grep -q '"arm64"' "$work/idx-amd64.json" && fail "mutate --remove-platform kept the arm64 image"
expect_code 2 "$kirc" mutate --strip-attestations "$R2/smoke/app:1"
"$kirc" mutate --remove-label org.example --remove-env FOO -t "$R3/smoke/app:unlabelled" "$R3/smoke/app:mutated" > /dev/null
"$kirc" inspect --config "$R3/smoke/app:unlabelled" > "$work/unlabelled-cfg.json"
grep -q 'org.example' "$work/unlabelled-cfg.json" && fail "mutate --remove-label kept the label"
grep -q 'FOO=bar' "$work/unlabelled-cfg.json" && fail "mutate --remove-env kept the variable"

step "diff (report, -t file=PATH, --json, registry & oci layout)"
"$kirc" diff --quiet "$R2/smoke/app:1" "$R3/smoke/app:mutated" > "$work/diff.txt"
expect "══ Size" "$work/diff.txt"
expect "══ Metadata  [0-9]* changed" "$work/diff.txt"
expect "labels.org.example" "$work/diff.txt"
expect "env.FOO" "$work/diff.txt"
expect "══ Packages" "$work/diff.txt"
"$kirc" diff --quiet -t layers -t history -t files --sort size "$R2/smoke/app:1" "$R3/smoke/app:mutated" > "$work/diff-layers.txt"
expect "══ Layers  1 shared" "$work/diff-layers.txt"
expect "══ Files  +0 −0 ~0" "$work/diff-layers.txt"
"$kirc" diff --quiet -t size -t file=/hello.txt "$R2/smoke/app:1" "$R3/smoke/app:mutated" > "$work/diff-file.txt"
expect "══ Size" "$work/diff-file.txt"
expect "══ File /hello.txt" "$work/diff-file.txt"
expect "^--- A " "$work/diff-file.txt"
expect "identical content" "$work/diff-file.txt"
expect_code 2 "$kirc" diff -t size,files "$R2/smoke/app:1" "$R3/smoke/app:mutated"
"$kirc" diff --json --type metadata --type files "oci:$layout" "$R3/smoke/app:mutated" > "$work/diff.json"
expect '"identical": false' "$work/diff.json"
expect '"files": {' "$work/diff.json"
"$kirc" diff --json -t all "$R2/smoke/app:1" "oci:$layout" > "$work/diff-same.json"
expect '"identical": true' "$work/diff-same.json"

step "inspect (table, --json, --raw, --config)"
if command -v script > /dev/null; then
  script -q -e -c "\"$kirc\" inspect \"$R2/smoke/app:1\"" /dev/null > "$work/inspect-tty.txt"
  expect "Image Details" "$work/inspect-tty.txt"
  # on a terminal the steps are shown on stderr, finished as a checklist
  expect "Resolving $R2/smoke/app:1 .*([0-9.]*s)" "$work/inspect-tty.txt"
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

step "a reference without a tag is shown with the latest tag it defaulted to"
"$kirc" -q copy --json "$R3/smoke/app:copied" "$R3/smoke/latest" > "$work/copy-latest.json"
expect "\"destination\": \"$R3/smoke/latest:latest\"" "$work/copy-latest.json"
"$kirc" analyze packages --json "$R3/smoke/latest" > "$work/pkgs-latest.json"
expect "\"image\": \"$R3/smoke/latest:latest\"" "$work/pkgs-latest.json"

step "copy registry -> oci layout"
"$kirc" copy "$R3/smoke/app:copied" "oci:$work/pulled" > "$work/pull-receipt.txt" 2> "$work/pull.txt"
expect "^Pulled $R3/smoke/app:copied -> oci:$work/pulled (1 manifest, 2 blobs, .* transferred)$" "$work/pull-receipt.txt"
if command -v script > /dev/null; then
  # on a terminal the layers get bars that collapse into one line when done; the copy above cached the layer
  script -q -e -c "\"$kirc\" copy \"$R3/smoke/app:copied\" \"oci:$work/pulled-tty\"" /dev/null > "$work/pull-tty.txt"
  expect "Copying 1 layer · .*(1 cached, [0-9.]*s)" "$work/pull-tty.txt"
  expect "✔.* Cached" "$work/pull-tty.txt"
fi

step "dive (--json, registry & oci layout)"
"$kirc" dive --json --quiet "$R2/smoke/app:1" > "$work/dive-reg.json"
expect '"efficiencyPercent":' "$work/dive-reg.json"
"$kirc" dive --json "oci:$work/pulled" > "$work/dive.json"
expect '"efficiencyPercent":' "$work/dive.json"
no_progress "$work/pull.txt"
[ "$(sha "$work/pulled/blobs/sha256/$layer")" = "$layer" ] || fail "pulled layer differs"

step "copy local-to-local (oci -> dir -> archive -> oci)"
"$kirc" copy "oci:$work/pulled" "dir:$work/dir-out" 2> "$work/local-dir.txt"
no_progress "$work/local-dir.txt"
[ -f "$work/dir-out/manifest.json" ] && [ -f "$work/dir-out/$layer" ] || fail "dir transport missing files"
"$kirc" copy "dir:$work/dir-out" --format oci "$work/local.tar.gz" 2> "$work/local-arc.txt"
no_progress "$work/local-arc.txt"
"$kirc" copy "$work/local.tar.gz" "oci:$work/local-oci" 2> "$work/local-oci.txt"
no_progress "$work/local-oci.txt"
[ "$(sha "$work/local-oci/blobs/sha256/$layer")" = "$layer" ] || fail "local-to-local layer differs"

step "copy registry -> archives (tar, tar.gz, tar.zst) -> registry & inspect archive"
for archive in image.tar image.tar.gz image.tar.zst; do
  "$kirc" copy "$R3/smoke/app:copied" "$work/$archive" 2> "$work/export.txt"
  no_progress "$work/export.txt"
  no_jdk_warnings "copy $archive export" "$work/export.txt"
  "$kirc" inspect --json "$work/$archive" > "$work/inspect-arc.json" 2> "$work/inspect-arc.err"
  expect '"Architecture": "amd64"' "$work/inspect-arc.json"
  no_jdk_warnings "inspect $archive" "$work/inspect-arc.err"
  name=$(echo "$archive" | tr . -)
  "$kirc" copy "$work/$archive" "$R2/smoke/imported:$name" 2> "$work/import.txt"
  no_progress "$work/import.txt"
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
expect '"otherTags": \[' "$work/delete-dry.json"
"$kirc" delete --dry-run --all-tags "$R3/smoke/synced:1" > "$work/delete-dry.txt"
expect "DRY-RUN: would delete" "$work/delete-dry.txt"
"$kirc" delete --json "$R3/smoke/synced:1" > "$work/delete.json"
expect '"deleted": true' "$work/delete.json"
# registry:3 deletes the tag alone: v2 (same digest) stays
expect '"method": "tag"' "$work/delete.json"
"$kirc" ls --plain "$R3/smoke/synced" > "$work/synced-after.txt"
expect "^v2$" "$work/synced-after.txt"
grep -q "^1$" "$work/synced-after.txt" && fail "kirc delete left the deleted tag"
expect_code 1 "$kirc" delete "$R3/smoke/synced:1"
# the sha256-* tags tools attach are hidden unless --attached-tags
attached="sha256-$(printf '%064d' 0).sig"
"$kirc" tag "$R3/smoke/synced:v2" "$attached" > /dev/null
"$kirc" ls --plain "$R3/smoke/synced" > "$work/synced-plain.txt"
grep -q "$attached" "$work/synced-plain.txt" && fail "kirc ls showed an attached tag"
"$kirc" ls --plain --attached-tags "$R3/smoke/synced" > "$work/synced-attached.txt"
expect "$attached" "$work/synced-attached.txt"
"$kirc" copy -q "$R2/smoke/app:1" "$R3/smoke/synced:gone"
"$kirc" delete "$R3/smoke/synced:gone" > "$work/delete.txt"
expect "^Deleted $R3/smoke/synced:gone (sha256:" "$work/delete.txt"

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
no_progress "$work/pipe-out.txt"
no_progress "$work/pipe-in.txt"
"$kirc" copy "$R3/smoke/app:copied" --format oci - 2> /dev/null | "$kirc" inspect --json - > "$work/pipe-inspect.json"
expect '"Architecture": "amd64"' "$work/pipe-inspect.json"

step "supply chain: build a two-layer Alpine-like OCI layout"
sc=$work/sc-layout
mkdir -p "$sc/blobs/sha256" "$work/sc1/etc/nginx/conf.d" "$work/sc1/lib/apk/db" "$work/sc1/usr/lib/jvm/java-21-openjdk" "$work/sc2/etc" "$work/sc2/usr/lib/jvm" "$work/sc2/app"
printf 'NAME="Alpine Linux"\nID=alpine\nVERSION_ID=3.20.3\nPRETTY_NAME="Alpine Linux v3.20"\n' > "$work/sc1/etc/os-release"
printf 'root:x:0:0:root:/root:/bin/sh\napp:x:1000:1000::/home/app:/bin/sh\n' > "$work/sc1/etc/passwd"
echo "hunter2" > "$work/sc1/etc/secret"
echo "events {}" > "$work/sc1/etc/nginx/nginx.conf"
echo "server {}" > "$work/sc1/etc/nginx/conf.d/default.conf"
printf 'P:libssl3\nV:3.3.1-r0\nA:x86_64\no:openssl\n\nP:zlib\nV:1.3.1-r1\nA:x86_64\no:zlib\n' > "$work/sc1/lib/apk/db/installed"
printf 'JAVA_VERSION="21.0.5"\n' > "$work/sc1/usr/lib/jvm/java-21-openjdk/release"
ln -s java-21-openjdk "$work/sc2/usr/lib/jvm/default-jvm"
: > "$work/sc2/etc/.wh.secret"
printf 'BIN\000\001\002' > "$work/sc2/app/data.bin"
# sc_blob <file>: stores the file in the layout and prints its digest
sc_blob() { local d; d=$(sha "$1"); cp "$1" "$sc/blobs/sha256/$d"; echo "$d"; }
sc_layers="" sc_diffs=""
for n in 1 2; do
  tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -C "$work/sc$n" -cf "$work/sc$n.tar" .
  gzip -n -c "$work/sc$n.tar" > "$work/sc$n.tar.gz"
  sc_diffs="$sc_diffs${sc_diffs:+,}\"sha256:$(sha "$work/sc$n.tar")\""
  sc_layers="$sc_layers${sc_layers:+,}{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar+gzip\",\"digest\":\"sha256:$(sc_blob "$work/sc$n.tar.gz")\",\"size\":$(stat -c %s "$work/sc$n.tar.gz")}"
done
printf '{"architecture":"amd64","os":"linux","config":{"User":"app"},"rootfs":{"type":"layers","diff_ids":[%s]}}' "$sc_diffs" > "$work/sc-config.json"
printf '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json","config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"sha256:%s","size":%d},"layers":[%s]}' \
  "$(sc_blob "$work/sc-config.json")" "$(stat -c %s "$work/sc-config.json")" "$sc_layers" > "$work/sc-manifest.json"
echo '{"imageLayoutVersion":"1.0.0"}' > "$sc/oci-layout"
printf '{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:%s","size":%d,"annotations":{"org.opencontainers.image.ref.name":"1"}}]}' \
  "$(sc_blob "$work/sc-manifest.json")" "$(stat -c %s "$work/sc-manifest.json")" > "$sc/index.json"
"$kirc" copy -q "oci:$sc" "$R3/smoke/sc:1"
"$kirc" copy -q "oci:$sc" "$work/sc.tar"

step "diff -t files as a tree (--depth, --sort size, --limit per directory)"
"$kirc" diff --quiet -t size -t files --sort size "$R2/smoke/app:1" "oci:$sc" > "$work/diff-tree.txt"
expect "══ Files  +[0-9]* −1 ~0" "$work/diff-tree.txt"
expect "^  + added  − removed  ~ modified" "$work/diff-tree.txt"
expect "^ *Size  .*Path" "$work/diff-tree.txt"
expect "^  − .*── hello.txt" "$work/diff-tree.txt"
expect "^  + *[0-9.]* [KMGi]*B .*├── etc/" "$work/diff-tree.txt"
expect "^  + .*│   .*── nginx/" "$work/diff-tree.txt"
expect "^  + .*│       .*── conf.d/" "$work/diff-tree.txt"
expect "^  uncompressed  *[0-9.]* [KMGi]*B  *→" "$work/diff-tree.txt"
"$kirc" diff --quiet -t files --depth 1 "$R2/smoke/app:1" "oci:$sc" > "$work/diff-depth.txt"
expect "^  + .*── etc/ .* [0-9]* entries$" "$work/diff-depth.txt"
grep -q "nginx/" "$work/diff-depth.txt" && fail "diff --depth 1 drew /etc/nginx"
"$kirc" diff --quiet -t files --limit 1 "$R2/smoke/app:1" "oci:$sc" > "$work/diff-limit.txt"
# one entry per directory, the rest of each on a last "… N more" line
expect "└── … [0-9]* more" "$work/diff-limit.txt"
expect "\-\-limit N lists N entries per directory" "$work/diff-limit.txt"
"$kirc" diff --json -t files "$R2/smoke/app:1" "oci:$sc" > "$work/diff-tree.json"
expect '"path": "/etc/"' "$work/diff-tree.json"
grep -q '"path": "/etc/nginx/' "$work/diff-tree.json" && fail "diff --json listed the paths inside an added directory"
expect '"owner": "0:0"' "$work/diff-tree.json"

step "analyze files and file (OCI layout, registry, archive)"
"$kirc" analyze files --depth 1 --format plain "oci:$sc" > "$work/fs-root.txt"
expect " /etc$" "$work/fs-root.txt"
expect " /usr$" "$work/fs-root.txt"
grep -q " /etc/passwd$" "$work/fs-root.txt" && fail "analyze --depth 1 expanded /etc"
"$kirc" analyze files "oci:$sc" /etc > "$work/fs-tree.txt"
expect "Owner" "$work/fs-tree.txt"
expect "└──" "$work/fs-tree.txt"
"$kirc" analyze files "$R3/smoke/sc:1" '/etc/**/*.conf' > "$work/fs-conf.txt"
expect "/etc/nginx/nginx.conf" "$work/fs-conf.txt"
expect "/etc/nginx/conf.d/default.conf" "$work/fs-conf.txt"
expect "Mode" "$work/fs-conf.txt"
"$kirc" analyze files --json --layer -1 "oci:$sc" '/**' > "$work/fs-top.json"
expect '"/app/data.bin"' "$work/fs-top.json"
"$kirc" analyze files --format plain --sort size --limit 1 "oci:$sc" '/**' > "$work/fs-largest.txt" 2> /dev/null
expect " /etc/os-release$" "$work/fs-largest.txt"
"$kirc" analyze file "$R3/smoke/sc:1" /etc/passwd > "$work/fs-passwd.txt"
expect "^app:x:1000:1000:" "$work/fs-passwd.txt"
"$kirc" analyze file "$work/sc.tar" /usr/lib/jvm/default-jvm/release | grep -q 'JAVA_VERSION="21.0.5"' || fail "analyze file through a symlinked directory"
"$kirc" analyze file "oci:$sc" /app/data.bin | cmp -s - "$work/sc2/app/data.bin" || fail "analyze file changed binary bytes"
"$kirc" analyze file --layer 1 "oci:$sc" /etc/secret | grep -q hunter2 || fail "analyze file --layer 1"
expect_code 1 "$kirc" analyze file "oci:$sc" /etc/secret
"$kirc" analyze file "oci:$sc" /etc/secret 2> "$work/fs-deleted.txt" || true
expect "deleted in layer 2" "$work/fs-deleted.txt"
"$kirc" analyze file "oci:$sc" /etc 2> "$work/fs-dir.txt" || true
expect "kirc analyze files oci:$sc /etc" "$work/fs-dir.txt"
"$kirc" analyze file --json "oci:$sc" /etc/passwd > "$work/fs-passwd.json"
expect '"encoding": "text"' "$work/fs-passwd.json"
expect_code 2 "$kirc" analyze file --depth 1 "oci:$sc" /etc/passwd
expect_code 2 "$kirc" analyze files --format cyclonedx "oci:$sc"
expect_code 2 "$kirc" fs ls "oci:$sc"

step "analyze packages (from the layers) and artifact sbom (attached only: OCI referrer)"
"$kirc" analyze packages "oci:$sc" > "$work/pkgs.txt"
expect "detected from 2 layers" "$work/pkgs.txt"
expect "libssl3" "$work/pkgs.txt"
"$kirc" analyze packages --format plain "oci:$sc" > "$work/pkgs-plain.txt"
expect "^apk libssl3" "$work/pkgs-plain.txt"
"$kirc" analyze packages --format cyclonedx "oci:$sc" > "$work/pkgs-cdx.json"
expect '"bomFormat"' "$work/pkgs-cdx.json"
expect 'pkg:apk/alpine/zlib@1.3.1-r1' "$work/pkgs-cdx.json"
# the JDK copied in without an apk package is detected from its release file
expect "^jdk openjdk 21.0.5 (OpenJDK) /usr/lib/jvm/java-21-openjdk$" "$work/pkgs-plain.txt"
# --plain is --format plain
"$kirc" analyze packages --plain "oci:$sc" > "$work/pkgs-plain2.txt"
cmp -s "$work/pkgs-plain.txt" "$work/pkgs-plain2.txt" || fail "analyze packages --plain differs from --format plain"
expect_code 2 "$kirc" analyze packages --plain --format cyclonedx "oci:$sc"
expect "openjdk" "$work/pkgs.txt"
expect '"cpe": "cpe:2.3:a:oracle:openjdk:21.0.5:' "$work/pkgs-cdx.json"
"$kirc" analyze packages --json "oci:$sc" openjdk > "$work/pkgs-jdk.json"
expect '"type": "jdk"' "$work/pkgs-jdk.json"
expect '"purl": "pkg:generic/openjdk@21.0.5"' "$work/pkgs-jdk.json"
expect_code 1 "$kirc" artifact sbom "oci:$sc"
"$kirc" artifact sbom "oci:$sc" 2> "$work/sbom-none.err" > /dev/null || true
expect "no SBOM is attached to oci:$sc" "$work/sbom-none.err"
expect "hint: kirc analyze packages oci:$sc lists the packages detected from its layers" "$work/sbom-none.err"
expect_code 2 "$kirc" artifact sbom --generate "oci:$sc"
printf '{"spdxVersion":"SPDX-2.3","SPDXID":"SPDXRef-DOCUMENT","name":"smoke","dataLicense":"CC0-1.0","packages":[{"SPDXID":"SPDXRef-smoke-lib","name":"smoke-lib","versionInfo":"1.2.3","externalRefs":[{"referenceCategory":"PACKAGE-MANAGER","referenceType":"purl","referenceLocator":"pkg:npm/smoke-lib@1.2.3"}]}]}' > "$work/sc-spdx.json"
"$kirc" artifact push --artifact-type application/spdx+json --subject "$R3/smoke/sc:1" "$R3/smoke/sc" "$work/sc-spdx.json:application/spdx+json" > /dev/null
"$kirc" artifact sbom --json "$R3/smoke/sc:1" > "$work/sbom-ref.json"
expect '"kind": "attached-sbom"' "$work/sbom-ref.json"
expect '"description": "referrer sha256:' "$work/sbom-ref.json"
expect 'smoke-lib' "$work/sbom-ref.json"
"$kirc" artifact sbom "$R3/smoke/sc:1" > "$work/sbom-ref.txt"
expect "attached" "$work/sbom-ref.txt"
"$kirc" artifact sbom --plain "$R3/smoke/sc:1" smoke > "$work/sbom-pkg.txt"
expect "smoke-lib 1.2.3" "$work/sbom-pkg.txt"
"$kirc" analyze packages --format plain "$R3/smoke/sc:1" zlib > "$work/pkgs-zlib.txt"
expect "^apk zlib 1.3.1-r1" "$work/pkgs-zlib.txt"
grep -q "smoke-lib" "$work/pkgs-zlib.txt" && fail "analyze read the attached SBOM"

step "system cache & config: ls, analyze twice (from the cache), --no-cache, prune, cache.max, copy write policy, mutate and index create"
cache_blobs() { "$kirc" system cache ls --json | sed -n 's/.*"blobs": \([0-9]*\).*/\1/p'; }
"$kirc" system config show --json > "$work/config-show.json"
expect '"exists": false' "$work/config-show.json"
[ ! -e "$work/config/kirc/config.json" ] || fail "config show created config.json"
"$kirc" system cache prune --all --json > "$work/cache-prune-all.json"
expect '"blobs": 0' "$work/cache-prune-all.json"
expect '"all": true' "$work/cache-prune-all.json"
"$kirc" system cache ls > "$work/cache-ls.txt"
expect "^══ Blob cache" "$work/cache-ls.txt"
expect "^  Used  *░* 0 B of 10.0 GiB (0%)$" "$work/cache-ls.txt"
expect "^  Blobs  *0$" "$work/cache-ls.txt"
expect "^  Limit  *10.0 GiB" "$work/cache-ls.txt"
"$kirc" system cache ls --json > "$work/cache-ls.json"
expect "\"path\": \"$work/cache/kirc/blobs\"" "$work/cache-ls.json"
"$kirc" analyze files --format plain --no-cache "$R3/smoke/sc:1" /etc > /dev/null
[ "$(cache_blobs)" = 0 ] || fail "analyze --no-cache added blobs to the cache"
"$kirc" analyze files --format plain "$R3/smoke/sc:1" /etc > "$work/cache-first.txt"
expect " /etc/passwd$" "$work/cache-first.txt"
# the config and both layers
[ "$(cache_blobs)" = 3 ] || fail "analyze did not cache the config and both layers: $(cache_blobs)"
if command -v script > /dev/null; then
  # the second read is served from the cache: on a terminal the layers show as cached
  script -q -e -c "\"$kirc\" analyze files \"$R3/smoke/sc:1\" /etc" /dev/null > "$work/cache-tty.txt"
  expect "Reading 2 layers · .*(2 cached, [0-9.]*s)" "$work/cache-tty.txt"
else
  "$kirc" analyze files --format plain "$R3/smoke/sc:1" /etc > /dev/null
fi
[ "$(cache_blobs)" = 3 ] || fail "the second analyze changed the cache"
"$kirc" system config set cache.max 1K > /dev/null
"$kirc" system cache ls --json > "$work/cache-ls-limit.json"
expect '"limit": 1024' "$work/cache-ls-limit.json"
expect_code 2 "$kirc" system config set cache.max lots
"$kirc" system config set cache.max 1 > /dev/null
"$kirc" system cache prune > "$work/cache-prune.txt"
expect "^  Removed  *3 blobs" "$work/cache-prune.txt"
expect "^  After  *.* · 0 blobs$" "$work/cache-prune.txt"
[ "$(cache_blobs)" = 0 ] || fail "prune left blobs over the limit"
"$kirc" system config set cache.max 0 > /dev/null
"$kirc" analyze files --format plain "$R3/smoke/sc:1" /etc > /dev/null
[ "$(cache_blobs)" = 0 ] || fail "cache.max=0 added blobs"
"$kirc" system config unset cache.max > /dev/null
"$kirc" copy -q "$R3/smoke/sc:1" "$R2/smoke/sc-uncached:1"
[ "$(cache_blobs)" = 0 ] || fail "a registry to registry copy added blobs without cache.registryCopy"
"$kirc" system config set cache.registryCopy true > /dev/null
"$kirc" copy -q "$R3/smoke/sc:1" "$R2/smoke/sc-cached:1"
[ "$(cache_blobs)" = 3 ] || fail "copy with cache.registryCopy did not add the blobs"
"$kirc" system config unset cache.registryCopy > /dev/null
"$kirc" system cache prune --all > /dev/null
"$kirc" copy -q "$R3/smoke/sc:1" "$work/cache-sc.tar"
[ "$(cache_blobs)" = 3 ] || fail "a copy to an archive did not add the blobs"
"$kirc" analyze files --format plain "$work/cache-sc.tar" /etc | grep -q " /etc/passwd$" || fail "archive copied from the cache"
"$kirc" copy -q --no-cache "$R3/smoke/sc:1" "oci:$work/cache-nocache"
# mutate and index create read their sources through the cache, but add nothing (registry to registry)
"$kirc" mutate --label cached=yes -t "$R2/smoke/sc-mutated:1" "$R3/smoke/sc:1" > /dev/null
"$kirc" index create --no-cache "$R2/smoke/sc-index:1" "$R3/smoke/sc:1" > /dev/null
[ "$(cache_blobs)" = 3 ] || fail "mutate or index create changed the cache: $(cache_blobs)"
# inspect and ls read the config through the cache too; --no-cache leaves it alone
"$kirc" system cache prune --all > /dev/null
"$kirc" inspect --no-cache "$R3/smoke/sc:1" > /dev/null
[ "$(cache_blobs)" = 0 ] || fail "inspect --no-cache added the config"
"$kirc" inspect "$R3/smoke/sc:1" > /dev/null
[ "$(cache_blobs)" = 1 ] || fail "inspect did not cache the config: $(cache_blobs)"
"$kirc" ls --no-cache "$R3/smoke/sc" > /dev/null

step "scan against a fake OSV and NVD (scan.osvUrl, scan.nvdUrl, offline)"
# the public OSV and NVD APIs are not reachable from every CI runner and their answers change: a fake serves one known
# OSV record (openssl) and one NVD CVE (the JDK)
cat > "$work/fake-osv.py" <<'PY'
import json, sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse
VULN = {"id": "SMOKE-2024-0001", "summary": "smoke test vulnerability", "aliases": ["CVE-2024-99999"],
        "severity": [{"type": "CVSS_V3", "score": "CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:U/C:H/I:H/A:H"}],
        "affected": [{"package": {"ecosystem": "Alpine:v3.20", "name": "openssl"},
                      "ranges": [{"type": "ECOSYSTEM", "events": [{"introduced": "0"}, {"fixed": "3.3.2-r0"}]}]}]}
NVD_CVE = {"cve": {"id": "CVE-2099-0001", "published": "2099-01-01T00:00:00.000", "vulnStatus": "Analyzed",
           "descriptions": [{"lang": "en", "value": "smoke test JDK vulnerability"}],
           "metrics": {"cvssMetricV31": [{"type": "Primary", "cvssData": {"version": "3.1", "baseScore": 5.3, "baseSeverity": "MEDIUM",
                                                                         "vectorString": "CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:U/C:L/I:N/A:N"}}]},
           "configurations": [{"nodes": [{"operator": "OR", "negate": False, "cpeMatch": [
               {"vulnerable": True, "criteria": "cpe:2.3:a:oracle:openjdk:*:*:*:*:*:*:*:*",
                "versionStartIncluding": "21", "versionEndExcluding": "21.0.6"}]}]}]}}
def nvd_page(items):
    return {"resultsPerPage": len(items), "startIndex": 0, "totalResults": len(items), "vulnerabilities": items}
class Handler(BaseHTTPRequestHandler):
    def answer(self, body, status=200):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)
    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
        hit = lambda q: q.get("package", {}).get("name") == "openssl"
        if self.path == "/v1/querybatch":
            self.answer({"results": [{"vulns": [{"id": VULN["id"]}]} if hit(q) else {} for q in request["queries"]]})
        elif self.path == "/v1/query":
            self.answer({"vulns": [VULN]} if hit(request) else {})
        else:
            self.answer({"message": "not found"}, 404)
    def do_GET(self):
        url = urlparse(self.path)
        if url.path == "/nvd":
            query = {k: v[0] for k, v in parse_qs(url.query, keep_blank_values=True).items()}
            hit = query.get("virtualMatchString") == "cpe:2.3:a:oracle:openjdk" or query.get("cveId") == NVD_CVE["cve"]["id"]
            self.answer(nvd_page([NVD_CVE] if hit else []))
        elif self.path in ("/v1/vulns/" + VULN["id"], "/v1/vulns/CVE-2024-99999"):
            self.answer(VULN)
        else:
            self.answer({"code": 5, "message": "Bug not found."}, 404)
    def log_message(self, *args):
        pass
# kirc sends its OSV and NVD requests concurrently (MCP calls run side by side): a longer listen queue than the
# default 5 keeps a burst from being dropped
ThreadingHTTPServer.request_queue_size = 128
ThreadingHTTPServer.daemon_threads = True
server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
with open(sys.argv[1], "w") as port:
    port.write(str(server.server_port))
server.serve_forever()
PY
python3 -I "$work/fake-osv.py" "$work/fake-osv.port" &
fake_osv_pid=$!
for _ in $(seq 1 50); do [ -s "$work/fake-osv.port" ] && break; sleep 0.1; done
[ -s "$work/fake-osv.port" ] || fail "fake OSV did not start"
"$kirc" system config set scan.osvUrl "http://127.0.0.1:$(cat "$work/fake-osv.port")" > /dev/null
"$kirc" system config set scan.nvdUrl "http://127.0.0.1:$(cat "$work/fake-osv.port")/nvd" > /dev/null
"$kirc" scan "oci:$sc" > "$work/scan.txt"
expect "SMOKE-2024-0001" "$work/scan.txt"
expect "3.3.2-r0" "$work/scan.txt"
expect "CVE-2099-0001" "$work/scan.txt"
expect "OSV · NVD" "$work/scan.txt"
"$kirc" scan --plain --source nvd "oci:$sc" > "$work/scan-nvd.txt"
expect "^medium  *CVE-2099-0001  *5.3  *openjdk  *21.0.5  *21.0.6  *nvd" "$work/scan-nvd.txt"
grep -q "SMOKE-2024-0001" "$work/scan-nvd.txt" && fail "scan --source nvd asked OSV"
"$kirc" scan --json --source osv "oci:$sc" > "$work/scan-osv.json"
grep -q "CVE-2099-0001" "$work/scan-osv.json" && fail "scan --source osv asked NVD"
expect '"source": "osv"' "$work/scan-osv.json"
[ -n "$(ls "$work/cache/kirc/nvd")" ] || fail "scan did not cache the NVD answers"
"$kirc" scan --plain --cve CVE-2099-0001 "$work/sc.tar" > "$work/scan-cve-nvd.txt"
expect "CVE-2099-0001: affected: openjdk 21.0.5 (fixed in 21.0.6)" "$work/scan-cve-nvd.txt"
expect_code 1 "$kirc" scan --fail-on high "oci:$sc"
"$kirc" scan --json --fail-on high "oci:$sc" > "$work/scan-fail.json" 2> "$work/scan-fail.err" || true
expect '"passed": false' "$work/scan-fail.json"
[ ! -s "$work/scan-fail.err" ] || fail "a --fail-on verdict wrote to stderr: $(cat "$work/scan-fail.err")"
expect_code 0 "$kirc" scan --fail-on critical --package zlib "oci:$sc"
"$kirc" scan --json --fixable --severity high "$R3/smoke/sc:1" > "$work/scan.json"
expect '"findings"' "$work/scan.json"
"$kirc" scan --cve SMOKE-2024-0001 "$work/sc.tar" > "$work/scan-cve.txt"
expect "Affected" "$work/scan-cve.txt"
"$kirc" scan --plain --cve SMOKE-2024-0001 "$work/sc.tar" > "$work/scan-cve-plain.txt"
expect "SMOKE-2024-0001: affected: libssl3 3.3.1-r0" "$work/scan-cve-plain.txt"

step "artifact provenance (SLSA v0.2 referrer, base image check)"
printf '{"_type":"https://in-toto.io/Statement/v0.1","predicateType":"https://slsa.dev/provenance/v0.2","subject":[],"predicate":{"builder":{"id":"https://example.com/smoke-builder"},"buildType":"https://mobyproject.org/buildkit@v1","invocation":{"configSource":{"uri":"https://github.com/example/smoke.git#refs/heads/main","digest":{"sha1":"0123456789abcdef0123456789abcdef01234567"},"entryPoint":"Dockerfile"},"parameters":{"frontend":"dockerfile.v0","args":{"build-arg:SMOKE":"1"}}},"materials":[{"uri":"pkg:docker/%s/smoke/app@1?platform=linux%%2Famd64","digest":{"sha256":"%s"}}]}}' \
  "$R2" "$manifest" > "$work/sc-provenance.json"
"$kirc" artifact push --artifact-type application/vnd.in-toto.provenance+json --subject "$R3/smoke/sc:1" "$R3/smoke/sc" "$work/sc-provenance.json" > /dev/null
"$kirc" artifact provenance --plain "$R3/smoke/sc:1" > "$work/provenance.txt"
expect "builder: *https://example.com/smoke-builder" "$work/provenance.txt"
expect "signature: *unsigned" "$work/provenance.txt"
expect "commit: *0123456789abcdef0123456789abcdef01234567" "$work/provenance.txt"
expect "SMOKE=1" "$work/provenance.txt"
expect "base-image $R2/smoke/app:1 sha256:$manifest  \[current\]" "$work/provenance.txt"
COLUMNS=120 "$kirc" artifact provenance "$R3/smoke/sc:1" > "$work/provenance-rich.txt"
expect "Builder *https://example.com/smoke-builder" "$work/provenance-rich.txt"
expect "Materials (1)" "$work/provenance-rich.txt"
expect "base image .*$R2/smoke/app:1 .*✔ current" "$work/provenance-rich.txt"
"$kirc" artifact provenance --json --no-check-base "$R3/smoke/sc:1" > "$work/provenance.json"
expect '"role": "base-image"' "$work/provenance.json"
expect '"origin": "referrer"' "$work/provenance.json"
expect '"verification": "unsigned"' "$work/provenance.json"
expect_code 1 "$kirc" artifact provenance "oci:$sc"

step "artifact list|show|cat|pull|push|rm (referrers of a registry image, images refused)"
"$kirc" artifact list "$R3/smoke/sc:1" > "$work/artifacts.txt"
expect "Attached (2)" "$work/artifacts.txt"
expect "referrer" "$work/artifacts.txt"
"$kirc" artifact list --json "$R3/smoke/sc:1" > "$work/artifacts.json"
expect '"kind": "sbom"' "$work/artifacts.json"
expect '"kind": "provenance"' "$work/artifacts.json"
sc_sbom=$(tr -d '\n ' < "$work/artifacts.json" | grep -o '"kind":"sbom"[^}]*"reference":"[^"]*"' | grep -o '"reference":"[^"]*"' | cut -d'"' -f4)
[ -n "$sc_sbom" ] || fail "no sbom reference in artifact list --json"
"$kirc" artifact show "$sc_sbom" > "$work/artifact-show.txt"
expect "SBOM" "$work/artifact-show.txt"
expect "application/spdx+json" "$work/artifact-show.txt"
"$kirc" artifact show --json "$sc_sbom" > "$work/artifact-show.json"
expect '"artifactType": "application/spdx+json"' "$work/artifact-show.json"
"$kirc" artifact cat "$sc_sbom" > "$work/artifact-cat.json"
cmp -s "$work/sc-spdx.json" "$work/artifact-cat.json" || fail "kirc artifact cat did not print the attached SBOM"
# a file inside a chart's tgz, by its path or a unique end of it
mkdir -p "$work/chart/demo"
printf 'name: demo\n' > "$work/chart/demo/Chart.yaml"
printf 'replicas: 3\n' > "$work/chart/demo/values.yaml"
tar -czf "$work/demo-1.0.0.tgz" -C "$work/chart" demo
"$kirc" artifact push "$R3/smoke/chart:1.0.0" "$work/demo-1.0.0.tgz:application/vnd.cncf.helm.chart.content.v1.tar+gzip" > /dev/null
"$kirc" artifact cat "$R3/smoke/chart:1.0.0" values.yaml > "$work/chart-values.txt"
expect "replicas: 3" "$work/chart-values.txt"
"$kirc" artifact cat "$R3/smoke/chart:1.0.0" demo/Chart.yaml > "$work/chart-yaml.txt"
expect "name: demo" "$work/chart-yaml.txt"
expect_code 1 "$kirc" artifact cat "$R3/smoke/chart:1.0.0" nope.yaml
"$kirc" artifact show "$R3/smoke/chart:1.0.0" > "$work/chart-show.txt"
expect "demo/values.yaml" "$work/chart-show.txt"
expect_code 1 "$kirc" artifact show "$R3/smoke/sc:1"
"$kirc" artifact show "$R3/smoke/sc:1" 2> "$work/artifact-image.err" > /dev/null || true
expect "hint: kirc inspect" "$work/artifact-image.err"
mkdir -p "$work/bundle-in"
echo "replicas: 2" > "$work/bundle-in/values.yaml"
echo "# demo" > "$work/bundle-in/README.md"
"$kirc" artifact push --dry-run "$R3/smoke/bundle:1" "$work/bundle-in/values.yaml" > "$work/push-dry.txt"
expect "DRY-RUN: would push values.yaml" "$work/push-dry.txt"
"$kirc" artifact push --json --artifact-type application/vnd.example.bundle --annotation org.example=smoke \
  "$R3/smoke/bundle:1" "$work/bundle-in/values.yaml:application/yaml" "$work/bundle-in/README.md" > "$work/push.json"
expect '"digest": "sha256:' "$work/push.json"
"$kirc" artifact show "$R3/smoke/bundle:1" > "$work/bundle-show.txt"
expect "values.yaml" "$work/bundle-show.txt"
expect "org.example" "$work/bundle-show.txt"
"$kirc" artifact pull "$R3/smoke/bundle:1" "$work/bundle-out" > /dev/null
cmp -s "$work/bundle-in/values.yaml" "$work/bundle-out/values.yaml" || fail "kirc artifact pull wrote another values.yaml"
cmp -s "$work/bundle-in/README.md" "$work/bundle-out/README.md" || fail "kirc artifact pull wrote another README.md"
expect_code 2 "$kirc" artifact pull "$R3/smoke/bundle:1" "$work/bundle-out"
"$kirc" artifact pull --overwrite --json "$R3/smoke/bundle:1" "$work/bundle-out" > "$work/pull.json"
expect '"name": "README.md"' "$work/pull.json"
"$kirc" artifact pull "$R3/smoke/bundle:1" - > "$work/bundle.tar"
tar -tf "$work/bundle.tar" > "$work/bundle-tar.txt"
expect "^values.yaml$" "$work/bundle-tar.txt"
expect "^README.md$" "$work/bundle-tar.txt"
"$kirc" artifact rm --dry-run "$R3/smoke/bundle:1" > "$work/rm-dry.txt"
expect "DRY-RUN: would delete artifact" "$work/rm-dry.txt"
"$kirc" artifact rm --json "$R3/smoke/bundle:1" > "$work/rm.json"
expect '"deleted": true' "$work/rm.json"
expect_code 1 "$kirc" artifact show "$R3/smoke/bundle:1"
expect_code 1 "$kirc" artifact rm "$R3/smoke/sc:1"

step "a Helm chart as helm push stores it (no titles): artifact pull names it <name>-<version>.tgz, ls shows its kind"
helm="$work/helm"
mkdir -p "$helm/blobs/sha256" "$work/helm-chart/podinfo"
echo "name: podinfo" > "$work/helm-chart/podinfo/Chart.yaml"
tar -czf "$work/podinfo.tgz" -C "$work/helm-chart" podinfo
printf '{"name":"podinfo","version":"6.7.1","apiVersion":"v2"}' > "$work/helm-config.json"
cp "$work/podinfo.tgz" "$helm/blobs/sha256/$(sha "$work/podinfo.tgz")"
cp "$work/helm-config.json" "$helm/blobs/sha256/$(sha "$work/helm-config.json")"
printf '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json","config":{"mediaType":"application/vnd.cncf.helm.config.v1+json","digest":"sha256:%s","size":%d},"layers":[{"mediaType":"application/vnd.cncf.helm.chart.content.v1.tar+gzip","digest":"sha256:%s","size":%d}]}' \
  "$(sha "$work/helm-config.json")" "$(stat -c %s "$work/helm-config.json")" "$(sha "$work/podinfo.tgz")" "$(stat -c %s "$work/podinfo.tgz")" > "$work/helm-manifest.json"
cp "$work/helm-manifest.json" "$helm/blobs/sha256/$(sha "$work/helm-manifest.json")"
printf '{"imageLayoutVersion":"1.0.0"}' > "$helm/oci-layout"
printf '{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:%s","size":%d,"annotations":{"org.opencontainers.image.ref.name":"6.7.1"}}]}' \
  "$(sha "$work/helm-manifest.json")" "$(stat -c %s "$work/helm-manifest.json")" > "$helm/index.json"
"$kirc" copy "oci:$helm:6.7.1" "$R3/smoke/podinfo:6.7.1" > /dev/null
"$kirc" artifact show "$R3/smoke/podinfo:6.7.1" > "$work/helm-show.txt"
expect "Helm chart" "$work/helm-show.txt"
"$kirc" artifact pull "$R3/smoke/podinfo:6.7.1" "$work/helm-out" > /dev/null
cmp -s "$work/podinfo.tgz" "$work/helm-out/podinfo-6.7.1.tgz" || fail "kirc artifact pull did not write podinfo-6.7.1.tgz"
"$kirc" ls "$R3/smoke/podinfo" > "$work/helm-ls.txt"
expect "helm" "$work/helm-ls.txt"

step "artifact cache (inline and registry BuildKit cache) and mutate --strip-inline-cache"
cached="$work/cached"
mkdir -p "$cached/blobs/sha256"
cp "$sc"/blobs/sha256/* "$cached/blobs/sha256/"
sc_first_layer=$(printf '%s' "$sc_layers" | grep -o 'sha256:[0-9a-f]*' | head -n 1)
printf '{"layers":[{"blob":"%s","parent":-1}],"records":[{"digest":"sha256:%s","results":[{"layer":0,"createdAt":"2026-12-01T10:00:00Z"}]}]}' \
  "$sc_first_layer" "$(printf 'step' | sha256sum | cut -d' ' -f1)" > "$work/cache-config.json"
sed 's/}$/,"moby.buildkit.cache.v0":"'"$(base64 -w0 < "$work/cache-config.json")"'"}/' "$work/sc-config.json" > "$work/cached-config.json"
cp "$work/cached-config.json" "$cached/blobs/sha256/$(sha "$work/cached-config.json")"
printf '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json","config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"sha256:%s","size":%d},"layers":[%s]}' \
  "$(sha "$work/cached-config.json")" "$(stat -c %s "$work/cached-config.json")" "$sc_layers" > "$work/cached-manifest.json"
cp "$work/cached-manifest.json" "$cached/blobs/sha256/$(sha "$work/cached-manifest.json")"
cp "$sc/oci-layout" "$cached/oci-layout"
printf '{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:%s","size":%d}]}' \
  "$(sha "$work/cached-manifest.json")" "$(stat -c %s "$work/cached-manifest.json")" > "$cached/index.json"
"$kirc" artifact cache "oci:$cached" > "$work/cache-inline.txt"
expect "BuildKit inline cache" "$work/cache-inline.txt"
expect "1 build steps" "$work/cache-inline.txt"
"$kirc" copy -q "oci:$cached" "$R3/smoke/cached:1"
"$kirc" artifact cache --json "$R3/smoke/cached:1" > "$work/cache-inline.json"
expect '"kind": "inline"' "$work/cache-inline.json"
expect '"inImage": true' "$work/cache-inline.json"
"$kirc" artifact list "$R3/smoke/cached:1" > "$work/cached-list.txt"
expect "BuildKit inline cache" "$work/cached-list.txt"
"$kirc" mutate --strip-inline-cache "$R3/smoke/cached:1" > /dev/null
expect_code 1 "$kirc" artifact cache "$R3/smoke/cached:1"
"$kirc" inspect --config "$R3/smoke/cached:1" > "$work/cached-stripped.json"
grep -q 'moby.buildkit.cache.v0' "$work/cached-stripped.json" && fail "mutate --strip-inline-cache left the inline cache"
expect '"User":"app"' "$work/cached-stripped.json"
"$kirc" artifact push --config "$work/cache-config.json:application/vnd.buildkit.cacheconfig.v0" \
  "$R3/smoke/cached:buildcache" "$work/sc1.tar.gz:application/vnd.oci.image.layer.v1.tar+gzip" > /dev/null
"$kirc" artifact cache "$R3/smoke/cached:buildcache" > "$work/cache-registry.txt"
expect "BuildKit registry cache" "$work/cache-registry.txt"
expect "2026-12-01 10:00:00" "$work/cache-registry.txt"

step "BuildKit attestations: artifact list, artifact rm refused, mutate --strip-attestations"
attested="$work/attested"
mkdir -p "$attested/blobs/sha256"
cp "$sc"/blobs/sha256/* "$attested/blobs/sha256/"
cp "$work/sc-spdx.json" "$attested/blobs/sha256/$(sha "$work/sc-spdx.json")"
echo '{}' > "$work/att-config.json"
cp "$work/att-config.json" "$attested/blobs/sha256/$(sha "$work/att-config.json")"
sc_manifest=$(sha "$work/sc-manifest.json")
printf '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json","config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"sha256:%s","size":%d},"layers":[{"mediaType":"application/vnd.in-toto+json","digest":"sha256:%s","size":%d,"annotations":{"in-toto.io/predicate-type":"https://spdx.dev/Document"}}]}' \
  "$(sha "$work/att-config.json")" "$(stat -c %s "$work/att-config.json")" "$(sha "$work/sc-spdx.json")" "$(stat -c %s "$work/sc-spdx.json")" > "$work/att-manifest.json"
att_manifest=$(sha "$work/att-manifest.json")
cp "$work/att-manifest.json" "$attested/blobs/sha256/$att_manifest"
cp "$sc/oci-layout" "$attested/oci-layout"
printf '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:%s","size":%d,"platform":{"os":"linux","architecture":"amd64"}},{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:%s","size":%d,"platform":{"os":"unknown","architecture":"unknown"},"annotations":{"vnd.docker.reference.type":"attestation-manifest","vnd.docker.reference.digest":"sha256:%s"}}]}' \
  "$sc_manifest" "$(stat -c %s "$work/sc-manifest.json")" "$att_manifest" "$(stat -c %s "$work/att-manifest.json")" "$sc_manifest" > "$work/att-index.json"
att_index=$(sha "$work/att-index.json")
cp "$work/att-index.json" "$attested/blobs/sha256/$att_index"
printf '{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.oci.image.index.v1+json","digest":"sha256:%s","size":%d}]}' \
  "$att_index" "$(stat -c %s "$work/att-index.json")" > "$attested/index.json"
"$kirc" copy -q --all "oci:$attested" "$R3/smoke/attested:1"
"$kirc" artifact list --platform linux/amd64 "$R3/smoke/attested:1" > "$work/attested-list.txt"
expect "BuildKit index" "$work/attested-list.txt"
expect_code 1 "$kirc" artifact rm "$R3/smoke/attested@sha256:$att_manifest"
"$kirc" artifact rm "$R3/smoke/attested@sha256:$att_manifest" 2> "$work/attested-rm.err" > /dev/null || true
expect "hint: kirc mutate --strip-attestations" "$work/attested-rm.err"
"$kirc" mutate --strip-attestations=sbom "$R3/smoke/attested:1" > "$work/strip.txt"
expect "1 attestation manifest stripped" "$work/strip.txt"
"$kirc" artifact list --platform linux/amd64 "$R3/smoke/attested:1" > "$work/stripped-list.txt"
expect "nothing attached" "$work/stripped-list.txt"

step "verify (unsigned registry image, local images refused)"
expect_code 1 "$kirc" verify "$R3/smoke/sc:1"
"$kirc" verify "$R3/smoke/sc:1" > "$work/verify.txt" || true
expect "Not signed" "$work/verify.txt"
"$kirc" verify --plain "$R3/smoke/sc:1" > "$work/verify-plain.txt" || true
expect "^unsigned" "$work/verify-plain.txt"
expect_code 2 "$kirc" verify "oci:$sc"

step "docker-daemon via dind (tcp:// and http://)"
# pinned by digest like every test container; Renovate updates it (customManagers in .github/renovate.json)
dind_cid=$(docker run -d --rm --privileged -e DOCKER_TLS_CERTDIR="" -p 127.0.0.1::2375 docker:29.10.2-dind@sha256:13e787938caa6db4659ffe840640dddf1c406e2cff139d315df75c3407345ca5)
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
no_progress "$work/dind-push.txt"
DOCKER_HOST="http://127.0.0.1:$dind_port" "$kirc" copy "docker-daemon:smoke/renamed:1" "$R2/smoke/from-dind:1" 2> "$work/dind-pull.txt"
no_progress "$work/dind-pull.txt"
"$kirc" inspect --json "$R2/smoke/from-dind:1" > "$work/dind-inspect.json"
expect '"Architecture": "amd64"' "$work/dind-inspect.json"
# an archive is loaded under the destination name too, not under the name stored in it
DOCKER_HOST="tcp://127.0.0.1:$dind_port" "$kirc" copy "$work/image.tar" "docker-daemon:smoke/from-archive:1" 2> "$work/dind-archive.txt"
no_progress "$work/dind-archive.txt"
DOCKER_HOST="tcp://127.0.0.1:$dind_port" "$kirc" copy "docker-daemon:smoke/from-archive:1" "$R2/smoke/from-dind-archive:1" 2> "$work/dind-archive-pull.txt"
no_progress "$work/dind-archive-pull.txt"
# the image filesystem of a daemon image, read through a spool of the one layer it needs
DOCKER_HOST="tcp://127.0.0.1:$dind_port" "$kirc" analyze file "docker-daemon:smoke/renamed:1" /hello.txt > "$work/dind-fs.txt"
expect "hello from the kirc smoke test" "$work/dind-fs.txt"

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
# mcp_no_error <out> <id> <what>: fails when the answer to request <id> is an error result, showing it (trimmed)
mcp_no_error() {
  local line
  line=$(grep "\"id\":$2[,}]" "$1" | grep '"isError":true' | head -n 1 || true)
  [ -z "$line" ] || fail "kirc mcp $3 returned an error result: $(printf '%s' "$line" | cut -c1-1500)"
}
# mcp_expect <out> <id> <pattern> <message>: fails with <message> and the answer to request <id> (trimmed) when the
# answer does not match <pattern>
mcp_expect() {
  grep "\"id\":$2[,}]" "$1" | grep -q -- "$3" && return 0
  fail "$4: $(grep "\"id\":$2[,}]" "$1" | head -n 1 | cut -c1-1500 || true)"
}
# a read-only call, a transfer with progress notifications, and a failing call (error result)
mcp_session "$work/mcp.jsonl" "$(printf '%s\n' \
  '{"name":"inspect","arguments":{"image":"'"$R2"'/smoke/app:1","mode":"digest"}}' \
  '{"name":"copy","arguments":{"source":"'"$R2"'/smoke/app:1","destination":"oci:'"$work"'/mcp-layout:1"},"_meta":{"progressToken":"smoke"}}' \
  '{"name":"inspect","arguments":{"image":"'"$R2"'/smoke/app:nope"}}' \
  '{"name":"diff","arguments":{"imageA":"'"$R2"'/smoke/app:1","imageB":"'"$R3"'/smoke/app:mutated","types":["size","metadata","packages","file=/hello.txt"]}}' \
  '{"name":"analyze_files","arguments":{"image":"'"$R3"'/smoke/sc:1","path":"/etc/**/*.conf"}}' \
  '{"name":"analyze_file","arguments":{"image":"oci:'"$sc"'","path":"/app/data.bin","maxBytes":4096}}' \
  '{"name":"analyze_packages","arguments":{"image":"oci:'"$sc"'"}}' \
  '{"name":"scan","arguments":{"image":"oci:'"$sc"'","cve":"SMOKE-2024-0001"}}' \
  '{"name":"artifact_provenance","arguments":{"image":"'"$R3"'/smoke/sc:1"}}' \
  '{"name":"verify","arguments":{"image":"'"$R3"'/smoke/sc:1"}}' \
  '{"name":"artifact_sbom","arguments":{"image":"'"$R3"'/smoke/sc:1"}}' \
  '{"name":"artifact_sbom","arguments":{"image":"oci:'"$sc"'"}}' \
  '{"name":"artifact_list","arguments":{"image":"'"$R3"'/smoke/sc:1"}}' \
  '{"name":"artifact_cache","arguments":{"reference":"'"$R3"'/smoke/cached:buildcache"}}' \
  '{"name":"artifact_cat","arguments":{"reference":"'"$R3"'/smoke/chart:1.0.0"}}' \
  '{"name":"list","arguments":{"target":"'"$R3"'/smoke/app","tagregex":"x"}}' \
  '{"name":"delete","arguments":{"target":"'"$R2"'/smoke/app:1","dryRun":true,"allTags":true}}')"
expect '"serverInfo":{"name":"kirc"' "$work/mcp.jsonl"
expect '"name":"copy"' "$work/mcp.jsonl"
expect '"name":"delete"' "$work/mcp.jsonl"
expect '"name":"artifact_push"' "$work/mcp.jsonl"
expect '"name":"artifact_rm"' "$work/mcp.jsonl"
expect '"readOnlyHint":true' "$work/mcp.jsonl"
expect "\"digest\":\"sha256:$manifest\"" "$work/mcp.jsonl"
mcp_no_error "$work/mcp.jsonl" 3 "inspect"
grep '"notifications/progress"' "$work/mcp.jsonl" | grep -q '"progressToken":"smoke"' || fail "kirc mcp sent no progress notifications"
mcp_expect "$work/mcp.jsonl" 4 '"action":"pulled"' "kirc mcp copy did not pull the image"
[ -f "$work/mcp-layout/index.json" ] || fail "kirc mcp copy wrote no OCI layout"
mcp_expect "$work/mcp.jsonl" 5 '"isError":true' "kirc mcp inspect of a missing tag did not fail"
mcp_expect "$work/mcp.jsonl" 5 '"error":"not_found"' "kirc mcp error result lacks the structured error"
mcp_expect "$work/mcp.jsonl" 6 '"field":"env.FOO"' "kirc mcp diff did not report the env change"
grep -q '"name":"login"' "$work/mcp.jsonl" && fail "kirc mcp exposes login"
for id in 7 8 9 10 11 12; do mcp_no_error "$work/mcp.jsonl" "$id" "supply-chain call $id"; done
mcp_expect "$work/mcp.jsonl" 7 '/etc/nginx/nginx.conf' "kirc mcp analyze (files) found no config files"
mcp_expect "$work/mcp.jsonl" 8 '"encoding":"base64"' "kirc mcp analyze (file) did not base64-encode a binary file"
mcp_expect "$work/mcp.jsonl" 9 '"packageCount":3' "kirc mcp analyze (packages) did not count the packages"
mcp_expect "$work/mcp.jsonl" 10 '"affected":true' "kirc mcp scan did not find the CVE"
mcp_expect "$work/mcp.jsonl" 11 '"status":"current"' "kirc mcp provenance did not check the base image"
mcp_expect "$work/mcp.jsonl" 12 '"status":"unsigned"' "kirc mcp verify did not report an unsigned image"
mcp_expect "$work/mcp.jsonl" 13 'smoke-lib' "kirc mcp sbom did not read the attached SBOM"
mcp_expect "$work/mcp.jsonl" 14 '"isError":true' "kirc mcp sbom without an attached SBOM did not fail"
mcp_expect "$work/mcp.jsonl" 14 'analyze_packages' "kirc mcp sbom without an attached SBOM gave no hint"
mcp_expect "$work/mcp.jsonl" 15 '"kind":"provenance"' "kirc mcp artifact_list did not list the provenance referrer"
mcp_expect "$work/mcp.jsonl" 16 '"kind":"registry"' "kirc mcp artifact_cache did not read the registry cache"
mcp_expect "$work/mcp.jsonl" 17 'demo/values.yaml' "kirc mcp artifact_cat did not list the files of the chart"
mcp_expect "$work/mcp.jsonl" 18 "unknown argument 'tagregex'" "kirc mcp accepted an unknown argument"
mcp_expect "$work/mcp.jsonl" 19 '"otherTags"' "kirc mcp delete dry run did not name the other tags"
mcp_session "$work/mcp-ro.jsonl" "" --read-only
expect '"name":"inspect"' "$work/mcp-ro.jsonl"
expect '"name":"dive"' "$work/mcp-ro.jsonl"
expect '"name":"diff"' "$work/mcp-ro.jsonl"
for tool in analyze_packages analyze_files analyze_file artifact_list artifact_show artifact_cat artifact_cache artifact_sbom scan artifact_provenance verify; do
  expect "\"name\":\"$tool\"" "$work/mcp-ro.jsonl"
done
grep -q '"name":"fs_ls"' "$work/mcp-ro.jsonl" && fail "kirc mcp still exposes fs_ls"
for destructive in copy sync tag delete mutate index_create artifact_push artifact_rm; do
  grep -q "\"name\":\"$destructive\"" "$work/mcp-ro.jsonl" && fail "kirc mcp --read-only exposes $destructive"
done

echo
echo "smoke test passed: $kirc"
