## 1. dws-controller: collect undeployed versions

- [x] 1.1 Reproduce the leftover step with a failing test, and write one for an overlapping deploy
- [x] 1.2 Annotate the orchestrator Deployment with the Services of its version
- [x] 1.3 Collect versions without a Deployment in `UndeployedVersionCollector`, called by `reconcile`
- [x] 1.4 Tests for each scenario in the spec

## 2. Documentation

- [x] 2.1 `dws-controller/README.md` (remove the manual workaround) and `dws-controller/CLAUDE.md`

## 3. Validation

- [x] 3.1 Run `./mvnw spotless:check` and `./mvnw verify` in `dws-controller`
