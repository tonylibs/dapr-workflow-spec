# ADR 0016: Deploying `dws-jq`: Caller Input, Secret Access and the Readiness Gate

- **Status:** Accepted (2026-12-30), with OpenSpec change `controller-jq-function-deploy` (roadmap row
  2m.2)
- **Date:** 2026-12-30
- **Supersedes:** none. It refines [ADR 0014](0014-dws-jq-expression-function.md) Decisions 2 and 6 and
  Decision 9 O-5, which stay in force.
- **Context:** `openspec/changes/controller-jq-function-deploy/design.md`
- **Related:** [ADR 0010](0010-use-components-as-a-shared-store.md) (version secret store, one
  Configuration per pod), [ADR 0015](0015-expression-sites-follow-todays-evaluators.md) (sites).

## Context

ADR 0014 says each `dws-jq` admits only its owner, reads only the secrets its expression names through
Dapr secret scopes, and fails the version's deploy when it cannot start. Building the controller side
showed three points it leaves open:

- The owner is not always the caller. `<task>.catch` sites are called by the `<task>` controller, v1
  sites by the orchestrator, and trigger sites by the trigger's app.
- Dapr secret scopes limit what a sidecar serves, not what it can fetch. The Kubernetes secret store
  reads Secrets as the pod's ServiceAccount, and step accounts have no permissions.
- "The deploy fails" needs a signal, a bound and a source for the reason.

## Decision 1: The caller is an input

Whoever plans the functions names the calling app for each site. The controller never derives it from
the owner path. Each function's Dapr Configuration denies by default and allows only `POST /run` from
that caller. This relies on Dapr mTLS for the caller's identity; without mTLS every call is denied.

The policy covers Dapr invocation only. It runs in the function's sidecar, and `dws-jq` itself checks no
credential, so a client inside the cluster that calls the pod or the Knative route directly is not
checked. The Knative Service is labelled `cluster-local`, which closes the external route. See
[Open risk](#open-risk-direct-calls-inside-the-cluster).

## Decision 2: Secret access has two layers

1. **Dapr**: the function's Configuration allows exactly the names its expression uses in the version's
   store (`<definition resource>-secrets`), and denies the built-in `kubernetes` store, which is open
   unless it is scoped.
2. **Kubernetes**: functions run as a dedicated ServiceAccount. The operator lists the Secret names that
   account may read; there is no default grant.

The controller does not create Secret permissions. Kubernetes lets it grant only what it holds, so it
would have to be able to read Secrets itself, which the `workflow-secrets` spec forbids.

## Decision 3: The deploy waits for the functions, before anything else changes

The controller applies a version's functions first, and waits for their latest revisions before it
applies steps and the orchestrator or drains the previous version. The wait has one deadline per
version. If it fails, the controller puts back what the functions' resources were before, and deletes the
ones it added. A function keeps the same app ID in every version, and Dapr sends calls to the newest
revision's pods, not to the last ready one, so without this the running version would lose the function. The reason in the failure message is the one Knative copies from the crashed container's log,
so the controller needs no permission to read pod logs.

## Consequences

- 5.3a, 6b and Phase 4 must supply a caller per site, and the names declared in `use.secrets`.
- Using `$secrets` in a `dws-jq` expression needs an operator step. If it is missing, the deploy fails
  with that reason.
- Another host that needs the version's secret store joins the same Component's scopes.
- A deploy with functions can take up to the readiness timeout before it answers.
- While a new version is being deployed, the running version's calls to a function that changed can fail
  or reach the new expression. Only app IDs that differ per version would remove that window; ADR 0014
  Decision 7 derives them from the site alone.

## Open risk: direct calls inside the cluster

Any pod that can reach a function can `POST /run` to it without passing the access policy. For a site
such as `{token: $secrets.token}` the answer contains the secret. Tested on 2026-12-30 (Knative 1.24,
Dapr 1.19): the direct call returned the value.

- A NetworkPolicy that admits only the sidecar's port is not enough. It blocked calls to the pod's IP,
  but calls to the Knative route still got through Knative's activator to a new function.
- The fix belongs in `dws-jq`: require Dapr's app API token (`dapr.io/app-token-secret`), as
  `dws-admin` does.

**No caller may plan a site that reads `$secrets` until `dws-jq` checks that token.** The v1 compiler,
which plans functions only when `dws.jq.v1-enabled` is on, refuses such sites, so nothing is exposed
today.
