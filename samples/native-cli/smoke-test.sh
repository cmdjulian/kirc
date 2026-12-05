#!/usr/bin/env bash
# Smoke test of the sample CLI: runs every command against the integration registries.
#
#   smoke-test.sh <kirc binary> <integration/registries.sh> <state-dir>
#
# Starts the registries in <state-dir> (stopped on exit), builds a tiny OCI layout with shell tools, then pushes,
# resolves, lists, copies, pulls, exports (tar, tar.gz, tar.zst), imports and logs in with a Docker config; then the
# same with a two-platform index and the platform options, and checks the exit codes of failures.
set -euo pipefail

kirc=${1:?usage: smoke-test.sh <kirc binary> <registries.sh> <state-dir>}
registries=${2:?registries.sh missing}
state=${3:?state dir missing}
work=$state/work

KIRC_IT_REQUIRED=true bash "$registries" up "$state"
trap 'bash "$registries" down "$state"' EXIT
rm -rf "$work"
mkdir -p "$work"
endpoint() { grep "^$1=" "$state/endpoints.properties" | cut -d= -f2; }
R2=$(endpoint registry2.anonymous)
R3=$(endpoint registry3.anonymous)
BASIC=$(endpoint registry2.basic)
TOKEN=$(endpoint registry3.token)

# an empty Docker config: anonymous unless a step sets its own
export DOCKER_CONFIG=$work/docker-anonymous
mkdir -p "$DOCKER_CONFIG"
echo '{}' > "$DOCKER_CONFIG/config.json"
unset DOCKER_AUTH_CONFIG

step() { echo; echo "==> $*"; }
fail() { echo "SMOKE TEST FAILED: $*" >&2; exit 1; }
expect() { grep -q -- "$1" "$2" || { cat "$2" >&2; fail "expected '$1' in $2"; }; }
sha() { sha256sum "$1" | cut -d' ' -f1; }
# the exit code of a command, its output discarded
code() { local c=0; "$@" > /dev/null 2>&1 || c=$?; echo "$c"; }
expect_code() { local expected=$1; shift; local c; c=$(code "$@"); [ "$c" = "$expected" ] || fail "expected exit code $expected, got $c: $*"; }

step "help and version"
"$kirc" --help > "$work/help.txt"
expect "Commands:" "$work/help.txt"
expect "login <registry>" "$work/help.txt"
"$kirc" version | grep -q '^kirc ' || fail "version"
expect_code 2 "$kirc" frobnicate
expect_code 2 "$kirc" resolve
expect_code 2 "$kirc" resolve "not a reference!"
expect_code 2 "$kirc" pull --platform linux/amd64 --all-platforms localhost:1/a:1 "$work/x"
expect_code 2 "$kirc" login "bad host!" smoke/app
expect_code 2 "$kirc" login localhost:1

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

step "push the layout"
"$kirc" push "$layout" "$R2/smoke/app:1" > "$work/push.txt"
expect "pushed $R2/smoke/app:1@sha256:$manifest" "$work/push.txt"

step "tags"
"$kirc" tags "$R2/smoke/app" > "$work/tags.txt"
expect "^1$" "$work/tags.txt"

step "resolve"
"$kirc" resolve "$R2/smoke/app:1" > "$work/resolve.txt"
expect "digest:    sha256:$manifest" "$work/resolve.txt"
expect "config:    sha256:$config" "$work/resolve.txt"
expect "platform:  linux/amd64" "$work/resolve.txt"
"$kirc" resolve --all "$R2/smoke/app:1" > "$work/resolve-all.txt"
[ "$(grep -c '^manifest:' "$work/resolve-all.txt")" = 1 ] || fail "resolve --all of a single image"
if "$kirc" resolve "$R2/smoke/app:missing" 2> "$work/missing.txt"; then fail "resolving a missing tag must fail"; fi
expect "kirc:" "$work/missing.txt"

step "copy across registries"
"$kirc" copy "$R2/smoke/app:1" "$R3/smoke/app:copied" > "$work/copy.txt"
expect "copied $R3/smoke/app:copied@sha256:$manifest" "$work/copy.txt"

