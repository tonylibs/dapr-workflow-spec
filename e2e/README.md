# DWS end-to-end tests (Tier 1, core engine)

Run by hand against a local cluster. Not wired into CI.
Target: Helm chart **1.2.0** (controller 2.0.0, orchestrator 0.3.0, call-http 0.2.0).

```
Chainsaw (structure, k8s asserts, reports)
  └─ script ─> Hurl (HTTP calls, JSON asserts, polling)
                 ├─ controller API   svc/dws-controller:80      -> localhost:18080
                 ├─ instance API     controller daprd :3500     -> localhost:13500
                 │                   /v1.0/invoke/<workflow>/method/workflows/...
                 └─ WireMock admin   svc/wiremock:8080          -> localhost:18081
```

## Prerequisites

| Tool | Version used |
|---|---|
| docker + kind (or any cluster via `E2E_CONTEXT`) | kind 0.30+ |
| kubectl, helm | helm 4.3.0 |
| [chainsaw](https://kyverno.github.io/chainsaw/) | 0.2.14 |
| [hurl](https://hurl.dev) | 7.1.0 |
| jq | 1.6+ |

The chart and images on `ghcr.io/tonylibs` are private. Export a GitHub user and a classic
token with `read:packages`. They are only used for `helm registry login` and the `ghcr-pull`
Secret in the test namespace; nothing is written to disk in this folder.

```sh
export GHCR_USER=<github user> GHCR_TOKEN=<token>
```

## Run

```sh
make -C e2e up                     # kind cluster dws-e2e + Knative 1.24 + Kourier + DWS 1.2.0 + WireMock
make -C e2e test                   # every case
make -C e2e test CASE=deploy-new   # one case
make -C e2e down                   # delete the kind cluster
```

Own cluster instead of kind (e.g. Docker Desktop): `E2E_CONTEXT=docker-desktop make -C e2e up`.
`down` then removes only the release and the `dws-e2e` namespace. If Dapr is already installed,
add `E2E_DAPR=external`.

Results: console output plus `e2e/reports/chainsaw-report.xml` (JUnit). On failure each case
prints controller logs, the workflow's pod logs and namespace events.

## Layout

Cases read as given / when / then. Each step name is a sentence; the mechanics live in shared
step templates, so a case folder holds only data.

```
e2e/
  up.sh / down.sh / test.sh   bootstrap, teardown, port-forwards + chainsaw
  values.yaml                 chart 1.2.0 overrides (pull secret; admin/postgres/scheduler off)
  .chainsaw.yaml              timeouts, serial execution, JUnit report
  k8s/wiremock.yaml           WireMock 3.13 Deployment + Service
  steps/                      reusable Given/When/Then steps (Chainsaw StepTemplates)
  hurl/                       the HTTP requests those steps send
  lib/                        record.sh (save a response for a Then step), hurl.sh
  cases/<case>/
    chainsaw-test.yaml        the scenario: a list of Given/When/Then sentences
    workflow.yaml             OWS definition under test
    input.json                instance input
    expected-output.json      instance output the Then step compares (exact JSON)
    mocks/*.json              WireMock stubs, served at /<case>/...
```

### Step library

| Step template | Sentence | Bindings |
|---|---|---|
| `given-no-workflow` | Given no workflow `<workflow>` is deployed | `workflow` |
| `given-fresh-mocks` | Given the external services have received no requests | `case` |
| `when-deploy` | When I deploy `<definition>` (deletes it at test end) | `workflow`, `definition`=workflow.yaml |
| `then-deploy-response` | Then it is created as a new version | `workflow`, `status`=201, `created`=true |
| `then-stack-ready` | Then its ConfigMap, orchestrator (+daprd) and step service are ready | `workflow`, `stepService` |
| `then-controller-ready` | Then the controller reports it READY | `workflow`, `stepService` |
| `when-start-instance` | When I start an instance with `<input>` | `workflow`, `input`=input.json |
| `then-instance-completed` | Then the instance completes with `<expected>` | `workflow`, `expected`=expected-output.json |
| `then-mock-called` | Then `<method> <url>` was called `<times>` time(s) | `method`, `url`, `times`=1 |

A When step saves its response under `cases/<case>/.state/` (git-ignored); the Then steps read it.
Don't name a binding `step`, `test` or `namespace`: Chainsaw reserves those.

## Cases

| ID | Case | What it proves |
|---|---|---|
| L1 | `deploy-new` | `POST /workflows` → 201 + `versionId`; ConfigMap `dws-def-orders-<v>` immutable; Deployment `orders-<v>` ready with `daprd`; ksvc `check-inventory` Ready; `GET /workflows/orders` READY; one instance `COMPLETED` with the stub's body; WireMock got exactly 1 call |

## Adding a case

1. `cases/<name>/workflow.yaml` + `input.json`.
2. Stubs in `cases/<name>/mocks/`, URLs under `/<name>/`; point `endpoint:` at
   `http://wiremock.dws-e2e.svc.cluster.local:8080/<name>/...`. Re-run `up.sh` to load them.
3. Copy `cases/deploy-new/chainsaw-test.yaml`, set the test-level bindings and pick sentences
   from the step library. Add a new template under `steps/` only for a sentence that is missing.
