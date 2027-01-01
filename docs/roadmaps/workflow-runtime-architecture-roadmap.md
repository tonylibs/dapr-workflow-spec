# Workflow Runtime Architecture — Implementation Roadmap

Implements [Workflow Runtime Architecture](workflow-runtime-architecture.md) (the spec —
read that first). This roadmap is the build order for turning it from target-state into running
code. Status: 🟡 in progress — Phases 0 and 1 done (2026-09-04, 2026-09-09), sub-phases 2a and 3a done (2026-10-02); Phase 2 is split into
sub-phases 2.0–2i (see [Phase 2 breakdown](#phase-2-breakdown)) and Phase 3 into sub-phases 3a–3k
(see [Phase 3 breakdown](#phase-3-breakdown)).

## Scope note: `dws-console` is unaffected

This is a **backend runtime/deploy** rewrite only. `dws-console` keeps showing the workflow the way
it does today — the DSL-authored view (`then`, `switch` cases, loop/fork structure, as written in
the definition). The spec's "component-invocation view" (`Flow: main` / `Step` / `CallActivityAsync`
mermaid diagrams) describes runtime *architecture*, for docs like this one — it is not a new
console screen, and nothing in this roadmap touches `dws-console`. See [Acceptance](#acceptance)
below for how this narrows the spec's own acceptance criteria for this build order.

## Where this leaves v1

Today `dws-controller` compiles a definition into **one** `dws-orchestrator` Deployment (generic
Java interpreter, loads a pinned definition at startup) that runs `switch`/`set`/`wait`/`listen`/
`emit`/`for`/`try`/`catch`/`retry`/`fork`/`raise` **in-process**, and only farms `call`/`run` out to
prebuilt Knative functions (`dws-call-*`, `dws-run-*`). v2 turns every task in the classification
table into its own deployable Flow or Step component, cross-app-invoked. That's a structural
rewrite of the runtime, not an incremental patch — `dws-orchestrator` and `dws-controller`'s
`WorkflowCompiler`/`StackSynthesizer` are both in scope.

## Design decision: uniform Step layer — every function image goes back to plain HTTP

_Recorded in [ADR 0001](../adr/0001-workflow-runtime-v2-decisions.md#decision-2-uniform-step-layer--every-function-image-goes-back-to-plain-http)._

Checked the actual code. Today the six prebuilt function images split into two shapes:

| Group | Task kinds | Image(s) | Confirmed in source | Today's dispatch |
|---|---|---|---|---|
| Go, already a Dapr Workflow activity worker | `call: http`, `run: shell`, `run: script`, `call: grpc` | `dws-call-http`, `dws-run-shell`/`-script-js`/`-script-python`, `dws-call-grpc` | each `main.go` registers a Dapr Workflow activity named `Run` against its own app-id (`workflow.NewRegistry()` + `daprc.NewWorkflowClient()`) | `dws-orchestrator` dispatches it as a **multi-app activity**, `CallActivityAsync` straight to the function's app-id, no wrapper |
| Node, plain HTTP | `call: openapi`, `call: asyncapi` | `dws-call-openapi`, `dws-call-asyncapi` | each `index.ts`: "Invoked by dws-orchestrator via Dapr service invocation; runs as a scale-to-zero Knative service" — plain Fastify server, no workflow SDK | `dws-orchestrator`'s local `CallServiceActivity` (a Java `WorkflowActivity`) does the Dapr-service-invocation `POST /run` call |

**Decision: v2 does not keep the Go group's shortcut.** All six images go back to (or, for the
Node two, stay) plain Dapr-sidecar HTTP apps — `POST /run`, `GET /healthz`, no Dapr Workflow SDK,
no registered activity. `dws-step` becomes the **one uniform Java Activity boundary in front of
every I/O step**, exactly the shape the spec's own
[Step-to-function delegation](workflow-runtime-architecture.md#step-to-function-delegation) section already
describes: `dws-flow` → `CallActivityAsync` → `dws-step` Activity → Dapr service invocation →
function's `POST /run`. No task kind is special-cased. This trades away the "skip a hop" shortcut
three of the six images happen to have today, in exchange for one dispatch path to build, test, and
reason about instead of two.

Concretely this means `dws-call-http`, `dws-run-*`, and `dws-call-grpc` need a real code change —
not just a v2-side wrapper: their `Run` activity-worker registration is removed (or, during
migration, left in place but unused — see the Phase 2/5 sequencing note below) and a plain HTTP
`POST /run` handler is added, matching `dws-call-openapi`/`dws-call-asyncapi`'s existing shape. The
step-execution logic itself (`runner.Run` internals) doesn't change — only the transport surface
around it does, so this isn't a "no reimplementing the functions" violation of the spec's
non-goals, just a narrower one: no change to what a step *does*, only to how it's *invoked*.

**Sequencing hazard to plan around:** `dws-orchestrator` (v1) depends on `dws-call-http`/`dws-run-*`/
`dws-call-grpc` staying activity workers — that's literally how it dispatches them today
(`StepActivity.java`, `activity-step-dispatch` spec). If Phase 2 strips the activity-worker
registration before v1 is retired, v1 breaks for those four task kinds during the whole migration
window that Phase 5 needs for side-by-side parity testing. So: add the plain-HTTP handler in
Phase 2 without removing the activity-worker registration yet; only delete the now-unused
activity-worker code as a cleanup step once Phase 5 retires `dws-orchestrator` for good.

**Corollary for new function images — they are born plain-HTTP.** This decision is forward-looking,
not only a migration plan for the existing six. Any prebuilt function image added from now on
implements `POST /run` + `GET /healthz` only, with no Dapr Workflow SDK dependency and no `Run`
activity-worker registration — it starts in the shape the other five are migrating *toward*, and
skips the activity-worker round trip entirely. There is no v1 dispatch path to preserve for an image
that never had one: `dws-orchestrator`'s `CallServiceActivity` already invokes plain-HTTP functions
(that is how it drives `dws-call-openapi`/`dws-call-asyncapi` today), so a new plain-HTTP image works
under v1 and v2 without the dual-interface window the Sequencing hazard above describes.

`dws-call-a2a` (`call: a2a`, OWS Feature Coverage Phase 5.5) is the first image under this rule —
Python/FastAPI, `POST /run`, no workflow SDK. Decided 2026-09-15.

## Design decision: one Dapr app per graph node

_Recorded in [ADR 0001](../adr/0001-workflow-runtime-v2-decisions.md#decision-1-one-dapr-app-per-graph-node), including the app-ID naming-collision resolution below._

The spec says each compiled Flow/Step "can be scheduled from its parent with a target app ID."
**Resolved: one Dapr app per graph node.** Every compiled Flow scope (`main`, each `for`, `try`,
`catch`, fork branch) gets its own deployed `dws-flow` instance, and — following from the decision
above — **every compiled Step task, with no exceptions**, gets its own deployed `dws-step` instance,
each addressed by its derived identifier as the Dapr app ID. Not a shared app multiplexing scopes
as registered workflow types, and not a carve-out for the Go-backed task kinds either. **Amended by
[ADR 0003](../adr/0003-fork-as-a-flow-node.md), 2026-09-05:** `fork` itself also gets its own
`dws-flow` instance now, not just its branches — see the fork design decision below. **Amended again by
[ADR 0004](../adr/0004-scope-nodes-carry-their-own-configuration.md), 2026-09-08:** fork *branches* are no
longer their own scope nodes (fork's children are the branch root tasks' own nodes, `forkBranch` retired),
and every Flow node is one of two shapes — a Sequencer (`main`/`do`, owns a task list) or a Controller
(`for`/`try-catch`/`fork`, owns that scope's configuration, empty `tasks`).

This is the closest literal reading of the spec, and it lines up with the convention
`dws-controller` already uses: `call`/`run` task names become kebab-case Dapr app IDs for their
Knative Services (root `CLAUDE.md` § *Task name → Dapr app-id*). Per-node app IDs generalize that
same rule to every task type.

**Trade-off to watch in Phase 4:** pod count scales with graph size on *both* axes now — Flow pods
with scope nesting (a `for` inside a `try` inside a `fork` branch is 4+ Flow pods on its own), and
Step pods 1:1 with every Step task, including every `call`/`run` (each of those also keeps its
existing, unchanged Knative Service running underneath as the thing `dws-step` proxies to — so a
`call: http` task is now *two* Dapr apps, not one). Flow/Step Dapr Workflow-adjacent apps hold or
front runtime state, so they aren't an obvious scale-to-zero fit the way the Knative functions
already are; worth a capacity check once Phase 4 has a real compiled graph to measure, and worth
reading the existing [`step-service-scaling` spec](../../openspec/specs/step-service-scaling/spec.md)
for prior art on whether `dws-step` itself can follow a similar scale-to-zero path.

### Example: one workflow, many pods

The spec's own [nested `try`/`for`/`catch` example](workflow-runtime-architecture.md#example-nested-try-for-and-catch-flows) —
3 leaf tasks, one level of nesting, one of those tasks (`reserveItem`) a `call: http` — compiles to:

| Node | Kind | Component | Dapr app ID | New? |
|---|---|---|---|---|
| `main` | Flow | `dws-flow` | `order-fulfillment-main` | ✅ new |
| `fulfillOrder` (`try`) | Flow | `dws-flow` | `fulfill-order` | ✅ new |
| `reserveItems` (`for`) | Flow | `dws-flow` | `reserve-items` | ✅ new |
| `fulfillOrder.catch` | Flow | `dws-flow` | `fulfill-order-catch` | ✅ new |
| `validateOrder` (`set`) | Step | `dws-step` | `validate-order` | ✅ new |
| `markOrderFailed` (`set`) | Step | `dws-step` | `mark-order-failed` | ✅ new |
| `reserveItem` (`call: http`) | Step | `dws-step` | `reserve-item` | ✅ new |
| — the function `reserveItem`'s `dws-step` proxies to | (unchanged) | `dws-call-http` | `reserve-item-fn` (resolved naming rule: `-fn` suffix on the function's app ID; `dws-step` keeps the unsuffixed, task-derived name) | ⚠️ existing, renamed `reserve-item` → `reserve-item-fn`; now sits behind a new pod instead of being called directly |

**7 new pods** (4 `dws-flow` + 3 `dws-step`) for a workflow with 3 leaf tasks, plus the 1 existing
`dws-call-http`-backed Knative Service that's now called by `reserveItem`'s `dws-step` instead of
directly by the orchestrator. **Naming rule (resolved):** `dws-step`'s app ID for a `call`/`run`
task keeps the plain task-derived name (`reserve-item`) unsuffixed — it's the node the rest of the
graph addresses, so it gets the conventional name. The underlying function's own Knative Service
app ID instead gets an explicit `-fn` suffix (`reserve-item` → `reserve-item-fn`), since it's the
pre-existing side and `dws-step` becomes the only thing that calls it directly going forward.

Note also: `fulfillOrder.catch`'s `.` isn't a legal Kubernetes Service/app-ID character, so Phase 1
must sanitize dots to dashes when turning a derived identifier into a Dapr app ID — the same kind of
transform `checkInventory` → `check-inventory` already does for `call`/`run` task names today, just
extended to dotted identifiers too.

## Design decision: fork as a standalone Flow node

_Recorded in [ADR 0003](../adr/0003-fork-as-a-flow-node.md), amending ADR 0001 Decision 1._

Every other structural task (`for`, `try`/`catch`) already follows one rule from its caller's
side: reach the task, call that scope's own `dws-flow` app-id, await, continue — the scope's own
behavior is entirely the child's problem. `fork`'s branches already got their own `dws-flow`
instances too, but the `allOf`/`anyOf` fan-out/combine itself was decided to run inline in the
parent — the one structural task kind the parent's dispatch code had to special-case.

Resolved: fork gets its own `FlowNode` too (same shape as any other Flow node, no new type —
see the compiler-strategy decision below), with `children` = branch app-ids and a new `forkMode:
all|any` field; its own `tasks` list is empty. This restores the uniform rule for every structural
task kind. Cost: +1 pod and +1 hop per fork occurrence — no new failure-semantics category, since
the branches were already separate cross-app instances either way. Applied in Phase 1
(2026-09-08): `openspec/schemas/single-node-definition.schema.json` gained the `fork` scope value and the
`forkMode` field; ADR 0004 later generalized the same shape to every structural scope.

## Design decision: WorkflowCompiler as two Strategies over a widened DeploymentPlan

_Recorded in [ADR 0002](../adr/0002-workflow-compiler-strategy-split.md)._

Phase 1 needs a second, structurally different compile pass alongside the existing one, and Phase
5 below already assumes v1 and v2 can run side by side behind a controller flag — without saying
how. Resolved: `WorkflowCompiler` becomes an interface (`compile(String specText) ->
DeploymentPlan`, same signature as today); the current class body is renamed to
`V1OrchestratorCompiler` with no behavior change; a new `V2StructuralCompiler` holds Phase 1's
graph logic as it's built. `CompilerProducer` is the one selection point, and **the flag itself
lives on a Dapr Configuration resource, not local app config** — following the precedent this repo
already set for `dws-definitions` (`charts/dws/templates/definitions-component.yaml`): a new
`configuration.redis` Component (working name `dws-controller-config`, scoped to `dws-controller`
only, same isolation reason `dws-definitions` is scoped to `dws-orchestrator` only), read via the
Dapr Configuration API rather than a Quarkus config property. Default `v1` until Phase 5 cutover.
Because it's a k/v store, one global key or per-workflow override keys both fit without a schema
change (which to use is still open). That flag *is* the Phase 5 "controller flag," decided now
instead of later. Because the interface keeps the `WorkflowCompiler` name, no caller
(`WorkflowResource`, etc.) changes while only v1 is wired.

`DeploymentPlan` is widened, not replaced: existing fields (`orchestrator`, `steps`, `bindings`,
`oauthEndpoints`, `bindingComponents`) keep their v1 meaning unchanged; a new `flowStepGraph` field
carries the compiled Flow/Step tree for v2 as a Composite — a sealed `CompiledNode` interface with
`FlowNode`/`StepNode` implementations, `children()` walking the tree the compiler's own recursive
classification pass naturally produces (see ADR 0002 for the shape; [ADR 0003](../adr/0003-fork-as-a-flow-node.md)
covers how `fork` fits it with no third node type). Contract: each strategy populates only its own
fields, never both, so nothing consuming the legacy fields needs to change while v1 is selected.
The same interface/two-strategy split repeats one layer down at `StackSynthesizer` in Phase 4 — not
a different mechanism, the same one applied to rendering instead of compiling. Recommended as the
first Phase 1 task (a pure refactor) before any classification-rule logic lands.

**`children()` is a plain `List<CompiledNode>`, not a `Map<String, CompiledNode>`** — resolved in
ADR 0002. Dispatch (`callActivity` vs. `callChildWorkflow`) is decided by the child's sealed type
alone, never by a key lookup, and a child's key (needed for the Phase 0 schema's keyed `children`
field, NetworkPolicy edges, logs) is a property of the child itself — a `key()` default method
derived from its own `nodeId()` — not something the parent stores in a map. A parent gets it with
`child.key()`; the schema's keyed object is built as a projection at serialization time
(`children.stream().collect(toMap(CompiledNode::key, CompiledNode::appId))`), so the already-merged
Phase 0 schema needs no change.

```mermaid
flowchart TD
  P0["Phase 0 — ADR + scaffolding"] --> P1["Phase 1 — Structural compiler v2"]
  P1 --> P2["Phase 2 — Step runtime (dws-step, Java/Spring)"]
  P1 --> P3["Phase 3 — Flow runtime (dws-flow, .NET)"]
  P2 --> P4["Phase 4 — Deploy synthesis v2"]
  P3 --> P4
  P4 --> P5["Phase 5 — Parity verification and cutover"]
```

## Phases

| Phase | Deliverable | Touches | Status |
|---|---|---|---|
| **0** | Write the ADR covering both decisions above ([ADR 0001](../adr/0001-workflow-runtime-v2-decisions.md) — done, 2026-08-29) (per-node app IDs; uniform plain-HTTP function images behind a uniform `dws-step`); scaffold `dws-flow` (.NET, Dapr Workflow SDK) and `dws-step` (Java/Spring, Dapr Workflow SDK) as new, per-node-deployable component templates — one running instance hosts exactly one compiled node, same "generic image, pinned definition at startup" shape `dws-orchestrator` uses today, just one node's definition instead of the whole workflow — alongside, not replacing, `dws-orchestrator`. Define the language-neutral single-node definition JSON contract (a node's own task list plus its children's target app IDs) the controller hands each instance | new repos/modules | ✅ done, 2026-09-04 (`workflow-runtime-v2-phase0-scaffolding`; schema + both runtime scaffolds, loaders, activities, Dockerfiles, READMEs, unit tests all landed; the deferred follow-up, path-filtered CI for `dws-flow`/`dws-step`, closed by 2026-10-05: `dws-step.yml` and `dws-flow.yml` exist, `dws-flow` 0.2.0 cut) |
| **1** | Structural compiler: extract `WorkflowCompiler` into an interface with `V1OrchestratorCompiler`/`V2StructuralCompiler` strategies over a widened `DeploymentPlan`, selected via a Dapr Configuration resource, not local app config (see [Design decision](#design-decision-workflowcompiler-as-two-strategies-over-a-widened-deploymentplan) above, [ADR 0002](../adr/0002-workflow-compiler-strategy-split.md)) — do this refactor first. Then `V2StructuralCompiler` gains a pass that emits the Flow/Step/fork-branch graph per the [classification rules](workflow-runtime-architecture.md#classification-rules), with derived identifiers (`<workflow>.main`, `<try-task>.catch`, `<fork-task>.branch.<branch-root-task>`) that become each node's Dapr app ID once sanitized to a DNS-1123 label (dots → dashes). Every Step node — no exceptions — gets a `dws-step` app-id entry; for `call`/`run` Step nodes, apply the resolved naming rule to avoid the app-ID collision with the existing function's Knative Service — `dws-step` keeps the task-derived name, the function's Knative Service app ID gets a `-fn` suffix (see worked example above). Plus duplicate/ambiguous-id rejection. Golden tests against the spec's 5 worked examples | `dws-controller/compile` | ✅ done, 2026-09-09 — three OpenSpec changes, all archived: `phase-1-compiler-strategy-split` (2026-09-06), `phase-1-structural-classification` (2026-09-08), `scope-node-sequencer-controller-split` (2026-09-09, [ADR 0004](../adr/0004-scope-nodes-carry-their-own-configuration.md)). Open follow-ups: v2 has no semantic validation yet (v1's `semanticErrors`) — close before the Phase 5 default flip; `FlowNode.withChild`/`withChildren` have no production caller — Phase 4's call |
| **2** | `dws-step` runtime: new `WorkflowActivity` implementations for `set`/`switch`/`emit`/`raise` (`wait`/`listen` moved to `dws-flow` by [ADR 0006](../adr/0006-wait-and-listen-as-flow-controllers.md), see Phase 3) (ported from the in-process orchestrator — no prebuilt image exists for these today); one uniform proxy `WorkflowActivity` for every `call`/`run` kind (`http`/`openapi`/`grpc`/`asyncapi`/`shell`/`script`) that does the same Dapr-service-invocation `POST /run` call `CallServiceActivity` already makes for `call: openapi` today, generalized to all six. In parallel: add a plain HTTP `POST /run` handler to `dws-call-http`/`dws-run-*`/`dws-call-grpc` (matching `dws-call-openapi`/`dws-call-asyncapi`'s existing shape) **without removing their current `Run` activity-worker registration yet** — see the sequencing note above; that removal is deferred to Phase 5's cleanup so v1 keeps working throughout | new `dws-step` | 🟡 in progress (2026-10-13) — 2a done 2026-10-02; 2.0 in progress (ADR 0012 accepted 2026-11-02, error contract open); 2.0b done 2026-10-20; 2c, 2d, 2e, 2h, 2i unblocked; 2b waits for 2h; 2g CI slice done, sidecar tests pending; 2f moved to Phase 3. See [Phase 2 breakdown](#phase-2-breakdown) |
| **3** | `dws-flow` runtime: .NET Dapr Workflow host where each deployed instance hosts the single compiled Flow node it was built for as its one registered workflow type. Every Flow node is a **Sequencer** (`main`/`do`: runs its task list) or a **Controller** (`for`, `try-catch`, `fork` and, per [ADR 0006](../adr/0006-wait-and-listen-as-flow-controllers.md), `wait` and `listen`: carries that scope's own configuration, empty `tasks`), per [ADR 0004](../adr/0004-scope-nodes-carry-their-own-configuration.md). Calls `CallActivityAsync`/`CallChildWorkflowAsync` per the classification rules — every Step child, with no exceptions, is invoked by calling its deployed `dws-step` app-id (never the underlying function image directly). Ports `try`/`catch`/`retry` (backoff, jitter, limits) from Java; `fork` does `allOf`/`anyOf` itself, not the parent ([ADR 0003](../adr/0003-fork-as-a-flow-node.md)); `wait` is a durable timer; `listen` waits for an external event and is its own pub/sub event bridge. Split into sub-phases 3a–3k, see the [Phase 3 breakdown](#phase-3-breakdown) | new `dws-flow` | 🟡 in progress (2026-10-13) — 3a and 3i done (3i 2026-10-16); 3j unblocked; 3k waits for the Phase 1 follow-up (companion nodes); 3b, 3d wait for 3k (3b also 2.0c/2j); 3c waits for 3k; 3e, 3f blocked on the Phase 1 wait/listen follow-up; 3g behind 3f. See the Phase 3 breakdown below |
| **4** | Deploy synthesis v2: `StackSynthesizer`/`StackApplier` gain a path that emits one `dws-flow` Deployment per compiled Flow node and one `dws-step` Deployment per compiled Step node — every Step node, no exceptions — per workflow version, each carrying its own node's compiled definition as its definition key; version-drain/GC logic extended to both. Knative synthesis for `dws-call-*`/`dws-run-*` is unchanged and still runs — `dws-step` is a new layer deployed *in front of* those functions, not a replacement for their synthesis. No new Helm templates — same "deployed dynamically per-workflow, not chart-managed" pattern `dws-orchestrator` already follows — only new base images to build/push in CI. **Observability obligation (added 2026-09-19, from [observability.md](observability.md) Phase 2a′):** stamp the OTel annotations *inside* this synthesis rather than bolting them on afterwards — `instrumentation.opentelemetry.io/inject-java` for `dws-step`, `inject-dotnet` for `dws-flow`, plus `container-names` and `dapr.io/config`, and `OTEL_RESOURCE_ATTRIBUTES` carrying `service.name` (= the node's Dapr app ID), `dws.workflow.name`/`version` and `dws.node.id`/`kind`. The observability roadmap cannot instrument `dws-flow`/`dws-step` until this phase exists, because nothing deploys them today; the stamping helper built for its Phase 2a (orchestrator) applies here unchanged, so adding it now costs almost nothing and retrofitting later costs a second pass over the same code. **ADR 0010 obligations:** the `use` store plus its name on every host Deployment (`DWS_FLOW_USE_STORE` / `DWS_STEP_USE_STORE` = `<definitionResource>-use`, ADR 0010 Decision 3), the secret store, credential resources for `-fn` services and one merged Configuration per workload — see [ADR 0010 integration](#adr-0010-integration-use-components) | `dws-controller/k8s`, CI | ❌ not started |
| **5** | Parity verification and cutover. **Prerequisites: 5.0**, the v1 `UseResolver` migration ([ADR 0010 integration](#adr-0010-integration-use-components)), so parity compares both runtimes on one source of `use` data, **and 5.1/5.2**, v1 data-flow conformance and jq builtin policy ([ADR 0012 integration](#adr-0012-integration-data-flow)), so both runtimes pass one corpus and reject the same expressions, **and 5.3** (5.3a–5.3d), v1 evaluates through `dws-jq` ([ADR 0014 integration](#adr-0014-integration-jq-convergence)), so parity compares one jq dialect. Cross-app integration tests (.NET Flow → child Flow, .NET Flow → Java Step, Java Step → function `POST /run`; success/retry/failure propagation); run v1 and v2 side by side behind a controller flag — `dws-call-http`/`dws-run-*`/`dws-call-grpc` keep serving both interfaces (activity worker for v1, plain HTTP for v2's `dws-step`) throughout this window; parity-tested against the full [OWS feature matrix](openworkflow-features.md#1-current-task-type-coverage). On cutover: retire `dws-orchestrator`, **then** remove the now-unused activity-worker registration from those three images as cleanup, update [deployed-workflow.md](../../openwiki/architecture/deployed-workflow.md) | `dws-orchestrator` (retired), `dws-call-http`/`dws-run-*`/`dws-call-grpc` (cleanup), openwiki | ❌ not started |

## Phase 2 breakdown

Phase 2 touches four modules in two languages (`dws-step`, plus the Go images `dws-call-http`,
`dws-run-*` and `dws-call-grpc`), has one open design question, and carries the v1-compatibility hazard
above — too much for one change. It is split into sub-phases, each **one OpenSpec change and one handoff
prompt**. They stay in this roadmap rather than a separate doc because their decisions and the Phase 3/4
dependencies live here.

```mermaid
flowchart LR
  A0["2.0 ADR 0012"] --> K["2.0b conformance corpus"]
  A["2a core"] --> H["2h data-flow handlers"]
  K --> H
  H --> B["2b set/switch"]
  A --> B
  A --> C["2c emit/raise"]
  A --> D["2d call/run proxy"]
  E["2e Go images"] --> G["2g exit gate"]
  B --> G
  C --> G
  D --> G
  H --> G
```

| Sub-phase | Deliverable | Depends on | Status |
|---|---|---|---|
| **2.0** | ADR (docs only): where `wait`/`listen` run — **decided: [ADR 0006](../adr/0006-wait-and-listen-as-flow-controllers.md), 2026-10-01, Flow controller nodes, see Phase 3**; where the v1 data-flow input/output transforms (`DataFlowPipeline`) live in v2 — **drafted: [ADR 0012](../adr/0012-data-flow-in-v2-node-handlers.md), Accepted 2026-11-02 (drafted 2026-10-14)** (handler chain per node; Step runs the whole pipeline in one activity; Flow nodes get a companion Step node; envelope carries `context`); the step error contract — what crosses the activity boundary so a Flow's `catch` can filter on `status` | — | 🟡 ADR 0012 accepted 2026-11-02; error contract still interim (2a copy of v1) |
| **2.0b** | **Shared data-flow conformance corpus.** One language-neutral set of cases (document, input, expected output/context or fault) that every implementation must pass: v1, the Step handlers (2h) and the Flow companion path (3k). Covers each pipeline stage, the context rules (sequential, `for`, `try`, `fork` snapshot, `catch` scope variable), schema faults naming the phase, the unsupported schema forms, and the jq builtin policy of ADR 0012 | ADR 0012 accepted | ✅ done 2026-10-20 (PR #161): `conformance/data-flow/` corpus + v1 runner, v1 divergences listed in `divergences/v1.yaml` against 5.1/5.2 |
| **2.0c** | **ADR 0014: `dws-jq` expression function** (docs only, no spike). `dws-flow` and `dws-schedule-event` have no jq engine, yet Flow controllers (`for` `in`/`while`, catch/retry `when`/`exceptWhen`, `listen` `until`/`correlate`/`data`) and 6b triggers evaluate expressions. **Decided 2026-11-24:** a new Go `dws-jq` function on gojq, one deployment per expression site per version, called from a Flow's own local activity (replay-safe) or by service invocation (`listen` bridge, `dws-schedule-event`). ADR 0012 Decision 3 unchanged. [ADR 0014](../adr/0014-dws-jq-expression-function.md) records the inventory, contract, startup builtin check, the gojq vs jackson-jq dialect table and the `conformance/expressions/` corpus | ADR 0012 accepted | ✅ done 2026-11-24: ADR 0014 Accepted |
| **2.0d** | **jq convergence design** (docs only, amends [ADR 0014](../adr/0014-dws-jq-expression-function.md) Decision 9). Every jq host moves to `dws-jq`. **Decided 2026-11-24:** O-1 one function per expression, `min-scale: 1` on busy sites; O-3 one `dws-jq` call per expression in the Step (no batching); O-4 `dws-jq` evaluates function-image `with` values, images never evaluate; O-5 `dws-jq` reads only the secrets its expression names from the version's secret store (scoped per app), never in requests or history, and redacts them in faults and logs; O-6 v1 migrates, and 2i, 5.2 and EX-1 stay as stop-gaps; O-2 the compiler rewrites each template field into one jq expression (parts wrapped as `([ expr ] \| .[0])`, constants written as JSON, no function for a constant-only field). **Refined by [ADR 0015](../adr/0015-expression-sites-follow-todays-evaluators.md) (2m.1, 2026-11-27):** records six corrections to ADR 0014 — per-field detection rules (v1 `set` is top-level strings only, bare strings in data-flow/conditions, SDK regex for `raise`, image rules for openapi/a2a); enclosing scope variables inherited into nested loops and `catch.do` (and v1 binds no `$context` in `for.in`/`for.while`); Decision 9 host table overstated what `dws-orchestrator` evaluates (`emit`, `listen` and `with` are not evaluated by v1); Decision 7 owner path vs caller (`<task>.catch` is called by the `<task>` controller); site-to-site app-ID collisions; and task-level `if` is silently ignored by v1. **Open:** which sites need `min-scale: 1`. EX-3 (2j) shows this is no longer only about busy sites: Dapr service invocation cannot wake a scaled-to-zero site, so every site called through Dapr needs `min-scale: 1`, a wake-up step or a caller retry; which expressions may use `$secrets`. Dynamic `$secrets[...]` is answered by 2j: rejected at startup | 2.0c ✅; 2j ✅ (EX-3 measured) | 🟡 O-1 to O-6 decided 2026-11-24; ADR 0015 corrections recorded 2026-11-30; two follow-ups open, now unblocked |
| **2a** | Step core: dispatch by task kind off the pinned definition, the activity's input/output data envelope, the error shape (502 reserved for transport failure, same contract as v1's `StepInvocationException`), and the jq evaluator port from `dws-orchestrator` | — | ✅ done, 2026-10-02 (`workflow-runtime-v2-phase2a-step-core`, archived, 7/7 tasks, `./mvnw verify` green) |
| **2b** | `set` + `switch` — ports of `EvaluateSetActivity` / `EvaluateSwitchActivity`. `switch` returns its next-task as the `directive` of the ADR 0012 envelope (closes the 3a `switch` seam) | 2a; 2h | ❌ not started |
| **2c** | `emit` + `raise` — ports of `EmitEventActivity` / `RaiseErrorActivity` | 2a | ❌ not started |
| **2d** | `call`/`run` proxy — one activity for all six kinds: Dapr `invokeMethod` `POST /run` to the node's `functionAppId`, carrying `X-Dws-Workflow-Instance-Id` / `X-Dws-Iteration-Index` as `CallServiceActivity` does today. Testable against `dws-call-openapi`/`-asyncapi`/`-a2a`, which are already plain HTTP | 2a | ❌ not started |
| **2e** | Go images, dual surface — add a plain-HTTP `POST /run` to `dws-call-http`, `dws-run-*` and `dws-call-grpc` while **keeping** their `Run` activity-worker registration (v1 depends on it until Phase 5). One change per image | — | ❌ not started |
| **2f** | ~~`wait` + `listen`~~ — **moved to Phase 3 (3e, 3f, 3g)** by [ADR 0006](../adr/0006-wait-and-listen-as-flow-controllers.md): they run as `dws-flow` controller nodes, not Steps | — | ↪ moved |
| **2g** | Exit gate: sidecar integration test per task kind, plus path-filtered CI for `dws-flow`/`dws-step` (the follow-up deferred from Phase 0) | 2b, 2c, 2d, 2e, 2h, 2i | 🟡 CI slice done (`dws-step.yml`, `dws-flow.yml`); sidecar integration tests not started |
| **2h** | **Step data-flow handlers and envelope.** The `dws-step` handler chain of ADR 0012: input (`from`, schema), body, output (`as`, schema), export (`as`, schema) in one activity; the envelope gains `context` in and returns `{data, context, directive?}` out; faults keep v1's shape and name the phase (the jq builtin policy is 2i). A task with no data-flow sections skips the chain. Lettered after 2g to avoid renumbering the exit gate | 2a; 2.0b | ❌ not started |
| **2i** | **jq builtin policy in `dws-step`.** The Step evaluator blocks the builtins that reach outside the document, per [ADR 0012](../adr/0012-data-flow-in-v2-node-handlers.md) Decision 9: `env`/`$ENV`, `input`/`inputs`/`input_filename`, `import`/`include`, `halt`/`halt_error`, `debug`/`stderr`. The clock and local-time functions stay allowed. A blocked builtin fails the expression with a fault naming the builtin. Applies to every expression in `set`, `switch` and the data-flow handlers. Lettered after 2h to avoid renumbering | 2a; 2.0b | ❌ not started |
| **2j** | **`dws-jq` expression function** ([ADR 0014](../adr/0014-dws-jq-expression-function.md)). New Go component on gojq: one instance per expression, expression and variable names fixed at deploy and checked at startup (a malformed expression or a Decision 9 builtin fails readiness, naming it); `POST /run` returns the first result and v1 truthiness, or a `422` expression fault; per-evaluation time limit. Delivers the language-neutral `conformance/expressions/` corpus with a `dws-jq` runner and divergence list, plus CI, image and release wiring. Callers (3b, 3c, 3f, 3g, 6b) and controller emission (Phase 1 follow-up schema, Phase 4, 6b) are not in this row. Lettered after 2i to avoid renumbering | 2.0c (ADR 0014) ✅ | ✅ done 2026-11-26: merged in PR #219, released as `dws-jq` 0.1.0 (PR #221). gojq service, 55-case corpus (0 divergences), image, CI workflow, EX-3 measured. Dynamic `$secrets[...]` is rejected at startup. EX-3 finding for 2.0d: a scaled-to-zero site is not woken by Dapr service invocation (see ADR 0014 "2j notes"). Residuals: W1, a `%q` redaction gap in `strptime`/regex error messages (parked, one-line fix) |
| **2k** | **`dws-step` evaluates through `dws-jq`.** `set`, `switch`, `emit`, `raise`, the data-flow handlers of 2h (companion nodes included) and `call`/`run` arguments call `dws-jq` per the 2.0d design; jackson-jq is removed from `dws-step`; the shared corpora pass unchanged. Supersedes 2i's engine-side policy. **Split into 2k.1–2k.4**, see [ADR 0014 integration](#adr-0014-integration-jq-convergence) | 2j; 2.0d; 2m.1; 2h; 2d | ❌ not started |
| **2l** | **Function images stop evaluating jq.** `dws-call-openapi`, `dws-call-asyncapi` (node-jq) and `dws-call-a2a` (jq.py) receive `with` values already evaluated by their caller, as the Go images do (O-4); their jq dependencies are removed. Both callers must evaluate first, since the images serve v1 and v2 during the Phase 5 window. **Split per image into 2l.1–2l.3** | 2.0d; 2k.3 (v2 caller); 5.3c (v1 caller) | ❌ not started |
| **2m** | **Controller: `dws-jq` expressions** (shared by v1, v2 and OWS 6b). **2m.1** find and rewrite: collect every expression with its owner and derived ID, rewrite template fields into one jq expression (ADR 0014 O-2, [ADR 0015](../adr/0015-expression-sites-follow-todays-evaluators.md)), scan `$secrets` names, no function for constant-only fields; compile time only, golden tests. **2m.2** deploy: one Knative Service per expression, owner-only access policy, secret scopes (O-5), `min-scale` rule (O-1), a version deploy that fails when a `dws-jq` never becomes ready. Built once, reused by the v1 path (5.3a, 6b) and v2 Phase 4 | 2j ✅ | 🟡 2m.1 ✅ done 2026-11-30: merged in PR #233, released in `dws-controller` 2.1.0 (PR #235) (`compile.jq`, 10 controller-pinned `templates/rewrite-*` corpus cases; not wired into `compile()` yet); **2m.2** implemented 2026-12-30 (`controller-jq-function-deploy`, [ADR 0016](../adr/0016-dws-jq-deployment-and-secret-access.md)), with the app-token check that stops direct calls (`jq-function-app-token`), not merged yet; 2k.1 ready |

**Progress, 2026-10-13.** 2a is done: `dws-step` routes by task kind, rejects `wait`/`listen` (ADR 0006) and unknown kinds at startup, carries v1's failure contract copied verbatim (the interim answer to 2.0 item 3), and evaluates jq as v1 does. All six kinds still fail "not implemented yet" until 2b to 2d. The CI slice of 2g is done: `dws-step.yml` and `dws-flow.yml` exist and `dws-flow` 0.2.0 was cut on 2026-10-05; the sidecar integration tests remain. 2e is still open: `dws-call-http` registers the `Run` activity only and has no `POST /run`. ADR numbers 0007 to 0011 are taken (the call-a2a ADR moved from 0004 to 0011 on 2026-10-13), ADR 0012 (data flow in v2 node handlers) is drafted and Proposed, so the next free number is 0013.

2.0, 2a and 2e have no prerequisites and can run in parallel; 2c and 2d fan out once 2a lands (their bodies are insulated from data flow by the handler chain). 2h and 2b wait for the 2.0b corpus. 2.0b and 2.0c start once ADR 0012 is accepted; 2j starts once ADR 0014 (2.0c) is accepted. The step error contract (2.0 item 3) still gates parts of Phase 3 — see its dependency table.

**Resolved: where `wait`/`listen` run (ADR 0006, 2026-10-01).** In v1, `wait` is `ctx.createTimer` and `listen` is
`ctx.waitForExternalEvent`, both called in the workflow body, not in an activity, and an activity cannot do either
durably. They therefore run as `dws-flow` controller nodes and are built in Phase 3 (3e–3g); `dws-step` keeps
`set`, `switch`, `emit`, `raise`, `call` and `run`.

## Phase 3 breakdown

Phase 3 holds six different kinds of logic in one runtime: sequencing, looping, error handling with retry,
parallel fan-out, durable timers, and event waiting with a pub/sub bridge. Two of them (retry, `listen`) are each
large on their own. It is split into sub-phases, each **one OpenSpec change and one handoff prompt**, the same
convention as Phase 2. Rules shared by every sub-phase: each node is a Sequencer or a Controller
([ADR 0004](../adr/0004-scope-nodes-carry-their-own-configuration.md)); a parent calls every child by the child's
type alone ([ADR 0003](../adr/0003-fork-as-a-flow-node.md)); every Step child is called through its `dws-step`
app ID ([ADR 0001](../adr/0001-workflow-runtime-v2-decisions.md)).

```mermaid
flowchart LR
  P1F["Phase 1 follow-up<br/>wait/listen classification + companion node emission"]
  K0["2.0b corpus"]
  X0["2.0c + 2j dws-jq"]
  SP["ADR 0006 spikes"]
  A["3a Flow core<br/>Sequencer"] --> B["3b for"]
  A --> C["3c try-catch + retry"]
  A --> D["3d fork"]
  A --> E["3e wait"]
  A --> F["3f listen workflow + registry"]
  A --> I["3i .NET UseResolver"]
  A --> K["3k Flow data-flow handlers"]
  K0 --> K
  K --> B
  K --> C
  K --> D
  X0 --> B
  X0 --> C
  X0 --> F
  X0 --> G
  I --> C
  I --> J["3j workflow-level timeout"]
  P1F --> E
  P1F --> F
  SP --> F
  F --> G["3g listen bridge"]
  B --> H["3h exit gate"]
  C --> H
  D --> H
  E --> H
  G --> H
  J --> H
  K --> H
```

| Sub-phase | Deliverable (expected behavior) | Depends on | Status |
|---|---|---|---|
| **3a** | **Flow core (Sequencer).** Load the node's pinned definition and register its one workflow type. A `main`/`do` node runs its task list in source order, with flow directives (`then`) and `switch` outcomes choosing the next task as v1 does. Each child is dispatched by its type alone: a Step child by `CallActivityAsync` to its `dws-step` app ID, a Flow child by `CallChildWorkflowAsync` with a deterministic instance ID (`<root>:<nodePath>:<iteration>`). Passes the same envelope the Step receives (workflow data, scope-local variables, root instance ID, iteration index). A task-level `timeout` races a timer against the call. A child failure fails the parent unless a catching scope handles it. Tested against stand-in children, so it does not wait for Phase 2 | — | ✅ done, 2026-10-02 (`workflow-runtime-v2-phase3a-flow-core`, archived, 9/9 tasks, 45 tests; gate is `dotnet test test/dws-flow.Tests.csproj`) |
| **3b** | **`for` controller.** Iterates its own `each`/`in`/`at`/`while` and calls its single `do` child once per item, passing the iteration index and loop variables. Output matches v1 | 3a; 3k (context); 2.0c, 2j (`in`/`while` through `dws-jq`, ADR 0014) | ❌ not started |
| **3c** | **`try-catch` controller.** Runs the `try` child; on failure applies its own `errors` filter (including `status`) against the failure wording defined by the Step error contract, applies `retry` (backoff, jitter, limits, ported from v1), and runs the `catch` child with the caught error as a scope-local variable. Exhausted or unmatched failures fail the node. Flow-side error classification lives here | 3a; 3i (named `retry`); 3k (context); 2a error contract; 2j (`when`/`exceptWhen` through `dws-jq`, ADR 0014) | ❌ not started |
| **3d** | **`fork` controller.** Fans out to its branch nodes in parallel. `forkMode: all` waits for every branch, `any` completes on the first; merged output matches v1. No new failure-semantics category ([ADR 0003](../adr/0003-fork-as-a-flow-node.md)) | 3a; 3k (each branch gets a context snapshot) | ❌ not started |
| **3e** | **`wait` controller.** Leaf controller (no tasks, no children). Creates a durable timer for the node's duration and returns the incoming data unchanged. The smallest controller, so it also proves the leaf-controller shape end to end | 3a; Phase 1 follow-up | ❌ not started |
| **3f** | **`listen` workflow and waiter registry.** Leaf controller. Registers the waiting instance (idempotent) *before* waiting, then waits on one external event per filter in `to`: `one`/`any` race them, `all` joins them, `until` loops. Merges the event payload into the data as v1 does, deregisters on completion, timeout or error, and every registry entry carries a TTL. Tested by raising events directly, without pub/sub | 3a; Phase 1 follow-up; ADR 0006 spikes; 2j (`until` and `correlate.expect` expressions, ADR 0014) | ❌ not started |
| **3g** | **`listen` bridge.** The `listen` app receives broker events at `POST /events`, matches them exactly per waiter and per filter (CloudEvents attributes, regex, `data` expressions, `correlate`), skips duplicates by CloudEvent ID, and raises the matching filter event on every matching waiter. Unmatched events go to a no-op default route. Broadcast semantics, [ADR 0006](../adr/0006-wait-and-listen-as-flow-controllers.md) | 3f; 2.0c, 2j (`data` and `correlate.from` through `dws-jq`, ADR 0014) | ❌ not started |
| **3i** | **.NET `UseResolver`.** The resolver contract of [ADR 0010](../adr/0010-use-components-as-a-shared-store.md) for `dws-flow`. At startup it loads, from the version's `<ver>-use` configuration store, exactly the `errors`/`retries`/`timeouts` names the node's definition references, and resolves "inline value, else look up by name" in one place. A missing entry fails the boot. Same entry shapes and failure wording as the Java resolver (2c). First use: a named task `timeout`, which 3a does not resolve (today a name fails as "not a valid ISO-8601 duration"). Workflow code reads only the in-memory result, so replay stays deterministic. Tested against a fake store, so it does not wait for Phase 4 | 3a | ✅ done 2026-10-16 (PR #160, archived `2026-10-16-dws-flow-use-resolver`); store name from `DWS_FLOW_USE_STORE` |
| **3j** | **Workflow-level `timeout`.** The document's `timeout` is enforced once, by the `main` node: one deadline for the whole run, measured from instance start, inline or a name resolved through 3i. When it passes, the run fails with v1's wording (`workflow timed out after <ISO-8601>`), in-flight children are terminated, and no scope inside the run can catch it, including a top-level `try-catch`. Only `main` carries and enforces it. Needs the compiler to put the value on the `main` node and the single-node schema to allow it there | 3a; 3i | ❌ not started |
| **3k** | **Flow data-flow handlers.** The `dws-flow` side of ADR 0012. The Flow carries `context` beside `data` through the envelope and applies the v1 context rules: sequential tasks thread it, `for` threads it through iterations and out, the `try` body returns it, `fork` gives each branch a snapshot and discards branch exports. It honors a Step's `directive` (`then`-target, `end`, `exit`). For a structural task with data-flow sections it calls the companion Step node `<task>.dataflow` before and after the node itself, so the parent Sequencer stays unaware. Task `timeout` wraps the whole pipeline as the outermost handler. Tasks without data flow behave exactly as today. Lettered after 3j to avoid renumbering the exit gate. Tested against a Step stand-in until 2h lands | 3a; 2.0b | ❌ not started |
| **3h** | **Exit gate.** Sidecar integration tests per node kind: Flow → child Flow, Flow → Step stand-in, success, retry, failure and timeout propagation, a waiting `wait`/`listen` child surviving a restart, and terminating a root instance cascading to a waiting child, and a workflow-level deadline firing through a real `try-catch`. Runs on the path-filtered `dws-flow` CI (delivered by 2g, or here if Phase 3 lands first) | 3b, 3c, 3d, 3e, 3g, 3j, 3k | ❌ not started |

3a has no prerequisites beyond Phase 1 and can run in parallel with Phase 2. 3e and 3i fan out once 3a
lands; 3b, 3c and 3d also wait for 3k (context); 3b also for 2.0c, and 3b, 3c, 3f and 3g for 2j (`dws-jq`, ADR 0014); 3c and 3j wait for 3i. 3i, 3j and 3k are lettered after 3g to avoid renumbering the exit gate. 3f and 3g come last because they are the only sub-phases gated by open ADR 0006 spikes.

**Progress, 2026-10-13.** 3a is done. A Sequencer runs its task list, resolves `then`, calls a Step child as an activity and a Flow child as a child workflow (`<root>:<appId>:<iteration>`, `0` outside loops), enforces task `timeout` with v1's ISO-8601 wording, and fails `for`/`try-catch`/`fork` with "not implemented yet". Findings to carry forward:

1. **Gate.** Bare `dotnet test` in `dws-flow/` runs nothing. The gate is `dotnet test test/dws-flow.Tests.csproj`, documented in `dws-flow/CLAUDE.md`.
2. **Replay.** It is proven with a fake `WorkflowContext` plus a source determinism check, not a real Dapr replay. 3h must cover real replay.
3. **`switch` seam.** A v2 Step returns data only, while v1's `EvaluateSwitchActivity` also returns a next-task directive. 2b must define how a Step returns one. Until then the Flow supports static `then` only.
4. **Workflow-level `timeout`** is now 3j (see the ADR 0010 section).
5. **No `UseResolver` in `dws-flow`.** The ADR 0010 table said 3a introduces it. It did not (the 3a handoff never asked for it), so a named task `timeout` fails as an invalid duration. It is now 3i, ahead of 3c's named `retry` and 3j.

Updated 2026-11-02: 3i and 2.0b are done; 3j is unblocked; 3e and 3k wait for the Phase 1 follow-up (3k for its companion nodes). 3b and 3d wait for 3k (3b also for 2.0c); 3c waits for 3i and 3k. 3c's dependency on the Step error contract is met by 2a's copy of v1's contract.

**Dependencies outside Phase 3**

| Dependency | Affects | What it decides |
|---|---|---|
| [ADR 0012](../adr/0012-data-flow-in-v2-node-handlers.md) (Accepted 2026-11-02): data flow in v2 node handlers | 3a, 3k | Decided: the Flow does not run the pipeline itself; structural tasks get a companion Step node. Until 3k lands, 3a passes data through untouched |
| 2.0c ADR 0014 and 2j `dws-jq` | 3b, 3c, 3f, 3g | Decided (ADR 0014, Accepted 2026-11-24): every expression a Flow node evaluates itself goes to a per-expression `dws-jq` function, called from the node's own local activity (the `listen` bridge calls it directly). 2j builds it |
| 2a Step error contract | 3c | The failure wording the `errors` filter and retry classification match on |
| Phase 1 follow-up: classify `wait`/`listen` as Controller nodes (classifier, scope enum and fields in the single-node schema, `dws-step`'s known kinds, `dws-flow` loader), **and emit the companion Step node `<task>.dataflow`** for every Flow-kind task with data-flow sections (derived id, no node for tasks without them, golden tests in the compiler) | 3e, 3f, 3k | The node shape these controllers load, and the companion nodes the Flow calls. Not yet scheduled as its own change |
| ADR 0006 spikes: raise-event scoping, early-event buffering, rule matching, registry store and TTL, `listen` output shape and timeout default, the sequential-`listen` race | 3f, 3g | Registry design and bridge behavior |
| Phase 4 | 3g | Generating one scoped `Subscription` per `listen` node is controller work; schedule it with deploy synthesis |
| Phase 5 | 3g | v1's name-matching event endpoint is replaced by selector matching; how long both are supported |

## ADR 0010 integration (`use` components)

[ADR 0010](../adr/0010-use-components-as-a-shared-store.md) moves named `use` entries out of the
whole-document lookup v1 relies on: `errors`/`retries`/`timeouts` go into a shared, version-scoped
Dapr configuration store read by name through one `UseResolver`; `$secrets` comes from a
version-scoped Dapr secret store; `basic`/`bearer` are injected by a Wasm sidecar middleware (OWS
Phase 4.1). v2 hosts adopt the store first and **v1's `dws-orchestrator` migrates last** (5.0), so
both runtimes read one source of `use` data before cutover parity runs.

| Phase | ADR 0010 work it carries |
|---|---|
| **2b** | `$secrets` in `set`/`switch`: read from the version's Dapr secret store inside the activity (short TTL cache), only names declared in `use.secrets`; needs the merged Configuration's secret allowlist (OWS 4.1b) |
| **2c** | Introduces the **Java `UseResolver`** (load the entries the node references at boot, inline-or-name in one place; a missing entry fails the boot; store name from `DWS_STEP_USE_STORE`, or `DWS_ORCHESTRATOR_USE_STORE` on the orchestrator). First use: named `raise.error` from `use.errors` |
| **3a** | Delivered the literal task `timeout` only. ⚠️ Corrected 2026-10-13: this row said 3a introduces the .NET `UseResolver`. It did not, so named timeouts are unresolved until 3i |
| **3i** | Introduces the **.NET `UseResolver`** (load referenced names at boot, inline-or-name in one place, missing entry fails the boot; store name from `DWS_FLOW_USE_STORE`). First use: named task `timeout` from `use.timeouts` |
| **3j** | Workflow-level `timeout` on the `main` node, inline or a `use.timeouts` name through the 3i resolver. The compiler carries the reference as written, never an expanded copy |
| **3c** | Named `retry` from `use.retries` via the 3i resolver; the `try-catch` node keeps carrying the reference, not a copy ([ADR 0004](../adr/0004-scope-nodes-carry-their-own-configuration.md)) |
| **4** | Emits per version: the `<ver>-use` ConfigMap + `configuration.kubernetes` Component (scoped to every node app ID, keys `<kind>.<name>`, charset-checked) and stamps its name on every host Deployment: `DWS_FLOW_USE_STORE` on `dws-flow`, `DWS_STEP_USE_STORE` on `dws-step` (ADR 0010 Decision 3; without it a node that references a name fails its boot); the `<ver>-secrets` `secretstores.kubernetes` Component (scoped to host app IDs only); OWS 4.1d credential resources for `-fn` function services; and **one merged Configuration per workload** (OWS 4.1b) — the observability obligation's `dapr.io/config` must go into it, not claim the slot separately. Sidecar service accounts need ConfigMap `get`/`list`/`watch` |
| **5.0** | **v1 migration.** `dws-orchestrator` adopts the Java `UseResolver` (2c): `errors`/`retries`/`timeouts` and `$secrets` come from the `<ver>-use` and `<ver>-secrets` stores instead of the whole-document lookups (`resolveError`, `resolvePolicy`, `namedTimeout`) and the `SECRET_<name>` env projection. The controller's v1 path emits the stores for v1 stacks (scope = the orchestrator), stamps `DWS_ORCHESTRATOR_USE_STORE` on the orchestrator Deployment, and grants the orchestrator's service account the same RBAC. Behavior is unchanged except a missing entry fails the boot. Depends on 2c and on Phase 4's store emission being reusable by the v1 path. Not started |
| **5** | Parity tests cover named `errors`/`retries`/`timeouts` and `$secrets` on both runtimes, after 5.0 |

## ADR 0012 integration (data flow)

[ADR 0012](../adr/0012-data-flow-in-v2-node-handlers.md) (Accepted 2026-11-02, drafted 2026-10-14) moves the v1 `DataFlowPipeline` into v2 as a handler chain around each node body, so no task body knows about it.

| Row | Delivers |
|---|---|
| **2.0b** | The shared conformance corpus every runtime must pass |
| **2.0c** | ADR 0014: Flow and trigger expressions go to a per-expression `dws-jq` function (closes ADR 0012 "Open"; blocks 2j) |
| **2j** | Builds `dws-jq` and the `conformance/expressions/` corpus (blocks 3b, 3c, 3f, 3g and OWS 6b) |
| **2h** | Step handlers, `context` in the envelope, `directive` out |
| **3k** | Flow context threading, `directive`, companion calls, timeout as outermost handler |
| **Phase 1 follow-up** | Compiler emits the companion Step node `<task>.dataflow` |
| **2i** | jq builtin policy in `dws-step` (ADR 0012 Decision 9, confirmed 2026-10-14). Interim once 2k lands: `dws-jq` enforces the policy (ADR 0014 Decision 4); 2.0d O-6 decides whether 2i still runs |
| **5.1** | v1 passes the same corpus: schema dialect (JSON Schema 2020-12, inline only). v1 needs a fix only where the corpus disagrees with it. A Phase 5 prerequisite alongside 5.0. ✅ Met by 2.0b (2026-10-20): v1 passes 53/54 corpus cases, schema dialect included; the one divergence (`builtins/clock-local-time`) belongs to 5.2 |
| **5.2** | jq builtin policy in v1 (`JqEvaluator`): same block list as 2i, so both runtimes reject the same expressions. A Phase 5 prerequisite. Not started. Superseded by 5.3 if v1 migrates to `dws-jq` (2.0d O-6) |

Follow-ups, deliberately not in this phase:

| Id | Item | Status |
|---|---|---|
| **DF-1** | Secrets must not enter `$context`: decide how `$secrets` interact with the exported context | Deferred |
| **DF-2** | Payload size guard for data and context in the envelope (this phase assumes small payloads) | Not started |
| **DF-3** | Map data-flow faults to OWS standard error types (`validation`, `expression`) so a `catch` can filter on them | Not started |

## ADR 0014 integration (jq convergence)

[ADR 0014](../adr/0014-dws-jq-expression-function.md) (Accepted 2026-11-24) moves jq evaluation into per-expression `dws-jq` functions, and its Decision 9 plans every other jq host onto it. No new component embeds a jq engine.

| Host | Engine today | Row |
|---|---|---|
| `dws-flow` | none | born on `dws-jq`: 3b, 3c, 3f, 3g |
| `dws-schedule-event` | none (not built) | born on `dws-jq`: OWS 6b |
| `dws-step` | jackson-jq 1.2.0 | 2k |
| `dws-orchestrator` (v1) | jackson-jq 1.2.0 | 5.3 |
| `dws-call-openapi`, `dws-call-asyncapi` | node-jq | 2l |
| `dws-call-a2a` | jq.py (libjq) | 2l |

| Row | Delivers | Depends on |
|---|---|---|
| **2.0c** | ADR 0014 ✅ | ADR 0012 accepted |
| **2j** ✅ | `dws-jq` itself and the `conformance/expressions/` corpus (merged 2026-11-26, `dws-jq` 0.1.0) | 2.0c |
| **2.0d** | Convergence design (O-1 to O-6 decided; follow-ups: `min-scale` rule given EX-3's scale-to-zero finding, which expressions may use `$secrets`) | 2.0c ✅; EX-3 measurements from 2j ✅ |
| **2m.1** ✅ | Controller: find every expression, rewrite template fields into one expression, scan secret names (`controller-jq-expression-sites`, ADR 0015; not wired into `compile()` yet) | 2j ✅ |
| **2m.2** | Implemented 2026-12-30, not merged yet (`controller-jq-function-deploy`, [ADR 0016](../adr/0016-dws-jq-deployment-and-secret-access.md)). Controller: deploy one `dws-jq` per expression (access policy, secret scopes, `min-scale`, deploy fails on a bad expression). A `$secrets` name not declared in `use.secrets` is a compile error naming owner and site (2m.1 design, resolved question 4). Direct in-cluster calls are closed (`jq-function-app-token`, 2026-12-30, not merged yet): `dws-jq` requires Dapr's app API token, and a `$secrets` site without one is not deployed, so `$secrets` needs `auth.enabled=true`. **Open before any `$secrets` site is planned:** release `dws-jq` with that check and raise the chart's pin (0.1.0 ignores the token). The v1 compiler fills `DeploymentPlan.expressionFunctions` only with `dws.jq.v1-enabled`, off by default, and refuses `$secrets` sites until then. | 2m.1 |
| **2k.1** | `dws-step`: `dws-jq` client, `set`/`switch`/`emit`/`raise`. Acceptance item: Step sites declare `$context` once `dws-step` sends it, and the 2m.1 goldens are updated (2m.1 design, resolved question 3) | 2j, 2m.1 |
| **2k.2** | `dws-step`: data-flow handlers (companion nodes included) | 2k.1, 2h |
| **2k.3** | `dws-step`: `call`/`run` arguments sent to images as values | 2k.1, 2d |
| **2k.4** | `dws-step`: jackson-jq removed, 2i retired | 2k.1–2k.3 |
| **5.3a** | v1 compiler deploys `dws-jq` through 2m. The code path exists since 2m.2 behind `dws.jq.v1-enabled`; 5.3a turns it on by default and lifts the `$secrets` refusal. Turning the finder's errors on for v1 is a deliberate tightening: the handoff lists the definitions v1 accepts today that stop compiling (2m.1 design, resolved question 2) | 2m.2 |
| **5.3b** | v1 control-flow tasks (`set`, `switch`, `for`, `while`, catch, `raise`) | 5.3a |
| **5.3c** | v1 data flow and call arguments | 5.3b |
| **5.3d** | v1: jackson-jq removed, 5.2 retired | 5.3b, 5.3c |
| **2l.1–2l.3** | `dws-call-openapi`, `dws-call-asyncapi`, `dws-call-a2a` drop their jq engines | 2k.3, 5.3c |
| **Phase 4** | Uses 2m.2 for Flow nodes (3b, 3c, 3f, 3g) and Step sites (2k) | 2m.2 |
| **OWS 6b** | Uses 2m.2 on the v1 path, so it does not wait for Phase 4 | 2j, 2m.2 |

```mermaid
flowchart LR
  J["2j dws-jq"] --> M1["2m.1 find + rewrite"] --> M2["2m.2 deploy"]
  M2 --> V1a["5.3a"] --> V1b["5.3b"] --> V1c["5.3c"] --> V1d["5.3d"]
  M2 --> P4["Phase 4 (Flow)"]
  M2 --> E6["OWS 6b"]
  M1 --> K1["2k.1"] --> K2["2k.2"] --> K4["2k.4"]
  K1 --> K3["2k.3"] --> K4
  K3 --> L["2l.1 / 2l.2 / 2l.3"]
  V1c --> L
```

## Non-goals (inherited from the spec, plus our own)

Same as [workflow-runtime-architecture.md § Non-goals](workflow-runtime-architecture.md#non-goals-of-the-target-state):
no DSL semantic changes, no merging structural topology with execution/data-flow/deployment views.
Refined for this roadmap: **no reimplementing what the functions *do*** — `runner.Run` and
equivalent step-execution logic is untouched — only their transport surface (activity-worker →
plain HTTP) changes, and only for `dws-call-http`/`dws-run-*`/`dws-call-grpc`. Also added: **no
`dws-console` changes** — its DSL-based workflow display stays exactly as-is (see
[Scope note](#scope-note-dws-console-is-unaffected)).

## Acceptance

Done when [workflow-runtime-architecture.md § Target-state acceptance criteria](workflow-runtime-architecture.md#target-state-acceptance-criteria)
items 1–6 and 9–10 hold against a live cluster. Items 7 and 8 aren't build targets for this
roadmap: the spec's visualizer language is reference material illustrating how target Flow/Step
components should be designed and wired together, not a UI this roadmap has to ship (see
[Scope note](#scope-note-dws-console-is-unaffected)). Item 8's "separate view modes" aspect is
likewise not a target change of this proposal — it can stay as-is or be improved later,
independently of this build order. No conflict with the spec to reconcile here.
