## ADDED Requirements

### Requirement: Expression functions get an app API token
With `auth.enabled=true` and `controller.enabled=true`, the chart SHALL provide one app API token for the
`dws-jq` expression functions, in a Secret with key `token` in the workload namespace. It SHALL be the
chart-generated `<release>-jq-app-api-token`, under the same generation, stability and non-disclosure rules
as the other tokens, or the Secret named by `auth.apiTokens.jq.appApi.existingSecret`.

The `controller` container SHALL receive the Secret's name as `DWS_JQ_APP_TOKEN_SECRET`. It SHALL NOT
receive the token, and the controller's Role SHALL NOT grant any access to Secrets. With
`auth.enabled=false` neither the Secret nor the variable SHALL be rendered.

Rendering SHALL fail when the Secret is the same as one used for another component's token.

Owning component: `charts/dws`.

#### Scenario: Auth on
- **WHEN** the chart is rendered with `auth.enabled=true`
- **THEN** the Secret `<release>-jq-app-api-token` exists with a token of at least 32 characters that
  differs from every other token
- **AND** `DWS_JQ_APP_TOKEN_SECRET` on the controller is that name
- **AND** no Role bound to the controller names `secrets`

#### Scenario: Operator-supplied Secret
- **WHEN** `auth.apiTokens.jq.appApi.existingSecret` is `my-jq-token`
- **THEN** the chart renders no `<release>-jq-app-api-token` and passes `my-jq-token` to the controller

#### Scenario: Shared with another component
- **WHEN** `auth.apiTokens.jq.appApi.existingSecret` and `auth.apiTokens.admin.appApi.existingSecret` name
  the same Secret
- **THEN** rendering fails with a message that names both settings

#### Scenario: Auth off
- **WHEN** the chart is rendered with default values
- **THEN** neither the Secret nor `DWS_JQ_APP_TOKEN_SECRET` is rendered
