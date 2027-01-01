---
type: Runtime Component
title: DWS jq expression service
description: Contract and operational limits for dws-jq, the Go service that evaluates one deployment-fixed jq expression with startup validation, scoped secret reads, and a documented gojq dialect.
tags: [dws, jq, expressions, runtime, go]
---

# DWS jq expression service

`dws-jq` evaluates **one jq expression fixed at deployment**. It is built and tested in this
repository, including its expression conformance corpus. The controller can now **optionally** deploy
one `dws-jq` Knative Service for each jq expression site in a v1 workflow. This is an experimental
controller feature, off by default; the v1 orchestrator still evaluates expressions itself and does
not invoke those Services, so switching it on does not change workflow results today.

The controller's framework-free expression-site finder walks a raw workflow definition, rewrites
each applicable field to one jq expression, derives an app ID, declares its visible variables, and
finds static `$secrets` names. It checks empty expressions, invalid or colliding app IDs, invalid
bindings, and non-static secret access together. This preserves the current evaluator's
field-specific behavior — not every string is jq. With `dws.jq.v1-enabled=true` (environment
`DWS_JQ_V1_ENABLED=true`), the v1 compiler adds the found sites to the deployment plan; dry runs
and `GET /workflows/{name}/plan` list them as `expressionFunctions`. On a `POST`, the controller
creates and waits for those Services **before** the rest of that workflow version, and rolls back
functions it applied if one cannot become ready. A function-start failure therefore fails the
workflow deploy. Re-post the workflow to apply a setting change; switching the option off does not
remove functions already owned by a deployed version.

