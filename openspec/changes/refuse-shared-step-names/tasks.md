## 1. dws-controller: ownership of step Services

- [x] 1.1 Reproduce the takeover with failing tests: a second workflow's deploy and delete
- [x] 1.2 Extend `ServiceOwners.refuseStep` to other workflows and unmanaged Services; check every step
  name in `StackApplier.requireStepNamesFree` and again at the write
- [x] 1.3 Rename `ExpressionFunctionConflictException` and its mapper to `ServiceConflictException`
- [x] 1.4 Tests for each scenario in the spec: deploy, redeploy, delete, unmanaged Service, earlier
  takeover, overlapping deploys, and the `409` body over HTTP

## 2. Documentation

- [x] 2.1 `dws-controller/README.md`, `dws-controller/CLAUDE.md`, `AGENTS.md`, and ADR 0017

## 3. Validation

- [x] 3.1 Run `./mvnw spotless:check` and `./mvnw verify` in `dws-controller`
