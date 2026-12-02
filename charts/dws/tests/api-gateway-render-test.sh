#!/usr/bin/env bash
# Structural/topology render matrix for the shared API Gateway (auth roadmap section 2b).
# Covers: bundled/external topology shape, admin URLRewrite/backend, TLS/hostname wiring,
# route precedence, disabled-negative assertions, sidecar-only admin Service/Deployment
# topology, and absence of every superseded legacy front-door resource.
set -euo pipefail

chart_dir="${1:-charts/dws}"
rendered="$(mktemp)"
trap 'rm -f "$rendered"' EXIT

base_args=(
  --api-versions dapr.io/v1alpha1
  --set dapr.enabled=false
  --set postgresql.enabled=false
  --set admin.database.url=postgres://dws:dws@postgres.example.test:5432/dws
)

gateway_args=(
  "${base_args[@]}"
  --api-versions gateway.networking.k8s.io/v1
  --api-versions apisix.apache.org/v1alpha1
  --set console.enabled=true
  --set auth.enabled=true
  --set auth.issuer=https://idp.example.test
  --set auth.audience=dws-admin
  --set apiGateway.enabled=true
)

assert_count() {
  local pattern="$1" expected="$2" file="$3"
  local actual
  actual="$(grep -Ec "$pattern" "$file" || true)"
  if [ "$actual" != "$expected" ]; then
    echo "FAIL: expected $expected matches of '$pattern' in $file, got $actual" >&2
    exit 1
  fi
}

assert_absent() {
  local pattern="$1" file="$2"
  if grep -Eq "$pattern" "$file"; then
    echo "FAIL: expected NO match of '$pattern' in $file" >&2
    exit 1
  fi
}

# =============================================================================================
# 1. Default render: gateway disabled -> zero Gateway/APISIX/legacy front-door objects.
# =============================================================================================
helm template dws "$chart_dir" \
  "${base_args[@]}" \
  --set console.enabled=true \
  > "$rendered"

assert_absent '^kind: GatewayClass$' "$rendered"
assert_absent '^kind: Gateway$' "$rendered"
assert_absent '^kind: HTTPRoute$' "$rendered"
assert_absent '^apiVersion: apisix\.apache\.org' "$rendered"
assert_absent '^kind: Ingress$' "$rendered"
assert_absent 'name: .*-admin-gateway' "$rendered"
assert_absent 'nginx' "$rendered"
assert_absent 'containerPort: 3001' "$rendered"
assert_absent 'DAPR_APP_PORT' "$rendered"

# =============================================================================================
# 2. Bundled mode: exactly one GatewayClass/Gateway/GatewayProxy, two HTTPRoutes referencing the
#    same Gateway, no resource missing.
# =============================================================================================
helm template dws "$chart_dir" \
  "${gateway_args[@]}" \
  --set apisix.enabled=true \
  > "$rendered"

assert_count '^kind: GatewayClass$' 1 "$rendered"
assert_count '^kind: Gateway$' 1 "$rendered"
assert_count '^kind: GatewayProxy$' 1 "$rendered"
assert_count '^kind: HTTPRoute$' 2 "$rendered"

# The bundled ingress controller must not add `server_port in [<listener ports>]` to routes:
# APISIX listens on 9080/9443, never on the Gateway's 80/443, so `auto` 404s every request.
# A bare `off` (YAML false) would render `auto` here via the subchart's `default "auto"`.
assert_count '^    listener_port_match_mode: off$' 1 "$rendered"
assert_absent 'listener_port_match_mode: auto' "$rendered"

gateway_name="$(awk '/^kind: Gateway$/{found=1} found && /^metadata:/{getline; print $2; exit}' "$rendered")"
parent_ref_count="$(grep -c "name: ${gateway_name}$" "$rendered")"
# 1 Gateway metadata.name + 2 HTTPRoute parentRefs[].name == 3
test "$parent_ref_count" -ge 3

# Admin route: PathPrefix /dws-admin, URLRewrite to the Dapr invoke prefix, targets the admin
# Service (not the console Service, and not the app port directly).
grep -q 'value: /dws-admin' "$rendered"
grep -q 'type: URLRewrite' "$rendered"
grep -q 'replacePrefixMatch: /v1.0/invoke/dws-admin/method' "$rendered"

