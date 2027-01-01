#!/usr/bin/env bash
# Render contract for the dws-jq expression functions (ADR 0016): the controller env naming the
# image and the dedicated <fullname>-jq ServiceAccount, that account's pull Secrets, and the
# optional get-only Secret grant from controller.jq.secretNames, and the controller.jq.v1Enabled switch.
#
# Run: bash charts/dws/tests/jq-functions-render-test.sh [chart_dir]
set -euo pipefail

chart_dir="${1:-charts/dws}"
umask 077
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

fail() { echo "FAIL: $1" >&2; exit 1; }

base_args=(
  --api-versions dapr.io/v1alpha1
  --set dapr.enabled=false
  --set postgresql.enabled=false
  --set admin.database.url=postgres://dws:dws@postgres.example.test:5432/dws
)

render() {
  local scenario="$1" release="$2"
  shift 2
  if ! helm template "$release" "$chart_dir" "${base_args[@]}" "$@" >"$work/$scenario.yaml" 2>"$work/$scenario.err"; then
    echo "FAIL: helm template unexpectedly failed for scenario '$scenario':" >&2
    head -c 1000 "$work/$scenario.err" >&2
    exit 1
  fi
}

# Every document of the given kind and metadata.name, without comment lines.
doc() {
  awk -v kind="$2" -v name="$3" '
    function flush() {
      if (k == kind && n == name) printf "%s", body
      body = ""; k = ""; n = ""; meta = 0
    }
    /^---[ \t]*$/ { flush(); next }
    /^[ \t]*#/ { next }
    { body = body $0 "\n" }
    /^kind: / { k = $2 }
    /^metadata:/ { meta = 1; next }
    /^[^ ]/ { meta = 0 }
    meta && /^  name: / { n = $2; gsub(/"/, "", n) }
    END { flush() }
  ' "$work/$1.yaml"
}

# Names of the Role/RoleBinding documents that mention the given ServiceAccount.
rbac_mentioning() {
  awk -v account="$2" '
    function flush() { if (rbac && hit) print k; rbac = 0; hit = 0 }
    /^---[ \t]*$/ { flush(); next }
    /^[ \t]*#/ { next }
    /^kind: (Cluster)?Role(Binding)?$/ { rbac = 1; k = $2 }
    $0 ~ ("name: \"?" account "\"?$") { hit = 1 }
    END { flush() }
  ' "$work/$1.yaml"
}

env_value() {
  awk -v n="$2" '$0 ~ ("name: " n "$") {
    getline
    sub(/^[[:space:]]*value: */, ""); gsub(/"/, "")
    print
    exit
  }' "$work/$1.yaml"
}

pull_secrets() {
  doc "$1" ServiceAccount "$2" | awk '
    /^imagePullSecrets:/ { p = 1; next }
    p && /^[ -]/ { sub(/^[ -]*name: */, ""); gsub(/"/, ""); printf "%s ", $0; next }
    { p = 0 }
  '
}

# The document from its `rules:`/`subjects:` key to the end.
from_key() { awk -v key="$1:" '$0 == key { p = 1 } p'; }

assert_equals() {
  [ "$1" = "$2" ] || fail "$3: expected '$2', got '$1'"
}

# --- Default: account and env, no permissions ----------------------------------------------------
render default dws --namespace release-space
account="$(doc default ServiceAccount dws-jq)"
[ -n "$account" ] || fail "default render has no dws-jq ServiceAccount"
grep -qx '  namespace: release-space' <<<"$account" || fail "dws-jq is not in the release namespace"
grep -qx '    app.kubernetes.io/component: step' <<<"$account" || fail "dws-jq lacks the step component label"
grep -qx '    app.kubernetes.io/instance: dws' <<<"$account" || fail "dws-jq lacks the common labels"
assert_equals "$(pull_secrets default dws-jq)" "" "default dws-jq pull Secrets"
assert_equals "$(rbac_mentioning default dws-jq)" "" "default render grants RBAC to dws-jq"
assert_equals "$(env_value default DWS_JQ_SERVICE_ACCOUNT)" dws-jq "DWS_JQ_SERVICE_ACCOUNT"
image="$(env_value default DWS_IMAGES_JQ)"
[[ "$image" == ghcr.io/tonylibs/dws-jq:?* ]] || fail "DWS_IMAGES_JQ is '$image'"

assert_equals "$(env_value default DWS_JQ_V1_ENABLED)" "" "DWS_JQ_V1_ENABLED by default"

# --- Planning switch -----------------------------------------------------------------------------
render v1_on dws --set controller.jq.v1Enabled=true
assert_equals "$(env_value v1_on DWS_JQ_V1_ENABLED)" true "DWS_JQ_V1_ENABLED when enabled"
render v1_off dws --set controller.jq.v1Enabled=false
assert_equals "$(env_value v1_off DWS_JQ_V1_ENABLED)" "" "DWS_JQ_V1_ENABLED when disabled"

render empty dws --set-json 'controller.jq.secretNames=[]'
assert_equals "$(rbac_mentioning empty dws-jq)" "" "empty secretNames grants RBAC to dws-jq"

# --- Allow-listed Secrets: one get-only rule, one subject ----------------------------------------
render secrets myrel --namespace release-space --set namespaceOverride=workloads \
  --set-json 'controller.jq.secretNames=["api-token","db.creds"]'
role="$(doc secrets Role myrel-dws-jq)"
[ -n "$role" ] || fail "no Role for controller.jq.secretNames"
grep -qx '  namespace: workloads' <<<"$role" || fail "Role is not in the workload namespace"
assert_equals "$(from_key rules <<<"$role")" 'rules:
  - apiGroups: [""]
    resources: ["secrets"]
    resourceNames:
      - api-token
      - db.creds
    verbs: ["get"]' "Role rules"
binding="$(doc secrets RoleBinding myrel-dws-jq)"
grep -qx '  namespace: workloads' <<<"$binding" || fail "RoleBinding is not in the workload namespace"
assert_equals "$(from_key subjects <<<"$binding")" 'subjects:
  - kind: ServiceAccount
    name: myrel-dws-jq
    namespace: workloads
roleRef:
  kind: Role
  name: myrel-dws-jq
  apiGroup: rbac.authorization.k8s.io' "RoleBinding subjects and roleRef"
assert_equals "$(rbac_mentioning secrets myrel-dws-jq | sort | tr '\n' ' ')" "Role RoleBinding " \
  "RBAC objects naming the jq account"
assert_equals "$(env_value secrets DWS_JQ_SERVICE_ACCOUNT)" myrel-dws-jq "custom DWS_JQ_SERVICE_ACCOUNT"

# The controller's own Role never depends on the allow-list.
render unlisted myrel --namespace release-space --set namespaceOverride=workloads
assert_equals "$(doc secrets Role myrel-dws-controller)" "$(doc unlisted Role myrel-dws-controller)" \
  "controller Role with and without secretNames"
[ -n "$(doc unlisted Role myrel-dws-controller)" ] || fail "no controller Role to compare"

# --- Schema --------------------------------------------------------------------------------------
render_fails() {
  local scenario="$1"
  shift
  if helm template dws "$chart_dir" "${base_args[@]}" "$@" >"$work/$scenario.out" 2>"$work/$scenario.err"; then
    fail "expected scenario '$scenario' to fail Helm validation"
  fi
  grep -qE 'controller[./]jq' "$work/$scenario.err" \
    || fail "scenario '$scenario' failed without a controller.jq schema diagnostic"
}

render_fails upper_case --set-json 'controller.jq.secretNames=["Api_Token"]'
render_fails wildcard --set-json 'controller.jq.secretNames=["*"]'
render_fails empty_name --set-json 'controller.jq.secretNames=[""]'
render_fails trailing_dot --set-json 'controller.jq.secretNames=["api."]'
render_fails duplicate --set-json 'controller.jq.secretNames=["a","a"]'
render_fails scalar --set-string controller.jq.secretNames=api-token
render_fails v1_enabled_string --set-string controller.jq.v1Enabled=true
render_fails unknown_key --set 'controller.jq.secretName[0]=api-token'

# --- Pull Secrets: inherit the global list, or replace it ----------------------------------------
global=(--set 'imagePullSecrets[0].name=regcred')
render inherited dws "${global[@]}"
assert_equals "$(pull_secrets inherited dws-jq)" "regcred " "inherited dws-jq pull Secrets"
render null_override dws "${global[@]}" --set-json 'controller.images.jq.imagePullSecrets=null'
assert_equals "$(pull_secrets null_override dws-jq)" "regcred " "null override dws-jq pull Secrets"
render overridden dws "${global[@]}" --set-json 'controller.images.jq.imagePullSecrets=[{"name":"jq-cred"}]'
assert_equals "$(pull_secrets overridden dws-jq)" "jq-cred " "overridden dws-jq pull Secrets"
assert_equals "$(pull_secrets overridden dws-task)" "regcred " "dws-task pull Secrets under a jq override"
if grep -q 'DWS_IMAGES_PULL_SECRETS_' "$work/overridden.yaml"; then
  fail "a jq override must not reach the controller's per-step pull-Secret env"
fi
render cleared dws "${global[@]}" --set-json 'controller.images.jq.imagePullSecrets=[]'
assert_equals "$(pull_secrets cleared dws-jq)" "" "[] override dws-jq pull Secrets"
render_fails_pull="$work/bad_pull.err"
if helm template dws "$chart_dir" "${base_args[@]}" \
  --set-string controller.images.jq.imagePullSecrets=jq-cred >/dev/null 2>"$render_fails_pull"; then
  fail "a scalar jq imagePullSecrets passed the schema"
fi
grep -q imagePullSecrets "$render_fails_pull" || fail "scalar jq imagePullSecrets failed without a diagnostic"

# --- --reuse-values from a release that predates both keys ---------------------------------------
render predates dws --set controller.images.jq=null --set controller.jq=null
[ -n "$(doc predates ServiceAccount dws-jq)" ] || fail "no dws-jq ServiceAccount without the new values"
assert_equals "$(env_value predates DWS_IMAGES_JQ)" "" "DWS_IMAGES_JQ without controller.images.jq"

# A reused release that only adds a jq pull Secret has no repository or tag: the controller's own
# default image must stand, never "<no value>:<no value>".
render pull_secret_only dws --set controller.images.jq.repository=null --set controller.images.jq.tag=null \
  --set-json 'controller.images.jq.imagePullSecrets=[{"name":"jq-cred"}]'
assert_equals "$(env_value pull_secret_only DWS_IMAGES_JQ)" "" "DWS_IMAGES_JQ without repository and tag"
assert_equals "$(pull_secrets pull_secret_only dws-jq)" "jq-cred " "dws-jq pull Secrets without an image"
# Half a reference cannot be honoured, so it is refused rather than ignored.
for missing in repository tag; do
  if helm template dws "$chart_dir" "${base_args[@]}" \
    --set "controller.images.jq.$missing=null" >/dev/null 2>"$work/half.err"; then
    fail "controller.images.jq without $missing rendered"
  fi
  grep -q 'controller.images.jq needs both repository and tag' "$work/half.err" \
    || fail "controller.images.jq without $missing failed without a diagnostic"
done

# --- Long names ----------------------------------------------------------------------------------
# The jq account may read Secrets, so no fullname may make its name equal to another account's.
for length in 59 60 61 62 63; do
  long="$(printf 'a%.0s' $(seq "$length"))"
  render long dws --set fullnameOverride="$long" --set-json 'controller.jq.secretNames=["api-token"]'
  assert_equals "$(env_value long DWS_JQ_SERVICE_ACCOUNT)" "$long-jq" "jq account, fullname of $length"
  [ -n "$(doc long ServiceAccount "$long-jq")" ] || fail "no $long-jq ServiceAccount"
  assert_equals "$(doc long RoleBinding "$long-jq" | from_key subjects | awk '/^    name:/ { print $2 }')" \
    "$long-jq" "jq RoleBinding subject, fullname of $length"
  for account in DWS_TASK_SERVICE_ACCOUNT DWS_TASK_OVERRIDE_SERVICE_ACCOUNT DWS_ORCHESTRATOR_SERVICE_ACCOUNT; do
    [ "$(env_value long "$account")" != "$long-jq" ] || fail "$account is the jq account, fullname of $length"
  done
done

# --- Controller disabled -------------------------------------------------------------------------
render controller_disabled dws --set controller.enabled=false \
  --set-json 'controller.jq.secretNames=["api-token"]'
render controller_disabled_shared dws --set controller.enabled=false \
  --set imagePullServiceAccount.enabled=true --set console.enabled=true \
  --set-json 'controller.jq.secretNames=["api-token"]'
for scenario in controller_disabled controller_disabled_shared; do
  if grep -Eq 'dws-jq|DWS_JQ_|DWS_IMAGES_JQ' "$work/$scenario.yaml"; then
    fail "jq resources rendered with controller.enabled=false ($scenario)"
  fi
done

echo "jq-functions-render-test.sh: all checks passed"
