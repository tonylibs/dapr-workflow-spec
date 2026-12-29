## 1. dws-controller: planning

- [ ] 1.1 Add `ExpressionCaller`, `ExpressionFunction` and the `ExpressionFunctions.plan` factory, with
  unit tests for caller variants and for the undeclared-secret error (one and several)
- [ ] 1.2 Add `expressionFunctions` to `DeploymentPlan`, empty by default and absent from JSON when
  empty; test that existing plan JSON is unchanged

## 2. dws-controller: settings

- [ ] 2.1 Add the `dws-jq` image (`DWS_IMAGES_JQ`), ServiceAccount (`DWS_JQ_SERVICE_ACCOUNT`) and
  readiness timeout (`DWS_JQ_READY_TIMEOUT`) settings, and mirror them in `k8s/` and the README

## 3. dws-controller: resources

- [ ] 3.1 Extend `SidecarConfiguration` with access policy and secret scopes; existing Configurations
  render unchanged
- [ ] 3.2 Add `ExpressionFunctionSynthesizer` (Knative Service, Configuration, secret store) and the
  single `min-scale` rule
- [ ] 3.3 Golden tests: plain site, variables, secrets, several sites, caller variants
- [ ] 3.4 Contract test against `dws-jq/testdata/contract/`

## 4. dws-controller: deploy

- [ ] 4.1 Add the readiness check with grace period, deadline, stale-status rule and bounded message;
  unit tests for each scenario in the spec
- [ ] 4.2 Add `ExpressionFunctionDeployer`, call it from `StackApplier.apply` before step services, and
  map its failure to an HTTP response
- [ ] 4.3 Fake-cluster tests: bad expression fails the deploy and leaves the previous version alone;
  workflow deletion and version collection remove every function resource
- [ ] 4.4 Leave functions out of `StackReader`'s step list
- [ ] 4.5 Run `./mvnw spotless:check` and `./mvnw verify`

## 5. charts/dws

- [ ] 5.1 Add `controller.images.jq`, `controller.jq.secretNames`, the schema entries, the controller
  env, the `<fullname>-jq` ServiceAccount and its optional Role and RoleBinding
- [ ] 5.2 Add `dws-jq` to `chart_release.py` and to the image overrides in `helm.yml`
- [ ] 5.3 Render tests for the default and the `secretNames` case; regenerate the default-render baseline
- [ ] 5.4 Run the chart gate from `AGENTS.md`

## 6. Documentation

- [ ] 6.1 Update `RULES.md` (contract now pinned), `AGENTS.md`, `dws-controller/CLAUDE.md` and the
  roadmap rows
- [ ] 6.2 Run `openspec validate controller-jq-function-deploy --type change`
