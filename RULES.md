# RULES.md

## Cross-cutting style rules

### Commit messages

`<type>(<scope>): <description>`, scope = the package directory name minus `dws-` prefix (`controller`,
`orchestrator`, `console`, `ci`, `openspec`, ...) or a cross-cutting area name. Matches actual repo
history:

```
fix(ci): assert admin's served /dapr/subscribe contract in helm e2e
feat(controller): select compiler strategy from Dapr Configuration flag
refactor(controller): extract WorkflowCompiler interface
docs(openspec): archive phase-1-compiler-strategy-split, sync capability spec
```

Types in use: `feat`, `fix`, `refactor`, `docs`, `chore`, `perf`, `ci`, `test`.

### Cross-package contract-change etiquette

- **Task-name → Dapr app-id resolution** is independently implemented in `dws-controller` (names
  the Knative Service) and `dws-orchestrator` (derives the same name to invoke it) — see
  "Task name → Dapr app-id" under [Cross-cutting architecture](AGENTS.md#cross-cutting-architecture).
  Changing this logic in one without the other breaks routing silently (wrong app-id, 404 at
  runtime, not a compile-time error).
- **Orchestrator environment contract** (`dws-controller` → `dws-orchestrator`): the controller
  stamps env vars on every orchestrator Deployment (`V1OrchestratorCompiler.orchestratorEnv`) and
  the orchestrator reads them through `dws-orchestrator/src/main/resources/application.yaml`
  (`DAPR_CONFIG_STORE`, `DEFINITION_KEY`, `SECRET_*`). A name that differs on either side is not a
  compile error: the orchestrator silently falls back to its defaults.
  - **Drift, fixed**: the controller used to stamp `DEFINITION_STORE`, which the orchestrator never
    read, so it looked in its default `dws-definitions` store ("configuration store
    dws-definitions not found"). The controller now stamps `DAPR_CONFIG_STORE` — the orchestrator's
    documented name (its README, `application.yaml` and `k8s/deployment.yaml` all use it, and the
    controller was its only producer). `OrchestratorEnvContractTest` in `dws-controller` reads the
    sibling `application.yaml` and fails if a stamped non-secret name is not one the orchestrator
    reads; keep it green rather than editing the name on one side only.
  - The orchestrator pod's **ServiceAccount** is part of the same contract: the definition
    Component reads its ConfigMap as the pod's service account, so the controller stamps
    `serviceAccountName` from `dws.orchestrator.service-account`
    (`DWS_ORCHESTRATOR_SERVICE_ACCOUNT`, default `dws-orchestrator`), and the chart
    (`templates/controller/orchestrator-rbac.yaml`) and `dws-controller/k8s/controller-rbac.yaml`
    must create an account of that name with configmaps `get`/`list`/`watch`. Renaming it in one
    place only fails at runtime (pods are rejected, or the sidecar crash-loops), not at render time.
- **Machine-auth token env contract** (`charts/dws` → `dws-admin`, `dws-controller`; auth
  roadmap Phase 10, `openspec/changes/auth-phase-10-api-tokens`). With `auth.enabled=true` the
  chart sets `DAPR_API_TOKEN` (sent by the app to its own sidecar) and, on `dws-admin` only,
  `APP_API_TOKEN` (required by `dws-admin` on `:3000`), always as `secretKeyRef` to Secrets that
  hold the value under key `token` — Dapr's own key for `dapr.io/api-token-secret` /
  `dapr.io/app-token-secret`, not ours to rename. `dws-admin` reads exactly those names in
  `src/config/configuration.ts`; `dws-controller` relies on the Dapr Java SDK reading
  `DAPR_API_TOKEN` from the environment. A renamed variable is not a compile error: `dws-admin`
  silently runs with the check off, or its relay and the controller's event publishing get 401
  from their sidecars. Pinned on both sides: `charts/dws/tests/api-tokens-render-test.sh` (names,
  `secretKeyRef` only, key `token`) and `dws-admin`'s `configuration.spec.ts` ("configuration
  machine-auth tokens"). Change both together. The bundled APISIX reads the admin Dapr API token
  as `DWS_ADMIN_DAPR_API_TOKEN` (`$env://` in the admin HTTPRoute); `dws.apiGateway.validate`
  fails the render if that wiring drifts.
  `dws-schedule-time` gets its own `DAPR_API_TOKEN` the same way
  (`<release>-schedule-time-dapr-api-token`, override `auth.apiTokens.scheduleTime.daprApi`),
  read by `DaprClientBuilder` for jobs/state, and passed explicitly by `Program.cs` to the
  service-invocation client, because `DaprClient.CreateInvokeHttpClient` does **not** read it from the
  environment (Dapr .NET SDK 1.18.10; without it every trigger start gets 401, live run 9.5); no
  app token, since its only inbound caller is its own sidecar delivering job callbacks. The chart
  fails the render if two sidecars would share one token Secret.
  The `dws-jq` functions share one app token (`<release>-jq-app-api-token`, override
  `auth.apiTokens.jq.appApi`). The chart passes only its Secret's **name** to the controller as
  `DWS_JQ_APP_TOKEN_SECRET` (`dws.jq.app-token-secret`), and the controller renders the annotation and
  the `secretKeyRef`. `ExpressionFunctionContractTest` and `api-tokens-render-test.sh` pin that name from
  either side. Renamed on one side, the controller sees no token and refuses `$secrets` sites,
  while other functions run unprotected. The Secret may not be shared with another component.
- **Structured log format** ([`docs/log-format.md`](docs/log-format.md)): `dws-controller`,
  `dws-admin`, `dws-orchestrator`, `dws-flow`, `dws-step`, `dws-schedule-time` and `dws-jq` each read `DWS_LOG_FORMAT` (`json`,
  trimmed and case-insensitive; anything else means today's text) and, in JSON mode, write one
  object per line with the six keys `timestamp`, `severity`, `logger`, `message`, `trace_id`,
  `span_id` (the last two omitted outside a valid span) plus `exception.type`/`.message`/
  `.stacktrace`. Each package has its own formatter and its own golden-case test — there is no
  shared library, so a key renamed in one package and not the others is not a build error; change
  all seven and `docs/log-format.md` together. The chart renders `DWS_LOG_FORMAT` on controller,
  admin and `dws-schedule-time` from `observability.logs.format`; the controller stamps it on instrumented orchestrators
  (`OrchestratorEnvContractTest` asserts the sibling `application.yaml` reads it). Runtime-v2
  Phase 4 synthesis must stamp it on `dws-flow`/`dws-step` too. A package that reads a different
  name silently stays on text.
- **Workflow start contract** (`dws-schedule-time` → `dws-orchestrator`; OpenSpec
  `scheduling-phase-6a-time-triggers`, spec `workflow-start-contract`). Triggers start an instance
  through Dapr service invocation of `POST /workflows/{name}/instances?instanceId=<id>` with
  `Content-Type: application/json`: `202` started, `200` an instance with that ID already exists in any
  status (nothing is restarted; Dapr alone would replace a completed one), `400` an ID outside
  `[A-Za-z0-9:._-]{1,256}`. Instance IDs are `<source>:<workflow>:<fire-key>` with sources `dws-sched`
  (`every`/`cron`), `dws-after` (`after`) and `dws-event` (reserved for Phase 6b). The regex lives in
  both `WorkflowController` and `InstanceIds`; pinned by `WorkflowControllerTest` and
  `OrchestratorInvokeStarterTests`. Change both sides together. The orchestrator's status endpoint
  returns `404` for an unknown ID (the Java SDK's "not found" is an empty name / epoch `createdAt`,
  never `null`); `after` polling depends on it. The scheduler reaches the orchestrator as Dapr app-id
  `dws-schedule-time` (chart `dws.scheduleTime.fullname`): any future Dapr access-control policy on
  orchestrator sidecars must allow that app-id, or every trigger start fails with 403.
- **Trigger ConfigMap and drain marker** (`dws-controller` → `dws-schedule-time`; OpenSpec
  `scheduling-phase-6a-time-triggers`, spec `workflow-schedule-compilation`). A scheduled v1
  version gets one immutable ConfigMap `dws-trigger-<workflow>-<version>` with the standard
  `dws.io/workflow`/`dws.io/version`/`dws.io/managed-by` labels plus `dws.io/trigger=time`, and key
  `trigger.json` = `{workflow, version, appId, kind, schedule}` (`kind` `every`/`cron`/`after`;
  `schedule` a canonical ISO-8601 duration or a single-spaced 5-field cron). The superseded
  orchestrator Deployment carries the **annotation** (not a label) `dws.io/drain: "true"`; the
  scheduler treats the non-draining version's trigger as active. Knative copies our labels onto the
  Deployment of each step revision, so both sides skip Deployments that carry
  `serving.knative.dev/revision`; those never get the annotation. `SchedulerContractTest` in
  `dws-controller` compares `dws-schedule-time/test/fixtures/trigger-*.json` with what it renders,
  the scheduler's `TriggerConfigTests` parse those fixtures, and `ActiveTriggersTests` pins the
  annotation. Neither side fails to compile when the other changes: a drifted key makes the
  scheduler skip the trigger (logged) and the workflow silently never fires. Regenerate the
  fixtures with `./mvnw test -Dtest=SchedulerContractTest -Ddws.writeTriggerFixtures=true` and
  update the parser in the same change. The chart's read-only scheduler Role (configmaps and
  apps/deployments, `get`/`list`/`watch`) is part of the same contract.
- **`dws-jq` configuration contract** (`dws-controller` 2m.2 → `dws-jq`; ADR 0014, OpenSpec
  `dws-jq-function`). One generic image serves every expression site; the controller renders one
  Knative Service per site with env `JQ_EXPRESSION`, `JQ_VARIABLES` (JSON array of names without
  `$`), `JQ_TIMEOUT`, `JQ_SECRET_STORE`, `JQ_SITE`, `DWS_LOG_FORMAT` and `APP_API_TOKEN` (a
  `secretKeyRef` to key `token` of the Secret that `dapr.io/app-token-secret` names, Dapr's own names);
  Knative and the Dapr injector set `PORT`, `DAPR_HTTP_PORT` and `DAPR_API_TOKEN`. The fixtures `dws-jq/testdata/contract/env-*.json` are the
  contract: `TestConfigContract` loads each through a recording lookup and asserts the set of names
  the loader actually asks for equals the union of fixture keys (fixture values differ from the
  defaults, so a dropped read also changes the loaded `Config`), so a name added or dropped on the
  `dws-jq` side without a fixture fails the build. `config.Names()` is derived from the same
  recording, not a hand-kept list. `dws-controller`'s `compile.jq` (`ExpressionSiteFinder`, 2m.1)
  now produces the site list (`expression`, `variables`, `id`, `appId`, `secrets`) and duplicates
  `dws-jq`'s variable-name rule (`^[A-Za-z_][A-Za-z0-9_]*$`, excluding `secrets`, `ENV`, `__loc__`)
  and reserved `bulk` secret-name rule at compile time — keep both sides in sync when changing
  either rule. A contract test in `dws-controller` compares what the deploy side renders
  (`ExpressionFunctionSynthesizer`, 2m.2, ADR 0016) with the same `dws-jq/testdata/contract/`
  fixtures, as `SchedulerContractTest` does for the scheduler. Without it a drifted name would not show
  up at build time: `dws-jq` fails startup (a missing `JQ_EXPRESSION`, a
  `$secrets` expression without `JQ_SECRET_STORE`) or silently ignores the knob (a misspelt
  `JQ_TIMEOUT` leaves the 5 s default). With `APP_API_TOKEN` set, `POST /run` answers `401` to a call
  without it in `dapr-api-token`; unset, it checks nothing, and an expression that reads `$secrets`
  does not start. Set but blank, or with whitespace around it, no expression starts. The controller refuses such a site before deploying it. `dws-jq` 0.1.0 predates the
  check: no compiler may plan a `$secrets` site until the chart pins a later release (ADR 0016). The `POST /run` shape is part of the contract for the callers
  3b/3c/3f/3g/6b will add: body exactly `{"input": any, "variables": {declared name: any}}` (any other
  key, or an undeclared variable, is `400`; both fields are optional, and `"input": null` or
  `"variables": null` is the same as leaving the field out); `200 {"result","truthy"}`; `422 {"fault":{"type":
  "expression","expression","detail"}}` for a jq error or timeout; `503` until ready. A caller that
  sends an extra field or reads another key breaks at runtime, not at build time. A bad expression
  or unreadable secret makes `dws-jq` exit 1 at startup, and `/healthz` is `503` until its secrets
  are read, so the failure shows up as a Knative revision that never becomes ready. Expression behaviour
  (gojq dialect, builtin policy) is pinned by `conformance/expressions/`, run by `dws-jq`'s
  `internal/conformance` inside `go test`.
- **Step-service request/response shape** (`dws-call-http`, `dws-call-grpc`, `dws-call-openapi`,
  `dws-call-asyncapi`, `dws-run`) is consumed by `dws-orchestrator`'s retry/error-classification
  logic (`WorkflowErrors.classify`). If you change a step-service's error/response contract,
  check `dws-orchestrator`'s `WorkflowErrors` and the sibling step-service packages for the same
  concept — they've drifted before (see note below) and are easy to leave inconsistent.
  - **Known drift, not yet fixed**: the Go step-services' READMEs (`dws-call-http`, `dws-call-grpc`,
    `dws-run`) describe an HTTP `POST /run` contract (200/400/502) that the code no longer
    implements — invocation is a Dapr Workflow `activity.Handler` callback now, the only real HTTP
    route left is `GET /healthz`. The TypeScript step-services (`dws-call-openapi`,
    `dws-call-asyncapi`) still genuinely serve `POST /run` over HTTP. Don't assume the Go and TS
    step-services share a live HTTP contract based on the
    [architecture summary in AGENTS.md](AGENTS.md#cross-cutting-architecture). Verify against the
    Go package's `internal/activity`/`internal/worker`
    code, not its README, before changing it.
  - `dws-call-openapi` and `dws-call-asyncapi` also disagree on env var naming for the same
    concept — `DOCUMENT_URL`/`DOCUMENT_SHA256` vs `DOC_ENDPOINT`/`DOC_SHA256`. Don't copy one
    package's env var name into the other assuming they match.

### Releasing

Component versions bump automatically (release-please), but tagging a component image and
cutting the Helm chart are deliberate, manually-triggered steps. See
[`docs/release-process.md`](docs/release-process.md) for the end-to-end runbook before
touching `release-please-config.json`, the `*-release.yml` workflows, or
`charts/dws/values.yaml` pins.
