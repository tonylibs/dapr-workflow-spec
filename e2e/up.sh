#!/usr/bin/env bash
# Brings up the Tier 1 e2e stack: cluster -> Knative + Kourier -> DWS chart 1.2.0 -> WireMock.
# Idempotent: safe to re-run (it upgrades / re-applies in place).
#
#   E2E_CONTEXT    use this existing kube context instead of creating a kind cluster
#   KIND_CLUSTER   kind cluster name (default dws-e2e)
#   E2E_NAMESPACE  namespace for DWS and the tests (default dws-e2e)
#   E2E_DAPR       chart (default): Dapr comes from the chart; external: Dapr already installed
#   CHART_VERSION  DWS chart release (default 1.2.0)
#   KNATIVE_VERSION Knative Serving + Kourier release (default 1.24.0)
#   GHCR_USER / GHCR_TOKEN  required: a GitHub user and a classic token with read:packages
set -euo pipefail
cd "$(dirname "$0")"

KIND_CLUSTER="${KIND_CLUSTER:-dws-e2e}"
NS="${E2E_NAMESPACE:-dws-e2e}"
E2E_DAPR="${E2E_DAPR:-chart}"
CHART_VERSION="${CHART_VERSION:-1.2.0}"
KNATIVE_VERSION="${KNATIVE_VERSION:-1.24.0}"
CHART="oci://ghcr.io/tonylibs/charts/dws"
: "${GHCR_USER:?set GHCR_USER (GitHub user) - images and chart on ghcr.io/tonylibs are private}"
: "${GHCR_TOKEN:?set GHCR_TOKEN (classic token with read:packages)}"

log() { printf '\n==> %s\n' "$*"; }

for bin in kubectl helm; do
  command -v "$bin" >/dev/null || { echo "missing $bin" >&2; exit 1; }
done

# 1. Cluster -----------------------------------------------------------------
if [ -n "${E2E_CONTEXT:-}" ]; then
  CTX="$E2E_CONTEXT"
  log "Using existing context $CTX"
else
  command -v kind >/dev/null || { echo "missing kind (or set E2E_CONTEXT)" >&2; exit 1; }
  CTX="kind-$KIND_CLUSTER"
  if ! kind get clusters 2>/dev/null | grep -qx "$KIND_CLUSTER"; then
    log "Creating kind cluster $KIND_CLUSTER"
    kind create cluster --name "$KIND_CLUSTER" ${KIND_NODE_IMAGE:+--image "$KIND_NODE_IMAGE"} --wait 120s
  fi
fi
k() { kubectl --context "$CTX" "$@"; }

# 2. Knative Serving + Kourier (cluster-scoped, shared by every run) -----------
if ! k get crd services.serving.knative.dev >/dev/null 2>&1; then
  log "Installing Knative Serving $KNATIVE_VERSION + Kourier"
  base="https://github.com/knative"
  k apply -f "$base/serving/releases/download/knative-v$KNATIVE_VERSION/serving-crds.yaml"
  k wait --for=condition=Established --timeout=60s crd/services.serving.knative.dev
  k apply -f "$base/serving/releases/download/knative-v$KNATIVE_VERSION/serving-core.yaml"
  k apply -f "https://github.com/knative-extensions/net-kourier/releases/download/knative-v$KNATIVE_VERSION/kourier.yaml"
  k patch configmap/config-network -n knative-serving --type merge \
    -p '{"data":{"ingress-class":"kourier.ingress.networking.knative.dev"}}'
fi
k -n knative-serving rollout status deploy --timeout=300s
k -n kourier-system rollout status deploy --timeout=300s

# 3. Namespace + ghcr pull secret ---------------------------------------------
log "Namespace $NS + ghcr-pull secret"
k create namespace "$NS" --dry-run=client -o yaml | k apply -f -
k -n "$NS" create secret docker-registry ghcr-pull \
  --docker-server=ghcr.io --docker-username="$GHCR_USER" --docker-password="$GHCR_TOKEN" \
  --dry-run=client -o yaml | k apply -f -

# 4. DWS chart -----------------------------------------------------------------
log "Installing DWS chart $CHART_VERSION"
printf '%s' "$GHCR_TOKEN" | helm registry login ghcr.io -u "$GHCR_USER" --password-stdin >/dev/null
extra=()
[ "$E2E_DAPR" = "external" ] && extra+=(--set dapr.enabled=false)
helm upgrade --install dws "$CHART" --version "$CHART_VERSION" \
  --kube-context "$CTX" -n "$NS" -f values.yaml ${extra[@]+"${extra[@]}"} --wait --timeout 15m

# 5. WireMock + every case's stubs -------------------------------------------
log "WireMock + stubs"
args=()
for f in cases/*/mocks/*.json; do
  [ -e "$f" ] || continue
  case_name="$(basename "$(dirname "$(dirname "$f")")")"
  args+=(--from-file="${case_name}--$(basename "$f")=$f")
done
k -n "$NS" create configmap wiremock-mappings ${args[@]+"${args[@]}"} --dry-run=client -o yaml | k apply -f -
k -n "$NS" apply -f k8s/wiremock.yaml
k -n "$NS" rollout restart deploy/wiremock >/dev/null   # pick up changed stubs
k -n "$NS" rollout status deploy/wiremock --timeout=120s
k -n "$NS" rollout status deploy/dws-controller --timeout=300s

# Remember the context for test.sh / down.sh.
own_kind=true; [ -n "${E2E_CONTEXT:-}" ] && own_kind=false
printf 'CTX=%s\nNS=%s\nKIND_CLUSTER=%s\nOWN_KIND=%s\n' "$CTX" "$NS" "$KIND_CLUSTER" "$own_kind" > .e2e-env
log "Stack is up (context $CTX, namespace $NS). Run: make test"