step "pull into a layout"
"$kirc" pull "$R3/smoke/app:copied" "$work/pulled" > "$work/pull.txt"
expect "pulled .*@sha256:$manifest" "$work/pull.txt"
[ "$(sha "$work/pulled/blobs/sha256/$layer")" = "$layer" ] || fail "pulled layer differs"
expect "smoke/app:copied" "$work/pulled/index.json"

step "export, import and push archives"
for archive in image.tar image.tar.gz image.tar.zst; do
  "$kirc" export "$R3/smoke/app:copied" -o "$work/$archive" > "$work/export.txt"
  expect "exported .*@sha256:$manifest" "$work/export.txt"
  name=$(echo "$archive" | tr . -)
  "$kirc" import "$work/$archive" "$R2/smoke/imported:$name" > "$work/import.txt"
  expect "imported $R2/smoke/imported:$name@sha256:$manifest" "$work/import.txt"
done
case "$(head -c 4 "$work/image.tar.zst" | od -An -tx1 | tr -d ' ')" in 28b52ffd) ;; *) fail "image.tar.zst is not zstd" ;; esac
"$kirc" export "$R3/smoke/app:copied" -o "$work/legacy.tar" --format legacy > /dev/null
"$kirc" import "$work/image.tar" > "$work/import-saved.txt"
expect "imported $R3/smoke/app:copied@sha256:$manifest" "$work/import-saved.txt"
"$kirc" push "$work/legacy.tar" "$R2/smoke/legacy:1" --zstd > "$work/push-legacy.txt"
expect "pushed $R2/smoke/legacy:1@" "$work/push-legacy.txt"

step "a two-platform index: push, resolve, pull, copy and export by platform"
multi=$work/multi
mkdir -p "$multi/blobs/sha256"
cp "$layout/blobs/sha256/"* "$multi/blobs/sha256/"
printf '{"architecture":"arm64","os":"linux","variant":"v8","config":{"Cmd":["/hello.txt"]},"rootfs":{"type":"layers","diff_ids":["sha256:%s"]}}' "$diff_id" > "$work/config-arm64.json"
arm_config=$(sha "$work/config-arm64.json")
cp "$work/config-arm64.json" "$multi/blobs/sha256/$arm_config"
printf '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json","config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"sha256:%s","size":%d},"layers":[{"mediaType":"application/vnd.oci.image.layer.v1.tar+gzip","digest":"sha256:%s","size":%d}]}' \
  "$arm_config" "$(stat -c %s "$work/config-arm64.json")" "$layer" "$(stat -c %s "$work/layer.tar.gz")" > "$work/manifest-arm64.json"
arm=$(sha "$work/manifest-arm64.json")
cp "$work/manifest-arm64.json" "$multi/blobs/sha256/$arm"
printf '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:%s","size":%d,"platform":{"architecture":"amd64","os":"linux"}},{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:%s","size":%d,"platform":{"architecture":"arm64","os":"linux","variant":"v8"}}]}' \
  "$manifest" "$(stat -c %s "$work/manifest.json")" "$arm" "$(stat -c %s "$work/manifest-arm64.json")" > "$work/index.json"
index=$(sha "$work/index.json")
cp "$work/index.json" "$multi/blobs/sha256/$index"
echo '{"imageLayoutVersion":"1.0.0"}' > "$multi/oci-layout"
printf '{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.oci.image.index.v1+json","digest":"sha256:%s","size":%d,"annotations":{"org.opencontainers.image.ref.name":"1"}}]}' \
  "$index" "$(stat -c %s "$work/index.json")" > "$multi/index.json"

"$kirc" push "$multi" "$R2/smoke/multi:1" > "$work/push-multi.txt"
expect "pushed $R2/smoke/multi:1@sha256:$index" "$work/push-multi.txt"
"$kirc" resolve --all "$R2/smoke/multi:1" > "$work/resolve-multi.txt"
[ "$(grep -c '^manifest:' "$work/resolve-multi.txt")" = 2 ] || { cat "$work/resolve-multi.txt" >&2; fail "resolve --all lists both platforms"; }
expect "manifest:  sha256:$manifest" "$work/resolve-multi.txt"
expect "manifest:  sha256:$arm" "$work/resolve-multi.txt"
expect "index:     sha256:$index" "$work/resolve-multi.txt"
"$kirc" resolve --platform linux/arm64 "$R2/smoke/multi:1" > "$work/resolve-arm.txt"
expect "manifest:  sha256:$arm" "$work/resolve-arm.txt"
expect "platform:  linux/arm64" "$work/resolve-arm.txt"

