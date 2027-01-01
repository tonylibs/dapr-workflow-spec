## Why

`dws-controller` collects a superseded version by starting from its orchestrator Deployment. A deploy
that fails after it wrote step Services, but before it created that Deployment, leaves resources that
no later deploy and no reconcile pass finds. Since `refuse-shared-step-names`, a leftover Service also
keeps its step name taken: every other workflow with such a task gets `409` until someone deletes the
Service by hand.

## What Changes

- The periodic reconcile pass also collects versions that have no orchestrator Deployment: Knative
  Services (steps and expression functions), access policies, ConfigMaps, and Dapr Components,
  Configurations and HTTPEndpoints.
- Such a version is kept while its workflow is being deployed, while it was written to recently, and while
  it holds a step or function that an active or draining version uses.
- The orchestrator Deployment gets the annotation `dws.io/services`: the Services its version invokes.

## Capabilities

### New Capabilities
- `undeployed-version-collection`: when the resources of a version that was never deployed are removed,
  and when they are kept.

### Modified Capabilities

None. `step-service-ownership` (in `refuse-shared-step-names`) already frees a name when its Service is gone.

## Impact

- **Components**: `dws-controller` only. Gate: `./mvnw verify`.
- **DSL behavior**: none.
- **Deployed resources**: one new annotation on the orchestrator Deployment, not on its pods, so posting a
  definition again restarts nothing. No new RBAC: the controller's Role already lists and deletes every kind.
- **Runtime interpretation**: none.
- **Compatibility**: leftovers of earlier failures are collected too. Next to a Deployment without the
  annotation nothing is collected, so that starts after the workflow's next deploy.
- **Non-goals**: undoing a failed deploy at once; repairing an active step that a failed deploy already
  changed; collecting resources without the controller's labels.
