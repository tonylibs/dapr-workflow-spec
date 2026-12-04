#!/usr/bin/env bash
# Runs the Chainsaw suite against the stack from up.sh.
#   ./test.sh                 all cases
#   ./test.sh deploy-new      one case (directory name under cases/)
# Opens three port-forwards for the duration of the run and writes .hurl-vars for Hurl:
#   controller  -> svc/dws-controller:80     (DWS REST API)
#   dapr        -> controller pod's daprd :3500 (start/poll instances by app-id)
#   wiremock    -> svc/wiremock:8080          (stub request journal)
set -euo pipefail
cd "$(dirname "$0")"
[ -f .e2e-env ] || { echo "run ./up.sh first" >&2; exit 1; }
# shellcheck disable=SC1091
. ./.e2e-env
for bin in kubectl chainsaw hurl jq; do
  command -v "$bin" >/dev/null || { echo "missing $bin" >&2; exit 1; }
done

CONTROLLER_PORT="${CONTROLLER_PORT:-18080}"
DAPR_PORT="${DAPR_PORT:-13500}"
WIREMOCK_PORT="${WIREMOCK_PORT:-18081}"

pids=()
cleanup() { for p in ${pids[@]+"${pids[@]}"}; do kill "$p" 2>/dev/null || true; done; }
trap cleanup EXIT
forward() { # target local:remote
  kubectl --context "$CTX" -n "$NS" port-forward "$1" "$2" >/dev/null 2>&1 &
  pids+=($!)
}
forward svc/dws-controller "$CONTROLLER_PORT:80"
forward deploy/dws-controller "$DAPR_PORT:3500"
forward svc/wiremock "$WIREMOCK_PORT:8080"

cat > .hurl-vars <<VARS
controller=http://localhost:$CONTROLLER_PORT
dapr=http://localhost:$DAPR_PORT
wiremock=http://localhost:$WIREMOCK_PORT
namespace=$NS
VARS

# Wait until all three answer.
for url in "http://localhost:$CONTROLLER_PORT/workflows" \
           "http://localhost:$DAPR_PORT/v1.0/healthz/outbound" \
           "http://localhost:$WIREMOCK_PORT/__admin/health"; do
  for _ in $(seq 1 30); do curl -fsS -o /dev/null "$url" 2>/dev/null && break; sleep 1; done
  curl -fsS -o /dev/null "$url" || { echo "port-forward not ready: $url" >&2; exit 1; }
done

export E2E_ROOT="$PWD"   # used by steps/*.yaml and lib/*.sh
target="cases"
[ $# -gt 0 ] && target="cases/$1"
mkdir -p reports
chainsaw test --config .chainsaw.yaml --kube-context "$CTX" --namespace "$NS" --test-dir "$target"
