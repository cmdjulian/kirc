#!/usr/bin/env bash
# Starts or stops the registries of kirc's integration tests (compose.yaml).
#
#   registries.sh up <state-dir>     starts them and writes <state-dir>/endpoints.properties
#   registries.sh down <state-dir>   stops them and removes their data
#
# endpoints.properties maps "<registry>.<auth>" (e.g. zot.basic) to "127.0.0.1:<port>". If Docker is not available or
# the registries cannot be started (e.g. images cannot be pulled offline), `up` stops what it started, writes
# "unavailable=<reason>" instead and succeeds, unless KIRC_IT_REQUIRED=true (set in CI).
# The compose project name defaults to one per state directory, so several checkouts can run side by side.
set -euo pipefail

command=${1:?usage: registries.sh up|down <state-dir>}
state=${2:?usage: registries.sh up|down <state-dir>}
here=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
mkdir -p "$state"
state=$(cd "$state" && pwd)
project=${KIRC_IT_PROJECT:-kirc-it-$(printf '%s' "$state" | cksum | cut -d' ' -f1)}
export KIRC_IT_STATE=$state
properties=$state/endpoints.properties

compose() { docker compose --progress quiet --project-name "$project" --file "$here/compose.yaml" "$@"; }

unavailable() {
  if [ "${KIRC_IT_REQUIRED:-false}" = "true" ]; then
    echo "integration registries required but unavailable: $1" >&2
    exit 1
  fi
  echo "integration registries unavailable, integration tests will be skipped: $1" >&2
  printf 'unavailable=%s\n' "$1" > "$properties"
  exit 0
}

published_port() { compose port "$1" "$2" | tail -n 1 | sed 's/.*://'; }

cleanup() { compose down --volumes --remove-orphans --timeout 2 > /dev/null 2>&1 || true; }

# Stops what was started, then skips (or fails if required) with the reason.
failed() {
  cleanup
  unavailable "$1"
}

# Polls url until it answers with one of the given statuses (any status if none are given).
wait_for() {
  local url=$1 status
  shift
  for _ in $(seq 1 120); do
    status=$(curl -s -o /dev/null -w '%{http_code}' "$url" || true)
    if [ "$status" != 000 ] && { [ $# = 0 ] || [[ " $* " == *" $status "* ]]; }; then return 0; fi
    sleep 0.5
  done
  echo "$url did not become ready (last status $status)" >&2
  return 1
}

case "$command" in
  up)
    rm -f "$properties"
    # Unexpected failures must not leave containers behind.
    trap cleanup ERR
    command -v docker > /dev/null || unavailable "docker CLI not found"
    command -v curl > /dev/null || unavailable "curl not found"
    docker info > /dev/null 2>&1 || unavailable "docker daemon not reachable"
    command -v openssl > /dev/null || unavailable "openssl not found (needed for the token signing certificate)"

    mkdir -p "$state/certs"
    if [ ! -s "$state/certs/token.crt" ]; then
      openssl req -x509 -newkey rsa:2048 -nodes -days 30 -subj "/CN=kirc-it-token" \
        -keyout "$state/certs/token.key" -out "$state/certs/token.crt" > /dev/null 2>&1
      chmod 644 "$state/certs/token.key"
    fi

    # registry:3 looks the signing key up by its JWK thumbprint (RFC 7638), registry:2 and zot by its libtrust key ID.
    awk '{ print } /^token:$/ { print "  disable_legacy_key_id: true" }' "$here/auth_config.yml" > "$state/auth3_config.yml"
    grep -q 'disable_legacy_key_id: true' "$state/auth3_config.yml" || failed "could not write auth3_config.yml"

    # The realms contain the published ports of the token services, so they have to run first.
    compose up --detach --quiet-pull auth auth3 > /dev/null || failed "could not start the token services (see the output above)"
    export KIRC_IT_REALM="http://127.0.0.1:$(published_port auth 5001)/auth"
    export KIRC_IT_REALM3="http://127.0.0.1:$(published_port auth3 5001)/auth"
    sed "s#\${KIRC_IT_REALM}#$KIRC_IT_REALM#" "$here/zot-token.json" > "$state/zot-token.json"
    compose up --detach --quiet-pull > /dev/null || failed "could not start the registries (see the output above)"
    # The token registries answer 401 without asking the token services, so they need their own check.
    for realm in "$KIRC_IT_REALM" "$KIRC_IT_REALM3"; do
      wait_for "$realm" || { compose logs auth auth3 >&2 || true; failed "token service $realm did not become ready"; }
    done

    tmp=$properties.tmp
    printf 'realm=%s\nrealm3=%s\n' "$KIRC_IT_REALM" "$KIRC_IT_REALM3" > "$tmp"
    for service in $(compose config --services); do
      case "$service" in auth | auth3) continue ;; esac
      port=$(published_port "$service" 5000)
      # registry2-anonymous -> registry2.anonymous
      printf '%s=127.0.0.1:%s\n' "${service/-/.}" "$port" >> "$tmp"
      if ! wait_for "http://127.0.0.1:$port/v2/" 200 401; then
        compose logs "$service" >&2 || true
        failed "registry $service did not become ready"
      fi
    done
    mv "$tmp" "$properties"
    echo "integration registries ($project) ready: $properties" >&2
    ;;
  down)
    if command -v docker > /dev/null && docker info > /dev/null 2>&1; then
      cleanup
    fi
    rm -f "$properties"
    ;;
  *)
    echo "usage: registries.sh up|down <state-dir>" >&2
    exit 2
    ;;
esac
