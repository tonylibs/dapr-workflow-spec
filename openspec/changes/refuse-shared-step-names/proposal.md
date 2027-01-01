## Why

A step's Knative Service is named after its task, and that name is also its Dapr app ID. Two workflows in
one namespace that each have a task `checkInventory` therefore write the same Service, `check-inventory`.
Today the second deploy silently replaces the first workflow's Service (image, env and `dws.io/*` labels)
and its `WorkflowAccessPolicy`, and deleting the second workflow removes them. Nothing reports that the
first workflow is broken.

`controller-jq-function-deploy` already refuses this between steps and expression functions, and left
step against step as it was, because refusing it changes behaviour for workflows that deploy today.

## What Changes

- **BREAKING**: a deploy with a step whose Service belongs to another workflow is refused with `409`
  before anything is written. The message names the Service and the owning workflow.
- **BREAKING**: the same applies to a Service of that name that `dws-controller` does not manage. Until
  now it was overwritten.
- A name is free again once its owner's Service is gone: the owning workflow is deleted, or a version
  without that task replaced the old one and the old version has been collected.

A workflow can still redeploy and roll out new versions over its own steps.

## Capabilities

### New Capabilities
- `step-service-ownership`: which workflow owns a step's Knative Service, when a deploy is refused, and
  when the name is free again.

### Modified Capabilities

None. `jq-expression-deployment` (in `controller-jq-function-deploy`) keeps its rule for functions.

## Impact

- **Components**: `dws-controller` only. Gate: `./mvnw verify`.
- **DSL behavior**: none. A definition compiles as before; `?dryRun=true` and `GET
  /workflows/{name}/plan` do not read the cluster and do not report a taken name.
- **Deployed resources**: names and contents are unchanged. Nothing is migrated.
- **Runtime interpretation**: none. `dws-orchestrator` still derives the app ID from the task name.
- **Compatibility**: running workflows are not touched by the upgrade. Where two workflows already share
  a step name, the one that deployed last owns the Service. The other gets `409` on its next deploy until
  one of them renames its task or is deleted.
- **Non-goals**: workflow-scoped app IDs; repairing a Service that was taken over before this change;
  reporting a taken name in a dry run; the Service names of expression functions.
