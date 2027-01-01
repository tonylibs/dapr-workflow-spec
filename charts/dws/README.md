# charts/dws

Helm chart for DWS (dapr-workflow-spec): `dws-controller`, `dws-admin`, `dws-console`, and their
supporting Dapr/PostgreSQL/Redis/Dex/APISIX dependencies. See the repository root
[`AGENTS.md`](../../AGENTS.md) for the overall project and [`docs/roadmaps/dws-auth.md`](../../docs/roadmaps/dws-auth.md)
for the auth/Gateway design history.

## Private registry credentials

`imagePullSecrets` is a list of references to existing Kubernetes image pull Secrets. Create each
Secret before installing or upgrading the chart in the effective workload namespace: the Helm
release namespace by default, or `namespaceOverride` when that value is set. The chart validates
the reference shape but does not create, copy, or inspect the Secret data.

```bash
kubectl create secret docker-registry regcred \
  --namespace <workload-namespace> \
  --docker-server <registry> \
  --docker-username <username> \
  --docker-password <password>

helm upgrade --install dws charts/dws \
  --namespace <workload-namespace> --create-namespace \
  --set 'imagePullSecrets[0].name=regcred'
```

The nonempty list is applied to all first-party DWS Deployment pod templates and chart-owned
ServiceAccounts, including the accounts used by generated orchestrators and Knative steps. An
omitted value or explicit `[]` leaves `imagePullSecrets` absent. Dependency chart configuration
is separate and is not changed by this value.

When `controller.enabled=true`, generated Knative step pods run as the dedicated
`<fullname>-task` ServiceAccount (`dws-task` for release `dws`, `myrel-dws-task` for release
`myrel`), not the namespace `default` account. The chart grants it no RBAC and passes its name to
the controller as `DWS_TASK_SERVICE_ACCOUNT`. The name keeps this Kubernetes identity distinct
from the `dws-step` runtime component. Existing step Services switch to the account when their
workflow is submitted again.

### Sharing the task account with admin and console

`imagePullServiceAccount.enabled=true` (default `false`) runs the `admin` and `console`
Deployments as the same zero-RBAC `<fullname>-task` ServiceAccount, so one account carries the
pull-secret references for every workload that needs no Kubernetes API access. The account is
rendered whenever `controller`, `admin`, or `console` is enabled and keeps the same name in both
modes, so toggling the option never deletes an account that running Knative Revisions still use.
The pod templates keep their own `imagePullSecrets` as well.

