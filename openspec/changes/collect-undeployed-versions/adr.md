# ADR Review Manifest

- Status: completed
- Review date: 2027-01-01

## Review Summary

ADR review completed for this change. No ADR is superseded.

## In-Force ADRs Reviewed

- [ADR 0016](../../../docs/adr/0016-dws-jq-deployment-and-secret-access.md): a failed function deploy
  undoes itself; functions that were ready before a later failure are covered by this change.
- [ADR 0017](../../../docs/adr/0017-one-workflow-owns-a-step-app-id.md): a name is free when its Service is
  gone, which this change brings about after a failed deploy.

The other ADRs do not constrain this change.

## New Durable ADRs Created

None. The change stays inside `dws-controller`'s apply pass and is easy to reverse.