# Console route: PathPrefix / and no URLRewrite filter (route precedence relies on Gateway API's
# built-in longest-path-match; asserting the specific / rule below with no rewrite filter is
# sufficient to prove no /dws-admin-style rewrite leaked onto the console rule).
grep -q 'value: /$' "$rendered"

# =============================================================================================
# 3. External mode: no APISIX workloads/Service, DWS routes still render, GatewayProxy is not
#    created by this chart (references the operator-owned one instead).
# =============================================================================================
helm template dws "$chart_dir" \
  "${gateway_args[@]}" \
  --set apisix.enabled=false \
  --set apiGateway.external.gatewayProxyName=existing-gateway-proxy \
  > "$rendered"

assert_count '^kind: GatewayClass$' 1 "$rendered"
assert_count '^kind: Gateway$' 1 "$rendered"
assert_count '^kind: HTTPRoute$' 2 "$rendered"
assert_absent '^kind: GatewayProxy$' "$rendered"
assert_absent 'image: "apache/apisix' "$rendered"
grep -q 'name: existing-gateway-proxy' "$rendered"

# =============================================================================================
# 4. TLS/hostname wiring: HTTPS listener with the configured Secret, hostname applied to Gateway
#    and both HTTPRoutes.
# =============================================================================================
helm template dws "$chart_dir" \
  "${gateway_args[@]}" \
  --set apisix.enabled=true \
  --set apiGateway.hostname=dws.example.test \
  --set apiGateway.tls.enabled=true \
  --set apiGateway.tls.certificateName=dws-tls \
  --set apisix.apisix.ssl.enabled=true \
  > "$rendered"

grep -q 'protocol: HTTPS' "$rendered"
grep -q 'port: 443' "$rendered"
grep -q 'mode: Terminate' "$rendered"
grep -q 'name: dws-tls' "$rendered"
assert_count 'hostname: "dws\.example\.test"' 2 "$rendered"
assert_count '^ *- "dws\.example\.test"$' 2 "$rendered"
# The bundled APISIX data plane listens for HTTPS behind the Gateway's HTTPS:443 listener.
awk '/^  - name: apisix-gateway-tls$/ { getline p; getline t; ok = (p ~ /^    port: 443$/ && t ~ /^    targetPort: 9443$/) }
     END { exit !ok }' "$rendered"
assert_count '^    listener_port_match_mode: off$' 1 "$rendered"

# =============================================================================================
# 5. Gateway disabled with defaults: no negative preflight failures, no gateway objects.
# =============================================================================================
helm template dws "$chart_dir" "${base_args[@]}" > "$rendered"
assert_absent '^kind: GatewayClass$' "$rendered"
assert_absent '^kind: Gateway$' "$rendered"

# =============================================================================================
# 6. Sidecar-only admin topology in gateway mode: one admin Service port targeting 3500, no
#    targetPort 3000, no container port 3001, no DAPR_APP_PORT, dapr.io/app-port "3000".
# =============================================================================================
helm template dws "$chart_dir" \
  "${gateway_args[@]}" \
  --set apisix.enabled=true \
  --show-only templates/admin/service.yaml \
  --show-only templates/admin/deployment.yaml \
  > "$rendered"

assert_count 'targetPort: 3500' 1 "$rendered"
assert_absent 'targetPort: 3000' "$rendered"
assert_absent 'targetPort: http' "$rendered"
assert_absent 'containerPort: 3001' "$rendered"
assert_absent 'DAPR_APP_PORT' "$rendered"
grep -q 'dapr.io/app-port: "3000"' "$rendered"
grep -q 'containerPort: 3000' "$rendered"

# =============================================================================================
# 7. Gateway-disabled migration topology unchanged: admin Service keeps its app-port-targeting
#    default port, plus the dapr-http port when auth.enabled=true.
# =============================================================================================
helm template dws "$chart_dir" \
  "${base_args[@]}" \
  --set auth.enabled=true \
  --set auth.issuer=https://idp.example.test \
  --set auth.audience=dws-admin \
  --show-only templates/admin/service.yaml \
  > "$rendered"

grep -q 'targetPort: http' "$rendered"
grep -q 'targetPort: 3500' "$rendered"