"$kirc" pull --all-platforms "$R2/smoke/multi:1" "$work/pulled-multi" > "$work/pull-multi.txt"
expect "pulled .*@sha256:$index" "$work/pull-multi.txt"
for digest in "$index" "$manifest" "$arm" "$config" "$arm_config" "$layer"; do
  [ -f "$work/pulled-multi/blobs/sha256/$digest" ] || fail "pull --all-platforms misses $digest"
done
"$kirc" pull --platform linux/arm64 "$R2/smoke/multi:1" "$work/pulled-arm" > /dev/null
[ -f "$work/pulled-arm/blobs/sha256/$arm_config" ] || fail "pull --platform misses the arm64 config"
[ ! -f "$work/pulled-arm/blobs/sha256/$config" ] || fail "pull --platform linux/arm64 pulled the amd64 config"

"$kirc" copy --all-platforms "$R2/smoke/multi:1" "$R3/smoke/multi:all" > "$work/copy-multi.txt"
expect "copied $R3/smoke/multi:all@sha256:$index" "$work/copy-multi.txt"
"$kirc" copy --platform linux/arm64 "$R2/smoke/multi:1" "$R3/smoke/multi:arm" > /dev/null
"$kirc" resolve --platform linux/arm64 "$R3/smoke/multi:arm" > "$work/resolve-copied-arm.txt"
expect "manifest:  sha256:$arm" "$work/resolve-copied-arm.txt"

"$kirc" export --all-platforms --format oci "$R2/smoke/multi:1" -o "$work/multi-oci.tar" > /dev/null
tar -tf "$work/multi-oci.tar" > "$work/multi-oci.txt"
expect "^oci-layout$" "$work/multi-oci.txt"
expect "blobs/sha256/$arm$" "$work/multi-oci.txt"
"$kirc" import "$work/multi-oci.tar" "$R3/smoke/multi:imported" > "$work/import-multi.txt"
expect "imported $R3/smoke/multi:imported@sha256:$index" "$work/import-multi.txt"
"$kirc" export --platform linux/arm64 "$R2/smoke/multi:1" -o "$work/arm.tar.gz" > /dev/null
"$kirc" import "$work/arm.tar.gz" "$R3/smoke/arm:1" > /dev/null
"$kirc" resolve "$R3/smoke/arm:1" --platform linux/arm64 > "$work/resolve-imported-arm.txt"
expect "config:    sha256:$arm_config" "$work/resolve-imported-arm.txt"

step "login and push with credentials from a Docker config"
auth=$(printf 'kirc:kirc-secret' | base64)
wrong=$(printf 'kirc:wrong' | base64)
export DOCKER_CONFIG=$work/docker
mkdir -p "$DOCKER_CONFIG"
printf '{"auths":{"%s":{"auth":"%s"},"%s":{"auth":"%s"}}}' "$BASIC" "$auth" "$TOKEN" "$auth" > "$DOCKER_CONFIG/config.json"
"$kirc" login "$R2" smoke/app | grep -q "does not require authentication" || fail "login to an anonymous registry"
"$kirc" login "$BASIC" smoke/app | grep -q "Login Succeeded" || fail "login with Basic"
"$kirc" login "$TOKEN" smoke/app | grep -q "Login Succeeded" || fail "login with a token"
"$kirc" copy "$R2/smoke/app:1" "$BASIC/smoke/app:1" > /dev/null
"$kirc" copy "$R2/smoke/app:1" "$TOKEN/smoke/app:1" > /dev/null
"$kirc" resolve "$TOKEN/smoke/app:1" | grep -q "sha256:$manifest" || fail "resolve with a token"
printf '{"auths":{"%s":{"auth":"%s"},"%s":{"auth":"%s"}}}' "$BASIC" "$wrong" "$TOKEN" "$wrong" > "$DOCKER_CONFIG/config.json"
for registry in "$BASIC" "$TOKEN"; do
  c=0; "$kirc" login "$registry" smoke/app > /dev/null 2> "$work/login.txt" || c=$?
  [ "$c" = 1 ] || fail "login to $registry with a wrong password must fail with exit code 1, got $c"
  expect "login to $registry failed" "$work/login.txt"
done

echo
echo "smoke test passed: $kirc"
