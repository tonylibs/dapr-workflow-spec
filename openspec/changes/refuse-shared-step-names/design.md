## Context

`dws-controller` names a step's Knative Service after its task (`checkInventory` → `check-inventory`).
`dws-orchestrator` derives the same name on its own and invokes it as a Dapr app ID, so the name holds
neither workflow nor version. Labels carry both: `dws.io/workflow` and `dws.io/version`.

`controller-jq-function-deploy` added what this change needs: `ServiceOwners` decides from the live labels
who a Service belongs to, `StackApplier.requireStepNamesFree` runs before the first write, and
`DynamicResources.applyService` ties each Service write to the state that was checked.

Each activity-invoked step also has a `WorkflowAccessPolicy` named `<step>-wap`, equally unscoped. It lists
the workflow's orchestrator as the only caller, so a takeover also replaces the allowed caller. Two
workflows therefore could not share an activity-invoked step even if their Services were identical.

## Goals / Non-Goals

**Goals:** no deploy changes or removes another workflow's step; the user learns which workflow is in the
way; nothing changes for a workflow that shares no name.

**Non-Goals:** letting two workflows use the same step name; repairing earlier takeovers.

## Decisions

### D1: Refuse, do not scope the app ID

The first workflow to deploy a step name owns it. Recorded in
[ADR 0017](../../../docs/adr/0017-one-workflow-owns-a-step-app-id.md).
- **Alternative rejected**: workflow-scoped app IDs (`order-check-inventory`). Controller and orchestrator
  would have to change together, every deployed step would get a new Service, and a definition that is
  posted again unchanged keeps its version, so old and new names could not be told apart by it. Names would
  also reach the 63-character DNS label limit sooner.
- **Alternative rejected**: allow sharing when image and env are equal. The access policy admits one
  caller, and deleting either workflow would still remove the Service.

### D2: Ownership comes from the live labels

`ServiceOwners.refuseStep(service, workflow)` refuses a Service that is not managed by the controller, is
an expression function, or has another `dws.io/workflow`. The version is not compared: a workflow's new
version updates its own Service in place.

Unmanaged Services are refused as they already are for functions. Overwriting one would put it under the
controller's labels, and deleting the workflow would then delete it.

### D3: Check each step by name before the first write, and again at the write

The early check reads the plan's step names one by one and reports every conflict at once. A label
selector would miss unmanaged Services, and listing the namespace would read Services that do not matter.

The check at the write covers two overlapping deploys. The access policies have no check of their own: they
are written after all Services, and their name follows from a step the deploy then owns. Only deleting the
workflow and deploying another one between those two writes could still mix them up.

### D4: One exception for a taken Service

`ExpressionFunctionConflictException` becomes `ServiceConflictException`, and its mapper follows, because
it now also reports a conflict without any function. The `409` answer and its body are unchanged.

## Risks / Trade-offs

- [Workflows that share a step name today get `409` on their next deploy] → Intended. The message names
  the other workflow; the README says how to resolve it.
- [A refused deploy publishes `deployment.failed` for the version, also when that version was deployed
  before and is posted again] → As for every other failed redeploy.
- [A deploy that fails after its first write leaves that version's resources behind, as before. Collection
  starts from a version's orchestrator Deployment, so a step Service of a version that never got one is
  not collected, and now keeps its name taken] → The early check makes this rare for name conflicts, but
  any API error can cause it. Posting a version that has the task takes the Service over again; otherwise
  delete the Service by hand or delete the workflow. Collecting such leftovers is a separate change.
- [A renamed task keeps its old name taken until the old version is drained and collected] → The Service
  is still in use by running instances of that version.

## Migration Plan

Nothing to run. To find names that are shared today, compare the definitions: the cluster shows only the
last owner. Rolling back the controller restores the old behaviour.

## Open Questions

None.
