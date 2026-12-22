#!/usr/bin/env bash
# Write the kubeconfig the dws-gateway `kubernetes` MCP target reads (../compose.yaml mounts
# its directory at /etc/dws-kube). It holds ONE context, the local cluster, never the whole
# host kubeconfig: that one may list remote and production clusters, and every agent that
# talks to the gateway can use this cluster read-only.
#
# The API server's 127.0.0.1/localhost address is rewritten to `kubernetes`, which the
# gateway container resolves to the engine host (`extra_hosts: kubernetes:host-gateway`)
# and which Docker Desktop's API server certificate is valid for.
#
# Usage: scripts/dws-gateway-kubeconfig.sh [context]   (default: docker-desktop)
# Env:   DWS_GATEWAY_KUBE_DIR  output directory (default: ~/.kube/dws-gateway; keep it in
#                              step with the same variable in compose.yaml)
# Re-run after the local cluster is reset (its port or CA may change), then
# `docker compose restart agentgateway`.
set -euo pipefail

context=${1:-docker-desktop}
out_dir=${DWS_GATEWAY_KUBE_DIR:-$HOME/.kube/dws-gateway}
out="$out_dir/config"

if ! kubectl config get-contexts "$context" >/dev/null 2>&1; then
    echo "error: kubeconfig context '$context' not found" >&2
    exit 1
fi

mkdir -p "$out_dir"
if [ ! -w "$out_dir" ]; then
    # `docker compose up` creates a missing bind source as root.
    echo "error: $out_dir is not writable (created by Docker?); run: sudo chown $(id -u):$(id -g) '$out_dir'" >&2
    exit 1
fi

tmp=$(mktemp "$out_dir/.config.XXXXXX")
trap 'rm -f "$tmp"' EXIT
kubectl config view --raw --minify --flatten --context "$context" \
    | sed -E 's#(server: https?://)(127\.0\.0\.1|localhost)(:|/|$)#\1kubernetes\3#' >"$tmp"

server=$(KUBECONFIG="$tmp" kubectl config view -o jsonpath='{.clusters[0].cluster.server}')
case "$server" in
    https://kubernetes:*) ;;
    *)
        echo "error: context '$context' server is '$server', not a 127.0.0.1/localhost address;" \
            "only a local cluster on the engine host is supported" >&2
        exit 1
        ;;
esac

# The gateway runs as uid 65532: the file and its directory must be readable by others.
# Keep the parent directory (~/.kube) closed to other host users.
chmod 0755 "$out_dir"
chmod 0644 "$tmp"
mv "$tmp" "$out"
trap - EXIT
echo "wrote $out (context $context, server $server)"
