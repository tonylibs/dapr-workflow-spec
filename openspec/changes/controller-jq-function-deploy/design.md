## Context

2m.1 produces `ExpressionSite(owner, site, id, appId, expression, variables, secrets)`. `dws-jq` 0.1.0
reads one expression from its env, reads its own secrets through its sidecar, exits 1 on a bad
expression, and serves `/healthz` 503 until ready. ADR 0014 Decisions 1, 2, 6, 7 and 9 (O-1, O-5) fix
what is deployed. This design fixes how the controller does it.

Facts checked for this design:

| Fact | Source |
|---|---|
| A pod names one Dapr Configuration, so access control, secret scopes and everything else share it. `SidecarConfiguration` already owns that slot. | ADR 0010; OWS 4.1b |
| Access control is evaluated by the callee's sidecar. With `defaultAction: deny`, a caller without a verified identity (mTLS off) is denied. A policy matches app ID, namespace and trust domain exactly. | Dapr 1.18 `pkg/acl/acl.go` |
| A secret scope with a non-empty `allowedSecrets` allows only those names. A store with no scope is fully allowed, including the built-in `kubernetes` store. | Dapr 1.18 `pkg/config/configuration.go`; Dapr docs, secret scopes |
| `secretstores.kubernetes` reads Secrets as the pod's ServiceAccount, in the pod's namespace. | `components-contrib` 1.18 |
| Knative defaults user containers to `FallbackToLogsOnError`. When no pod of a revision is available and a container has crashed, the revision, then the Service, reports `Ready=False` with `Revision "<name>" failed with message: Container failed with: <end of the log>`. | Knative Serving 1.22 `reconcile_resources.go`, `deploy.go`, `configuration_lifecycle.go` |

## Goals / Non-Goals

**Goals:** one planning step and one deploy step that v1, v2 and 6b can call; least privilege; a deploy
that fails with a useful message; no change for existing workflows.

**Non-Goals:** planning functions by default, or from the v2 compiler; the busy-site rule; where `$secrets` is allowed.

## Decisions

### D1: Plan with a pure factory, carry the result on `DeploymentPlan`

`ExpressionFunctions.plan(sites, callerOf, declaredSecrets)` returns `List<ExpressionFunction>`, where
`ExpressionFunction` is a site plus its `ExpressionCaller(appId, namespace)`. `DeploymentPlan` gets an
`expressionFunctions` list that is empty by default and left out of the JSON when empty.
- **Why**: the undeclared-secret check is a compile error, so it must run before anything is applied,
  and `/plan` should show the functions once a compiler plans them.
- **Alternative rejected**: pass the list to `StackApplier.apply` as a second argument. Dry run would
  not see it, and each caller would carry it separately.

### D1a: The v1 compiler fills the list, behind a switch that is off

`V1OrchestratorCompiler` runs the finder and the factory when `dws.jq.v1-enabled` is true, and returns
the plan with the functions in it. Synthesizer and deployer read only the plan. The orchestrator is the
caller of every v1 site, because it interprets the whole definition and v1 rejects `schedule.on`.
- **Why**: the plan is where an operator looks for what will be deployed, and the whole path, from
  definition to ready function, can be tried on a cluster.
- **Why off by default**: the v1 orchestrator evaluates jq itself until 5.3b. Switched on, every
  expression costs one always-on pod that nothing calls, a function that cannot start fails a workflow
  that deploys today, and some definitions v1 accepts stop compiling (2m.1 design, resolved question 2).
- **`$secrets` sites are refused** when it is on, which enforces ADR 0016's rule in code.
- **Left to 5.3a**: turning it on by default, which is the tightening that needs its own hand-off.
- **Alternative rejected**: leave such sites out of the plan and deploy the rest. A version with some of
  its functions missing would look complete until 5.3b calls one.

### D2: A separate synthesizer and deployer

`ExpressionFunctionSynthesizer` renders. `ExpressionFunctionDeployer.deploy(plan)` applies and waits.
`StackApplier.apply` calls it, and Phase 4 can call the same bean. `StackSynthesizer` is already over the
800-line limit and does not grow.

### D3: Extend `SidecarConfiguration`

It gains access policy and secret scopes, both empty for existing workloads, whose rendered spec stays
the same. A second Configuration would never be read, because `dapr.io/config` holds one name.

### D4: The version's secret store

It is the Component ADR 0010 Decision 3 names, `<definition resource>-secrets`. No code creates it yet,
so this step does, scoped to the secret-reading sites. When another host needs the store (3j, 5.0), its
app IDs join the same scopes list; it must not create a second one.

Every function also denies the built-in `kubernetes` store. Without that, a sidecar whose account can
read Secrets could read them past the version store's scope.

### D5: Who may read the Secret object

Dapr scopes limit what the sidecar serves. The Kubernetes read itself runs as the pod's ServiceAccount,
and `dws-task` has no permissions on purpose. So `$secrets` in `dws-jq` needs a Kubernetes grant that
ADR 0014 O-5 does not mention.
- **Decision**: a dedicated ServiceAccount, `dws-jq`. The operator lists the Secret names it may read
  (`controller.jq.secretNames`), and the chart grants `get` on those names only. The default is empty.
