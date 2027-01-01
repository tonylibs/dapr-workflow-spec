## ADDED Requirements

### Requirement: Every function requires its sidecar's token
When the controller is configured with the name of an app token Secret, every expression function it
renders SHALL carry both of these, naming that Secret:
- the pod annotation `dapr.io/app-token-secret`, which makes the sidecar send the token;
- the container variable `APP_API_TOKEN`, as a `secretKeyRef` with key `token` and no literal value.

A deploy that runs out of time SHALL name the Secret in its failure message, because Knative does not
report that it is missing. When no Secret is configured, or its name is blank, neither SHALL be rendered. The controller SHALL NOT
read the Secret and SHALL NOT gain any permission on Secrets.

Owning component: `dws-controller`.

#### Scenario: Token configured
- **GIVEN** the app token Secret is `dws-jq-app-api-token`
- **WHEN** a site with secrets and a site without secrets are rendered
- **THEN** both pod templates have `dapr.io/app-token-secret: dws-jq-app-api-token`
- **AND** both containers have `APP_API_TOKEN` from key `token` of that Secret

#### Scenario: Token Secret missing
- **GIVEN** the configured Secret does not exist
- **WHEN** a version with a function is deployed
- **THEN** the deploy fails at the readiness deadline and its message names the Secret

#### Scenario: No token configured
- **WHEN** a site without secrets is rendered and no app token Secret is configured
- **THEN** its resources contain neither the annotation nor the variable

### Requirement: A secret-reading function is not deployed without a token
When no app token Secret is configured and a version has a site that reads `$secrets`, the controller SHALL
fail the version's deploy before it applies any resource of the version's functions. The failure SHALL use
the existing deploy-failed path, answer `422`, and name every such owner and site and the setting to
configure. A version whose sites read no secret SHALL deploy.

Owning component: `dws-controller`.

#### Scenario: Secret-reading site without a token
- **GIVEN** no app token Secret is configured
- **WHEN** a version with a plain site and a site that reads `$secrets` is deployed
- **THEN** the deploy fails with a message that names the secret-reading site and
  `DWS_JQ_APP_TOKEN_SECRET`
- **AND** no Knative Service, Configuration or Component of a function exists

#### Scenario: Plain sites without a token
- **GIVEN** no app token Secret is configured
- **WHEN** a version whose sites read no secret is deployed
- **THEN** its functions are deployed
