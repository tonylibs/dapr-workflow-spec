#!/usr/bin/env bash
# Tears down what up.sh created.
#   kind cluster made by up.sh  -> delete the cluster
#   E2E_CONTEXT (your cluster)  -> uninstall the release and delete the namespace only;
#                                  Knative is left in place (cluster-scoped, maybe shared)
set -euo pipefail
cd "$(dirname "$0")"
[ -f .e2e-env ] || { echo "nothing to tear down (.e2e-env missing)"; exit 0; }
# shellcheck disable=SC1091
. ./.e2e-env
if [ "${OWN_KIND:-false}" = "true" ]; then
  kind delete cluster --name "$KIND_CLUSTER"
else
  helm uninstall dws --kube-context "$CTX" -n "$NS" --wait || true
  kubectl --context "$CTX" delete namespace "$NS" --wait=true --ignore-not-found
fi
rm -f .e2e-env .hurl-vars
