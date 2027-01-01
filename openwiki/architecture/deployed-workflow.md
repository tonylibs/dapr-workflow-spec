---
type: Runtime Architecture
title: Deployed workflow lifecycle
description: How DWS compiles a workflow definition into Kubernetes resources and runs it through a pinned, generic Dapr Workflow interpreter.
tags: [dws, controller, orchestrator, dapr, kubernetes]
---

# Deployed workflow lifecycle

The controller owns deployment while the orchestrator owns runtime interpretation. A `POST /workflows` accepts DSL 1.0 YAML or JSON, compiles it without Kubernetes mutation, then applies the resulting stack unless `dryRun=true`. First deployment returns `201`; reposting identical definition content resolves to the same version and returns `200`. Source: `dws-controller/src/main/java/io/dws/controller/api/WorkflowResource.java` and `compile/WorkflowCompiler.java`.

```mermaid
sequenceDiagram
  participant Client
  participant Controller
  participant Cluster
  participant Orchestrator
  participant Step as Step service
  Client->>Controller: POST workflow definition
  Controller->>Controller: validate and compile deployment plan
  Controller->>Cluster: create immutable definition and apply runtime resources
  Controller->>Cluster: deploy pinned orchestrator
  Controller->>Cluster: publish controller lifecycle events
  Orchestrator->>Cluster: load definition at startup
  Client->>Orchestrator: start workflow instance
  Orchestrator->>Step: invoke task through Dapr activity or service invocation
  Orchestrator->>Cluster: publish instance and task events
```

This sequence shows the ownership boundary: controller apply, runtime interpretation, and advisory telemetry. The event data and delivery boundaries are documented in [lifecycle events](../integrations/lifecycle-events.md).

### Orchestrator tracing and replay boundary

