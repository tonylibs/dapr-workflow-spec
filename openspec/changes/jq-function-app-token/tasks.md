## 1. dws-jq

- [x] 1.1 Read `APP_API_TOKEN` in `internal/config`; add it to `testdata/contract/env-secrets.json` and the
  expected `Config`
- [x] 1.2 Require the token on `POST /run`, first, in constant time; tests for each scenario in the spec
- [x] 1.3 Fail startup when the expression reads `$secrets` and no token is set; test that no secret is read
- [x] 1.4 Update the README, `CLAUDE.md` and `k8s/knative-service.yaml`
- [x] 1.5 Run `make lint && make test`

## 2. dws-controller

- [x] 2.1 Add `dws.jq.app-token-secret` (`DWS_JQ_APP_TOKEN_SECRET`), optional, blank means unset; mirror it in
  the README and `k8s/`
- [x] 2.2 Render the annotation and the `secretKeyRef`; regenerate the goldens; test the unset case
- [x] 2.3 Extend `ExpressionFunctionContractTest` to `APP_API_TOKEN`
- [x] 2.4 Refuse a `$secrets` site without a token before any function resource is applied; fake-cluster tests
- [x] 2.5 Run `./mvnw spotless:check` and `./mvnw verify`

## 3. charts/dws

- [x] 3.1 Add `auth.apiTokens.jq.appApi`, the Secret, the controller env and the shared-Secret guard; update
  `NOTES.txt` and the README
- [x] 3.2 Extend `tests/api-tokens-render-test.sh`: name, key, no value outside the Secret, supplied Secret,
  auth off, shared Secret, no Secret permission for the controller
- [x] 3.3 Run the chart gate from `AGENTS.md`

## 4. Live check

- [x] 4.1 In a throwaway namespace with Knative and Dapr, deploy a secret-reading function from the
  controller's rendering: a direct call to the pod and to the Knative route gets `401`, the allowed caller
  through Dapr gets `200`, also with a forged header.
  Done 2026-12-30 (Knative 1.24, Dapr 1.19.1) with `secret-reading.json`: `401` on the pod IP, the
  queue-proxy port and the route; `200` for the allowed caller; `403` for another Dapr app. With the token
  Secret missing, the pod stays in `CreateContainerConfigError` and Knative reports only `Unknown`. The
  controller itself did not run in the cluster: its deadline message is covered by unit tests

## 5. Review findings (PR 264)

- [x] 5.1 `dws-jq`: fail startup on a blank or padded `APP_API_TOKEN`; close the connection on `401`, tested
  over a real connection
- [x] 5.2 `dws-controller`: pin `DWS_JQ_APP_TOKEN_SECRET` to the name the chart sets, in
  `ExpressionFunctionContractTest`
- [x] 5.3 `charts/dws`: limit the documented pod restart to the release's own functions
- [x] 5.4 Say where the docs promise protection that it needs a token and a `dws-jq` later than 0.1.0

## 6. Documentation

- [x] 6.1 Update ADR 0016 "Open risk", `RULES.md` and roadmap row 2m.2
- [x] 6.2 Run `openspec validate jq-function-app-token --type change`
