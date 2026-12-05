#!/usr/bin/env bash
# Local benchmark comparing real `skopeo` against `kirc` (GraalVM native and JVM + JFR).
# Not part of CI. Requires Docker (for integration registries), `/usr/bin/time`, and `skopeo` on PATH.
#
#   benchmarks/skopeo-compare.sh [--size-mb 128]
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
size_mb=128
while [ $# -gt 0 ]; do
  case "$1" in
    --size-mb) size_mb=${2:?missing MB}; shift 2 ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
done

command -v skopeo >/dev/null || { echo "skopeo not found on PATH" >&2; exit 1; }
[ -x /usr/bin/time ] || { echo "/usr/bin/time not found" >&2; exit 1; }

echo "==> Building kirc JVM dist and GraalVM native binary (-O3 -march=native)"
"$root/gradlew" :samples:native-cli:installDist :samples:native-cli:nativeCompile -q
kirc_jvm="$root/samples/native-cli/build/install/kirc/bin/kirc"
kirc_native="$root/samples/native-cli/build/native/nativeCompile/kirc"

state="$root/benchmarks/build/skopeo-compare"
work="$state/work"
rm -rf "$state"
mkdir -p "$work"

KIRC_IT_REQUIRED=true bash "$root/integration/registries.sh" up "$state"
trap 'bash "$root/integration/registries.sh" down "$state"' EXIT
endpoint() { grep "^$1=" "$state/endpoints.properties" | cut -d= -f2; }
R2=$(endpoint registry2.anonymous)
R3=$(endpoint registry3.anonymous)

echo "==> Seeding ${size_mb} MiB uncompressed-layer test image into $R2/bench/raw:1"
layout="$work/seed"
mkdir -p "$layout/blobs/sha256" "$work/rootfs"
# Mix compressible and incompressible data so gzip/zstd work realistically
dd if=/dev/zero of="$work/rootfs/zeros.bin" bs=1M count=$((size_mb / 2)) status=none
dd if=/dev/urandom of="$work/rootfs/rand.bin" bs=1M count=$((size_mb - size_mb / 2)) status=none
tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -C "$work/rootfs" -cf "$work/layer.tar" zeros.bin rand.bin
layer=$(sha256sum "$work/layer.tar" | cut -d' ' -f1)
cp "$work/layer.tar" "$layout/blobs/sha256/$layer"
printf '{"architecture":"amd64","os":"linux","rootfs":{"type":"layers","diff_ids":["sha256:%s"]}}' "$layer" > "$work/config.json"
config=$(sha256sum "$work/config.json" | cut -d' ' -f1)
cp "$work/config.json" "$layout/blobs/sha256/$config"
printf '{"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json","config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"sha256:%s","size":%d},"layers":[{"mediaType":"application/vnd.oci.image.layer.v1.tar","digest":"sha256:%s","size":%d}]}' \
  "$config" "$(stat -c %s "$work/config.json")" "$layer" "$(stat -c %s "$work/layer.tar")" > "$work/manifest.json"
manifest=$(sha256sum "$work/manifest.json" | cut -d' ' -f1)
cp "$work/manifest.json" "$layout/blobs/sha256/$manifest"
echo '{"imageLayoutVersion":"1.0.0"}' > "$layout/oci-layout"
printf '{"schemaVersion":2,"manifests":[{"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:%s","size":%d}]}' \
  "$manifest" "$(stat -c %s "$work/manifest.json")" > "$layout/index.json"
"$kirc_native" copy "oci:$layout" "$R2/bench/raw:1" -q

measure() {
  local label=$1; shift
  local metrics="$work/time.txt"
  /usr/bin/time -f "wall=%e user=%U sys=%S rss_kb=%M" -o "$metrics" "$@" >/dev/null 2>&1
  printf "%-32s %s\n" "$label" "$(cat "$metrics")"
}

echo
echo "==> Benchmark results (${size_mb} MiB uncompressed layer)"
measure "skopeo inspect"                skopeo inspect --tls-verify=false "docker://$R2/bench/raw:1"
measure "kirc-native inspect"           "$kirc_native" inspect --tls-verify=false "$R2/bench/raw:1"
measure "kirc-jvm inspect"              "$kirc_jvm" inspect --tls-verify=false "$R2/bench/raw:1"

