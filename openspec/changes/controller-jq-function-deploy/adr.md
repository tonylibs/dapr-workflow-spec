# ADR Review Manifest

- Status: completed
- Review date: 2026-12-30

## Review Summary

ADR review completed for this change. No ADR is superseded as a whole; ADRs 0003 and 0004 supersede
parts of ADR 0001 Decision 1. This change refines ADR 0014 and reverses nothing in it, so the new ADR
supersedes nothing.

## In-Force ADRs Reviewed

- [ADR 0001](../../../docs/adr/0001-workflow-runtime-v2-decisions.md): per-node app IDs, plain-HTTP
  function images.
- [ADR 0002](../../../docs/adr/0002-workflow-compiler-strategy-split.md): the step serves both
  strategies.
- [ADR 0010](../../../docs/adr/0010-use-components-as-a-shared-store.md): the version's secret store and
  one Configuration per workload.
- [ADR 0013](../../../docs/adr/0013-time-triggers-in-dws-schedule-time.md): the trigger app as a caller.
- [ADR 0014](../../../docs/adr/0014-dws-jq-expression-function.md): Decisions 1, 2, 6, 7 and 9.
- [ADR 0015](../../../docs/adr/0015-expression-sites-follow-todays-evaluators.md): owner paths and the
  site list.

ADRs 0003 to 0009, 0011 and 0012 do not constrain this change.

## New Durable ADRs Created

- [ADR 0016: Deploying `dws-jq`: Caller Input, Secret Access and the Readiness Gate](../../../docs/adr/0016-dws-jq-deployment-and-secret-access.md)
