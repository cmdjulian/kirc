#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT_DIR"

if [[ ! -x kirc-cli/build/install/kirc/bin/kirc ]]; then
  ./gradlew :kirc-cli:installDist
fi

TAPES=("${@:-docs/demos/kirc-dive.tape docs/demos/kirc-inspect.tape docs/demos/kirc-ls.tape docs/demos/kirc-copy.tape}")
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
    PATH="$ROOT_DIR/kirc-cli/build/install/kirc/bin:$PATH" vhs "$tape"
  else
    local java_home="${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")}"
    docker run --rm \
      --user "$(id -u):$(id -g)" \
      -v "$ROOT_DIR:/vhs" \
      -v "$java_home:/opt/java:ro" \
      -e JAVA_HOME=/opt/java \
      -e HOME=/tmp \
      -e LANG=C.UTF-8 \
      -e LC_ALL=C.UTF-8 \
      -e "PATH=/vhs/kirc-cli/build/install/kirc/bin:/opt/java/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin" \
      ghcr.io/charmbracelet/vhs "$tape"
  fi
}

for tape in "${TAPES[@]}"; do
  echo "Recording $tape..."
  run_vhs "$tape"
done

ls -lh docs/images/*.gif
