## MODIFIED Requirements

### Requirement: Deploy-time configuration contract
`dws-jq` SHALL read its configuration only from these environment variables:
- `JQ_EXPRESSION`: required.
- `JQ_VARIABLES`: a JSON array of variable names. Default `[]`.
- `JQ_TIMEOUT`: a Go duration greater than zero. Default `5s`.
- `JQ_SECRET_STORE`: required when the expression references `$secrets`.
- `JQ_SITE`: default `dws-jq`.
- `PORT`: default `8080`.
- `DAPR_HTTP_PORT`: default `3500`.
- `DAPR_API_TOKEN`: optional.
- `APP_API_TOKEN`: required when the expression references `$secrets`, otherwise optional. When set, it
  MUST NOT be blank and MUST NOT start or end with whitespace.
- `DWS_LOG_FORMAT`: optional.

Each variable name MUST match `^[A-Za-z_][A-Za-z0-9_]*$`, MUST be unique, and MUST NOT be `secrets`,
`ENV` or `__loc__`.

The names SHALL be pinned by fixtures under `dws-jq/testdata/contract/`. The package tests SHALL fail
in either of these cases:
- the loader reads a name that no fixture contains;
- a fixture contains a name the loader does not read.

Owning component: `dws-jq`.

#### Scenario: Minimal configuration loads with defaults
- **WHEN** only `JQ_EXPRESSION='.'` is set
- **THEN** the configuration has no variables, a 5 s time limit, site `dws-jq`, port `8080` and no secret store

#### Scenario: Invalid variable list fails startup
- **WHEN** `JQ_VARIABLES` is `["item","item"]`, `["secrets"]`, `["1x"]` or not a JSON array of strings
- **THEN** the process logs one structured error naming `JQ_VARIABLES` and the reason, and exits non-zero without serving

#### Scenario: Non-positive time limit fails startup
- **WHEN** `JQ_TIMEOUT` is `0s`, `-1s` or `soon`
- **THEN** the process logs one structured error naming `JQ_TIMEOUT` and exits non-zero

#### Scenario: Unusable app token fails startup
- **WHEN** `APP_API_TOKEN` is set but empty or blank, or has leading or trailing whitespace, whether or not
  the expression reads `$secrets`
- **THEN** the process logs one structured error that names `APP_API_TOKEN` and not its value, and exits
  non-zero without serving

#### Scenario: Contract fixtures and loader agree
- **WHEN** the package tests run
- **THEN** every fixture in `testdata/contract/` loads successfully
- **AND** the set of names the loader reads equals the union of fixture keys

## ADDED Requirements

### Requirement: POST /run accepts only calls from the function's own sidecar
When `APP_API_TOKEN` is set, `POST /run` SHALL answer `401` with
`{"error":"unauthorized"}` unless the request's `dapr-api-token` header equals that value. The check SHALL
run before readiness is considered and before the body is read. The comparison SHALL take constant time.
A missing and a wrong token MUST get the same response. The response SHALL be sent without waiting for the
rest of the request body, and the connection SHALL be closed.

`GET /healthz` SHALL NOT require the token. When `APP_API_TOKEN` is unset, `POST /run` SHALL NOT
check the header.

Neither the configured nor the supplied token SHALL appear in a response or a log record.

Owning component: `dws-jq`.

#### Scenario: Call through the sidecar
- **GIVEN** `APP_API_TOKEN` is set
- **WHEN** `POST /run` carries the same value in `dapr-api-token`
- **THEN** the expression is evaluated and the response is `200`

#### Scenario: Direct call
- **GIVEN** `APP_API_TOKEN` is set
- **WHEN** `POST /run` has no `dapr-api-token` header, an empty one, or a wrong one
- **THEN** the response is `401` and the expression is not evaluated
- **AND** the log has one `WARN` record that names the site and contains neither token

#### Scenario: Refused before anything else
- **GIVEN** `APP_API_TOKEN` is set and the function is still starting
- **WHEN** `POST /run` arrives without the token
- **THEN** the response is `401`, not `503`, and the body is not read

#### Scenario: Incomplete body
- **GIVEN** `APP_API_TOKEN` is set
- **WHEN** a client without the token announces a body and does not send all of it
- **THEN** it gets `401` at once and the connection is closed

#### Scenario: Probes stay open
- **GIVEN** `APP_API_TOKEN` is set
- **WHEN** `GET /healthz` arrives without the token
- **THEN** the response is `200` or `503` according to readiness

#### Scenario: No token configured
- **GIVEN** `APP_API_TOKEN` is unset and the expression reads no secret
- **WHEN** `POST /run` arrives without the header
- **THEN** the expression is evaluated

### Requirement: Secrets are never served without the token
When the expression references `$secrets` and `APP_API_TOKEN` is unset, `dws-jq` SHALL fail
startup: it SHALL write one structured error record that names `APP_API_TOKEN`, the site and the
expression, and exit non-zero without listening and without reading a secret.

Owning component: `dws-jq`.

#### Scenario: Secret-reading expression without a token
- **WHEN** `JQ_EXPRESSION` is `$secrets.a`, `JQ_SECRET_STORE` is set and `APP_API_TOKEN` is unset
- **THEN** the process exits non-zero with one error record naming `APP_API_TOKEN`
- **AND** the sidecar receives no request
