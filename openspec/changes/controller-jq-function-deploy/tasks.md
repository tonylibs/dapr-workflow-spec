## 1. dws-controller: planning

- [x] 1.1 Add `ExpressionCaller`, `ExpressionFunction` and the `ExpressionFunctions.plan` factory, with
  unit tests for caller variants and for the undeclared-secret error (one and several)
- [x] 1.2 Add `expressionFunctions` to `DeploymentPlan`, empty by default and absent from JSON when
  empty; test that existing plan JSON is unchanged

- [x] 1.3 Fill `expressionFunctions` in the v1 compiler behind `dws.jq.v1-enabled`, off by default, with
  the orchestrator as caller and `$secrets` sites refused; test the plan with the switch on and off, and
  one workflow from definition to applied function

## 2. dws-controller: settings

- [x] 2.1 Add the `dws-jq` image (`DWS_IMAGES_JQ`), ServiceAccount (`DWS_JQ_SERVICE_ACCOUNT`) and
  readiness timeout (`DWS_JQ_READY_TIMEOUT`) settings, and mirror them in `k8s/` and the README

## 3. dws-controller: resources

- [x] 3.1 Extend `SidecarConfiguration` with access policy and secret scopes; existing Configurations
  render unchanged
- [x] 3.2 Add `ExpressionFunctionSynthesizer` (Knative Service, Configuration, secret store) and the
  single `min-scale` rule
- [x] 3.3 Golden tests: plain site, variables, secrets, several sites, caller variants
- [x] 3.4 Contract test against `dws-jq/testdata/contract/`

## 4. dws-controller: deploy

- [x] 4.1 Add the readiness check with grace period, deadline, stale-status rule and bounded message;
  unit tests for each scenario in the spec
- [x] 4.2 Add `ExpressionFunctionDeployer`, call it from `StackApplier.apply` before step services, and
  map its failure to an HTTP response
- [x] 4.3 Fake-cluster tests: bad expression fails the deploy and leaves the previous version alone;
  workflow deletion and version collection remove every function resource
- [x] 4.4 Leave functions out of `StackReader`'s step list
- [x] 4.5 Undo a failed function deploy; refuse a Service that another workflow owns; stop when
  superseded; test each scenario in the spec
- [x] 4.6 Deploy the functions before the version's first write; tie each Service write to the state that
  was checked; keep steps and functions from replacing each other; count status reads towards the deadline
- [x] 4.7 Run `./mvnw spotless:check` and `./mvnw verify`

## 5. charts/dws

- [x] 5.1 Add `controller.images.jq`, `controller.jq.secretNames`, the schema entries, the controller
  env, the `<fullname>-jq` ServiceAccount and its optional Role and RoleBinding
- [x] 5.2 Add `dws-jq` to `chart_release.py` and to the image overrides in `helm.yml`
- [x] 5.3 Render tests for the default and the `secretNames` case; regenerate the default-render baseline
- [x] 5.4 Run the chart gate from `AGENTS.md`
- [x] 5.5 Add `controller.jq.v1Enabled`, its schema entry and render tests
- [x] 5.6 Keep the `-jq` suffix for a long fullname, and never render an incomplete image reference

## 6. Live check

- [x] 6.1 Apply the rendered goldens to a throwaway namespace with Knative and Dapr: readiness, crash
  reason, access policy, secret scopes, missing grant, and a bad update of a running function

## 7. Documentation

- [x] 7.1 Update `RULES.md` (contract now pinned), `AGENTS.md`, `dws-controller/CLAUDE.md` and the
  roadmap rows
- [x] 7.2 Run `openspec validate controller-jq-function-deploy --type change`