When the Helm/control-plane settings described in [Helm chart packaging](helm-chart-roadmap.md#control-plane-observability) enable it, the controller stamps a newly deployed pinned orchestrator for Java-agent injection and creates its workload-specific Dapr `Configuration` with a tracing block. A pod has only one `dapr.io/config` slot, so the controller composes each workload's sidecar settings into that single resource rather than attaching a separate tracing Configuration; the same mechanism supplies OAuth HTTP-pipeline handlers to participating step services. Deployment supplies `OTEL_SERVICE_NAME` as the workflow app ID plus workflow name/version resource attributes; the generic image remains unchanged. The Dapr engine owns workflow-level `create_orchestration`, `orchestration`, timer, and activity spans, and agent-created activity spans sit beneath them. New instrumentation belongs in activities or step services, not in workflow functions that replay.

Live Phase 2a evidence (`docs/adr/0009-trace-context-across-workflow-replay.md`) showed one replacement pod joining the same workflow trace after a restart without repeating activities when a local guard was applied. It also showed that incoming trace context on a start request does not become the workflow trace, and that step calls remain untraced because their step pods are outside this instrumentation slice. The guard is not committed: `InterpreterWorkflow` currently catches Dapr's blocked-workflow runtime exception in lifecycle-publishing paths, which can schedule extra activities during replay and produce spurious failed events or a stalled instance. That is a determinism defect, not a tracing feature; changes to those catches or lifecycle scheduling must verify replay behavior alongside [lifecycle events](../integrations/lifecycle-events.md).

## Compile and apply model

A compiled plan contains the workflow definition, step services, an orchestrator specification, and topic bindings. The controller materializes:

1. an immutable, versioned definition ConfigMap;
2. a workflow-scoped Dapr Configuration component;
3. scale-to-zero Knative Services for deployable I/O tasks; and
4. an orchestrator Deployment configured with the immutable definition key.

Every generated Knative step template sets `dapr.io/metrics-port: "9095"`. This moves the injected Dapr sidecar's metrics listener away from the queue-proxy's reserved port `9090` in the shared pod network namespace, preventing a bind collision that would keep the revision from becoming Ready. The controller applies this to every step kind; the non-Knative orchestrator Deployment retains Dapr's default metrics port. See `dws-controller/src/main/java/io/dws/controller/k8s/StackSynthesizer.java` and `StackSynthesizerTest.java`.

`StackApplier` creates the ConfigMap only if it is absent, then reconciles the remaining resources on every submission, before draining superseded orchestrator versions and collecting them only after their Deployment explicitly reports zero replicas (`dws-controller/src/main/java/io/dws/controller/k8s/StackApplier.java`). The controller deliberately selects only the per-version orchestrator Deployment for rollout, collection, and workflow GET status: a Knative step revision Deployment inherits the same `dws.io/*` labels but has `serving.knative.dev/revision`, so it is excluded. An idle scale-to-zero step must not cause its version to drain or be collected; the runtime Deployment alone reports that lifecycle. When a retained Knative step Service is re-applied, the controller carries forward its Knative-stamped `serving.knative.dev/creator` and `serving.knative.dev/lastModifier` annotations before the full update; Knative rejects an update that drops `creator` (or changes `lastModifier` without a spec change). This lets an identical re-submission reconcile an existing version without breaking its step Services. The cluster, selected through `dws.io/*` labels, is the source of truth; there is no controller database.

Version identity is `<workflow>@v<sha256-8>` of the canonicalized definition. This makes repeat submission idempotent while preserving the submitted definition text in immutable storage. Knative Service names remain stable—not version-suffixed—because the orchestrator routes by their Dapr app ID; services no longer present in a new version retain their old labels and can be garbage-collected. Task names must now be unique across the entire definition, including `try` and `catch.do` scopes: duplicate `call` or `run` names would collide on that app ID and Knative Service. These rules are defined in `dws-controller/CLAUDE.md` and are surfaced by controller deployment events in [lifecycle events](../integrations/lifecycle-events.md#controller-events).

## Interpreter conventions

Each orchestrator pod runs as the controller-configured `dws-orchestrator` ServiceAccount and loads one definition once at startup from the Dapr Configuration API, using a required immutable `DEFINITION_KEY`; it does not subscribe to definition updates. The Dapr Configuration component reads the versioned definition ConfigMap with that pod identity, which is granted only namespace-wide `get`, `list`, and `watch` access to ConfigMaps because versions are created at runtime. The controller stamps the ServiceAccount name through `DWS_ORCHESTRATOR_SERVICE_ACCOUNT`; the standalone manifest and the Helm release install its ServiceAccount, Role, and RoleBinding. `InterpreterWorkflow` runs each task list as a scope with its own program counter, so flow targets resolve only within that scope. It supports `call`, `run`, `switch`, `set`, `wait`, `listen`, `emit`, `for`, `try`, `fork`, and `raise`, including nested task lists in `try`/`catch.do`, `for.do`, and fork branches. Every supported task dispatches through a durable mechanism: `call: http`, `call: grpc`, `run: shell`, and `run: script` schedule the remote Dapr Workflow activity named `Run` against the task's step-runner app ID; `call: openapi` and `call: asyncapi` use the local activity that invokes the task app by Dapr service invocation. `call: asyncapi` then publishes an AsyncAPI `send` operation through its scoped Dapr output binding. `switch`, `set`, and `for.in`/`for.while` evaluation use local replay-safe activities; `wait` and `listen` use workflow timer/event primitives; and `emit` invokes its pub/sub activity. See `dws-orchestrator/src/main/java/io/dws/orchestrator/workflow/InterpreterWorkflow.java`, `dws-controller/src/main/java/io/dws/controller/compile/WorkflowCompiler.java`, and [OWS DSL feature roadmap](roadmap.md).

Task names are the common deployment/runtime adapter:

- `call: http` task `checkInventory` schedules activity `Run` against Dapr app ID `check-inventory`, passing the current workflow JSON unchanged; an empty activity result preserves that document.
- `call: openapi` task `getCatalog` invokes Dapr app ID `get-catalog` at `POST /run`; that is the remaining service-invocation path because its Node step image is not a multi-app activity worker.
- `emit` task `orderPlaced` publishes current workflow data to topic `order-placed`.
- `listen` task `approval` waits for external event `approval`.

The schema-required `with.endpoint` on a call task is not used for routing. Changing task naming therefore affects both controller-created Knative service names and orchestrator invocation targets: remote activity dispatch and the retained OpenAPI HTTP path both derive the Dapr app ID from the kebab-cased task name. The controller recursively compiles deployable `call`/`run` tasks, and `emit`/`listen` bindings, in `try`/`catch.do`, `for.do`, and fork branches; nested tasks therefore receive the same resources as top-level tasks.

### Protected calls and secret projection

A definition may declare `use.secrets` as unique DNS-1123 Kubernetes Secret names. Each name maps to that Secret's `value` key; the controller records typed `secretKeyRef` environment values rather than reading or serializing plaintext. Kubernetes resolves missing Secret/key references when a workload starts. The controller projects only each step's required credentials and the orchestrator's declared secrets, then the orchestrator reads `SECRET_<NAME>` once at startup. It exposes those values to jq as `$secrets` in `set` and `switch` expressions (dot notation for identifier-like names and bracket notation for other valid names). This is a DWS extension and is deliberately hazardous: authors must not place its values in workflow data, emitted events, or logs. The related feature status and future protocol work are tracked in the [OWS DSL feature roadmap](roadmap.md).

HTTP and OpenAPI endpoints can use inline or named `basic`, `bearer`, or OAuth2 `client_credentials` policies; credential fields must reference declared secrets. The controller rejects literals, undeclared references, absent named policies, and unsupported OAuth grants before deployment. **Today**, Basic and Bearer runner configuration produces the outbound `Authorization` header. For OAuth, the controller groups calls that share an external host and canonical policy into version-scoped Dapr `HTTPEndpoint` and OAuth middleware `Component` resources, each restricted to the requesting step app IDs and paths. Every participating step then receives one workload-specific Dapr `Configuration`, selected through its `dapr.io/config` annotation, whose deterministically ordered HTTP pipeline contains that step's OAuth middleware handlers. This single-configuration boundary also composes tracing when a workload needs it, as described in [Orchestrator tracing and replay boundary](#orchestrator-tracing-and-replay-boundary). The runners invoke the endpoint through their local Dapr sidecar; they neither fetch nor cache OAuth tokens.

```mermaid
sequenceDiagram
  participant Controller
  participant Cluster
  participant Runner
  participant Sidecar as Dapr sidecar
  participant External as External service
  Controller->>Cluster: project secretKeyRef into workload
  Controller->>Cluster: create scoped OAuth endpoint resources
  Runner->>Sidecar: invoke configured external endpoint
  Sidecar->>External: send request with OAuth token
```

This sequence shows the OAuth path: Dapr owns token acquisition and external authorization, while the runner owns only request construction and sidecar invocation. **Today**, Basic and Bearer calls instead attach their generated header directly.

### Planned Basic and Bearer sidecar middleware

The `dws-mid-bearer` delivery image and `bearer.wasm` guest now exist, but no workflow deploys them: controller wiring is the unstarted 4.1d item in the [OWS DSL feature roadmap](roadmap.md). This is a future replacement for direct runner-side Bearer header creation, not a new workflow-author setting.

When the controller implements [ADR 0010 Decision 4a](../../docs/adr/0010-use-components-as-a-shared-store.md#decision-4a-basicbearer--a-wasm-middleware-injects-the-header-the-controller-composes-its-config), it will compose secret-backed `guestConfig` for each protected endpoint, add a `middleware.http.wasm` component and workload configuration, and deliver `/bearer.wasm` to the sidecar through a pinned `dws-mid-bearer` init-container image. The guest accepts only JSON `endpoint` and `token` strings. It replaces `Authorization` only for `/v1.0/invoke/<endpoint>/method` and its subpaths; it leaves other endpoints and non-invocation requests alone. Invalid, empty, or newline-containing credentials make the guest fail at load, so the Component must **not** set `ignoreErrors: true`—that Dapr option would skip the middleware and forward the request without the Bearer header.

```mermaid
sequenceDiagram
  participant Step as Step image
  participant Sidecar as Dapr sidecar
  participant Guest as bearer.wasm guest
  participant Target as Protected endpoint
  Step->>Sidecar: invoke configured endpoint
  Sidecar->>Guest: process invocation request
  Guest->>Guest: match endpoint path and replace Authorization
  Guest->>Target: continue protected request
```

This planned sequence shows the boundary after 4.1d: the step image invokes its sidecar, while the Wasm guest owns the Bearer credential and only applies it to its configured endpoint.

Source: `dws-controller/src/main/java/io/dws/controller/compile/WorkflowCompiler.java`, `dws-controller/src/main/java/io/dws/controller/k8s/StackSynthesizer.java`, `dws-orchestrator/src/main/java/io/dws/orchestrator/config/WorkflowRuntimeBootstrap.java`, `dws-call-http/internal/runner/runner.go`, `dws-call-openapi/src/request.ts`, and `dws-mid-bearer/README.md`. The live Dapr path-isolation probe passed on 2026-10-05: the intended external path received the issued bearer token and an unrelated path received no `Authorization` header. The probe used an existing Dapr 1.18.2 control plane, one patch above the chart's 1.18.1 default, so repeat the check against the deployed Dapr version when upgrading it; its evidence is in `openspec/changes/archive/2026-10-05-workflow-auth/verify.md`. The new bearer guest's Kubernetes probe passed against Dapr 1.18.1 on a local kind cluster on 2026-10-28; it is not evidence of controller integration.

### For iteration

A `for` task evaluates `for.in` once through a replay-safe activity and requires its result to be a JSON array; a non-array result fails the named task. It runs `for.do` sequentially for each array element, passing each body's output data to the next iteration. `for.each` and `for.at` bind the current element and zero-based index as scope-local jq variables (defaulting to `item` and `index`), so they are visible in that iteration's body and optional `while` expression but do not escape the loop. `while` is re-evaluated before each body and stops iteration when jq evaluates it as falsy. An empty array leaves input data unchanged; `exit` finishes only the current body iteration, while `end` ends the instance. Tasks inside `for.do` are resolved from the pinned definition and report lifecycle events normally; a failure can therefore be handled by an enclosing `try` as described below. `for` itself creates no additional controller resource. This implemented control-flow capability is tracked in the [OWS DSL feature roadmap](roadmap.md).

### Try, catch, and retry

A `try` task runs its `try` list as a nested scope. On an inner-task failure, a `catch` may filter the synthesized five-field error object (`type`, `status`, `instance`, `title`, `detail`) with static fields, `when`, and `exceptWhen`; the object is available to `catch.do` expressions under `catch.as` or the default `error` name. The binding is scope-local, rather than added to workflow data or `$context`.

A matching `catch` may reference a named `use.retries` policy or declare one inline. The interpreter uses a durable timer for retry delay and re-runs the whole `try` list from the try task's original transformed input. Constant, linear, and exponential backoff, jitter, attempt-count limits, total-duration limits, and `retry.limit.attempt.duration` are supported. The per-attempt duration races the attempt's child scope against a durable timer; a deadline failure is handled by the normal catch decision path, so it counts toward retry limits and can match a timeout filter. An unhandled error, or an error in `catch.do`, propagates normally; a handled recovery completes the enclosing `try` task and then applies that task's own data-flow/output and `then` behavior.

### Timeouts and error classification

A task-level `timeout` races the task's child workflow against a durable timer; a document-level `timeout` similarly races the top-level task scope. Each can be inline or refer to `use.timeouts`. A task or retry-attempt deadline becomes the standard error `https://serverlessworkflow.io/spec/1.0.0/errors/timeout`, with status `408`, and can be selected by `catch.errors.with.type`; an instance-wide workflow deadline is outside the top-level scope and cannot be caught by a top-level `try`. Other runtime failures are classified into the same standard URI catalogue where the runtime has sufficient information (`validation`, `communication`, or `timeout`), with `runtime` retained as a 500 catch-all. See `dws-orchestrator/src/main/java/io/dws/orchestrator/error/WorkflowErrors.java` and `ErrorKind.java`.

`exit` ends only the current task scope, while `end` terminates the whole instance even from a nested scope. Lifecycle events continue to report the `try` task and each inner task; a handled failure reports the `try` task as completed. This implementation is the completed `try`/`catch`/`retry` slice described in the [OWS DSL feature roadmap](roadmap.md).

## Change and verification guide

- Change resource shape or versioning in `dws-controller/src/main/java/io/dws/controller/compile/` or `k8s/`; run `cd dws-controller && ./mvnw test`, and use `./mvnw verify` for package/integration coverage. The cdk8s imports are generated during the build and require Node.js on `PATH`.
- Change task semantics in `dws-orchestrator/src/main/java/io/dws/orchestrator/workflow/`; run `cd dws-orchestrator && ./mvnw verify`.
- When changing apply or execution boundaries, update [lifecycle events](../integrations/lifecycle-events.md) if emitted types, payload fields, or best-effort semantics change; their contract is maintained in `docs/events.md`.