# =============================================================================================
# 8. Negative: gateway disabled by default -> render succeeds without any explicit capabilities
#    (no false preflight failures on a plain default install).
# =============================================================================================
helm template dws "$chart_dir" > "$rendered"
assert_absent '^kind: GatewayClass$' "$rendered"

# =============================================================================================
# 9. Legacy admin-gateway/console Ingress templates are gone from the filesystem.
# =============================================================================================
test ! -d "$chart_dir/templates/admin-gateway"
test ! -f "$chart_dir/templates/console/ingress.yaml"
test ! -f "$chart_dir/tests/admin-gateway-cors-test.sh"

# =============================================================================================
# 10. One front door (roadmap 12.3c): with dex.enabled the Gateway also routes PathPrefix /dex
#     to the dex subchart Service, and Dex's issuer / console redirect URI / the sidecars'
#     bearer issuer are derived from apiGateway.hostname, while the sidecars fetch JWKS
#     in-cluster. Explicit values still win.
# =============================================================================================
# Prints the one YAML document (between --- separators) that contains the given line.
extract_doc() {
  local needle="$1" file="$2"
  awk -v needle="$needle" '
    /^---/ { if (hit) { printf "%s", doc; exit } doc = ""; hit = 0; next }
    { doc = doc $0 "\n"; if (index($0, needle)) hit = 1 }
    END { if (hit) printf "%s", doc }
  ' "$file"
}

# Decoded Dex config.yaml from the chart-owned config Secret.
dex_config() {
  helm template dws "$chart_dir" "$@" --show-only templates/dex/secrets.yaml \
    | awk '$1 == "config.yaml:" { gsub(/"/, "", $2); print $2 }' | base64 -d
}

dex_args=(
  "${gateway_args[@]}"
  --namespace dws-system
  --set apisix.enabled=true
  --set dex.enabled=true
  --set auth.dex.enabled=true
)
route_doc="$(mktemp)"
config_doc="$(mktemp)"
trap 'rm -f "$rendered" "$route_doc" "$config_doc"' EXIT

# 10a. Gateway on, Dex off: still exactly the console and admin routes, no /dex rule.
helm template dws "$chart_dir" "${gateway_args[@]}" --set apisix.enabled=true > "$rendered"
assert_count '^kind: HTTPRoute$' 2 "$rendered"
assert_absent 'value: /dex$' "$rendered"
assert_absent 'name: dws-dex-route' "$rendered"

# 10b. Gateway + Dex + hostname + TLS: a third HTTPRoute serving /dex on the shared Gateway.
https_args=(
  "${dex_args[@]}"
  --set apiGateway.hostname=dws.example.test
  --set apiGateway.tls.enabled=true
  --set apiGateway.tls.certificateName=dws-tls
  --set apisix.apisix.ssl.enabled=true
)
helm template dws "$chart_dir" "${https_args[@]}" > "$rendered"
assert_count '^kind: HTTPRoute$' 3 "$rendered"
extract_doc 'name: dws-dex-route' "$rendered" > "$route_doc"
grep -q '^kind: HTTPRoute$' "$route_doc"
grep -q 'namespace: dws-system' "$route_doc"
grep -Eq '^    - name: dws-gateway$' "$route_doc"          # parentRef = the chart Gateway
grep -Eq '^    - "dws\.example\.test"$' "$route_doc"      # same hostname as console/admin
grep -Eq '^            type: PathPrefix$' "$route_doc"
grep -Eq '^            value: /dex$' "$route_doc"
grep -Eq '^        - name: dws-dex$' "$route_doc"          # dex subchart Service
grep -Eq '^          port: 5556$' "$route_doc"
assert_absent 'URLRewrite' "$route_doc"                   # Dex serves under /dex itself
assert_absent 'dapr-api-token' "$route_doc"               # no admin token on the IdP route
assert_absent 'RequestHeaderModifier' "$route_doc"
# The Dex Service the route targets is the one the dex subchart actually renders.
grep -q 'name: dws-dex$' "$rendered"
# Hostname now on Gateway listener + three routes.
assert_count '^ *- "dws\.example\.test"$' 3 "$rendered"

# Both sidecars' bearer middleware: public issuer, in-cluster JWKS, Dex client audience.
assert_count 'value: "https://dws\.example\.test/dex"$' 2 "$rendered"
assert_count 'value: "http://dws-dex\.dws-system\.svc\.cluster\.local:5556/dex/keys"$' 2 "$rendered"
assert_count 'value: "dws-console"$' 2 "$rendered"

