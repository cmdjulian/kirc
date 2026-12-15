#!/usr/bin/env bash
# Local benchmark: real `skopeo` vs the native `kirc` binary on real image archives.
# Not part of CI. Needs Docker (registry:2), skopeo, perf, /usr/bin/time, pigz, gzip, zstd.
#
#   benchmarks/skopeo-real-compare.sh [--runs 3] [--kirc path] name=archive [name=archive ...]
#
# Uses an already built native binary (default kirc-cli/build/native/nativeCompile/kirc), does not build.
# Two registry:2 containers (source, destination) keep their storage in tmpfs and are reached on their bridge IPs
# (no docker-proxy). The destination registry is recreated before every push so neither tool can skip or mount blobs;
# skopeo gets a fresh blob info cache per run. Archives, outputs and TMPDIR live in /dev/shm so disk speed is out of
# the picture. Tools alternate within each run. Per run: wall/user/sys/max RSS (/usr/bin/time; for a pipeline of two
# processes the RSS is the larger one) and perf stat counters (summed over all child processes).
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
runs=3
kirc=$root/kirc-cli/build/native/nativeCompile/kirc
images=()
while [ $# -gt 0 ]; do
  case "$1" in
    --runs) runs=${2:?}; shift 2 ;;
    --kirc) kirc=${2:?}; shift 2 ;;
    *=*) images+=("$1"); shift ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
