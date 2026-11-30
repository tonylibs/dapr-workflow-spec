# CLAUDE.md

See [`AGENTS.md`](AGENTS.md) for repository/architecture guidance. This file is the style-guide
index: a package map plus rules that apply across every package. Each package also has its own
`CLAUDE.md` with that stack's idioms only — read the package one before writing code there.

## Package map

| Path | Stack | Note |
|---|---|---|
| [`dws-controller`](dws-controller) | Java 25, Quarkus | DSL 1.0 compiler + Kubernetes apply pass. |
| [`dws-orchestrator`](dws-orchestrator) | Java 25, Spring Boot | Generic Dapr workflow interpreter. |
| [`dws-step`](dws-step) | Java 25, Spring Boot | Minimal single-node step activity host. |
| [`dws-call-http`](dws-call-http) | Go 1.26 | `call: http` step image. |
| [`dws-call-grpc`](dws-call-grpc) | Go 1.26 | `call: grpc` step image (unary only). |
| [`dws-jq`](dws-jq) | Go 1.26 | Per-expression jq function (ADR 0014): one compiled expression, `POST /run`; not yet called or deployed. |
| [`dws-run`](dws-run) | Go 1.26 | `run: shell` / `run: script` step images (3 variants, 1 codebase). |
| [`dws-call-openapi`](dws-call-openapi) | Node 24, TypeScript, Fastify | `call: openapi` step image. |
| [`dws-call-asyncapi`](dws-call-asyncapi) | Node 24, TypeScript, Fastify | `call: asyncapi` step image. |
| [`dws-call-a2a`](dws-call-a2a) | Python 3.13, FastAPI | Prebuilt step image for `call: a2a` tasks. |
| [`dws-admin`](dws-admin) | Node, TypeScript, NestJS, Drizzle | Admin/query API + lifecycle-event projection. |
| [`dws-console`](dws-console) | TypeScript, React, TanStack Start/Router, Vite | Admin console frontend. |
| [`dws-flow`](dws-flow) | .NET 10 | Generic `kind: flow` single-node host (early phase). |
| [`dws-schedule-time`](dws-schedule-time) | .NET 10 | Time-trigger scheduler for `schedule.every`/`cron`/`after` of v1 workflows (scheduling Phase 6a, ADR 0013): watches trigger ConfigMaps, keeps one Dapr job per workflow, starts instances through the orchestrator. Deployed by the chart (`scheduleTime.*`, Core layer). |
| [`dws-mid-basic`](dws-mid-basic) | Go 1.23, TinyGo 0.34.0 (pinned) | Wasm guest for daprd's `middleware.http.wasm`: adds `Authorization: Basic` on a step's sidecar (ADR 0010 Decision 4a). Image only delivers `basic.wasm` to an init container. |
| [`dws-mid-bearer`](dws-mid-bearer) | Go 1.23 language level, TinyGo 0.34.0 | Wasm HTTP middleware guest + delivery image: adds `Authorization: Bearer` on a step's Dapr sidecar (OWS 4.1c). |
| [`charts/dws`](charts/dws) | Helm | Chart packaging the control plane (`dws-controller`, `dws-admin` + Postgres, optional console/Dapr/Redis/Dex/APISIX). Not a code package — see its own [`README.md`](charts/dws/README.md). |

`dws-call-grpc`, `dws-call-asyncapi`, `dws-call-a2a`, `dws-admin`, `dws-console`, `dws-flow`,
`dws-schedule-time`, `dws-jq`, `dws-mid-basic`, and `dws-mid-bearer` are not yet listed in `AGENTS.md`'s component table — that table predates them. Don't treat its absence
as "this package doesn't exist."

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
  `AGENTS.md` "Task name → Dapr app-id" section. Changing this logic in one without the other
  breaks routing silently (wrong app-id, 404 at runtime, not a compile-time error).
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
  scheduler treats the non-draining version's trigger as active. `SchedulerContractTest` in
  `dws-controller` compares `dws-schedule-time/test/fixtures/trigger-*.json` with what it renders,
  the scheduler's `TriggerConfigTests` parse those fixtures, and `ActiveTriggersTests` pins the
  annotation. Neither side fails to compile when the other changes: a drifted key makes the
  scheduler skip the trigger (logged) and the workflow silently never fires. Regenerate the
  fixtures with `./mvnw test -Dtest=SchedulerContractTest -Ddws.writeTriggerFixtures=true` and
  update the parser in the same change. The chart's read-only scheduler Role (configmaps and
  apps/deployments, `get`/`list`/`watch`) is part of the same contract.
