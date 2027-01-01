## ADDED Requirements

### Requirement: A step's Service belongs to one workflow

`dws-controller` SHALL deploy a step only when no Knative Service with the step's name exists in the
namespace, or when the existing one is a step Service of the same workflow. Otherwise it SHALL answer
`409` before it writes any resource, naming each refused Service and its owner. Owning component:
`dws-controller`.

#### Scenario: Another workflow owns the step name
- **GIVEN** workflow `order` is deployed with the task `checkInventory`
- **WHEN** workflow `billing`, which also has a task `checkInventory`, is posted
- **THEN** the answer is `409` with a message that names the Service `check-inventory` and workflow `order`
- **AND** the Service and the access policy of `order` are unchanged
- **AND** no resource of `billing` exists

#### Scenario: The refused workflow is posted again
- **GIVEN** the deploy of `billing` was refused because `order` owns `check-inventory`
- **WHEN** the same definition of `billing` is posted again
- **THEN** it is refused again with the same message

#### Scenario: The Service is not managed by the controller
- **GIVEN** a Knative Service `check-inventory` without the `dws.io/managed-by` label of the controller
- **WHEN** a workflow with the task `checkInventory` is posted
- **THEN** the answer is `409`, and the Service is unchanged

#### Scenario: The owner deploys again
- **GIVEN** workflow `order` owns `check-inventory`
- **WHEN** the same definition, or a new version that still has the task, is posted for `order`
- **THEN** the deploy succeeds and the Service carries the version that was posted

#### Scenario: The Service was taken over before this rule existed
- **GIVEN** `order` and `billing` both have a task `checkInventory`, and the Service is labelled `billing`
- **WHEN** `order` is posted again
- **THEN** the answer is `409` with a message that names workflow `billing`, and the Service is unchanged

### Requirement: The owner is checked again at the write

Each write of a step's Service SHALL succeed only against the state that was checked. When another
workflow creates the Service after the deploy started, the deploy SHALL fail with the same `409` and SHALL
NOT replace that Service. Owning component: `dws-controller`.

#### Scenario: Two workflows take the name at once
- **GIVEN** workflows `order` and `billing` that both found the name `check-inventory` free
- **WHEN** `billing` creates the Service first
- **THEN** the deploy of `order` fails with a message that names `billing`, and the Service is unchanged

### Requirement: A step name is free again when its owner's Service is gone

Deleting a workflow SHALL remove only the step Services that it owns. Collecting a drained version SHALL
remove the Services of the steps that the newer version no longer has. After either, another workflow
SHALL be able to deploy a step of the same name. Owning component: `dws-controller`.

#### Scenario: The refused workflow is deleted
- **GIVEN** the deploy of `billing` was refused because `order` owns `check-inventory`
- **WHEN** `billing` is deleted
- **THEN** the Service and the access policy of `order` still exist

#### Scenario: The owner is deleted
- **GIVEN** `order` owns `check-inventory` and the deploy of `billing` was refused
- **WHEN** `order` is deleted and `billing` is posted again
- **THEN** the deploy succeeds and `check-inventory` belongs to `billing`

#### Scenario: The owner no longer has the task
- **GIVEN** a new version of `order` without the task `checkInventory` is deployed, and the old version is
  still draining
- **WHEN** `billing` is posted before and after the old version is collected
- **THEN** the first deploy is refused and the second one succeeds
