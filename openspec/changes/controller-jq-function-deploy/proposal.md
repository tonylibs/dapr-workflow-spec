## Why

Roadmap row 2m.1 gave `dws-controller` a finder that turns a definition into a list of jq expression
sites, and `dws-jq` 0.1.0 can evaluate one such expression. Nothing connects the two. Row **2m.2** is
that connection: a reusable step that turns a version's site list into deployed `dws-jq` functions and
fails the version's deploy when one of them cannot start. 5.3a (v1), OWS 6b (`schedule.on`) and v2
Phase 4 all wait on it.

## What Changes

- **One reusable planning step.** A pure factory takes the site list, a caller for each site, and the
  names declared in `use.secrets`. It returns the version's expression functions, or a compile error
  for every site that reads an undeclared secret, naming owner and site.
- **One reusable deploy step.** For each function the controller renders and applies:
  - a Dapr-enabled Knative Service running the configured `dws-jq` image, with the env of the
    `dws-jq` contract;
  - a Dapr Configuration that admits only the site's caller, and lets the sidecar read exactly the
    secrets the expression names.

  A version with at least one `$secrets` site also gets its secret store Component (ADR 0010
  Decision 3), scoped to those sites.
- **Readiness gate.** After applying them, the controller waits, for a bounded time, until every
  function's latest revision is ready. A function that cannot start fails the deploy through the
  existing deploy-failed path, with a message naming owner, site and the reason `dws-jq` logged.
- **`min-scale` rule in one place**, returning `1` for every site until 2.0d defines "busy".
- **Configuration and chart.** The `dws-jq` image, its ServiceAccount and the readiness timeout are
  controller settings. The chart sets the image and creates the account. An operator lists the Secret
  names `dws-jq` may read; the default is none.

- **The v1 compiler can fill the plan.** With `dws.jq.v1-enabled` (chart: `controller.jq.v1Enabled`) it
  puts one function per expression site into `DeploymentPlan`, called by the version's orchestrator. A
  site that reads `$secrets` is refused for now (ADR 0016).

**No existing workflow changes.** The switch is off by default, and then every compiled plan has an
empty function list.

## Capabilities

### New Capabilities
- `jq-expression-deployment`: planning, resources, access, secret access, scaling, readiness and
  removal of the `dws-jq` functions of a workflow version.

### Modified Capabilities

None. `jq-expression-sites` and `jq-expression-function` are consumed as they are.

## Impact

- **Components**:
  - `dws-controller`: new model, planning, synthesis and readiness types; `SidecarConfiguration`
    gains access control and secret scopes; new settings. Gate: `./mvnw verify`.
  - `charts/dws`: `controller.images.jq`, `controller.jq.secretNames`, the `<fullname>-jq`
    ServiceAccount and its optional Role. Gate: the chart commands in `AGENTS.md`.
  - `dws-jq`: no change. Its `testdata/contract/` fixtures are read by a controller test.
- **DSL behavior**: none by default. With the switch on, v1 rejects expressions `dws-jq` cannot run.
- **Deployed resources**: none for existing workflows. A chart upgrade adds one ServiceAccount.
- **Runtime interpretation**: none.
- **Contracts**: the controller side of the `dws-jq` configuration contract (`RULES.md`) is now pinned
  by a test.
- **Compatibility**: `/plan` and dry-run JSON are unchanged for plans without expression functions.
- **Non-goals**: planning functions by default in v1 (5.3a), in the v2 compiler or for triggers; writing site app IDs
  into node definitions or trigger ConfigMaps; changing `dws-jq` or a runtime caller; deciding which
  sites are busy or where `$secrets` is allowed (2.0d).
