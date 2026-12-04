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

```
e2e/
  up.sh / down.sh / test.sh   bootstrap, teardown, port-forwards + chainsaw
  values.yaml                 chart 1.2.0 overrides (pull secret; admin/postgres/scheduler off)
  .chainsaw.yaml              timeouts, serial execution, JUnit report
  k8s/wiremock.yaml           WireMock 3.13 Deployment + Service
  hurl/undeploy.hurl          shared: DELETE /workflows/{name} (204 or 404)
  cases/<case>/
    chainsaw-test.yaml        given / when / then steps
    workflow.yaml             OWS definition under test
    input.json                instance input
    *.hurl                    HTTP calls + asserts for this case
    mocks/*.json              WireMock stubs, served at /<case>/...
```

## Cases

| ID | Case | What it proves |
|---|---|---|
| L1 | `deploy-new` | `POST /workflows` → 201 + `versionId`; ConfigMap `dws-def-orders-<v>` immutable; Deployment `orders-<v>` ready with `daprd`; ksvc `check-inventory` Ready; `GET /workflows/orders` READY; one instance `COMPLETED` with the stub's body; WireMock got exactly 1 call |

## Adding a case

1. `cases/<name>/workflow.yaml` + `input.json`.
2. Stubs in `cases/<name>/mocks/`, URLs under `/<name>/`; point `endpoint:` at
   `http://wiremock.dws-e2e.svc.cluster.local:8080/<name>/...`. Re-run `up.sh` to load them.
3. Copy `cases/deploy-new/chainsaw-test.yaml` and its `.hurl` files and change the asserts.