A site that reads `$secrets` now needs the controller's `dws.jq.app-token-secret` setting
(`DWS_JQ_APP_TOKEN_SECRET`): the named Secret must have a `token` key. The controller gives that
value to `dws-jq` as `APP_API_TOKEN` and configures Dapr with the same Secret. daprd overwrites the
`dapr-api-token` header on calls into the app, so `POST /run` returns `401` to a direct pod or
Knative-route call that bypasses its sidecar. This closes the in-cluster bypass that the Dapr access
policy alone could not cover; a secret-reading site is rejected when the setting is absent. The
runtime-v2 design makes `dws-jq` the expression boundary for Flow controllers such as `for`,
`try`/`catch`, and `listen`; [the Flow host](flow-host.md) will call it through a local activity so
its result is recorded in Dapr Workflow history. Invocation by the v1 orchestrator remains future
work in the [OWS DSL feature roadmap](roadmap.md#phased-roadmap).

## Contract

A deployment sets `JQ_EXPRESSION` to either bare jq or one outer `${ ... }` wrapper. It compiles
that expression once at startup. `JQ_VARIABLES` may declare the variable names callers can provide;
`JQ_TIMEOUT` bounds each evaluation and defaults to five seconds.

Callers use `POST /run`:

```json
{
  "input": { "amount": 42 },
  "variables": { "limit": 100 }
}
```

`input` is jq `.`, and a declared variable becomes `$<name>`. Both fields are optional: omitted
input and declared variables are `null`. Expression text is deliberately **not** accepted in a
request.

| Response | Meaning |
|---|---|
| `200 {"result":…, "truthy":…}` | First jq output, or `null` when there is no output; only `null` and `false` are falsy. |
| `400 {"error":…}` | Bad JSON shape, an unknown field, an undeclared variable, or a body larger than 4 MiB. |
| `401 {"error":"unauthorized"}` | A configured application token was missing or wrong; the connection closes without reading the body. |
| `422 {"fault":{"type":"expression",…}}` | A jq evaluation error, `error(...)`, timeout, or unencodable result. |
| `503 {"error":"not ready"}` | Startup has not completed. |

`GET /healthz` returns the configured site and `200` only after configuration, expression checking,
and required secret reads succeed. A failed startup exits instead of accepting traffic with a bad
expression.

```mermaid
sequenceDiagram
  participant Caller as Owning runtime
  participant JQ as dws-jq
  Caller->>JQ: POST /run with input and declared variables
  JQ->>JQ: evaluate fixed expression
  alt evaluation succeeds
    JQ-->>Caller: 200 result and truthy
  else expression fails
    JQ-->>Caller: 422 expression fault
  end
```

This diagram shows a fixed, precompiled expression being evaluated; the request never carries expression text.

## Optional controller deployment

The finder is shared by the v1 compiler, v2 compiler, and planned `schedule.on` trigger path, so
later migrations can keep today's expression boundaries rather than silently changing workflow
results. With the v1 switch on, it names a site `<owner>.jq.<site>` and sanitizes that into a
Knative Service and Dapr app ID. A site collision with another site or a resource already claimed by
the workflow version is a compile-time error. The controller creates a Dapr Configuration that
allows the owning orchestrator app to invoke each function, and a cluster-local Knative Service with
`min-scale: 1`; keeping a pod avoids the known Dapr-invocation wake-up failure. Each function uses
the configured `dws-jq` image and the no-RBAC `dws-jq` ServiceAccount by default. The all-functions
readiness deadline is 90 seconds unless `DWS_JQ_READY_TIMEOUT` changes it.

Its field rules intentionally follow the evaluator that already owns each field: `for` and conditions
use whole expressions; data-flow and most structured fields use `${...}` template parts; `set` and
OpenAPI parameters inspect only top-level strings; A2A accepts its balanced wrapper; and `raise` uses
the SDK pattern. Constant-only fields create no site. The rules, variable scoping, and known v1 quirks
are defined in [`docs/adr/0015-expression-sites-follow-todays-evaluators.md`](../../docs/adr/0015-expression-sites-follow-todays-evaluators.md).

## Expression and secret safety

The service rejects at startup the builtins that could inspect its environment, stream input, load
modules, halt, or write diagnostics: `env`, `$ENV`, `input`, `inputs`, `input_filename`, `import`,
`include`, `halt`, `halt_error`, `debug`, and `stderr`. It also installs no environment, input, or
module loader.

An expression can reference `$secrets`, but only with a static name such as `$secrets.token` or
`$secrets["api-token"]`. At startup, the service reads only those names through the configured Dapr
secret store and keeps them in memory. Dynamic forms such as `$secrets[.key]`, iteration, and bare
`$secrets` are rejected because their secret scope cannot be derived safely. Secret-reading sites
also require `APP_API_TOKEN`; `/run` checks the sidecar-supplied `dapr-api-token` header **before**
readiness or request-body processing, while `/healthz` remains available to Kubernetes. Faults,
bad-request messages, and logs redact loaded secret values; an expression result is not redacted.

This service-level policy is separate from the existing v1 workflow secret projection described in
[Deployed workflow lifecycle](deployed-workflow.md#secrets-and-authorized-steps). When the controller
has `dws.jq.app-token-secret`, it creates the version-scoped Kubernetes secret-store Component,
scopes it to services with static secret names, and uses that Secret for both the Dapr sidecar and
the service container. This means the process accepts only calls that traversed its own sidecar;
changing the Secret requires replacing the pod because both containers read it at startup.

## Dialect and verification

`dws-jq` uses gojq v0.12.20. Its supported dialect is gojq minus the blocked builtins above. In
particular, object keys are sorted, `keys_unsorted` and `$__loc__` fail to compile, local-time
functions are available, integer arithmetic preserves precision, string indexing returns a
character, and regular expressions use RE2 (no look-around or backreferences).

The language-neutral [`conformance/expressions/`](../../conformance/expressions/README.md) corpus
pins the HTTP result/truthiness contract, builtin policy, dialect behavior, and v1-shaped loop,
catch, and template expressions. `dws-jq` runs all of it through the same compile/evaluate path as
its server; the current gojq divergence list is empty. The corpus will also expose differences while
v1 and `dws-step` remain on jackson-jq, as tracked by the [roadmap](roadmap.md#shared-data-flow-conformance).

## Watch out: functions stay at one replica

Local measurements recorded in ADR 0014 found that Dapr service invocation could not wake a
scaled-to-zero `dws-jq` Knative revision: the first call failed before a pod started. The controller
therefore deploys each optional expression function with `min-scale: 1`. This avoids that known
wake-up failure, but means every detected expression site keeps a pod while its workflow version is
deployed; leave the experimental switch off unless you are testing this deployment path.

## Under the hood

- Service code and its full environment/HTTP contract: [`dws-jq/README.md`](../../dws-jq/README.md).
- Controller-side site discovery and deferred integration boundary: `dws-controller/src/main/java/io/dws/controller/compile/jq/ExpressionSiteFinder.java` and [ADR 0015](../../docs/adr/0015-expression-sites-follow-todays-evaluators.md).
- Server routing and readiness: `dws-jq/main.go`, `dws-jq/internal/server/server.go`.
- Expression policy and static secret analysis: `dws-jq/internal/expr/` and `dws-jq/internal/secrets/`.
- Verify changes from `dws-jq/` with `make lint && make test`; the latter includes the conformance corpus.
- Design and rollout dependencies: [ADR 0014](../../docs/adr/0014-dws-jq-expression-function.md) and
  [the runtime roadmap](../../docs/roadmaps/workflow-runtime-architecture-roadmap.md).