- **`dws-jq` configuration contract** (`dws-controller` 2m.2 → `dws-jq`; ADR 0014, OpenSpec
  `dws-jq-function`). One generic image serves every expression site; the controller will render one
  Knative Service per site with env `JQ_EXPRESSION`, `JQ_VARIABLES` (JSON array of names without
  `$`), `JQ_TIMEOUT`, `JQ_SECRET_STORE`, `JQ_SITE`, plus the usual `PORT`, `DAPR_HTTP_PORT`,
  `DAPR_API_TOKEN` and `DWS_LOG_FORMAT`. The fixtures `dws-jq/testdata/contract/env-*.json` are the
  contract: `TestConfigContract` loads each through a recording lookup and asserts the set of names
  the loader actually asks for equals the union of fixture keys (fixture values differ from the
  defaults, so a dropped read also changes the loaded `Config`), so a name added or dropped on the
  `dws-jq` side without a fixture fails the build. `config.Names()` is derived from the same
  recording, not a hand-kept list. `dws-controller`'s `compile.jq` (`ExpressionSiteFinder`, 2m.1)
  now produces the site list (`expression`, `variables`, `id`, `appId`, `secrets`) and duplicates
  `dws-jq`'s variable-name rule (`^[A-Za-z_][A-Za-z0-9_]*$`, excluding `secrets`, `ENV`, `__loc__`)
  and reserved `bulk` secret-name rule at compile time — keep both sides in sync when changing
  either rule. The controller deploy side (2m.2) must still compare its rendering with the same
  `dws-jq/testdata/contract/` fixtures, as `SchedulerContractTest` does for the scheduler; until it
  does, nothing pins the rendered env names. A drifted name is not a compile error: `dws-jq` fails
  startup (a missing `JQ_EXPRESSION`, a
  `$secrets` expression without `JQ_SECRET_STORE`) or silently ignores the knob (a misspelt
  `JQ_TIMEOUT` leaves the 5 s default). The `POST /run` shape is part of the contract for the callers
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
    step-services share a live HTTP contract just because `AGENTS.md` says so — verify against the
    Go package's `internal/activity`/`internal/worker` code, not its README, before changing it.
  - `dws-call-openapi` and `dws-call-asyncapi` also disagree on env var naming for the same
    concept — `DOCUMENT_URL`/`DOCUMENT_SHA256` vs `DOC_ENDPOINT`/`DOC_SHA256`. Don't copy one
    package's env var name into the other assuming they match.

### Before calling a change done, run that package's own gate

There is no root-level build; always `cd` into the package first. Exact commands, pulled from
each package's own config:

| Package | Command |
|---|---|
| `dws-controller` | `./mvnw verify` (Spotless auto-formats on `process-sources`; `./mvnw spotless:check` to check without applying) |
| `dws-orchestrator` | `./mvnw verify` |
| `dws-step` | `./mvnw verify` (Spotless auto-formats on `process-sources`; `./mvnw spotless:check` first to see drift, as CI does) |
| `dws-call-http` | `make lint && make test` |
| `dws-call-grpc` | `make lint && make test` |
| `dws-run` | `make lint && make test` |
| `dws-call-openapi` | `pnpm lint && pnpm test && pnpm build` |
| `dws-call-asyncapi` | `pnpm lint && pnpm test && pnpm build` |
| `dws-call-a2a` | `uv run ruff check . && uv run ruff format --check . && uv run pyright && uv run pytest` |
| `dws-admin` | `pnpm lint && pnpm test && pnpm build` |
| `dws-console` | `pnpm check && pnpm typecheck && pnpm test && pnpm build` (`check` = Biome lint+format) |
| `dws-jq` | `make lint && make test` (the expression corpus runs inside `go test`; reads `conformance/expressions/` at the repo root) |
| `dws-mid-bearer` | `make lint && make test` (TinyGo only runs inside `make docker`) |
| `dws-flow` | `dotnet test test/dws-flow.Tests.csproj` (name the test project: a bare `dotnet test` in `dws-flow/` only finds the app project, runs no tests and exits 0). No lint/format gate configured yet — no `.editorconfig`, no analyzers |
| `dws-schedule-time` | `dotnet test test/dws-schedule-time.Tests.csproj` (name the test project, as for `dws-flow`). No lint/format gate configured yet |
| `dws-mid-basic` | `make lint && make test && make wasm && make test-wasm`, with `GOTOOLCHAIN=go1.23.12` exported (TinyGo 0.34.0 rejects newer Go). `make wasm` needs Docker, or `TINYGO=/path/to/tinygo` pointing at TinyGo 0.34.0 exactly; see its `CLAUDE.md` |

Windows: Java packages use `mvnw.cmd` instead of `./mvnw`.

`charts/dws` has no build, but it has its own gate — run it from the repository root before
calling a chart change done:

The observability render test byte-compares a fixture and therefore requires Helm 4.3.0, matching
the pinned version in `.github/workflows/helm.yml`.

```sh
helm lint charts/dws
helm template dws charts/dws
bash charts/dws/tests/values-schema-test.sh charts/dws
bash charts/dws/tests/api-gateway-render-test.sh charts/dws
bash charts/dws/tests/auth-pipeline-placement-test.sh charts/dws
bash charts/dws/tests/observability-render-test.sh charts/dws
bash charts/dws/tests/orchestrator-wiring-render-test.sh charts/dws
bash charts/dws/tests/image-pull-secrets-render-test.sh charts/dws
bash charts/dws/tests/api-tokens-render-test.sh charts/dws
bash charts/dws/tests/schedule-time-render-test.sh charts/dws
```

`helm lint`/`helm template` do not run Kubernetes' apimachinery validation, so a manifest that
renders cleanly can still be rejected by a real API server (this has bitten the APISIX Service's
`externalTrafficPolicy` before). For anything touching the Gateway/auth path, rehearse against a
live cluster with `scripts/verify-console-ingress-migration.sh`.

### Releasing

Component versions bump automatically (release-please), but tagging a component image and
cutting the Helm chart are deliberate, manually-triggered steps. See
[`docs/release-process.md`](docs/release-process.md) for the end-to-end runbook before
touching `release-please-config.json`, the `*-release.yml` workflows, or
`charts/dws/values.yaml` pins.

<!-- OPENWIKI:START -->

## OpenWiki

This repository uses OpenWiki for recurring code documentation. Start with `openwiki/quickstart.md`, then follow its links to architecture, workflows, domain concepts, operations, integrations, testing guidance, and source maps.

The scheduled OpenWiki GitHub Actions workflow refreshes the repository wiki. Do not hand-edit generated OpenWiki pages unless explicitly asked; prefer updating source code/docs and letting OpenWiki regenerate.

<!-- OPENWIKI:END -->
