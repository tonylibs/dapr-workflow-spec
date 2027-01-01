## Context

A deploy writes, in this order: expression functions (and waits for them), the definition ConfigMap, Dapr
resources, step Services, access policies, and last the orchestrator Deployment. Every resource carries
`dws.io/workflow` and `dws.io/version`. Collection of a drained version needs the Deployment's replica
count, so it starts there.

Most names contain the version. Two do not: a Knative Service (`check-inventory`) and its access policy
(`check-inventory-wap`). A deploy takes them over from the previous version by writing its own label. After
a failed deploy they can therefore carry the version that failed, while an older version still invokes them.

## Goals / Non-Goals

**Goals:** nothing of a failed deploy stays for good; no resource that a running deploy, the active version
or a draining version needs is removed.

**Non-Goals:** undoing a failed deploy; collecting at the moment of failure.

## Decisions

### D1: Collect in the reconcile pass, not in the deploy

After collecting drained versions, `StackApplier.reconcile` calls `UndeployedVersionCollector.collect`. It
lists every managed resource and removes the versions that have no orchestrator Deployment.
- **Alternative rejected**: undo the writes when a deploy fails, as is done for functions. It misses a
  controller that stops halfway, and it would have to restore the steps of the previous version as well.
- **Alternative rejected**: collect at the end of the next successful deploy. Leftovers that a draining
  version still uses would need a second pass anyway, and a workflow that is never posted again would keep
  its leftovers.

Knative creates a Deployment for each revision of a Service and copies the labels of the revision onto it,
the version's included. Those Deployments (label `serving.knative.dev/revision`) are left out. Otherwise
every version with a step would count as deployed.

### D2: The Deployment says which Services its version uses

`dws.io/services` lists the step and function Services of the version. A version is kept while any existing
Deployment of the workflow lists one of its Services, or the Service of one of its policies. It is kept as a
whole, because such a Service also needs the Configuration and Components it was written with.

A Deployment without the annotation comes from an earlier controller. What it uses is unknown, so nothing
of its workflow is collected until it is posted again or gone.
- **Alternative rejected**: derive the steps from the stored definition. That repeats the compile pass,
  which depends on the controller's settings and can fetch documents.

### D3: Two guards for a deploy that is still running

- In one process, a deploy holds a shared lock of its workflow and collection needs it exclusively. If a
  deploy is running, the pass skips the workflow. A deploy that starts during the collection waits for it.
- Another process can be a second replica or the old pod during an upgrade. A version is therefore kept
  until its newest write is older than `dws.jq.ready-timeout` plus five minutes: waiting for functions is
  the only long step of a deploy. The newest write is the latest creation or field update that the API
  server recorded, without status updates.

### D4: No event

`io.dws.deployment.collected` is defined for a drained version. The failed deploy has already published
`io.dws.deployment.failed`, and `dws-admin` would replace that status. The collection is logged.

## Risks / Trade-offs

- [Another replica posts a failed version again, unchanged, after the waiting time: its first writes change
  nothing and leave no trace, so a pass at that moment can remove resources of that deploy] → The window is
  the few seconds of such a deploy. The chart runs one replica by default. Posting it again repairs it.
- [A failed deploy that changed a step of the active version stays until the workflow is deployed again] →
  The active version uses that Service. Removing it would break the version.
- [Each pass lists six more kinds] → Only objects with the controller's label, every 30 seconds.

## Migration Plan

Nothing to run. An older controller ignores the annotation.

## Open Questions

None.