- **Why**: exact names keep the grant as narrow as O-5 asks. A namespace-wide `get` would expose every
  Secret in the namespace to anything that runs as the account.
- **Alternatives rejected**:
  - The controller creates a Role per site. Kubernetes lets it grant only what it holds, so it would
    need to read Secrets itself, which the `workflow-secrets` spec forbids.
  - `secretKeyRef` env, as v1 does. ADR 0014 O-5 decided that `dws-jq` fetches its own secrets, and
    changing `dws-jq` is out of scope.
- **Cost**: a secret the operator forgot to list fails the deploy, with the reason in the message.

A dedicated account also carries the image's pull secrets, so `dws-jq` needs no entry in the per-kind
pull-secret override.

### D6: Readiness

- **When**: right after the functions are applied, which is before anything else of the version. They need
  none of it, and a rejected version then leaves no definition or Dapr Component that nothing would
  collect. Its only event is deployment-failed.
- **What**: the Knative Service's `Ready` condition, only when `status.observedGeneration` equals
  `metadata.generation`. The reason is taken from `ConfigurationsReady`: on a live cluster the message of
  `Ready` was only `Configuration "x" does not have any ready Revision.`
- **Fail early, but not on the first `False`**: Knative reports `False` for a pod that cannot be
  scheduled yet, or a sidecar that crashed once. `False` for longer than a 15 s grace period is a
  failure. That covers a second start attempt, since the kubelet's first back-off is 10 s.
- **Bound**: one deadline for the version, 90 s by default (`dws.jq.ready-timeout`). `dws-jq` retries its
  secrets for up to 60 s before it exits, so a shorter bound would hide the real reason. Each status read
  gets the remaining time as its limit and is not retried by the client; a read that fails for a passing
  reason is tried again at the next poll.
- **Message**: each failed function's owner, site and Knative message. Both the length of a reason and
  the number of functions listed are limited.
- **Missing Secret grant**: `dws-jq` exits after 60 s, but Knative keeps the status `Unknown`, so the
  deploy ends at the deadline. The message then names the Secrets the function reads and the account that
  must be able to read them.
- **HTTP status**: `422` when a function failed, `504` when the time ran out, `409` for D8.
- **Undo on failure**: the deployer remembers each resource it is about to change. If the deploy fails, it
  restores those that existed and deletes those that did not. Dapr points `<app-id>-dapr` at the newest
  revision's pods, whether or not they are ready. In a live test, a bad new expression made the running
  version's calls fail within 15 s, and restoring the old Service fixed them in about 8 s.
- **Alternative rejected**: read pod logs. That needs a `pods/log` permission for text that Knative
  already copies into the status.

### D7: Function services are not steps

They carry `dws.io/step-type: jq`, and `StackReader` leaves them out of a version's step list.

### D8: One name, several deploys

The Service name is the site's app ID, so two workflows, or two versions being deployed at once, can want
the same Service.
- Another workflow already owns it: fail before anything is applied, naming that workflow.
- A step has the name, even one of the same workflow: fail too. Replacing it would break the calls of the
  version that still runs. The reverse, a step named like a function, fails as well.
- Two workflows find it free at the same time: the check is repeated at the write, which is a create, or
  an update tied to the `resourceVersion` that was checked. Knative's own status updates change that
  version too, so a conflict means read, check and write again, at most five times.
- Two workflows with a step of the same name still replace each other's Service, as before this change.
- A newer deploy replaces it during the wait: fail as superseded, and do not undo what is no longer ours.

## Risks / Trade-offs

- [A deploy blocks for up to 90 s, longer than some proxies wait] → The bound is a setting. The
  deploy-failed event is published even if the client has gone.
- [A function's app ID is not version-scoped, so a new version updates the Service in place, as steps
  do today] → A failed deploy is undone (D6). While a deploy is running, the running version's calls to a
  changed function can still fail or reach the new expression.
- [An in-cluster client can call a function directly, past the access policy, and read what the
  expression returns] → Not closed here; the Service is only made `cluster-local`. ADR 0016 forbids
  planning `$secrets` sites until `dws-jq` checks Dapr's app API token.
- [A version that fails after its functions are ready, on a step or the orchestrator, is not undone] → The
  running version then calls the new functions, as it already does with steps updated in place. The next
  good deploy overwrites them, or the workflow's deletion removes them.
- [Two deploys of one workflow at the same time are not serialized] → Version labels stop a deploy from
  undoing a different version, but two posts of the same definition share a label. Posting again repairs the state.
- [mTLS off denies every call] → Fail closed on purpose; the chart keeps Dapr's default, mTLS on.
- [The crash reason is the end of the container's log] → `dws-jq` redacts secret values before it logs.
- [The Kubernetes grant covers the account, not one function] → A function's sidecar still serves only
  the names in its own scope.

## Migration Plan

Release the controller and the chart in any order: an old controller ignores the new env, and a new
controller has defaults for all of it. Rollback needs no cleanup while `dws.jq.v1-enabled` is off.

The switch takes effect for a workflow when it is posted again. Switching it off removes nothing by
itself: a version's functions stay until the version is collected or the workflow is deleted.

## Open Questions

None. 2.0d will replace the `min-scale` rule and decide where `$secrets` is allowed.