done
[ ${#images[@]} -gt 0 ] || { echo "usage: $0 [--runs N] name=archive ..." >&2; exit 2; }
for t in skopeo perf pigz gzip zstd docker; do command -v "$t" >/dev/null || { echo "$t missing" >&2; exit 1; }; done
[ -x "$kirc" ] || { echo "kirc binary not found: $kirc" >&2; exit 1; }

export LC_ALL=C
work=/dev/shm/kirc-real-bench
out=$root/benchmarks/build/real-compare
rm -rf "$work"; mkdir -p "$work/tmp" "$out"
export TMPDIR=$work/tmp
csv=$out/results.csv
echo "image,case,tool,run,wall_s,user_s,sys_s,rss_kb,task_clock_ms,cycles,instructions,ctx_switches,migrations,page_faults,out_bytes" > "$csv"

run_registry() {
  docker rm -f "$1" >/dev/null 2>&1 || true
  docker run -d --name "$1" --tmpfs /var/lib/registry:size=6g \
    -e REGISTRY_LOG_LEVEL=error -e REGISTRY_LOG_ACCESSLOG_DISABLED=true registry:2 >/dev/null
  local ip
  ip=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' "$1")
  for _ in $(seq 1 100); do curl -sf "http://$ip:5000/v2/" >/dev/null && break; sleep 0.1; done
  echo "$ip:5000"
}
cleanup() { docker rm -f kirc-bench-src kirc-bench-dst >/dev/null 2>&1 || true; rm -rf "$work"; }
trap cleanup EXIT

SRC=$(run_registry kirc-bench-src)
DST=$(run_registry kirc-bench-dst)
reset_dst() { DST=$(run_registry kirc-bench-dst); }

# measure <image> <case> <tool> <run> <output-file-or-empty> <cmd...>
measure() {
  local image=$1 case=$2 tool=$3 run=$4 output=$5; shift 5
  rm -rf "$TMPDIR"/* "$work/xdg"; mkdir -p "$work/xdg"
  sync
  if ! XDG_DATA_HOME=$work/xdg perf stat -x, -o "$work/perf.txt" \
      -e task-clock,cycles,instructions,context-switches,cpu-migrations,page-faults -- \
      /usr/bin/time -f "%e,%U,%S,%M" -o "$work/time.txt" "$@" >/dev/null 2>"$work/err.txt"; then
    echo "FAILED: $image $case $tool" >&2; tail -5 "$work/err.txt" >&2
    echo "$image,$case,$tool,$run,FAIL,,,,,,,,,," >> "$csv"; return 0
  fi
  local p size=""
  p=$(awk -F, '/task-clock/{tc=$1} /,cycles,/{cy=$1} /,instructions,/{ins=$1} /context-switches/{cs=$1} /cpu-migrations/{mi=$1} /page-faults/{pf=$1} END{printf "%s,%s,%s,%s,%s,%s",tc,cy,ins,cs,mi,pf}' "$work/perf.txt")
  [ -n "$output" ] && [ -e "$output" ] && size=$(stat -c %s "$output")
  echo "$image,$case,$tool,$run,$(cat "$work/time.txt"),$p,$size" | tee -a "$csv"
}

for spec in "${images[@]}"; do
  name=${spec%%=*}; src=${spec#*=}
  ext=.tar; case "$src" in *.tar.gz|*.tgz) ext=.tar.gz ;; *.tar.zst) ext=.tar.zst ;; esac
  archive=$work/$name-src$ext
  cp "$src" "$archive"
  echo "==> seeding $name into $SRC/bench/$name:1"
  "$kirc" copy -q --dest-insecure "$archive" "$SRC/bench/$name:1"
  ref=$SRC/bench/$name:1
  "$kirc" copy -q --src-insecure "$ref" "$work/$name-in.tar.gz"
  "$kirc" copy -q --src-insecure "$ref" "$work/$name-in.tar.zst"
  o=$work/o

  for run in $(seq 1 "$runs"); do
    echo "==> $name run $run/$runs"
    measure "$name" inspect skopeo "$run" "" skopeo inspect --tls-verify=false "docker://$ref"
    measure "$name" inspect kirc "$run" "" "$kirc" inspect --insecure "$ref"

    reset_dst; measure "$name" "archive->reg" "skopeo (docker-archive)" "$run" "" skopeo copy -q --dest-tls-verify=false "docker-archive:$archive" "docker://$DST/b/s:1"
    reset_dst; measure "$name" "archive->reg" "skopeo (oci-archive)" "$run" "" skopeo copy -q --dest-tls-verify=false "oci-archive:$archive" "docker://$DST/b/s:1"
    reset_dst; measure "$name" "archive->reg" kirc "$run" "" "$kirc" copy -q --dest-insecure "$archive" "$DST/b/k:1"

    reset_dst; measure "$name" "reg->reg" skopeo "$run" "" skopeo copy -q --src-tls-verify=false --dest-tls-verify=false "docker://$ref" "docker://$DST/b/s:1"
    reset_dst; measure "$name" "reg->reg" kirc "$run" "" "$kirc" copy -q --src-insecure --dest-insecure "$ref" "$DST/b/k:1"

    rm -f "$o"*; measure "$name" "reg->tar" "skopeo (oci-archive)" "$run" "$o.tar" skopeo copy -q --src-tls-verify=false "docker://$ref" "oci-archive:$o.tar"
    rm -f "$o"*; measure "$name" "reg->tar" "skopeo (docker-archive)" "$run" "$o.tar" skopeo copy -q --src-tls-verify=false "docker://$ref" "docker-archive:$o.tar"
    rm -f "$o"*; measure "$name" "reg->tar" kirc "$run" "$o.tar" "$kirc" copy -q --src-insecure "$ref" "$o.tar"

    sk="skopeo copy -q --src-tls-verify=false docker://$ref oci-archive:$o.tar"
    rm -f "$o"*; measure "$name" "reg->tar.gz" "skopeo + pigz -6" "$run" "$o.tar.gz" bash -c "$sk && pigz -6 $o.tar"
    rm -f "$o"*; measure "$name" "reg->tar.gz" "skopeo + gzip -6" "$run" "$o.tar.gz" bash -c "$sk && gzip -6 $o.tar"
    rm -f "$o"*; measure "$name" "reg->tar.gz" kirc "$run" "$o.tar.gz" "$kirc" copy -q --src-insecure "$ref" "$o.tar.gz"

    rm -f "$o"*; measure "$name" "reg->tar.zst" "skopeo + zstd -3" "$run" "$o.tar.zst" bash -c "$sk && zstd -q -3 --rm $o.tar"
    rm -f "$o"*; measure "$name" "reg->tar.zst" "skopeo + zstd -3 -T0" "$run" "$o.tar.zst" bash -c "$sk && zstd -q -3 -T0 --rm $o.tar"
    rm -f "$o"*; measure "$name" "reg->tar.zst" kirc "$run" "$o.tar.zst" "$kirc" copy -q --src-insecure "$ref" "$o.tar.zst"

    reset_dst; measure "$name" "tar.gz->reg" "skopeo (docker-archive)" "$run" "" skopeo copy -q --dest-tls-verify=false "docker-archive:$work/$name-in.tar.gz" "docker://$DST/b/s:1"
    reset_dst; measure "$name" "tar.gz->reg" "skopeo (oci-archive)" "$run" "" skopeo copy -q --dest-tls-verify=false "oci-archive:$work/$name-in.tar.gz" "docker://$DST/b/s:1"
    reset_dst; measure "$name" "tar.gz->reg" kirc "$run" "" "$kirc" copy -q --dest-insecure "$work/$name-in.tar.gz" "$DST/b/k:1"

    reset_dst; measure "$name" "tar.zst->reg" "skopeo (docker-archive)" "$run" "" skopeo copy -q --dest-tls-verify=false "docker-archive:$work/$name-in.tar.zst" "docker://$DST/b/s:1"
    reset_dst; measure "$name" "tar.zst->reg" "skopeo (oci-archive)" "$run" "" skopeo copy -q --dest-tls-verify=false "oci-archive:$work/$name-in.tar.zst" "docker://$DST/b/s:1"
    reset_dst; measure "$name" "tar.zst->reg" kirc "$run" "" "$kirc" copy -q --dest-insecure "$work/$name-in.tar.zst" "$DST/b/k:1"
    rm -f "$o"*
  done
  rm -f "$archive" "$work/$name-in".*
done

echo "==> raw results: $csv"