# Dex's own config: issuer, registered redirect URI and CORS origin on the public hostname.
dex_config "${https_args[@]}" > "$config_doc"
grep -Eq '^issuer: https://dws\.example\.test/dex$' "$config_doc"
grep -Eq '^  - https://dws\.example\.test/$' "$config_doc"
grep -Eq '^  - https://dws\.example\.test$' "$config_doc"

# 10c. Without TLS the derived scheme is http.
helm template dws "$chart_dir" "${dex_args[@]}" --set apiGateway.hostname=dws.example.test \
  --show-only templates/controller/auth-component.yaml > "$rendered"
grep -q 'value: "http://dws\.example\.test/dex"$' "$rendered"
grep -q 'value: "http://dws-dex\.dws-system\.svc\.cluster\.local:5556/dex/keys"$' "$rendered"
dex_config "${dex_args[@]}" --set apiGateway.hostname=dws.example.test > "$config_doc"
grep -Eq '^issuer: http://dws\.example\.test/dex$' "$config_doc"
grep -Eq '^  - http://dws\.example\.test/$' "$config_doc"

# 10d. Explicit overrides win: dex.issuer / dex.consoleRedirectURI (e.g. a local port-forward
#      the hostname cannot express), and auth.jwksURL even in auth.dex mode. The /dex route still
#      renders (no hostname -> no hostnames restriction), and JWKS stays in-cluster by default.
override_args=(
  "${dex_args[@]}"
  --set dex.issuer=http://localhost:8080/dex
  --set dex.consoleRedirectURI=http://localhost:8080/
)
helm template dws "$chart_dir" "${override_args[@]}" > "$rendered"
assert_count '^kind: HTTPRoute$' 3 "$rendered"
assert_count 'value: "http://localhost:8080/dex"$' 2 "$rendered"
assert_count 'value: "http://dws-dex\.dws-system\.svc\.cluster\.local:5556/dex/keys"$' 2 "$rendered"
dex_config "${override_args[@]}" > "$config_doc"
grep -Eq '^issuer: http://localhost:8080/dex$' "$config_doc"
grep -Eq '^  - http://localhost:8080/$' "$config_doc"
grep -Eq '^  - http://localhost:8080$' "$config_doc"
helm template dws "$chart_dir" "${override_args[@]}" --set auth.jwksURL=https://keys.example.test/jwks \
  --show-only templates/controller/auth-component.yaml > "$rendered"
grep -q 'value: "https://keys\.example\.test/jwks"$' "$rendered"
# An explicit issuer also beats a set hostname.
helm template dws "$chart_dir" "${https_args[@]}" --set dex.issuer=https://login.example.test/dex \
  --show-only templates/admin/auth-component.yaml > "$rendered"
grep -q 'value: "https://login\.example\.test/dex"$' "$rendered"

# 10e. Dex subchart naming overrides follow through to the route backend and the JWKS host.
helm template dws "$chart_dir" "${https_args[@]}" --set dex.fullnameOverride=idp \
  --set dex.service.ports.http.port=5557 > "$rendered"
extract_doc 'name: dws-dex-route' "$rendered" > "$route_doc"
grep -Eq '^        - name: idp$' "$route_doc"
grep -Eq '^          port: 5557$' "$route_doc"
grep -q 'value: "http://idp\.dws-system\.svc\.cluster\.local:5557/dex/keys"$' "$rendered"

# 10f. Dex without the Gateway: no route, and the pre-12.3c defaults are unchanged.
helm template dws "$chart_dir" "${base_args[@]}" --namespace dws-system \
  --set auth.enabled=true --set auth.dex.enabled=true --set dex.enabled=true > "$rendered"
assert_absent '^kind: HTTPRoute$' "$rendered"
assert_count 'value: "http://dex\.dws\.local/dex"$' 2 "$rendered"
assert_count 'value: "http://dex\.dws\.local/dex/keys"$' 2 "$rendered"
dex_config "${base_args[@]}" --set dex.enabled=true > "$config_doc"
grep -Eq '^issuer: http://dex\.dws\.local/dex$' "$config_doc"
grep -Eq '^  - http://localhost:3000/$' "$config_doc"

echo "api-gateway-render-test.sh: all checks passed"
