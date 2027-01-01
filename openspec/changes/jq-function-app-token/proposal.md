## Why

Roadmap row 2m.2 limits who may call a `dws-jq` function with a Dapr access policy, but that policy runs
in the function's sidecar. On a live cluster (Knative 1.24, Dapr 1.19) any pod could `POST /run` straight
to the function, or through its Knative route, and get back a value built from `$secrets`.
[ADR 0016](../../../docs/adr/0016-dws-jq-deployment-and-secret-access.md) therefore forbids planning any
`$secrets` site until `dws-jq` itself checks that a call came through its sidecar. That blocks 5.3a,
OWS 6b and Phase 4 for those sites.

## What Changes

- **`dws-jq` checks Dapr's app API token.** With `APP_API_TOKEN` set, `POST /run` answers `401` unless the
  request carries the same value in `dapr-api-token`, the header daprd adds to every call it makes into
  its app. `/healthz` stays open for the kubelet.
- **`dws-jq` refuses to serve secrets unprotected.** An expression that reads `$secrets` with no
  `APP_API_TOKEN` fails at startup.
- **The controller wires the token.** A new setting names the Secret. Every function gets the
  `dapr.io/app-token-secret` annotation and `APP_API_TOKEN` as a `secretKeyRef`. Without the setting, a
  version with a `$secrets` site fails its deploy before any resource of its functions is applied; other sites deploy as today.
- **The chart provides the token.** With `auth.enabled=true` it creates `<release>-jq-app-api-token`, or
  uses `auth.apiTokens.jq.appApi.existingSecret`, and passes only the name to the controller.

**Consequence:** `$secrets` in a `dws-jq` expression needs `auth.enabled=true`.

## Capabilities

### New Capabilities

None.

### Modified Capabilities
- `jq-expression-function`: new `APP_API_TOKEN` setting; `POST /run` requires the token when it is set;
  `$secrets` requires it.
- `jq-expression-deployment` (added by `controller-jq-function-deploy`, not archived yet): functions carry
  the token, and a `$secrets` site cannot be deployed without one.
- `helm-dapr-api-tokens`: a fifth token, for the expression functions.

## Impact

- **Components** (each keeps its own build and gate):
  - `dws-jq`: config, server, startup check, `testdata/contract/`. Gate: `make lint && make test`.
  - `dws-controller`: `dws.jq.app-token-secret` (`DWS_JQ_APP_TOKEN_SECRET`), function synthesis and
    deploy. Gate: `./mvnw verify`.
  - `charts/dws`: token Secret, controller env, values, docs. Gate: the chart commands in
    `AGENTS.md`.
- **Contracts**: the `dws-jq` configuration contract and the machine-auth token contract in `RULES.md`.
- **DSL behavior and runtime interpretation**: none.
- **Deployed resources**: none for existing workflows, since the v1 compiler plans functions only with
  `dws.jq.v1-enabled`, off by default. It keeps refusing `$secrets` sites; lifting that is a separate
  change, after the chart pins a `dws-jq` release with this check. A chart upgrade with auth on adds one Secret.
- **Compatibility**: `dws-jq` without `APP_API_TOKEN` behaves as before for expressions without
  `$secrets`. `dws-jq` 0.1.0 ignores the token, so the `$secrets` rule is lifted only for a `dws-jq`
  release that contains this change.
- **Non-goals**: calling the finder from a compiler; a token per function or per workflow; rotating tokens
  without a restart; the controller's own app token; a NetworkPolicy.
