# dws-controller

The DWS controller: it accepts Open Workflow Specification DSL 1.0 definitions, compiles them with the
Open Workflow Specification SDK, and deploys one stack per definition — an immutable definition ConfigMap,
a Dapr configuration Component, one Knative Service per I/O task (from prebuilt images), and a
dedicated orchestrator Deployment.

## API

| Method | Path | Description |
|--------|------|-------------|
| `POST` | `/workflows` | Body is DSL 1.0 YAML or JSON. `201` on first deploy, `200` when that exact version is already deployed, `400` with an error list when invalid. `?dryRun=true` returns the computed plan without applying. |
| `GET` | `/workflows` | List: name, version, status. |
| `GET` | `/workflows/{name}` | Detail, including the current version and every version present. |
| `GET` | `/workflows/{name}/plan` | Recomputes the `DeploymentPlan` from the deployed definition. |
| `DELETE` | `/workflows/{name}` | Tears down the whole stack by label selector. |

Versions are content-addressed: `<workflow>@v<sha256-8>` of the normalized definition, so
re-posting identical content is a no-op. There is no database — every read comes from live
cluster state selected by the `dws.io/*` labels.

Configure the prebuilt images and target namespace in `src/main/resources/application.yaml`
(`dws.images.call-http`, `.call-openapi`, `.run`, `.orchestrator`, `dws.namespace`).

### One workflow owns a step name

A step's Knative Service and Dapr app ID come from its task name alone: `checkInventory` becomes
`check-inventory`. So one workflow per namespace can own a step name. A deploy answers `409`, before it
writes anything, when a Service with the name of one of its steps belongs to another workflow or is not
managed by the controller:

```
Step services cannot be deployed: Service 'check-inventory' belongs to workflow 'order'
```

Rename the task, or delete the workflow the message names. A workflow that renames or drops a task frees
the old name once its previous version has drained and been collected. A deploy that failed halfway keeps its
step names until the controller collects what it left behind: about seven minutes later
(`dws.jq.ready-timeout` plus five minutes), or later while another version of that workflow still uses one of
those steps. `?dryRun=true` and `GET /workflows/{name}/plan` do not check this.

**Upgrading:** earlier versions let the second workflow replace the first one's Service without an error.
The upgrade does not repair such a workflow: the one that did not deploy last still has no step of its own,
and gets `409` the next time it is posted. See [ADR 0017](../docs/adr/0017-one-workflow-owns-a-step-app-id.md).

### Expression functions (`dws-jq`)

A plan can carry expression functions, one `dws-jq` Knative Service per jq expression site (ADR
0014 and 0016). The v1 compiler plans them only when `dws.jq.v1-enabled` is on; `GET
/workflows/{name}/plan` and `?dryRun=true` then list them under `expressionFunctions`. The deploy
applies them and waits for them before anything else: a function that cannot start answers `422`,
running out of time answers `504`, and a Service owned by another workflow or replaced by another
deploy answers `409`. So does a function named like a deployed step, or a step named like a deployed
function (this one also with the switch off). A failed function deploy restores or removes what it
applied.

| Setting | Env | Default | Meaning |
|---------|-----|---------|---------|
| `dws.images.jq` | `DWS_IMAGES_JQ` | `ghcr.io/tonylibs/dws-jq:latest` | Image of every function. |
| `dws.jq.v1-enabled` | `DWS_JQ_V1_ENABLED` | `false` | Plan and deploy one function per expression of a v1 workflow. |
| `dws.jq.service-account` | `DWS_JQ_SERVICE_ACCOUNT` | `dws-jq` | Account functions run as. No RBAC by default; `$secrets` needs `get` on the named Secrets. |
| `dws.jq.ready-timeout` | `DWS_JQ_READY_TIMEOUT` | `PT90S` | One deadline for all of a version's functions. |
| `dws.jq.app-token-secret` | `DWS_JQ_APP_TOKEN_SECRET` | unset | Name of the Secret (key `token`) with the functions' Dapr app API token. |

With `dws.jq.app-token-secret` set, every function gets `dapr.io/app-token-secret` and `APP_API_TOKEN`
from that Secret and answers `401` to a call that did not come through its own sidecar. That needs a
`dws-jq` image later than 0.1.0; 0.1.0 ignores the token and answers direct calls. Unset, a version
with a site that reads `$secrets` answers `422` before anything is applied, because any
pod could otherwise call the function directly. The controller uses only the name; the kubelet and the
Dapr injector resolve the Secret, which must exist in `dws.namespace`. The Helm chart sets it when
`auth.enabled=true`.

Leave `dws.jq.v1-enabled` off unless you are trying the functions out. The orchestrator still evaluates
jq itself, so each function is an always-on pod that nothing calls. With it on:

- a definition `dws-jq` cannot serve is rejected, including any expression that reads `$secrets`. This
  also applies to `GET /workflows/{name}/plan` of a workflow deployed before;
