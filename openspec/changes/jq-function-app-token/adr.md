# ADR Review Manifest

- Status: completed
- Review date: 2026-12-30

## Review Summary

ADR review completed for this change. It carries out what ADR 0016 already decided under "Open risk":
`dws-jq` requires Dapr's app API token. It reverses no decision, so nothing is superseded.

ADR 0016 is not on `main` yet. Its "Open risk" section records the state of a risk, not a decision, so this
change updates that section in place instead of adding an ADR.

## In-Force ADRs Reviewed

- [ADR 0010](../../../docs/adr/0010-use-components-as-a-shared-store.md): the version's secret store.
- [ADR 0014](../../../docs/adr/0014-dws-jq-expression-function.md): Decisions 1, 2, 6 and 9 (O-5).
- [ADR 0015](../../../docs/adr/0015-expression-sites-follow-todays-evaluators.md): sites.
- [ADR 0016](../../../docs/adr/0016-dws-jq-deployment-and-secret-access.md): Decisions 1 to 3 and the open
  risk this change closes.

The other ADRs do not constrain this change.

## New Durable ADRs Created

- None - no major durable architectural decisions were introduced.
