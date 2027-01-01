# ADR 0017: One Workflow Owns a Step's App ID

- **Status:** Accepted (2027-01-01), with OpenSpec change `refuse-shared-step-names`
- **Date:** 2027-01-01
- **Supersedes:** none
- **Context:** `openspec/changes/refuse-shared-step-names/design.md`
- **Related:** [ADR 0001](0001-workflow-runtime-v2-decisions.md) (per-node app IDs),
  [ADR 0016](0016-dws-jq-deployment-and-secret-access.md) (functions in the same namespace of names).

## Context

A step's Dapr app ID is its task name in kebab case. It is also the name of its Knative Service and, with
a suffix, of its `WorkflowAccessPolicy`. `dws-controller` and `dws-orchestrator` derive it independently.
The name holds no workflow, so two workflows with a task of the same name in one Kubernetes namespace want
the same objects. The later deploy silently replaced the earlier workflow's step, and deleting the later
workflow removed it.

## Decision

Step app IDs stay unscoped, and each belongs to one workflow per Kubernetes namespace: the one whose
Service exists, as its `dws.io/workflow` label says. `dws-controller` refuses a deploy that needs an app ID
owned by another workflow, or a Service it does not manage, with `409` and the owner's name, before it
writes anything.

## Alternatives

- **Scope app IDs by workflow.** This would allow equal task names. It changes the naming contract in both
  services at once and renames every deployed step, so it needs a migration, and it uses up part of the
  63-character limit. It stays possible later: a stricter rule now does not get in its way.
- **Share a Service between workflows.** Each policy admits one orchestrator, and either workflow's
  deletion or new version would change the other's step.

## Consequences

- Task names of `call` and `run` tasks must be unique across the workflows of a Kubernetes namespace.
  Workflows that need equal names go to different namespaces, each with its own controller.
- Nothing changes at the upgrade for workflows that already share a name. The one that does not own the
  Service stays broken at that step, as it was, and its next deploy is refused until the name is free.
- The compiler cannot see the conflict, so a dry run does not report it.
