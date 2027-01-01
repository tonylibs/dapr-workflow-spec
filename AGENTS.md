# AGENTS.md

This file is the entry point for AI coding agents working in this repository. It covers the
architecture, package map, commands, and verification gates. The root `CLAUDE.md` and `GEMINI.md`
both point here.

Each package also has its own `AGENTS.md` with that stack's idioms only — read the package one
before writing code there. The `CLAUDE.md` next to it only points to it.

## Agent code execution

Use the [opensandbox-exec skill](.agents/skills/opensandbox-exec/SKILL.md) only when executing
code for a DWS component in a `dws-*` directory: building, testing, linting, installing that
component's dependencies, or running its scripts or application. Run those commands through
the DWS `opensandbox` MCP server on backend port 8090. This requirement also applies to delegated agents
and to the component commands below.

[`profiles.json`](sandbox/code-sandbox/profiles.json) maps every `dws-*` package to its image and
preflight command. [`execution.md`](sandbox/code-sandbox/execution.md) covers creating the sandbox and
uploading the worktree.

Docker image builds (`make docker`, `docker build`, the default `make wasm` in `dws-mid-basic`) run in
the sandbox too: it has Docker Desktop's socket. That socket controls the whole Docker engine, so only
change or remove images and containers your task created. Read
[Docker in a sandbox](sandbox/code-sandbox/execution.md#docker-in-a-sandbox) first; `docker run -v` does
not see sandbox files.

Do not use OpenSandbox for repository workflow or management tools that do not execute
component code. Run those tools normally on the host. Use the host for repository inspection,
editing, trusted sandbox setup, and workspace transfer. If the execution profile is
unavailable, report the blocker and leave component code execution pending.

## Project overview

DWS (dapr-workflow-spec) is a config-driven workflow platform for Kubernetes built on
[Dapr](https://dapr.io/) and the [Open Workflow Specification](https://open-workflow-specification.org/)
DSL 1.0. Workflow definitions are plain YAML/JSON — **no per-workflow code is ever written or
generated**. A definition is `POST`ed to the controller, which compiles it and deploys the
corresponding Dapr-backed resources; a generic orchestrator then interprets the definition at
runtime.

This is a **monorepo of independently-built packages**, each with its own toolchain,
`Dockerfile`, and path-filtered CI workflow. There is no shared build system — always `cd` into
the package directory before running its commands.

### Package map

| Path | Stack | Role |
|---|---|---|
| [`dws-controller`](dws-controller) | Java 25, Quarkus | DSL 1.0 compiler + Kubernetes apply pass. Accepts DSL 1.0 definitions, compiles them, deploys one stack per definition (definition ConfigMap, Dapr Configuration component, Knative Services per I/O task, orchestrator Deployment). |
| [`dws-orchestrator`](dws-orchestrator) | Java 25, Spring Boot | Generic, config-driven Dapr workflow orchestrator (interpreter pattern). Loads one workflow definition at startup and walks its task list. |
| [`dws-step`](dws-step) | Java 25, Spring Boot | Minimal single-node step activity host. |
| [`dws-call-http`](dws-call-http) | Go 1.26 | Prebuilt step image for `call: http` tasks. One image serves every HTTP call step; behavior is entirely environment-configured. |
| [`dws-call-grpc`](dws-call-grpc) | Go 1.26 | `call: grpc` step image (unary only). |
| [`dws-jq`](dws-jq) | Go 1.26 | Per-expression jq function (ADR 0014): one compiled expression, `POST /run`. `dws-controller` deploys one per expression site of a v1 workflow when `dws.jq.v1-enabled` is on (ADR 0016; off by default, and nothing calls them yet). |
| [`dws-run`](dws-run) | Go 1.26 | Prebuilt step images for `run: shell` and `run: script` tasks. One codebase produces three images (`dws-run-shell`, `dws-run-script-js`, `dws-run-script-python`) differing only in base layer and interpreter. |
| [`dws-call-openapi`](dws-call-openapi) | Node 24, TypeScript, Fastify | Prebuilt step image for `call: openapi` tasks. Loads an OpenAPI document, resolves an operation, executes it via `swagger-client` + `undici`. |
| [`dws-call-asyncapi`](dws-call-asyncapi) | Node 24, TypeScript, Fastify | `call: asyncapi` step image. |
| [`dws-call-a2a`](dws-call-a2a) | Python 3.13, FastAPI | Prebuilt step image for `call: a2a` tasks. |
| [`dws-admin`](dws-admin) | Node, TypeScript, NestJS, Drizzle | Admin/query API + lifecycle-event projection. |
| [`dws-console`](dws-console) | TypeScript, React, TanStack Start/Router, Vite | Admin console frontend. |
| [`dws-flow`](dws-flow) | .NET 10 | Generic `kind: flow` single-node host (early phase). |
| [`dws-schedule-time`](dws-schedule-time) | .NET 10 | Time-trigger scheduler for `schedule.every`/`cron`/`after` of v1 workflows (scheduling Phase 6a, ADR 0013): watches trigger ConfigMaps, keeps one Dapr job per workflow, starts instances through the orchestrator. Deployed by the chart (`scheduleTime.*`, Core layer). |
| [`dws-mid-basic`](dws-mid-basic) | Go 1.23, TinyGo 0.34.0 (pinned) | Wasm guest for daprd's `middleware.http.wasm`: adds `Authorization: Basic` on a step's sidecar (ADR 0010 Decision 4a). Image only delivers `basic.wasm` to an init container. |
| [`dws-mid-bearer`](dws-mid-bearer) | Go 1.23 language level, TinyGo 0.34.0 | Wasm HTTP middleware guest + delivery image: adds `Authorization: Bearer` on a step's Dapr sidecar (OWS 4.1c). |
| [`charts/dws`](charts/dws) | Helm | Chart packaging the control plane (`dws-controller`, `dws-admin` + Postgres, optional console/Dapr/Redis/Dex/APISIX). Not a code package — see its own [`README.md`](charts/dws/README.md). |

### How it fits together

1. A client `POST`s a DSL 1.0 definition to `dws-controller`.
2. The controller validates and compiles it, then deploys: an immutable, versioned definition
   (stored in a Dapr Configuration component), one scale-to-zero Knative Service per I/O (`call`
   or `run`) task using the prebuilt `dws-call-http`/`dws-call-openapi`/`dws-run-*` images, and a
   dedicated `dws-orchestrator` Deployment.
3. `dws-orchestrator` loads the definition once at startup and interprets it: `call` and `run`
   tasks invoke the corresponding step service via Dapr service invocation, `switch`/`set` are
   evaluated with `jq`, `wait`/`listen`/`emit` map to Dapr timers, external events, and pub/sub.

Each deployed workflow gets its own orchestrator plus one step service per `call`/`run` task. See
the root [`README.md`](README.md) for the full deployment diagram.

## Commands

There is no top-level build — run these from inside each package directory. This section gives
day-to-day commands for the original five packages; the per-package gate for **every** package is
in [Before calling a change done](#before-calling-a-change-done-run-that-packages-own-gate).

### dws-controller (Java 25, Quarkus, Maven)

```shell
cd dws-controller
./mvnw quarkus:dev                                   # dev mode, Dev UI at localhost:8080/q/dev/
./mvnw test                                          # unit tests
./mvnw test -Dtest=WorkflowCompilerTest               # single test class
./mvnw test -Dtest=WorkflowCompilerTest#versionIsStable # single test method
./mvnw package                                       # target/quarkus-app/quarkus-run.jar
./mvnw verify                                        # package + integration tests (*IT.java)
```

Windows: use `mvnw.cmd` instead of `./mvnw`. See `dws-controller/AGENTS.md` for the compiler/apply
architecture, key invariants, and cdk8s build quirks — read it before working in that directory.

### dws-orchestrator (Java 25, Spring Boot, Maven)

```shell
cd dws-orchestrator
./mvnw verify                                        # compile + test
./mvnw test -Dtest=JqEvaluatorTest                    # single test class
```

### dws-call-http (Go 1.26)

```shell
cd dws-call-http
make build          # compile bin/dws-call-http
make test           # go test -race ./...
go test ./internal/runner/ -run TestInterpolate  # single test
make vet            # go vet ./...
make lint           # vet + gofmt check (+ golangci-lint if installed)
make docker         # build registry.io/dws/dws-call-http:1.0
```

CI gate: `go vet ./... && go test ./...`.

### dws-run (Go 1.26)

```shell
cd dws-run
make build          # compile bin/dws-run
make test           # go test -race ./...
make vet            # go vet ./...
make fmt-check      # gofmt check
make lint           # vet + fmt-check (+ golangci-lint if installed)
make docker         # build all three images (dws-run-shell, dws-run-script-js, dws-run-script-python)
```

One Go codebase produces three images (`dws-run-shell`, `dws-run-script-js`,
`dws-run-script-python`) from three Dockerfiles sharing an identical Go build stage and differing
only in final-stage base image and exec command; `MODE` selects the interpreter at runtime.

CI gate: `go vet ./... && go test ./...`.

### dws-call-openapi (Node 24, TypeScript, pnpm)

```shell
cd dws-call-openapi
pnpm install
pnpm lint            # eslint .
pnpm test            # vitest run
pnpm test:watch      # vitest watch mode
pnpm build           # tsc -p tsconfig.json
pnpm dev             # node --watch --experimental-strip-types src/index.ts
```

CI gate: `pnpm lint && pnpm test && pnpm build`. To run a single test file, use vitest directly:
`pnpm vitest run test/auth.test.ts`.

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
| `dws-console` | `npm run check && npm run typecheck && npm test && npm run build` (npm, not pnpm; `check` = Biome lint+format) |
| `dws-jq` | `make lint && make test` (the expression corpus runs inside `go test`; reads `conformance/expressions/` at the repo root) |
| `dws-mid-bearer` | `make lint && make test` (TinyGo only runs inside `make docker`) |
| `dws-flow` | `dotnet test test/dws-flow.Tests.csproj` (name the test project: a bare `dotnet test` in `dws-flow/` only finds the app project, runs no tests and exits 0). No lint/format gate configured yet — no `.editorconfig`, no analyzers |
| `dws-schedule-time` | `dotnet test test/dws-schedule-time.Tests.csproj` (name the test project, as for `dws-flow`). No lint/format gate configured yet |
| `dws-mid-basic` | `make lint && make test && make wasm && make test-wasm`, with `GOTOOLCHAIN=go1.23.12` exported (TinyGo 0.34.0 rejects newer Go). `make wasm` needs Docker, or `TINYGO=/path/to/tinygo` pointing at TinyGo 0.34.0 exactly; see its `AGENTS.md` |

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
bash charts/dws/tests/jq-functions-render-test.sh charts/dws
bash charts/dws/tests/api-tokens-render-test.sh charts/dws
bash charts/dws/tests/schedule-time-render-test.sh charts/dws
```

`helm lint`/`helm template` do not run Kubernetes' apimachinery validation, so a manifest that
renders cleanly can still be rejected by a real API server (this has bitten the APISIX Service's
`externalTrafficPolicy` before). For anything touching the Gateway/auth path, rehearse against a
live cluster with `scripts/verify-console-ingress-migration.sh`.

## Cross-cutting architecture

These conventions span multiple components — understanding them requires reading more than one
codebase, so they're captured here rather than in a single component's docs.

- **Task → resource mapping** (applied by `dws-controller` at compile time): `call http` /
  `call openapi` / `run shell` / `run script` tasks each become a `StepService` (a deployed
  Knative Service) using the corresponding prebuilt image — `dws-call-http`, `dws-call-openapi`,
  or one of `dws-run-shell` / `dws-run-script-js` / `dws-run-script-python` (chosen by the
  script's `language`); `run container` and `run workflow` are rejected at compile time (no
  deployable image exists for either). `emit` / `listen` become a topic binding only (nothing
  deployed); `switch` / `set` / `wait` / `for` / `try` / `raise` deploy nothing themselves — they're
  interpreted in-process by the orchestrator. A `try` task's nested `try` / `catch.do` lists **are**
  walked at compile time, so tasks inside them map to resources exactly as at top level; lists
  nested under `for` / `fork` are not walked.
- **Task name → Dapr app-id (kebab-case adapter)**: `dws-orchestrator` resolves a `call` task's
  target purely from its task name — `checkInventory` → Dapr app-id `check-inventory`, invoked at
  `POST /run`. Task names are therefore **unique across the whole definition at every depth**, and
  `dws-controller` rejects duplicates at compile time. They are also unique across the workflows of a
  namespace: a deploy whose step another workflow already owns gets `409` (ADR 0017). The
  `with.endpoint` field in the DSL is schema-required but **ignored** for routing. This convention is implicit and independently relied on by both `dws-controller`
  (which names the Knative Service/app-id) and `dws-orchestrator` (which derives the same name
  from the task) — keep the two in sync if this logic changes. Changing it in one without the
  other breaks routing silently (wrong app-id, 404 at runtime, not a compile-time error).
- **Content-addressed versioning**: workflow versions are `<name>@v<sha256-8>` of the
  *canonicalized* (parsed, key-sorted, re-serialized) definition. Identical content re-posted is a
  no-op. Definition storage is immutable; Knative Service names are **not** version-suffixed
  (they're the stable Dapr app-id), so a new version updates the same object in place and old,
  dropped steps are garbage-collected by label.
- **Shared step-service HTTP contract** (partly stale — see the known-drift note under
  [Cross-package contract-change etiquette](RULES.md#cross-package-contract-change-etiquette)):
  `dws-call-http`, `dws-call-openapi`, and `dws-run` were built to the *same* contract —
  `POST /run` (body = current workflow data JSON, empty body = `{}`), `GET /healthz`,
  `OUTPUT=replace|merge` response shaping, and `502` (not `400`/`500`) for upstream/transport
  failures specifically so the orchestrator's retry policy re-invokes the step. The TypeScript
  services still serve it over HTTP; the Go services no longer serve `POST /run`. A new step image
  should follow the contract of the sibling in its own language, verified against code, not README.
- **No persistence layer anywhere**: `dws-controller` answers every `GET` from live cluster state
  selected by `dws.io/*` labels; `dws-orchestrator` holds only its one pinned, immutable
  definition for the pod's lifetime (no config-change subscription, no DB).
- **CI**: each component has its own path-filtered GitHub Actions workflow
  (`.github/workflows/<component>.yml`) — test/lint/build gates on every push and PR, image
  build+push to `ghcr.io/tonylibs/<component>` only on merge to `main` (PRs build the image to
  validate the Dockerfile but don't push).

## Cross-cutting style rules

Read [RULES.md](RULES.md) before making changes. It covers commit messages, cross-package
contract changes, and releases.

@./RULES.md

## Workflow routing (read on session start)

This repo uses [`superpowers-bridge`](https://github.com/JiangWay/openspec-schemas/tree/main/superpowers-bridge) to bridge OpenSpec and Superpowers. Integration rules (language, artifact paths, PRECHECK) follow that bridge's README; this section is the routing guidance for Claude.

### Entry routing

| Trigger you observe | What to do |
|---|---|
| User starts a narrative "design discussion / let's brainstorm" | Run verbal `superpowers:brainstorming`, but **do NOT** write to `docs/superpowers/specs/`. Once the conversation converges per the 5 criteria below, promote to `/opsx:propose` |
| User invokes `/opsx:new` / `/opsx:ff` / `/opsx:propose` directly | Follow the schema's flow; artifact instructions inject at each step |
| User explicitly says bug fix / typo / config tweak / doc update | Direct PR — **do NOT** open a change (see skip rules below) |
| User is mid-change | Advance with `/opsx:continue`, `/opsx:apply`, `/opsx:verify`, or `/opsx:archive` |

### When NOT to use opsx (direct PR)

| Scenario | Direct PR? |
|---|---|
| New feature / new capability / architectural change / breaking change | ❌ Use opsx |
| Bug fix (no contract change) / test backfill / linter tweak / non-breaking upgrade / typo / docs / config value tweak | ✅ Direct PR |

Principle: **process ceremony scales with risk**. External contracts / schema / cross-system integration / compliance → opsx. Otherwise → direct PR.

### Verbal brainstorm → opsx promotion criteria

All 5 must hold before promoting (any missing → keep brainstorming, **never** write to `docs/superpowers/specs/`):

1. **Scope locked** — one sentence describes what's in / out
2. **Major design forks resolved** — alternatives weighed; remaining TBDs have an owner and impact-scope statement
3. **Cross-system dependencies mapped** — ready / mockable / genuinely unknown — pick one per dep
4. **Acceptance criteria stateable** — concrete pass conditions (e.g., `./mvnw clean verify` passes + N deliverables)
5. **Conversation converging** — recent turns are confirmations, not new alternatives

When all 5 hold → proactively suggest "ready to `/opsx:propose`?" — wait for user ack. Never auto-trigger.

### Front-door anti-patterns (don't do)

- Letting brainstorming write to `docs/superpowers/specs/`
- Letting writing-plans write to `docs/superpowers/plans/`
- Promoting to opsx with unresolved blocking TBDs
- Opening a change for bug fix / typo

Full detail: [superpowers-bridge README §Entry & exit gates](https://github.com/JiangWay/openspec-schemas/blob/main/superpowers-bridge/README.md#entry--exit-gates).

<!-- OPENWIKI:START -->

## OpenWiki

This repository uses OpenWiki for recurring code documentation. Start with `openwiki/quickstart.md`, then follow its links to architecture, workflows, domain concepts, operations, integrations, testing guidance, and source maps.

The scheduled OpenWiki GitHub Actions workflow refreshes the repository wiki. Do not hand-edit generated OpenWiki pages unless explicitly asked; prefer updating source code/docs and letting OpenWiki regenerate.

<!-- OPENWIKI:END -->

<!-- context7 -->
Use Context7 MCP to fetch current documentation whenever the user asks about a library, framework, SDK, API, CLI tool, or cloud service — even well-known ones like React, Next.js, Prisma, Express, Tailwind, Django, or Spring Boot. This includes API syntax, configuration, version migration, porting code between libraries, platforms, or SQL dialects, library-specific debugging, setup instructions, and CLI tool usage. Use even when you think you know the answer — your training data may not reflect recent changes. Prefer this over web search for library docs.

Do not use for: refactoring, debugging, or reviewing code that does not depend on a library or platform API, or general programming concepts.

## Steps

1. Always start with `resolve-library-id` using the library name and what to look up in the library's documentation, unless the user provides an exact library ID in `/org/project` format
2. Pick the best match (ID format: `/org/project`) by: exact name match, description relevance, code snippet count, source reputation (High/Medium preferred), and benchmark score (higher is better). If results don't look right, try alternate names or queries (e.g., "next.js" not "nextjs", or rephrase the question). Use version-specific IDs when the user mentions a version
3. `query-docs` with the selected library ID and what to look up in the library's documentation (not single words), scoped to a single concept. If the question spans multiple distinct concepts (e.g. routing and auth and caching), make a separate `query-docs` call per concept with the same library ID, unless the question is about how the concepts interact — combined queries dilute ranking and return shallow results for each topic
4. Answer using the fetched docs
<!-- context7 -->
