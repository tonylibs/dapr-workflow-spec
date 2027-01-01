# AGENTS.md

This file provides guidance to AI coding agents when working with code in this repository.

## Project state

The DWS controller. Accepts Open Workflow Specification DSL 1.0 definitions, compiles them, and deploys
one stack per definition: an immutable definition ConfigMap + Dapr configuration Component, one
Knative Service per I/O task (from prebuilt images), and a dedicated orchestrator Deployment.
Package root is `io.dws.controller`. The sibling projects in the parent directory
(`dws-orchestrator`, `dws-call-http`, `dws-call-openapi`) build the prebuilt images this
controller deploys; they are separate Maven projects, not modules of this one.

There is **no persistence layer**. Every GET answers from live cluster state selected by the
`dws.io/*` labels — the cluster is the source of truth.

## Commands

**Where to run these:** in this package's OpenSandbox profile, not on the host. See
[Agent code execution](../AGENTS.md#agent-code-execution).
For the native container build there, use `-Dquarkus.native.remote-container-build=true` instead of
`container-build=true`, which mounts a path that Docker Desktop cannot see.
Tests here read files outside this package (`dws-orchestrator/`,
`dws-schedule-time/`, `conformance/`, `charts/`), so upload the repository root as
the workspace and run from `/workspace/dws-controller`.

Windows: use `mvnw.cmd`; POSIX shells (Git Bash): use `./mvnw`.

```shell
# Dev mode (live coding, Dev UI at http://localhost:8080/q/dev/)
./mvnw quarkus:dev

# Run unit tests only
./mvnw test

# Run a single test class
./mvnw test -Dtest=WorkflowCompilerTest

# Run a single test method
./mvnw test -Dtest=WorkflowCompilerTest#versionIsStable

# Package (produces target/quarkus-app/quarkus-run.jar)
./mvnw package

# Package + run integration tests (QuarkusIntegrationTest, packaged mode)
./mvnw verify

# Über-jar
./mvnw package -Dquarkus.package.jar.type=uber-jar

# Native executable (requires GraalVM)
./mvnw package -Dnative

# Native executable via container build (no local GraalVM needed)
./mvnw package -Dnative -Dquarkus.native.container-build=true
```

`skipITs` is `true` by default in `pom.xml` — integration tests (`*IT.java`, e.g. `GreetingResourceIT`) only run under `./mvnw verify`, and only actually execute against a native binary when the `native` Maven profile is active (`-Dnative`).

## Architecture

### Package layout (`io.dws.controller`)

| Package | Role |
|---------|------|
| `api` | JAX-RS resource (`/workflows`) + exception mappers |
| `compile` | **Pure** compile pass — no Kubernetes calls. Holds the strategy family (`WorkflowCompiler` + both concretes, selected by `CompilerProducer`) and what both share: `SpecParser` (parse), `SpecDigest` (content-addressed version), `Names` (naming rules), `AppIds` (shared DNS-1123 app-ID derivation), `CompilationException`. |
| `compile.jq` | Pure compile-time expression-site finder (`ExpressionSiteFinder`, `ExpressionSite`, `ClaimedAppIds`, plus package-private walker, per-field detection rules, template rewriter, jq lexer, `$secrets` scanner and variable collector). Shared by v1, v2 and OWS 6b; `ExpressionFunctions.plan` turns its sites into `ExpressionFunction`s. `V1ExpressionFunctions` calls both from v1's `compile()` when `dws.jq.v1-enabled` is on (off by default); v2 and OWS 6b do not yet. |
| `compile.v1` | v1-only machinery: `OpenApiDocumentFetcher` and its HTTP implementation. |
| `compile.v2` | v2-only machinery: `NodeClassifier` (recursive descent), `RawTaskList`/`RawTaskItem` (the raw-JSON half of the lockstep walk), `NodeNaming`, `SingleNodeDefinition`, `FlowScope`, `ChildIndex`, `AppIdRegistry`. Only `NodeClassifier`, `SingleNodeDefinition` and `AppIdRegistry` are public — the rest are sealed inside the package. |
| `k8s` | Apply pass. `ExpressionFunctionSynthesizer`/`ExpressionFunctionDeployer` render, apply and wait for a plan's `dws-jq` functions (ADR 0016). `StackSynthesizer` renders the plan (cdk8s for Knative/Dapr, fabric8 models for ConfigMap/Deployment); `StackApplier` mutates + rolls out + GCs; `StackReader` answers all GETs from the cluster. |
| `model` | Records: `DeploymentPlan`, `StepService`, `OrchestratorSpec`, status projections. |
| `config` | `DwsConfig` `@ConfigMapping` over `dws.*` in `application.yaml`. |
| `logging` | `DWS_LOG_FORMAT=json` support: `JsonLogFormatter` + `LogScrubber` implement `docs/log-format.md`; `StructuredLogging.install` (called from `ControllerMain` before `Quarkus.run`) disables Quarkus' console handler and puts the JSON handler on the root logger, so boot records are JSON too. Unset/unknown = Quarkus' own output, untouched. Never pass a secret to a log call. |

### Key invariants

- **Version = `<workflow>@v<sha256-8>`** of the *canonicalized* spec (parsed, key-sorted, re-serialized
  as JSON). Same content → same version → idempotent no-op. The ConfigMap stores the text *verbatim*;
  only the hash uses the canonical form.
- **Definition ConfigMaps are immutable**, so they are created only when absent. Everything else is
  applied with `createOr(NonDeletingOperation::update)` — a full replace. Knative Services first get
  the live `serving.knative.dev/creator`/`lastModifier` annotations copied on
  (`DynamicResources.apply`): Knative's webhook stamps them on create and denies an update
  that drops `creator` (issue #182). The CRUD mock server has no webhook, so only a live cluster
  catches a regression here.
- **Knative Service names are NOT version-suffixed** — the name is the Dapr `app-id` the orchestrator
  invokes, so it must be stable. A new version *updates* the same object and re-labels it to the new
  version; that is what makes label-scoped GC of the old version safe. Steps dropped in the new version
  keep the old label and get collected.
- **A step's Service belongs to one workflow** (ADR 0017): the name holds no workflow either, so a step
  whose Service is another workflow's, or not managed by the controller, is a `409` before the first
  write (`StackApplier.requireStepNamesFree`) and again at the write. `ServiceOwners` decides from the
  live labels. `<step>-wap` policies rely on this check; they have none of their own.
- **Task mapping**: `call http`/`call openapi`/`run` → a `StepService`; `emit`/`listen` → a topic binding
  only; `switch`/`set`/`wait`/`for`/`try`/`raise` deploy nothing *themselves*. A `try` task's nested
  `try`/`catch.do` lists **are** walked, so `call`/`run`/`emit`/`listen` inside them compile exactly
  as at top level; lists nested under `for`/`fork` are not walked.
- **Task names are unique across the whole definition**, at every depth — the app-id/Knative Service
  name derives from the task name alone, so a duplicate is a deployed-object collision. Rejected at
  compile time.
- **Time triggers** (scheduling Phase 6a): `TimeSchedule` validates `schedule` on the *raw* tree
  before the typed parse (the SDK `Schedule` has no `read` field), and a scheduled version gets one
  immutable, create-only ConfigMap `dws-trigger-W-vN` (`dws.io/trigger=time`, key `trigger.json`)
  for `dws-schedule-time`. Its shape, the label and the drain annotation are a cross-package
  contract pinned by `SchedulerContractTest` against `../dws-schedule-time/test/fixtures/`. The v2
  strategy rejects `schedule`.
- **Expression functions** (`DeploymentPlan.expressionFunctions`, the only source the apply pass
  reads; filled by v1 with `dws.jq.v1-enabled`, else empty): deployed and waited for *before* every other write of the version, the definition
  ConfigMap included, so a rejected version leaves nothing behind. They are labelled `dws.io/step-type:
  jq` and are not steps (`StackReader` skips them).
  - A failed `deploy` is **undone** (`RevertibleApply`): Dapr's `<app-id>-dapr` points at the newest
    revision's pods, not at Knative's routed one, so leaving a broken Service would break the active
    version. Only resources still labelled with the failing version are restored or deleted. A
    failure *after* `deploy` returns (steps, orchestrator) does not undo them.
  - A Service name is not version- or workflow-scoped: another owner, a step/function clash
    (`ServiceOwners`), or another version taking it over mid-wait, is a `409`. Write Knative Services
    only through `DynamicResources.applyService`, which ties the write to the state that was checked.
  - v1 refuses every `$secrets` site, token or not, until the chart pins a `dws-jq` release that checks
    the app token (ADR 0016). Its caller is always the orchestrator.
  - The access policy covers **Dapr invocation only**, and `cluster-local` only stops external
    exposure. What stops an in-cluster client calling the pod or Knative route directly is the app API
    token (`dws.jq.app-token-secret`): it is stamped on every function when set, and a `$secrets` site
    without it is a `422` before anything is applied. `dws-jq` 0.1.0 ignores the token. Never relax that
    check.
  - Env names are a contract with `dws-jq`, pinned by `ExpressionFunctionContractTest` against
    `../dws-jq/testdata/contract/`; values are `$`-escaped because the kubelet expands `$(VAR)`. The
    controller never reads or grants access to Secrets.
- **Rollout**: the controller only annotates the superseded orchestrator `dws.io/drain=true`. Draining is
  the orchestrator's concern; the controller collects that version once its Deployment reports
  `status.replicas == 0` (a null status means "not reported yet", never "drained").
- **Undeployed versions**: a deploy that fails before its orchestrator Deployment exists leaves labelled
  resources. `UndeployedVersionCollector` removes them in the reconcile pass, unless the workflow is being
  deployed (per-workflow lock; for other processes, the age of the last write) or a remaining Deployment
  names one of the version's Services in `dws.io/services`. A failed deploy may have relabelled a Service
  that an older version still invokes, so a `dws.io/version` label alone never proves that it is unused.
  A new kind of managed resource goes into `ManagedResources`, which all deletion uses. Knative copies the
  `dws.io/*` labels onto the Deployment of each step revision: a labelled Deployment is an orchestrator only
  without `serving.knative.dev/revision`. Select orchestrators with `ManagedResources.orchestrators`, never by
  `dws.io/*` labels alone. The CRUD mock server creates no such Deployment: seed one with
  `RevisionDeployments` in a test.

### Framework

- **Framework**: Quarkus 3.37.4, Java 25 (`maven.compiler.release=25`), packaging type `quarkus`.
- **Open Workflow Specification SDK**: `io.serverlessworkflow:serverlessworkflow-api` 7.26.0.Final. Note the model
  shape: `call http`/`call openapi` are *not* direct on `Task` — they hang off `Task.getCallTask()`
  (`CallTask` is a oneOf of `CallHTTP`/`CallOpenAPI`/`CallGRPC`/...).
- **cdk8s needs Node.js at runtime**: jsii executes its bundled JavaScript in a Node child process, so
  synthesis fails without `node` on PATH. `src/main/docker/Dockerfile.jvm` installs it for that reason —
  don't drop that layer.
  The same Dockerfile sets `JSII_RUNTIME_PACKAGE_CACHE=disabled`: jsii refuses a package cache in a
  group-writable directory, and the UBI image's home is 0770, so without it every `POST /workflows`
  returned 500 ("Cannot use the jsii package cache"). Keep it unless the cache root moves to a private
  directory (`JSII_RUNTIME_PACKAGE_CACHE_ROOT`).
- **Web layer**: `quarkus-rest` + `quarkus-rest-jackson` (JAX-RS style resources, e.g. `@Path`/`@GET` in `GreetingResource.java`; Jackson for JSON).
- **DI**: `quarkus-arc` (CDI-based dependency injection) — use constructor injection per this repo's Java coding conventions.
- **Kubernetes**: `quarkus-kubernetes-client` is on the classpath — expect this project to interact with a Kubernetes API (likely in service of Dapr workflow orchestration, per the repo name) rather than being a plain REST CRUD app.
- **Testing**: `quarkus-junit` (JUnit 5 + `@QuarkusTest`), AssertJ, `rest-assured` for HTTP-level assertions, and `quarkus-test-kubernetes-client` (`@WithKubernetesTestServer`, CRUD mock) for the apply pass. `WorkflowCompilerTest` is a plain JUnit test — the compiler is deliberately framework-free. Note rest-assured cannot encode `application/yaml` out of the box; `WorkflowResourceTest` registers an `EncoderConfig` for it.
- **Native profile**: activated via `-Dnative`, flips `quarkus.native.enabled=true`, disables the jar build, and enables `skipITs=false` so failsafe actually runs.
- **cdk8s**: `org.cdk8s:cdk8s` (Maven) is used to define/synthesize Kubernetes manifests from Java code, not just talk to the API via `quarkus-kubernetes-client`.
- **cdk8s imports are generated at build time, not committed.** The Maven build runs `cdk8s import` during the `generate-sources` phase (`exec-maven-plugin`, pinned to `cdk8s-cli@${cdk8s-cli.version}` in `pom.xml`) and emits the constructs into `target/generated-sources/cdk8s/`. `build-helper-maven-plugin` adds `target/generated-sources/cdk8s/src/main/java` as a compile source root, and `target/generated-sources/cdk8s/src/main/resources` is declared as a `<resource>` directory so the jsii metadata lands on the classpath. Because everything is under `target/`, none of it is in git; there is nothing to hand-edit or check in. Bumping a CRD bundle or the `cdk8s-cli.version` regenerates on the next build.
  - `cdk8s import` (jsii) ignores its `--output` flag for Java and always writes to the working directory's `src/main/{java,resources}/imports`, so the plugin runs it with `target/generated-sources/cdk8s` as the working directory. Passing both CRD bundles to a single `import` invocation drops one of them, so the two bundles are imported in **separate** executions.
  - Requires **Node.js/npx on PATH at build time** (in addition to the runtime requirement — jsii shells out to Node during synthesis). CI and any image that runs `./mvnw package` need Node; the runtime Dockerfiles already install it.
- **Knative Serving constructs**: generated under package `imports.dev.knative.*` from the CRD bundle pinned at `k8s/serving-crds.yaml` (Knative `knative-v1.22.1`). Covers `serving.knative.dev` (`Service`, `Route`, `Configuration`, `Revision`, `DomainMapping`) plus the internal `networking`/`autoscaling`/`caching` CRDs Knative Serving depends on.
- **Dapr constructs**: generated under package `imports.io.dapr.*` from the CRD bundle pinned at `k8s/dapr-crds.yaml` (Dapr `v1.18.2`, content verified identical to `v1.18.7`; concatenation of `charts/dapr/crds/*.yaml` from the dapr/dapr repo). Covers `dapr.io` — `Component`, `Configuration`, `HttpEndpoint`, `McpServer`, `Resiliency`, `Subscription` (plus `SubscriptionV2Alpha1` for the `v2alpha1` version), `WorkflowAccessPolicy`. Note `io.dapr.Configuration` and `dev.knative.serving.Configuration` are distinct generated classes in different packages — import the right one.

## Known issues

- `pom.xml` sets `maven.compiler.release=25`; the environment's default JDK may be older (e.g. GraalVM 21), which fails `./mvnw compile` with "release version 25 not supported". This is a pre-existing project/environment mismatch, not something recent changes caused — resolve by pointing `JAVA_HOME` at a JDK 25, or ask before lowering the pom's release version (it's a project-wide decision).

## Style guide

Root-level cross-cutting rules are in the repo root `AGENTS.md`. This section is dws-controller-specific
idioms only, inferred from the actual source (not generic Java advice).

### Null handling: prefer `Optional` chaining over explicit null checks

This is a repo-wide decision (all three Java packages) even though dws-controller's current code
leans more on explicit checks and `Optional` as a finder return type. New code here should prefer
chaining over adding another `if (x == null)`.

```java
// Before — explicit check (existing style, e.g. StackApplier.java:180-184)
String orchestratorAppId = plan.orchestrator() != null ? plan.orchestrator().appId() : null;
if (orchestratorAppId == null) {
    throw new IllegalStateException("orchestrator app-id missing");
}

// After — chain to the same outcome
String orchestratorAppId = Optional.ofNullable(plan.orchestrator())
        .map(OrchestratorSpec::appId)
        .orElseThrow(() -> new IllegalStateException("orchestrator app-id missing"));
```

`Optional<T>` as a return type for finder-style methods stays the existing, correct pattern — don't
change that part:

```java
// StackReader.java:54 — keep this shape
public Optional<WorkflowDetail> get(String workflow) { ... }
```

### Loops vs streams: for-loops for imperative/validation walks, streams for one-shot collect

Matches the existing split in `V1OrchestratorCompiler.java` and `StackApplier.java` — don't convert
one style into the other wholesale.

```java
// For-loop — used when the body does more than one thing per element
// (StackReader.java:63)
for (Deployment deployment : deployments) {
    if (deployment.getStatus() == null) {
        continue;
    }
    // ...multiple statements...
}

// Stream — used for a simple map-to-list, nothing else
// (StackApplier.java:119)
List<String> stepNames = plan.steps().stream().map(StepService::name).toList();
```

### DI: constructor injection only, never `@Inject` on a field

Verified zero field-injection usages in `src/main/java`. Quarkus ARC does implicit constructor
injection for a CDI bean with exactly one constructor — no annotation needed.

```java
// Wrong
@Inject
StackReader stackReader;

// Right (WorkflowResource.java:31-35 pattern)
public class WorkflowResource {
    private final StackReader stackReader;

    public WorkflowResource(StackReader stackReader) {
        this.stackReader = stackReader;
    }
}
```

### Exceptions: one custom `RuntimeException` per failure kind + one JAX-RS `ExceptionMapper` each

No global catch-all handler — each exception type gets its own `@Provider ExceptionMapper`, mapped
to a shared `ErrorResponse` record.

```java
// 1. The exception (WorkflowNotFoundException.java)
public class WorkflowNotFoundException extends RuntimeException {
    public WorkflowNotFoundException(String workflow) {
        super("workflow not found: " + workflow);
    }
}

// 2. Its mapper (WorkflowNotFoundExceptionMapper.java)
@Provider
public class WorkflowNotFoundExceptionMapper implements ExceptionMapper<WorkflowNotFoundException> {
    @Override
    public Response toResponse(WorkflowNotFoundException e) {
        return Response.status(404).entity(new ErrorResponse(e.getMessage())).build();
    }
}
```

### Static-utility classes use Lombok's `@UtilityClass`

The only Lombok annotation in use here — in particular, models are plain records, so don't reach
for `@Data`/`@Value`/`@Builder`. `@UtilityClass` makes the class final, makes every member static,
and generates the private throwing constructor — so don't hand-write one.

```java
// Wrong
final class NodeNaming {
    private NodeNaming() {}
    static String appId(String nodeId) { ... }
}

// Right (NodeNaming.java, Names.java, ChildIndex.java, Labels.java, ...)
@UtilityClass
class NodeNaming {
    static String appId(String nodeId) { ... }
}
```

`@UtilityClass` does not change the class's own access modifier — keep `public class` on the ones
other packages use (`Names`, `SpecDigest`, `Labels`, `ResourceContexts`).

### Validation lives in the type that reads the data, not in the caller

A check the caller can forget will eventually be forgotten. Fuse reading and validating so the
value cannot exist unvalidated (`RawTaskList.in` reads a raw task list *and* aligns it against the
typed one).

```java
// Wrong — two calls, and the second is optional in practice
JsonNode raw = rawArray(parent, "do");
requireAligned(typed, raw);

// Right (RawTaskList.java) — one call, no unaligned RawTaskList can be constructed
RawTaskList raw = RawTaskList.in(parent, "do", typed);
```

### Optional/absent arguments go in a value object, not trailing nulls

```java
// Wrong — every caller pads the tail
flow(context, nodeId, "do", tasks, children, null, null);

// Right (FlowScope.java) — one value object per shape; callers name only what they have
flow(context, nodeId, FlowScope.sequencer("do", tasks), children);
flow(context, nodeId, FlowScope.controller(recovery.withCatch(catchAppId)), children);
```

A controller's configuration is one `FlowScope.ScopeConfig` (sealed: `ForConfig`, `TryCatchConfig`,
`ForkConfig`, `WaitConfig`, `ListenConfig`), and `FlowScope`'s constructor rejects a sequencer
scope with configuration, configuration for another scope, or a controller with a task list.
`SingleNodeDefinition` renders it with an exhaustive `switch`, so a new controller scope is a
new record plus one `case` — the compiler flags a renderer that misses it.

### A rule that end-to-end tests can't reach belongs in its own type

Private statics behind a full parse (`ChildIndex.of`'s duplicate-key rule, `NodeNaming
.requireUndottedTaskName`) get no direct coverage. Extracting is what makes them testable — treat
the untestability as the signal to move it.

### Moved code keeps its `CompilationException` message verbatim

Those strings are operator-facing and asserted on by tests. Reword them in a separate change, never
as a side effect of moving them.

### Tests: AssertJ for object assertions, Hamcrest only inside REST-Assured chains

```java
// Plain object assertion — AssertJ (WorkflowCompilerTest.java style)
assertThat(plan.steps()).hasSize(2);

// REST-Assured HTTP assertion chain — Hamcrest, because .body() expects a Matcher
// (WorkflowResourceTest.java:5-8)
given().when().get("/workflows/foo").then().body("steps", hasSize(2));
```

`@QuarkusTest` + `@WithKubernetesTestServer` for the apply/read pass; plain JUnit 5 (no Quarkus
annotations) for `WorkflowCompilerTest` — the compiler is deliberately framework-free, keep it that
way when adding compiler tests.

### Formatting

Spotless + `googleJavaFormat` 1.32.0 auto-applies on every `./mvnw compile`/`test`/`package` (bound
to `process-sources`) — you don't run a separate formatter command, just build. `./mvnw spotless:check`
checks without mutating files.
