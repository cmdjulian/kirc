#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT_DIR"

KIRC_BIN=""
DOCKER_BIN_MOUNT=()
CONTAINER_PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

if [[ -x /usr/local/bin/kirc ]]; then
  KIRC_BIN="/usr/local/bin/kirc"
  DOCKER_BIN_MOUNT=(-v "/usr/local/bin/kirc:/usr/local/bin/kirc:ro")
elif [[ -x "$ROOT_DIR/kirc-cli/build/native/nativeCompile/kirc" ]]; then
  KIRC_BIN="$ROOT_DIR/kirc-cli/build/native/nativeCompile/kirc"
  CONTAINER_PATH="/vhs/kirc-cli/build/native/nativeCompile:$CONTAINER_PATH"
else
  if [[ ! -x "$ROOT_DIR/kirc-cli/build/install/kirc/bin/kirc" ]]; then
    ./gradlew :kirc-cli:installDist
  fi
  KIRC_BIN="$ROOT_DIR/kirc-cli/build/install/kirc/bin/kirc"
  CONTAINER_PATH="/vhs/kirc-cli/build/install/kirc/bin:$CONTAINER_PATH"
fi

if [[ $# -eq 0 ]]; then
  TAPES=(
    docs/demos/kirc-dive.tape
    docs/demos/kirc-inspect.tape
    docs/demos/kirc-ls.tape
    docs/demos/kirc-copy.tape
  )
else
  TAPES=("$@")
fi

run_vhs() {
  local tape="$1"
  if command -v vhs >/dev/null 2>&1; then
    PATH="$(dirname "$KIRC_BIN"):$PATH" vhs "$tape"
  else
    local java_args=()
    if [[ "$KIRC_BIN" == *"/install/kirc/bin/kirc" ]]; then
      local java_home="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")}"
      java_args=(-v "$java_home:/opt/java:ro" -e "JAVA_HOME=/opt/java")
      CONTAINER_PATH="$CONTAINER_PATH:/opt/java/bin"
    fi
    docker run --rm \
      --user "$(id -u):$(id -g)" \
      -v "$ROOT_DIR:/vhs" \
      "${DOCKER_BIN_MOUNT[@]}" \
      "${java_args[@]}" \
      -e HOME=/tmp \
      -e LANG=C.UTF-8 \
      -e LC_ALL=C.UTF-8 \
      -e "PATH=$CONTAINER_PATH" \
      ghcr.io/charmbracelet/vhs "$tape"
  fi
}

for tape in "${TAPES[@]}"; do
  echo "Recording $tape..."
  run_vhs "$tape"
done

ls -lh docs/images/*.gif
