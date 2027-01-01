## Context

`dws-admin` already closes the same hole with Dapr's app API token (auth roadmap Phase 10). This change
applies that pattern to the expression functions of 2m.2, whose pods the controller creates.

Facts checked for this design:

| Fact | Source |
|---|---|
| With an app token configured, daprd always sends it to the app as `dapr-api-token`, on service invocation too. | Dapr 1.19 docs, "Authenticate requests from Dapr using token authentication" |
| daprd *sets* the header, so a value the caller sent is overwritten. | Dapr 1.19.1 `pkg/channel/http/http_channel.go` |
| `dapr.io/app-token-secret` puts `APP_API_TOKEN` (Secret key `token`) in the `daprd` container only. The app container needs its own reference. | Dapr 1.19.1 `pkg/injector/patcher/sidecar_container.go` |
| Function pods run in the controller's namespace, which is the chart's workload namespace. | `DWS_NAMESPACE` in the chart |
| `$secrets` and v1 `use.secrets` read the Secret key `value`; token Secrets hold `token`. A definition cannot read a chart token by declaring its name. | `V1OrchestratorCompiler`, `dws-jq/internal/secrets` |

## Goals / Non-Goals

**Goals:** a direct call to the pod or the Knative route gets `401`; the allowed caller through Dapr is
unaffected; `$secrets` can never be served without the check; the controller gains no permission.

**Non-Goals:** see the proposal.

## Decisions

### D1: Check the token first, on `POST /run` only

The check runs before readiness, before the body is read and before evaluation, so an unauthenticated
client learns nothing and cannot make the function buffer 4 MiB. `/healthz` stays open: the kubelet and
Knative's queue-proxy probe it, and it returns only the site ID and a status.

Both values are hashed with SHA-256 and compared in constant time, as `dws-admin` does, so neither content
nor length shows in the timing. A missing and a wrong token get the same body. The refusal is logged at
`WARN` with the site and never with either value.

### D2: An absent token is allowed only where there is nothing to protect

| Site | No token configured |
|---|---|
| reads no secret | allowed; behaves as before |
| reads `$secrets` | refused, twice |

- **The controller refuses first**, before it applies anything, with a message that names the sites and
  the setting.
- **`dws-jq` refuses at startup.** The controller cannot read Secrets, so it cannot see that the named
  Secret holds an empty token. `dws-jq` can. It is also the only guard for a function deployed by hand.
- **Alternatives rejected**: require a token for every site, which would make plain expressions depend on
  `auth.enabled`; only warn, which leaves the hole open by default.

### D3: The controller gets a Secret name, never a value

`dws.jq.app-token-secret` (`DWS_JQ_APP_TOKEN_SECRET`) is optional, and blank counts as unset. The kubelet
resolves the reference, so the controller needs no access to Secrets. When it is set, every function
carries the token, including those without secrets: one rule, and nobody can use a function as a free
evaluator.

### D4: One token per release, provided like the other tokens

The chart renders `<release>-jq-app-api-token` under the same rules as the four existing tokens: only with
`auth.enabled=true`, generated once and kept on upgrade, replaceable by an existing Secret.
- **Why one for all functions**: only a function's own pod holds it. A token per function would need the
  controller to create Secrets.
- **Why follow `auth.enabled`**: it is the documented single switch for machine-auth tokens, and the
  `helm-dapr-api-tokens` spec promises that auth off renders none.
- **Alternative rejected**: always render it. `$secrets` would then work with auth off, at the price of an
  exception to that promise. It stays possible later without a contract change.
- The Secret must not be shared with another component's token, or function pods would hold a credential
  for that component. The chart rejects that.

## Risks / Trade-offs

- [`dws-jq` 0.1.0 ignores the variable, so an older pinned image leaves the hole open with the token
  configured] → The ADR 0016 rule is lifted only for releases that contain this change. The chart's pin
  must be raised before a compiler plans a `$secrets` site.
- [A missing Secret keeps the pod from starting] → Knative keeps every condition `Unknown`
  (seen live), so the deploy fails at the readiness deadline and is undone. The message names the Secret.
- [Rotating the token needs a pod restart, and containers of one pod that restart at different times
  disagree and give `401`] → Documented with the restart command, as for the other tokens.
- [Turning auth on does not change functions that are already deployed] → They get the token when their
  workflow is posted again. Those functions read no secrets, because D2 refused them.
- [Anyone who can read Secrets or exec into a function pod can read the token] → They can read the
  workflow's secrets as well; not a new exposure.

## Migration Plan

Release `dws-jq`, then the controller, then the chart with both pins raised. Any other order is safe: an old
`dws-jq` ignores the variable, an old controller does not set it, and no compiler plans a
`$secrets` site yet. To roll back, unset the setting or use the previous chart.

## Open Questions

None. No in-force ADR needs to be superseded.