Workloads that need RBAC keep their own least-privilege ServiceAccounts in both modes:
`<fullname>-controller`, `<fullname>-schedule-time`, `<fullname>-orchestrator` (generated
orchestrators read their definition ConfigMap), `<fullname>-jq` (its Role renders only
when `controller.jq.secretNames` is set; see [jq expression functions](#jq-expression-functions-dws-jq)),
and `<fullname>-dapr-ready`. A Pod has exactly one
`serviceAccountName`, so merging them would grant their RBAC to step pods. The top-level
`imagePullSecrets` list is rendered on each of them; `controller.images.jq.imagePullSecrets` replaces
it on `<fullname>-jq`.

### Per-step-image overrides

Each generated step image under `controller.images` (`callHttp`, `callOpenapi`, `callGrpc`,
`callAsyncapi`, `callA2a`, `run.shell`, `run.scriptJs`, `run.scriptPython`) accepts an optional
`imagePullSecrets` list that **replaces** the top-level list for that image. Omitted or `null`
inherits the global list; `[]` means no pull Secret (for example, a public image).

```yaml
imagePullSecrets: [{name: regcred}]
controller:
  images:
    callHttp:
      imagePullSecrets: [{name: http-cred}]
    run:
      shell:
        imagePullSecrets: []
```

Kubernetes and Knative add a ServiceAccount's `imagePullSecrets` to the pod's own list rather
than replacing it. Overridden steps therefore run as a second zero-RBAC account,
`<fullname>-task-override`, which never carries `imagePullSecrets`; the controller stamps the
override list on the step's Revision template. The chart renders this account whenever
`controller.enabled=true` and passes both names (`DWS_TASK_SERVICE_ACCOUNT`,
`DWS_TASK_OVERRIDE_SERVICE_ACCOUNT`) and each override (`DWS_IMAGES_PULL_SECRETS_<KIND>`, a JSON
array of Secret names) to the controller. `<fullname>-task` is never changed, so other steps keep
pulling with the global list. Resubmit the workflows that use an overridden step kind
(`POST /workflows`) to apply a new or removed override; the definition version does not change.

## jq expression functions (`dws-jq`)

The controller receives the `dws-jq` image (`controller.images.jq`, `DWS_IMAGES_JQ`) and the name of
a dedicated ServiceAccount, `<fullname>-jq` (`DWS_JQ_SERVICE_ACCOUNT`), that expression functions
run as ([ADR 0016](../../docs/adr/0016-dws-jq-deployment-and-secret-access.md)). The account's
`imagePullSecrets` are `controller.images.jq.imagePullSecrets` when that is a list (`[]` means
none), else the top-level list. It has no permissions by default. Its name keeps the `-jq` suffix
however long `<fullname>` is, so it can be longer than 63 characters.

`controller.jq.v1Enabled` (default `false`) makes the controller plan and deploy one function per jq
expression of a v1 workflow. Leave it off unless you are trying the functions out: the orchestrator
still evaluates jq itself, so each one is an always-on pod that nothing calls. With it on, an
expression that reads `$secrets` is rejected for now, so `secretNames` has no use yet.

A jq expression that reads `$secrets` needs its Secrets listed by name:

```yaml
controller:
  jq:
    secretNames: [api-token]
```

The chart then grants `<fullname>-jq` `get` on exactly those Secrets through a Role and RoleBinding.
The grant belongs to the account, so every listed Secret is readable by the account all `dws-jq`
functions run as; Dapr secret scopes narrow each function further to the names its own expression
uses. An unlisted Secret that an expression reads fails the workflow's deploy. With the default
empty list neither object is rendered.

Expressions that read `$secrets` also need `auth.enabled=true`. The chart then provides the functions'
[app API token](#machine-auth-tokens), without which any pod in the cluster could call a function
directly and read what it computes. The token works only with a `dws-jq` image later than 0.1.0. With auth off the controller refuses to deploy such a workflow;
expressions without `$secrets` deploy either way. After turning auth on, deploy existing workflows again
to give their functions the token. Turning auth off removes a chart-generated token Secret, so
functions that use it no longer start.

## Upgrading to scheduling Phase 6a (time triggers)

This chart version adds `dws-schedule-time` (`scheduleTime.enabled`, default `true`; see
[Time-trigger scheduler](#time-trigger-scheduler-dws-schedule-time)), and `dws-controller` starts
validating the DSL `schedule` block. Nothing changes for a workflow until it is redeployed
(`POST /workflows` again); on its next deploy:

- a v1 definition with a valid `schedule.every`, `schedule.cron` or `schedule.after` **starts
  firing**: the controller writes its trigger ConfigMap and the scheduler registers a Dapr job;
- a definition whose `schedule` was silently ignored until now **may be rejected**: exactly one of
  `every`, `cron`, `after` is allowed; durations must be literal and at least 1 s; `cron` must be a
  standard 5-field expression; `schedule.on` (event triggers, Phase 6b) and `schedule.read` without
  `on` are rejected as not yet supported;
- under the runtime v2 compiler strategy, any `schedule` is rejected (not yet supported on v2).

The scheduler image is pinned at `scheduleTime.image.tag`; until that tag is published (its first
`component-release`, see `docs/release-process.md`), install with `scheduleTime.enabled=false` or
override the tag. Every trigger start takes a claim in the chart's Redis state store
(`<fullname>-actor-statestore`, already rendered), and `after` keeps its sequence there, so a Redis
outage pauses scheduled starts until it recovers (fires are retried briefly, then dropped).

## Upgrading from a pre-Gateway release

If an existing release still has `console.ingress.enabled=true` set (the plain
`networking.k8s.io/v1 Ingress` that fronted `dws-console` before the shared Gateway API front
door), any `helm upgrade` to this chart version fails at render time with an explicit migration
message (`dws.console.legacyIngress.validate` in `templates/_helpers.tpl`, called unconditionally
from `templates/preflight.yaml`). This is intentional: the old `Ingress` and the bundled nginx
`admin-gateway` templates were removed, and the chart refuses to silently drop your route instead
of migrating it.

This section is the operator-facing version of that message, expanded with what a real
`helm upgrade` rehearsal against a live cluster found (see
[`scripts/verify-console-ingress-migration.sh`](../../scripts/verify-console-ingress-migration.sh),
which runs and asserts every step below end to end in a disposable namespace).

### 1. Choose bundled or external APISIX — and read this before choosing bundled

The shared Gateway (`apiGateway.enabled=true`) needs an APISIX / Gateway API controller behind
it, selected by `apisix.enabled`:

- **(a) Bundled (`apisix.enabled=true`)**: this chart installs its own APISIX data plane,
  ingress controller, and (by default) a Bitnami etcd StatefulSet as chart dependencies.
- **(b) External (`apisix.enabled=false` + `apiGateway.external.gatewayProxyName`)**: you point
  the chart at an APISIX / Gateway API controller and `GatewayProxy` you manage separately.

**For an existing release, use (b), external mode.** Bundled mode (a) can only be turned on via a
brand-new `helm install`. Enabling `apisix.enabled=true` via `helm upgrade` on a release that
never had it before **deadlocks**: the bundled Bitnami-etcd sub-chart ships a `pre-upgrade` hook
Job that requires a JWT-token Secret which only the chart's own main manifest sync would create —
but that sync never runs, because the pre-upgrade hook blocks (and eventually times out) first.
Helm also only ever applies a chart's `crds/` directory on `helm install`, never on `helm
upgrade`, so even the Gateway API/APISIX CRDs themselves may not get installed. Neither of these
is specific to `charts/dws` — they're both general Helm/vendored-chart limitations that this
chart happens to expose the first time an operator flips `apisix.enabled` on an existing release.
This was verified reproducibly on a live cluster; it does **not** show up in `helm
template`/`helm lint`, since rendering doesn't execute hooks.

To migrate an existing release with bundled APISIX anyway, install APISIX as its **own**,
separate Helm release first (a fresh `helm install`, so the hook/CRD issue above doesn't apply),
create a `GatewayProxy` pointed at its admin API (mirroring
`templates/api-gateway/gatewayproxy.yaml`), and then use external mode
(`apiGateway.external.gatewayProxyName=<that GatewayProxy>`) for this chart's own migration
upgrade — exactly what `scripts/verify-console-ingress-migration.sh` does.

### 2. Set the required values

```yaml
auth:
  enabled: true
  issuer: https://your-idp.example.com    # or auth.dex.enabled: true for the in-chart IdP
  audience: dws-admin

apiGateway:
  enabled: true
  hostname: dws.example.com               # was console.ingress.host
  tls:
    enabled: true                         # was console.ingress.tls
    certificateName: dws-tls              # the same Secret name, moved from the Ingress spec
  external:
    gatewayProxyName: my-platform-apisix-proxy   # only when apisix.enabled=false

apisix:
  enabled: false   # or true, ONLY on a fresh install — see above
  # apisix:
  #   ssl:
  #     enabled: true  # required with apisix.enabled=true and apiGateway.tls.enabled=true

console:
  ingress:
    enabled: false   # drop the legacy value entirely once migrated
```

**HTTPS with the bundled APISIX.** `apiGateway.tls.enabled=true` adds an HTTPS:443 listener to
the Gateway, but the bundled APISIX only listens for HTTPS (container port 9443, Service port 443)
when its own subchart value `apisix.apisix.ssl.enabled` is true. Helm cannot set a subchart value
from a parent value, so set both; rendering fails if `apiGateway.tls.enabled=true` and
`apisix.enabled=true` but `apisix.apisix.ssl.enabled` is false. An external APISIX
(`apisix.enabled=false`) is not checked: its HTTPS listener is the operator's.

**Listener port matching.** The chart sets the bundled ingress controller's
`apisix.ingress-controller.config.listenerPortMatchMode` to `"off"`. The controller's own default,
`auto`, adds `server_port in [<Gateway listener ports>]` to every route, and APISIX compares that
with the port it actually listens on (9080/9443), never the Gateway's 80/443: every request then
gets `404 Route Not Found`, on HTTP and HTTPS alike. Keep the value quoted if you override it:
bare `off` is YAML `false`, which the subchart turns back into `auto`, so rendering fails on a
boolean there.

`console.ingress.className` and `console.ingress.annotations` have no Gateway API equivalent —
drop them; ingress-class-equivalent routing is expressed by `apiGateway.controllerName` /
`apiGateway.gatewayClassName` instead.

Also update your OIDC client's registered redirect URI (`dex.consoleRedirectURI` for the in-chart
Dex, or your external IdP client configuration) to the new shared Gateway origin — console and
admin now share one origin, so the redirect URI changes even if the hostname doesn't.

### 3. Run the upgrade

```bash
helm upgrade <release> charts/dws --namespace <namespace> \
  --set auth.enabled=true --set auth.issuer=... --set auth.audience=... \
  --set apiGateway.enabled=true --set apiGateway.hostname=... \
  --set apisix.enabled=false --set apiGateway.external.gatewayProxyName=... \
  --set console.ingress.enabled=false
```

On success, the legacy `Ingress` and `admin-gateway` `Deployment`/`Service`/`ConfigMap` are gone,
and a `GatewayClass`/`Gateway`/two `HTTPRoute`s (console + `/dws-admin`; a third, `/dex`, when `dex.enabled=true`) exist in their place.

### 4. Rollback

**Verified working**: `helm rollback <release> <pre-migration-revision>` restores the exact
pre-migration state — the legacy `Ingress` and `admin-gateway` objects come back, and the
`Gateway`/`HTTPRoute`/`GatewayClass` objects are removed. This works even though the current
chart's templates no longer contain the legacy resources, because Helm rollback re-applies the
**stored manifest** from that revision's release history (a Secret), not a fresh render from the
chart on disk — so it does not depend on those templates still existing.

If a coordinated application-level change also shipped in the same migration (for example, an
admin image built for a different listener contract than the one the old `admin-gateway` expects
— see `docs/roadmaps/dws-auth.md` §2b), rolling back the chart's Kubernetes objects alone does not
undo that; restore the matching application image alongside the chart-level rollback.

## Login on the console's hostname (Dex behind the Gateway)

With `apiGateway.enabled=true` and the in-chart Dex (`dex.enabled=true`), the Gateway serves Dex
at `<scheme>://<apiGateway.hostname>/dex` next to the console (`/`) and the Admin API
(`/dws-admin`): one origin, no separate Dex hostname or port-forward. The route
(`templates/api-gateway/dex-httproute.yaml`, `<release>-dex-route`) forwards PathPrefix `/dex` to
the dex subchart's Service (`<release>-dex:5556`) unmodified — no URL rewrite, because Dex serves
under its issuer's path, and no `dapr-api-token` header or bearer check, because Dex's endpoints
are public.

```yaml
apiGateway:
  enabled: true
  hostname: dws.example.com
  tls:
    enabled: true            # scheme of every derived URL; http when false
    certificateName: dws-tls
apisix:                      # bundled APISIX (fresh install only): its HTTPS listener
  apisix:
    ssl:
      enabled: true          # required whenever apiGateway.tls.enabled=true
dex:
  enabled: true              # issuer and consoleRedirectURI left empty: derived
auth:
  enabled: true
  dex:
    enabled: true            # sidecars check Dex tokens; nothing else to set
```

What the chart derives when a value is left empty (an explicit value always wins):

| Value | Derived with the Gateway on and a hostname | Otherwise |
|---|---|---|
| `dex.issuer` | `https://dws.example.com/dex` | `http://dex.dws.local/dex` |
| `dex.consoleRedirectURI` (and Dex's CORS origin) | `https://dws.example.com/` | `http://localhost:3000/` |
| sidecars' bearer `issuer` (`auth.dex.enabled=true`) | the resolved `dex.issuer` | the resolved `dex.issuer` |
| sidecars' bearer `jwksURL` (`auth.dex.enabled=true`) | `http://<release>-dex.<namespace>.svc.cluster.local:5556/dex/keys` | `<issuer>/keys` |

The sidecars fetch Dex's keys in-cluster whenever the Gateway is on (with or without a hostname),
because the public hostname usually doesn't resolve from inside a pod. `auth.jwksURL`, when set,
overrides that in both auth modes. With `auth.dex.enabled=false` (an external IdP, or setting
`auth.issuer`/`audience` by hand) nothing is derived for the sidecars.

**Local port-forward.** With no hostname (`kubectl port-forward svc/<release>-apisix-gateway
8080:80`), the chart can't know the browser's origin, so set it:

```yaml
dex:
  issuer: http://localhost:8080/dex          # keep the /dex path: the route doesn't rewrite
  consoleRedirectURI: http://localhost:8080/
```

**The console image must agree.** Until the console reads its OIDC settings at startup (roadmap
12.3a), the issuer is baked into the image at build time (`VITE_OIDC_ISSUER_URI`); it must equal the
resolved `dex.issuer` exactly.

## OpenTelemetry observability (Phase 1)

`observability.enabled=false` by default. With it off the chart renders exactly what it rendered
before the feature existed — no `Instrumentation`, no OTLP Secret, no Dapr tracing, no injection
annotations. `tests/observability-render-test.sh` pins that against a recorded baseline.

### External prerequisite: the OpenTelemetry Operator

The Operator is **not** a `Chart.yaml` dependency and this chart will not install it. It requires
cert-manager, which is a cluster singleton — bundling it risks colliding with an existing install.
Install it yourself, pinned to the combination this phase was verified against:

| Component | Pinned version |
|---|---|
| `open-telemetry/opentelemetry-operator` Helm chart | `0.123.0` |
| operator image | `0.159.0` |
| cert-manager | whatever your cluster already standardises on (the Operator's own prerequisite) |

```bash
helm repo add jetstack https://charts.jetstack.io --force-update
helm upgrade --install cert-manager jetstack/cert-manager \
  --namespace cert-manager --create-namespace --set crds.enabled=true

helm repo add open-telemetry https://open-telemetry.github.io/opentelemetry-helm-charts --force-update
helm upgrade --install opentelemetry-operator open-telemetry/opentelemetry-operator \
  --namespace opentelemetry-operator-system --create-namespace \
  --version 0.123.0 \
  --set 'manager.collectorImage.repository=otel/opentelemetry-collector-k8s'
```

`helm install`/`helm upgrade` of this chart fails fast with explicit guidance when
`observability.enabled=true` and `opentelemetry.io/v1alpha1` is absent. Set
`observability.operator.required=false` to bypass that check in an environment that installs the
Operator out of band after the release.

You also need a reachable OTLP receiver. `observability.otlp.endpoint` defaults to
`http://dws-otel-collector:4318`. For a quick evaluation, `observability.collector.enabled=true`
installs a collector under exactly that name (see [Bundled collector](#bundled-collector-dev--eval-only));
otherwise it names a collector you install yourself, and in production it should point at your
managed one.

### What Phase 1 covers

| Pod | Agent | Dapr sidecar |
|---|---|---|
| `dws-controller` | Java, injected into container `controller` only | exports spans via its shared Dapr `Configuration` |
| `dws-admin` | Node.js, injected into container `admin` only | exports spans via its shared Dapr `Configuration` |

The compiled workflow orchestrators `dws-controller` generates are covered by the controller-driven
path in [Compiled workflow orchestrators](#compiled-workflow-orchestrators) below. `dws-flow`,
`dws-step`, and the compiled Knative step Services are later phases (see
[`docs/roadmaps/observability.md`](../../docs/roadmaps/observability.md)).

Two things worth knowing before enabling it:

- **`dapr.io/config` is single-valued.** Tracing is merged into the same per-component Dapr
  `Configuration` that may already carry the bearer auth pipeline
  (`templates/controller/configuration.yaml`, `templates/admin/configuration.yaml`). There is no
  separate tracing `Configuration`, and there is never more than one `dapr.io/config` annotation.
- **The application agent is the only sampling root.** `observability.traces.samplingRate` sets
  the agent's `parentbased_traceidratio` argument; every Dapr `Configuration` is pinned to
  `samplingRate: "1"` so daprd honours the parent decision instead of sampling again (ADR 0005
  Decision 2). Two independent samplers would compose multiplicatively and produce partial traces
  that look like exporter failures.

### Compiled workflow orchestrators

`dws-controller` generates one orchestrator Deployment per workflow version. With observability on,
that Deployment gets targeted Java injection (container `orchestrator` only, never the Dapr
sidecar), workflow identity in the agent's resource attributes, and a Dapr sidecar pointed at a
tracing-only Configuration. This is a two-part switch because the chart and the controller own
different halves:

| Half | Owner | Switch |
|---|---|---|
| `dws-tracing` Dapr `Configuration` | this chart | `observability.enabled=true` **and** `observability.workflows.enabled=true` (default `true`) |
| Stamp the generated orchestrator Deployment | `dws-controller`, at each workflow deploy | keys in the `dws-controller-config` store (below) |

**`dws-tracing`** (`templates/observability/workflow-tracing-configuration.yaml`) is a standalone
Configuration whose `spec` contains **only** `tracing`, built by the same
`dws.observability.daprTracing` helper as the controller and admin Configurations, so the endpoint
(scheme stripped), `isSecure` and protocol mapping are identical and `samplingRate` is the literal
`"1"`. It has no `appHttpPipeline`/`httpPipeline`: an orchestrator sidecar has no bearer token, so it
must not reuse the controller's Configuration when `auth.enabled=true`. The controller Role gains one
rule for it, `get` on `configurations.dapr.io`. No pod references `dws-tracing` itself: the
controller reads its `spec.tracing` and copies that block into the one Dapr Configuration it renders
for the orchestrator of each workflow version (`<workflow>-<version>-cfg`), next to any other sidecar
settings that workload needs, so tracing never competes with another feature for `dapr.io/config`.
`dws-tracing` therefore stays the single definition of the tracing settings. If the store flag is on
but `dws-tracing` is absent, unreadable or has no `spec.tracing`, the controller deploys the
orchestrator un-instrumented and logs a warning; it never fails a deploy.

**Store keys** live in the chart-managed `dws-controller-config` Dapr configuration store (the same
one that holds the compiler-version flag). They are runtime flags set out of band and are **not**
templated by this chart:

| Key | Value |
|---|---|
| `observability.enabled` | `true` (trimmed, case-insensitive) turns it on; anything else or absent is off |
| `observability.instrumentation` | optional OpenTelemetry Operator `Instrumentation` reference, `<name>` or `<namespace>/<name>`; default `"true"` (the Operator's namespace-default behaviour) |

Note `observability.instrumentation` defaults to `"true"`, which asks the Operator to pick the
Instrumentation in the workflow's namespace. Compiled workflows deploy into the controller's own
namespace (`DWS_NAMESPACE`, the release namespace by default), where the chart renders its
Instrumentation, so the default works for a single-namespace install. If that namespace holds more
than one Instrumentation, set the key to a named reference such as `dws-instrumentation` (or
`<namespace>/dws-instrumentation`), because the Operator cannot choose between several.

**Enable procedure**

1. Upgrade the chart with `observability.enabled=true` (and leave `observability.workflows.enabled`
   at its default `true`). This renders `dws-tracing` and the Role rule. Confirm with
   `kubectl get configurations.dapr.io dws-tracing -n <release-namespace>`.
2. Set `observability.enabled` to `true` in the `dws-controller-config` store, and optionally
   `observability.instrumentation`.
3. Deploy (or redeploy) a workflow. **Only the next deploy of each workflow is affected**; already
   running orchestrators are not retrofitted, and each new version recreates its pod set anyway.

**Rollback:** set the store key to `false` (or delete it); the next deploy of each workflow reverts
to the un-instrumented orchestrator. To also remove `dws-tracing`, set
`observability.workflows.enabled=false` or `observability.enabled=false` and upgrade the chart,
after redeploying (or deleting) workflows that still reference it.

### Logs and trace correlation

With `observability.enabled=true` the controller and admin write one JSON object per line to
stdout, carrying `trace_id` and `span_id` whenever a span is active, so the log lines of a trace
can be found from the trace ID. The line contract is [`docs/log-format.md`](../../docs/log-format.md).

| Value | Default | Meaning |
|---|---|---|
| `observability.logs.format` | `json` | `json` or `text`; anything else fails the render. Rendered as `DWS_LOG_FORMAT` on the `controller` and `admin` containers. |
| `observability.logs.enabled` | `true` | With `observability.enabled`, gates whether `DWS_LOG_FORMAT` is rendered at all. With either toggle off the variable is absent and every component logs text, exactly as before. |

**Single log path.** Stdout is the only way log lines leave a pod: the node writes them under
`/var/log/pods` and your collector's `filelog` receiver reads them. The `Instrumentation` resource
sets `OTEL_LOGS_EXPORTER=none` unconditionally, so the application agents never also export logs
over OTLP and no line is delivered twice. This chart does not install a collector; yours must be able
to read node log files (an agent or DaemonSet-style collector); the optional
[bundled collector](#bundled-collector-dev--eval-only) is one. The receiver below is the reference
to adapt; it is the same block as in
[`tests/fixtures/otel-collector-dev.yaml`](tests/fixtures/otel-collector-dev.yaml), which pairs it
with a dev-only Loki so the lines of one `trace_id` can be queried, and as the bundled collector's
`opentelemetry-collector.config.receivers.filelog` in `values.yaml`.
`tests/observability-render-test.sh` fails if the three diverge or if the exclusions and
trace-context operators disappear.

```yaml
filelog:
  include:
    - /var/log/pods/${env:K8S_NAMESPACE}_*/*/*.log
  exclude:
    - /var/log/pods/*/daprd/*.log
    - /var/log/pods/*/collector/*.log
    - /var/log/pods/*/opentelemetry-collector/*.log
    - /var/log/pods/*/jaeger/*.log
    - /var/log/pods/*/loki/*.log
  start_at: end
  include_file_path: true
  operators:
    # CRI/containerd line framing, plus k8s.* resource attributes from the file path.
    - type: container
    # Only a line that starts with "{" is a DWS JSON record; anything else keeps its raw body.
    - type: json_parser
      id: dws_json
      if: 'body startsWith "{"'
      timestamp:
        parse_from: attributes.timestamp
        layout_type: gotime
        layout: '2006-01-02T15:04:05Z07:00'
      severity:
        parse_from: attributes.severity
    - type: trace_parser
      id: dws_trace
      if: 'attributes.trace_id != nil'
      trace_id:
        parse_from: attributes.trace_id
      span_id:
        parse_from: attributes.span_id
    - type: move
      id: dws_message
      if: 'attributes.message != nil'
      from: attributes.message
      to: body
    - type: move
      id: dws_logger
      if: 'attributes.logger != nil'
      from: attributes.logger
      to: attributes["logger.name"]
    - type: remove
      id: dws_drop_timestamp
      if: 'attributes.timestamp != nil'
      field: attributes.timestamp
    - type: remove
      id: dws_drop_severity
      if: 'attributes.severity != nil'
      field: attributes.severity
    - type: remove
      id: dws_drop_trace_id
      if: 'attributes.trace_id != nil'
      field: attributes.trace_id
    - type: remove
      id: dws_drop_span_id
      if: 'attributes.span_id != nil'
      field: attributes.span_id
```

Adapt the `include` pattern to the namespace(s) your release runs in (the fixture takes it from the
collector pod's own namespace). The `daprd` and collector exclusions are not optional (the bundled
chart's container is named `opentelemetry-collector`, the fixture's `collector`, hence both lines): the sidecar
logs in a different schema, and the collector's `debug` exporter prints every record to its own
stdout, which would be read back in an endless loop. A line that does not start with `{` (text mode,
startup banners) is forwarded with the raw line as its body and no trace context.

**Things to know**

- **Compiled workflow orchestrators change on their next deploy only.** The controller stamps
  `DWS_LOG_FORMAT=json` onto the orchestrator Deployments it generates when that deploy is already
  instrumented (the `observability.enabled` store flag, see
  [Compiled workflow orchestrators](#compiled-workflow-orchestrators)) and its own value is `json`.
  Changing `observability.logs.format` does not retrofit running orchestrators; each workflow picks
  it up when it is next deployed. The variable lives on the Deployment, not in the definition
  ConfigMap, so content-addressed definition versions are unaffected.
- **A `trace_id` can point at a trace that does not exist.** The agent stamps any valid span context
  onto a log line, but only traced requests that survive `observability.traces.samplingRate`
  (default `0.1`) are exported. Most lines therefore carry a `trace_id` with no trace behind it. Set
  `observability.traces.samplingRate=1` when you need every line to resolve, for example during
  evidence runs.
- **`json` is harder to read in `kubectl logs`.** Pipe through `jq`, or set
  `observability.logs.format=text` to get each component's previous output back. The `text` escape
  keeps `observability.logs.enabled` and the single log path as they are, but `filelog` then
  forwards raw bodies without `trace_id`, so trace correlation is lost; set
  `observability.logs.enabled=false` to stop rendering the variable altogether.
- **Rollback** is `observability.logs.format=text` and a `helm upgrade`; the controller and admin
  roll, and compiled workflows follow on their next deploy.

### Bundled collector (dev / eval only)

> **Dev/eval only; point at a managed collector in production.** The bundled collector prints
> telemetry to its own stdout and ships it nowhere: no backend, persistence, HA or tail sampling.

`observability.collector.enabled=true` (with `observability.enabled=true`; the render fails
otherwise) installs the upstream `opentelemetry-collector` chart (pinned in `Chart.yaml`, vendored
in `charts/`) as a **DaemonSet**, because the `filelog` receiver reads node-local `/var/log/pods`
through a read-only `hostPath` mount. It runs as root for that reason (pod log files are not
world-readable), with privilege escalation and all capabilities dropped. Its Service is named
`dws-otel-collector` in the release namespace, so the default `observability.otlp.endpoint`
(`http://dws-otel-collector:4318`) reaches it with no override; the controller, admin,
`dws-schedule-time`, the `dws-tracing` Configuration and the compiled-orchestrator `Instrumentation`
all follow that value. The pod carries `dapr.io/enabled: "false"`.

```bash
helm upgrade --install dws charts/dws -n dws --create-namespace \
  --set observability.enabled=true --set observability.collector.enabled=true
kubectl logs -n dws -l app.kubernetes.io/name=opentelemetry-collector --tail=100
```

What it does by default (everything under the top-level `opentelemetry-collector:` key in
`values.yaml`):

- **Receivers**: OTLP on 4318 (HTTP) and 4317 (gRPC), plus the `filelog` receiver above, scoped to
  the release namespace through `K8S_NAMESPACE`. Setting `observability.otlp.protocol=grpc` means
  also setting the endpoint to `:4317`; the chart does not rewrite the port.
- **Exporter**: `debug` with `verbosity: detailed` for traces, metrics and logs. To send data to a
  backend, add an exporter under `opentelemetry-collector.config.exporters` and list it in each
  `opentelemetry-collector.config.service.pipelines.<signal>.exporters`. Helm replaces lists, so
  restate the pipeline's whole `receivers`/`processors`/`exporters`.
- **Name**: `fullnameOverride: dws-otel-collector`, regardless of the release name, so only one
  release per namespace can enable it. A custom `observability.otlp.endpoint` that does not name
  this Service means the bundled collector receives nothing; `helm install`'s NOTES says so.
- **Operator**: the OpenTelemetry Operator stays a prerequisite (see above), never a dependency.
  Do not combine this with `tests/fixtures/otel-collector-dev.yaml` in one namespace; both claim
  the Service name.

### OTLP headers

Header credentials (a SaaS backend API key, for example) always travel through a Secret; they are
never inlined into the `Instrumentation` resource. The contract is one key named `headers` holding
the comma-separated `key=value` list `OTEL_EXPORTER_OTLP_HEADERS` expects.

```yaml
observability:
  enabled: true
  otlp:
    # A BASE endpoint, with a scheme and no signal path: the agents append /v1/traces,
    # /v1/metrics and /v1/logs themselves. The chart strips the scheme on the way into Dapr,
    # whose tracing.otel.endpointAddress wants a bare host:port and carries its own isSecure.
    endpoint: https://otlp.vendor.example
    protocol: http/protobuf
    # (a) let the chart create the Secret
    headers:
      api-key: REDACTED
    # (b) or point at one you manage; this wins over headers above and the chart creates none
    existingSecret: ""
```

An operator-managed Secret must expose that same `headers` key:

```bash
kubectl create secret generic platform-otlp \
  --namespace dws-system \
  --from-literal=headers='api-key=REDACTED,x-tenant=acme'
```

Dapr's own exporter does not receive these headers. Dapr's `otel.headers[]` structure needs a
header-name-to-secret-key mapping that the single-string contract above cannot express, so a
deployment that needs authenticated Dapr export should point `observability.otlp.endpoint` at an
in-cluster collector and let that collector authenticate upstream.

## Time-trigger scheduler (`dws-schedule-time`)

`scheduleTime.enabled` (default `true`, Core layer) renders `dws-schedule-time`, which fires the
DSL `schedule` time triggers (`every`, `cron`, `after`) of v1 workflows (scheduling Phase 6a,
`docs/adr/0013-time-triggers-in-dws-schedule-time.md`). Without it a scheduled workflow deploys but
never fires. It renders a ServiceAccount, a read-only Role (`get`/`list`/`watch` on `configmaps` and
`apps/deployments` only), a RoleBinding and a Dapr-enabled Deployment with app-id
`<fullname>-schedule-time` (`dws-schedule-time` for a release named `dws`). Keep that app-id
stable: Dapr jobs belong to the app-id that registered them. There is no Service; the scheduler
only answers its own sidecar's job callbacks and `/healthz`.

| Value | Default | Rendered as |
|---|---|---|
| `scheduleTime.image.{repository,tag,pullPolicy}` | `ghcr.io/tonylibs/dws-schedule-time`, pinned tag | container image |
| `scheduleTime.replicaCount` | `1` | replicas; more is safe (one job delivery per fire, starts claimed per instance ID) |
| `scheduleTime.afterPollInterval` | `PT15S` | `DWS_SCHEDULE_TIME_AFTER_POLL_INTERVAL` |
| `scheduleTime.claimTtl` | `PT24H` | `DWS_SCHEDULE_TIME_CLAIM_TTL` |
| `scheduleTime.{resources,nodeSelector,tolerations,affinity}` | `defaults.*` | merged like the other components |

`DWS_SCHEDULE_TIME_STATE_STORE` is always the chart's shared state store Component
(`<fullname>-actor-statestore`, Redis with ETags and TTLs), `POD_NAMESPACE` the release namespace,
and `DWS_LOG_FORMAT` follows `observability.logs.*` through the same helper as the controller and
admin. With `auth.enabled=true` the pod gets its own Dapr API token (next section).
`values.schema.json` closes the `scheduleTime` block: an unknown or ill-typed key fails the render.
It is deliberately the only block the schema constrains (ADR 0007, question 8).

## Machine-auth tokens

With `auth.enabled=true` the chart also turns on Dapr's two machine-auth tokens for the
control-plane sidecars (auth roadmap Phase 10; openspec change `auth-phase-10-api-tokens`). They
are additive to the bearer JWT check, not a replacement for it, and render **only** when
`auth.enabled=true` — with auth off none of the Secrets, annotations, env vars or route header
below exist. There is no separate switch; `auth.enabled=false` is the kill switch.

| Token | Secret (generated name) | What it does |
|---|---|---|
| admin Dapr API token | `<release>-admin-dapr-api-token` | A caller of the `dws-admin` sidecar's HTTP API must send it as the `dapr-api-token` header. The `dws-admin` app sends it on its own calls to its sidecar (`DAPR_API_TOKEN`), and the Gateway injects it on the `/dws-admin` route. |
| admin app API token | `<release>-admin-app-api-token` | Dapr attaches it to every call from the `dws-admin` sidecar into the app port; `dws-admin` (`APP_API_TOKEN`) rejects any other caller, which closes the `<pod-ip>:3000` bypass. `GET /health` stays open for kubelet probes. |
| controller Dapr API token | `<release>-controller-dapr-api-token` | Same as the admin Dapr API token, for the `dws-controller` sidecar. The controller container receives it as `DAPR_API_TOKEN` so its own event publishing keeps working. |
| scheduler Dapr API token | `<release>-schedule-time-dapr-api-token` | Same, for the `dws-schedule-time` sidecar (rendered while `scheduleTime.enabled=true`). The scheduler receives it as `DAPR_API_TOKEN` and sends it on its jobs, state-store and service-invocation calls (it passes it explicitly to the invocation client, which does not read the variable itself). No app token: its only inbound caller is its own sidecar delivering job callbacks. |
| expression function app API token | `<release>-jq-app-api-token` | Dapr attaches it to every call from a `dws-jq` function's sidecar into the function, which answers `401` to any other `POST /run`: a direct call to the pod or to the Knative route. **Needs a `dws-jq` image later than 0.1.0**: 0.1.0, the current default of `controller.images.jq.tag`, ignores the token, so direct calls still succeed. One token for all functions (rendered while `controller.enabled=true`). The controller gets only the Secret's **name** (`DWS_JQ_APP_TOKEN_SECRET`) and puts it on the function pods; it has no access to Secrets. |

Each component gets its own token, so a leak from one pod does not unlock another sidecar. Names
come from the bare release name (`.Release.Name`), not the chart fullname, and every Secret holds
the token under the key **`token`** (Dapr's contract for `dapr.io/api-token-secret` and
`dapr.io/app-token-secret`). The controller's *app* token is reserved: `dws-controller`'s
app-port check is a follow-up change, so its pod carries no `dapr.io/app-token-secret` and no
`APP_API_TOKEN` yet, and `auth.apiTokens.controller.appApi.existingSecret` is not consulted.

The tokens reach the containers only as `secretKeyRef` env vars and pod annotations naming a
Secret. The chart never prints a token: `NOTES.txt` names the Secrets and the restart command,
nothing more, and `tests/api-tokens-render-test.sh` never echoes Secret data either.

### Generated or supplied

By default the chart generates each token (48 random alphanumerics) and, on `helm upgrade`,
reads it back from the cluster so it stays stable. **A generated token is readable by anyone who
can read the Helm release Secret** (Helm stores the rendered manifest there) — the same trade-off
the generated Dex and Postgres credentials make. `helm template` and `--dry-run` have no cluster
to read, so they print a fresh random token on every run; do not paste their output anywhere.

For production, create the Secret yourself — that keeps the token out of Helm entirely — and name
it:

```bash
kubectl create secret generic my-admin-dapr-token --namespace dws-system \
  --from-literal=token="$(openssl rand -hex 24)"

helm upgrade --install dws charts/dws --namespace dws-system \
  --set auth.enabled=true \
  --set auth.apiTokens.admin.daprApi.existingSecret=my-admin-dapr-token
```

The five values are `auth.apiTokens.admin.daprApi.existingSecret`,
`auth.apiTokens.admin.appApi.existingSecret`,
`auth.apiTokens.controller.daprApi.existingSecret`,
`auth.apiTokens.scheduleTime.daprApi.existingSecret` and
`auth.apiTokens.jq.appApi.existingSecret`. The three sidecar API tokens must name
three different Secrets, and the expression functions' Secret must differ from all the others;
rendering fails otherwise. Each Secret must live in the release namespace
and carry the key `token`; a named Secret is never created, modified or deleted by the chart.

### Restart after every change (daprd reads the token at startup)

daprd reads its token environment once, at start. After the first install with auth on, any
`helm upgrade` that changes a token or a pod template, and any rotation, restart the affected
workloads and wait for them — admin, controller, the scheduler **and** (if the Gateway is on) APISIX:

```bash
kubectl rollout restart --namespace dws-system \
  deployment/<release>-dws-admin deployment/<release>-dws-controller \
  deployment/<release>-dws-schedule-time deployment/<release>-apisix
kubectl rollout status --namespace dws-system deployment/<release>-dws-admin
```

(`NOTES.txt` prints this with your real names.) Upgrading an existing `auth.enabled=true` release
restarts the pods anyway because their templates change, but expect a brief window in which the
old APISIX sends no token to the new admin sidecar (401): the upgrade is not zero-downtime for the
admin API. Roll back with `helm rollback` or `auth.enabled=false`; chart-generated Secrets are
removed on uninstall, supplied ones are never touched.

### Rotating a token

1. Replace the value in the Secret without printing it. For a chart-generated Secret (the chart
   reads the stored value back on the next upgrade, so the new one sticks):
   ```bash
   kubectl patch secret <release>-admin-dapr-api-token --namespace dws-system --type merge \
     --patch "{\"stringData\":{\"token\":\"$(openssl rand -hex 24)\"}}"
   ```
   For a supplied Secret, update it however you manage it.
2. Restart the pods that use it **and** APISIX if it is the admin Dapr API token (command
   above). Rotating the admin Dapr API token without restarting APISIX leaves the Gateway
   injecting the old value, and every `/dws-admin` request returns 401.
   The controller creates the `dws-jq` function pods, so the command above does not cover them.
   Replace them after rotating their token; a function answers `401` while its two containers
   hold different tokens. The account (`<fullname>-jq`) limits this to the release's own functions;
   `NOTES.txt` prints the command with the real name:
   ```bash
   kubectl delete pod --namespace dws-system -l dws.io/step-type=jq \
     --field-selector spec.serviceAccountName=<fullname>-jq
   ```
3. Check without revealing anything — with the Gateway on, the admin Service fronts the sidecar,
   which must answer 401 to a call with no token (`<release>-dws-admin` is the admin fullname;
   `NOTES.txt` and `kubectl get deploy` show yours):
   ```bash
   kubectl port-forward --namespace dws-system svc/<release>-dws-admin 3000:3000 &
   curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:3000/v1.0/invoke/<release>-dws-admin/method/instances
   kill %1
   ```

### Gateway: the admin route injects the Dapr API token

With `apiGateway.enabled=true`, the admin `HTTPRoute` carries a `RequestHeaderModifier` filter
that `set`s the `dapr-api-token` header to `$env://DWS_ADMIN_DAPR_API_TOKEN` — a reference APISIX
resolves from its own environment, so the token is never a cleartext value in any manifest. `set`
(not `add`) means a client-supplied `dapr-api-token` is overwritten. The console route has no such
filter, so the admin token is never sent to the console.

> **Verified on Docker Desktop, 2026-10-31.** APISIX 3.17 resolves the environment reference, and ingress-controller 2.1.0 merges both filters into one Service `proxy-rewrite` configuration. A token-protected echo app confirmed the distinct app token reaches the app, including with a forged client header. See `openspec/changes/auth-phase-10-api-tokens/verify.md`.

**Bundled APISIX (`apisix.enabled=true`)**: wired by default in `values.yaml`, two settings that
are both required:

```yaml
apisix:
  extraEnvVars:                      # puts the variable in the pod, from the admin Dapr API token Secret
    - name: DWS_ADMIN_DAPR_API_TOKEN
      valueFrom:
        secretKeyRef:
          name: "{{ .Release.Name }}-admin-dapr-api-token"
          key: token
          optional: true             # absent Secret (auth or admin off) leaves it unset, APISIX still starts
  apisix:
    nginx:
      envs:                          # the APISIX chart's nginx.envs: lets nginx workers read it
        - DWS_ADMIN_DAPR_API_TOKEN
```

Render fails with a message naming the problem if the variable is missing from `extraEnvVars`, if
it is sourced from a different Secret than the admin Dapr API token Secret (for example after you
set `auth.apiTokens.admin.daprApi.existingSecret` and forgot to re-point APISIX — override
`apisix.extraEnvVars` with your Secret's name), or if it is absent from the nginx `envs`. These
checks apply whether or not the reference is `optional`.

The default reference is `optional: true`. The admin Dapr API token Secret only exists with
`auth.enabled=true` and `admin.enabled=true`, and the APISIX subchart cannot read those values. So
an install with auth or admin off but `apisix.enabled=true` starts APISIX with the variable unset.
Nothing reads it in that case, because there is no admin route (`apiGateway.enabled=true` requires
both). You don't have to clear these settings for such an install. If you cleared them under an
older chart version (`extraEnvVars: []`, `nginx.envs: []`), that override still works, and you
can drop it. When the Secret exists, the variable resolves as usual. Create an `existingSecret`
before APISIX starts, or restart APISIX afterwards, as for any token change. The same applies when
you turn on `auth.enabled` (or `admin.enabled`) for a release that already runs APISIX. Its pod
template does not change, so `helm upgrade` does not restart it, and it keeps running without the
token until you run `kubectl rollout restart deployment/<release>-apisix`. Until then, every
`/dws-admin` request through the Gateway gets a 401. To make APISIX fail to
start when the Secret is missing, override the entry without `optional`.

**External APISIX (`apisix.enabled=false`)**: the chart cannot render into a workload it does not
own, and nothing is added to it. You must expose the same variable the same way:

- set `DWS_ADMIN_DAPR_API_TOKEN` on the APISIX data-plane pods from the admin Dapr API token Secret
  (`<release>-admin-dapr-api-token`, or your `existingSecret`, key `token`). A Secret reference
  only works within a namespace, so if APISIX runs elsewhere, copy the Secret there (or manage
  one Secret yourself and name it in both places);
- list `DWS_ADMIN_DAPR_API_TOKEN` in APISIX's nginx `env` allow-list (`nginx_config.envs` in its
  `config.yaml`; `apisix.nginx.envs` in the APISIX Helm chart);
- restart APISIX whenever the token changes.

Without both, the Gateway sends no valid token and every `/dws-admin` request returns 401 from
the Dapr sidecar.

## Validating changes to this chart

The observability render test compares a committed fixture byte-for-byte, so it requires Helm
4.3.0, the `HELM_VERSION` pinned in `.github/workflows/helm.yml`. It rejects other Helm versions rather
than allowing them to produce an incompatible baseline.

```bash
cd charts/dws
helm lint .
helm template dws .
bash tests/values-schema-test.sh .
bash tests/api-gateway-render-test.sh .
bash tests/auth-pipeline-placement-test.sh .
bash tests/observability-render-test.sh .
bash tests/orchestrator-wiring-render-test.sh .
bash tests/image-pull-secrets-render-test.sh .
bash tests/jq-functions-render-test.sh .
bash tests/api-tokens-render-test.sh .
bash tests/schedule-time-render-test.sh .
```

`scripts/verify-console-ingress-migration.sh` (repo root) additionally rehearses the pre-Gateway
migration end to end against a real cluster in a disposable namespace; see its header comment for
prerequisites.

The gateway live script supports GW_E2E_CONTROLLER_TAG to select an available controller tag, GW_E2E_VERIFY_RESTARTS=1 to test individual pod deletion recovery, and GW_E2E_KEEP_NAMESPACE=1 to retain its disposable namespace for additional probes. Clean retained releases with the script's normal cleanup on the next run.
