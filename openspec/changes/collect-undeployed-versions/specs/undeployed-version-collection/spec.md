## ADDED Requirements

### Requirement: A version that was never deployed is collected

The periodic reconcile pass of `dws-controller` SHALL remove every resource it manages that belongs to a
workflow version without an orchestrator Deployment: Knative Services of steps and expression functions,
access policies, ConfigMaps, and Dapr Components, Configurations and HTTPEndpoints. The requirements below
say when it keeps them. It SHALL NOT publish an event for this. Owning component: `dws-controller`.

#### Scenario: A failed version is followed by a successful one
- **GIVEN** version 1 of `order` with the step `a` is deployed, and the deploy of version 2 with `a` and `b`
  failed after its Services were written
- **WHEN** version 3 with only `a` is deployed and version 1 has drained
- **THEN** the Service `b`, its access policy and every other resource of version 2 are removed
- **AND** the Service `a` and its policy, which belong to version 3, are unchanged
- **AND** another workflow can deploy a step `b`

#### Scenario: The first deploy of a workflow failed
- **GIVEN** the only deploy of `order` failed after its Services were written
- **WHEN** the waiting time for recent writes has passed
- **THEN** no resource of `order` remains

#### Scenario: The failed version had expression functions
- **GIVEN** a deploy whose functions became ready and that failed before its orchestrator Deployment existed
- **WHEN** the version is collected
- **THEN** its function Services and their Dapr Configurations are removed

### Requirement: Only an orchestrator Deployment marks a version as deployed

A Deployment that Knative created for a revision of a step or function carries the labels of the version.
`dws-controller` SHALL NOT count it as an orchestrator Deployment when it looks for versions to collect.
Owning component: `dws-controller`.

#### Scenario: Knative created Deployments for the steps
- **GIVEN** version 1 of `order` is active and version 2 with the step `b` failed, and Knative created a
  Deployment with the version's labels for the revision of each step
- **WHEN** a reconcile pass runs
- **THEN** every resource of version 2 is removed, and version 1 is unchanged

### Requirement: A running deploy keeps its resources

`dws-controller` SHALL NOT collect anything of a workflow while the same process is deploying a version of
it, and SHALL NOT collect a version that was written to within `dws.jq.ready-timeout` plus five minutes.
Owning component: `dws-controller`.

#### Scenario: Two deploys of one workflow overlap
- **GIVEN** a deploy of version 2 of `order` that has written its Services but not its orchestrator Deployment
- **WHEN** version 3 is deployed completely and a reconcile pass runs
- **THEN** every resource of version 2 is kept, and its deploy succeeds

#### Scenario: The overlapped deploy fails
- **GIVEN** version 3 of `order` was deployed while the deploy of version 2 was running
- **WHEN** the deploy of version 2 fails and the waiting time for recent writes has passed
- **THEN** a later reconcile pass removes the resources of version 2

#### Scenario: Another controller process may be deploying
- **GIVEN** a version without an orchestrator Deployment whose resources were written moments ago
- **WHEN** a reconcile pass runs in a process that is not deploying it
- **THEN** its resources are kept

### Requirement: A step or function in use is kept

Each orchestrator Deployment SHALL name the Knative Services its version invokes in the annotation
`dws.io/services`, comma separated. A version without a Deployment SHALL be kept as a whole while a
Deployment of the same workflow, active or draining, names one of its Services or the Service of one of its
access policies. While a Deployment of the workflow lacks the annotation, no version of that workflow SHALL
be collected this way. Owning component: `dws-controller`.

#### Scenario: The active version uses a step that the failed version took over
- **GIVEN** version 1 of `order` is active with the step `a`, and the failed version 2 wrote `a` and `b`
- **WHEN** a reconcile pass runs
- **THEN** every resource of version 2 is kept

#### Scenario: A draining version uses a step that the failed version took over
- **GIVEN** version 1 with the steps `a` and `c` is draining, version 2 with `a`, `b` and `c` failed, and
  version 3 with only `a` is active
- **WHEN** reconcile passes run before and after version 1 has drained
- **THEN** the first one keeps the Services `b` and `c`, and the second one removes them

#### Scenario: The Deployment comes from an earlier controller
- **GIVEN** the active Deployment of `order` has no annotation `dws.io/services`, and a later version failed
- **WHEN** a reconcile pass runs before and after the active version is posted again
- **THEN** the first one keeps the resources of the failed version, and the second one removes them