- a function that cannot start, or whose image cannot be pulled, fails the workflow's deploy.

A change reaches a workflow when it is posted again. Switching it off does not remove functions that
are already deployed; they go with their version.

See [k8s/README.md](k8s/README.md) for deployment, RBAC and a worked `POST order.yaml` flow.

## Observability

Tracing of the compiled orchestrator is **off by default**. It is switched on through two keys in
the Dapr configuration store `dws-controller-config` (the same store that holds `compiler.version`),
not through controller environment variables:

| Key | Meaning |
|-----|---------|
| `observability.enabled` | On only when the trimmed value equals `true` (case-insensitive). Absent, any other value, or an unreadable store means off. |
| `observability.instrumentation` | Optional OpenTelemetry `Instrumentation` to inject: `<name>` or `<namespace>/<name>`. Blank or absent means `true` (the single Instrumentation in the namespace). |

When on, and the Dapr `Configuration` **`dws-tracing`** (tracing only; rendered by the Helm chart
when `observability.enabled` and `observability.workflows.enabled` are set) exists in the workflow
namespace, the orchestrator pod template gets `instrumentation.opentelemetry.io/inject-java`,
`instrumentation.opentelemetry.io/container-names: orchestrator` and `dapr.io/config:
<workflow>-<version>-cfg`. That is the orchestrator's own Configuration, owned by the version, whose
`spec.tracing` is copied from `dws-tracing` (the chart stays the one definition of the settings).
Every workload that needs any Dapr Configuration feature gets exactly one such resource (OAuth2 steps
get `<step>-<version>-cfg` holding their `httpPipeline`); workloads that need none get none.
The agent is injected into the container named **`orchestrator`** only, never the Dapr sidecar. The
container also gets `OTEL_SERVICE_NAME` (the Dapr app ID) and `dws.workflow.name` /
`dws.workflow.version` in `OTEL_RESOURCE_ATTRIBUTES` (values percent-encoded; existing values are
kept). If `dws-tracing` is missing, cannot be read or has no `spec.tracing`, the controller logs one warning and renders
the orchestrator exactly as before. A store failure never fails a deploy (the read is bounded to
one second).

The flags are read **per deploy**, so a change applies to a workflow on its **next deploy only**;
already-deployed orchestrators are not modified. To roll back, set the key to `false` (or delete it)
and redeploy. The controller Role needs `get` on `configurations.dapr.io` for the existence check
(see `k8s/controller-rbac.yaml`).

## Quarkus

This project uses Quarkus, the Supersonic Subatomic Java Framework.

If you want to learn more about Quarkus, please visit its website: <https://quarkus.io/>.

## Running the application in dev mode

You can run your application in dev mode that enables live coding using:

```shell script
./mvnw quarkus:dev
```

> **_NOTE:_**  Quarkus now ships with a Dev UI, which is available in dev mode only at <http://localhost:8080/q/dev/>.

## Packaging and running the application

The application can be packaged using:

```shell script
./mvnw package
```

It produces the `quarkus-run.jar` file in the `target/quarkus-app/` directory.
Be aware that it’s not an _über-jar_ as the dependencies are copied into the `target/quarkus-app/lib/` directory.

The application is now runnable using `java -jar target/quarkus-app/quarkus-run.jar`.

### Windows-mounted workspaces

When this checkout is mounted from Windows (for example through Docker Desktop), Maven and Quarkus can
observe stale or missing files under `target` during a build. Keep build output on the container's native
filesystem instead:

```shell script
./mvnw clean package -Dmaven.build.directory=/tmp/dws-controller-target
```

The default remains `target`; use the same property with `quarkus:dev` or native-package commands when needed.

If you want to build an _über-jar_, execute the following command:

```shell script
./mvnw package -Dquarkus.package.jar.type=uber-jar
```

The application, packaged as an _über-jar_, is now runnable using `java -jar target/*-runner.jar`.

## Creating a native executable

You can create a native executable using:

```shell script
./mvnw package -Dnative
```

Or, if you don't have GraalVM installed, you can run the native executable build in a container using:

```shell script
./mvnw package -Dnative -Dquarkus.native.container-build=true
```

You can then execute your native executable with: `./target/dws-controller-1.0.0-SNAPSHOT-runner`

If you want to learn more about building native executables, please consult <https://quarkus.io/guides/maven-tooling>.

## Related Guides

- REST Jackson ([guide](https://quarkus.io/guides/rest#json-serialisation)): Jackson serialization support for Quarkus REST. This extension is not compatible with the quarkus-resteasy extension, or any of the extensions that depend on it
- Kubernetes Client ([guide](https://quarkus.io/guides/kubernetes-client)): Interact with Kubernetes and develop Kubernetes Operators

## Provided Code

### REST

Easily start your REST Web Services

[Related guide section...](https://quarkus.io/guides/getting-started-reactive#reactive-jax-rs-resources)