measure "skopeo list-tags"              skopeo list-tags --tls-verify=false "docker://$R2/bench/raw"
measure "kirc-native list-tags"         "$kirc_native" list-tags --tls-verify=false "$R2/bench/raw"
measure "kirc-jvm list-tags"            "$kirc_jvm" list-tags --tls-verify=false "$R2/bench/raw"

measure "skopeo copy reg->reg"          skopeo copy --src-tls-verify=false --dest-tls-verify=false -q "docker://$R2/bench/raw:1" "docker://$R3/bench/skopeo:1"
measure "kirc-native copy reg->reg"     "$kirc_native" copy --src-tls-verify=false --dest-tls-verify=false -q "$R2/bench/raw:1" "$R3/bench/native:1"
measure "kirc-jvm copy reg->reg"        "$kirc_jvm" copy --src-tls-verify=false --dest-tls-verify=false -q "$R2/bench/raw:1" "$R3/bench/jvm:1"

measure "skopeo copy reg->tar"          skopeo copy --src-tls-verify=false -q "docker://$R2/bench/raw:1" "docker-archive:$work/skopeo.tar"
measure "kirc-native copy reg->tar"     "$kirc_native" copy --src-tls-verify=false -q "$R2/bench/raw:1" "docker-archive:$work/kirc-native.tar"
measure "kirc-jvm copy reg->tar"        "$kirc_jvm" copy --src-tls-verify=false -q "$R2/bench/raw:1" "docker-archive:$work/kirc-jvm.tar"

measure "skopeo copy reg->gzip"         skopeo copy --src-tls-verify=false --dest-compress --dest-compress-format gzip -q "docker://$R2/bench/raw:1" "oci-archive:$work/skopeo-gz.tar"
measure "kirc-native copy reg->tar.gz"  "$kirc_native" copy --src-tls-verify=false -q "$R2/bench/raw:1" "oci-archive:$work/kirc-native.tar.gz"
measure "kirc-jvm copy reg->tar.gz"     "$kirc_jvm" copy --src-tls-verify=false -q "$R2/bench/raw:1" "oci-archive:$work/kirc-jvm.tar.gz"

measure "skopeo copy reg->zstd"         skopeo copy --src-tls-verify=false --dest-compress --dest-compress-format zstd -q "docker://$R2/bench/raw:1" "oci-archive:$work/skopeo-zst.tar"
measure "kirc-native copy reg->tar.zst" "$kirc_native" copy --src-tls-verify=false -q "$R2/bench/raw:1" "oci-archive:$work/kirc-native.tar.zst"
measure "kirc-jvm copy reg->tar.zst"    "$kirc_jvm" copy --src-tls-verify=false -q "$R2/bench/raw:1" "oci-archive:$work/kirc-jvm.tar.zst"

measure "skopeo copy tar.gz->reg"       skopeo copy --dest-tls-verify=false -q "oci-archive:$work/skopeo-gz.tar" "docker://$R3/bench/from-gz-skopeo:1"
measure "kirc-native copy tar.gz->reg"  "$kirc_native" copy --dest-tls-verify=false -q "oci-archive:$work/kirc-native.tar.gz" "$R3/bench/from-gz-native:1"
measure "kirc-native copy tar.zst->reg" "$kirc_native" copy --dest-tls-verify=false -q "oci-archive:$work/kirc-native.tar.zst" "$R3/bench/from-zst-native:1"

echo
echo "==> JFR profiling of kirc-jvm (copy reg->reg)"
jfr_file="$work/kirc-copy.jfr"
JAVA_OPTS="-XX:StartFlightRecording=filename=$jfr_file,settings=profile,dumponexit=true" \
  "$kirc_jvm" copy --src-tls-verify=false --dest-tls-verify=false -q "$R2/bench/raw:1" "$R3/bench/jfr:1"
jfr summary "$jfr_file" | head -n 25
echo "--- VirtualThreadPinned events ---"
jfr print --events jdk.VirtualThreadPinned "$jfr_file" || true
echo "Full recording: $jfr_file"
