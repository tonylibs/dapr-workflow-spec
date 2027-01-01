## ADDED Requirements

### Requirement: Expression functions are planned by one reusable step

Owning component: `dws-controller`.

The controller SHALL provide one pure, framework-free step that turns a list of expression sites into
the expression functions of a workflow version. Its inputs are the sites, a caller for each site, and
the secret names declared in `use.secrets`. A caller is a Dapr app ID and, optionally, a namespace. The
caller SHALL be supplied by whoever invokes the step and SHALL NOT be derived from the site's owner
path. The step SHALL NOT depend on the active compiler strategy.

A site that reads a `$secrets` name not declared in `use.secrets` SHALL be a compile error that names
the owner, the site and the secret. All such errors SHALL be collected and reported together.

#### Scenario: Caller is an input
- **GIVEN** a site owned by `guard.catch`
- **WHEN** the step is given the caller `guard` for that site
- **THEN** the function admits `guard`, not an app ID derived from `guard.catch`

#### Scenario: Undeclared secret
- **GIVEN** a site with ID `fulfillOrder.jq.from`, owner `fulfillOrder` and site `from` that reads
  `$secrets["api-token"]`, and a definition whose `use.secrets` does not list `api-token`
- **WHEN** the step runs
- **THEN** it fails with a compile error containing
  `expression site 'fulfillOrder.jq.from' (owner 'fulfillOrder', site 'from') reads $secrets name 'api-token', which is not declared in use.secrets`

#### Scenario: Every undeclared secret is reported at once
- **GIVEN** two sites that each read an undeclared secret
- **WHEN** the step runs
- **THEN** one compile error lists both

### Requirement: Each function is one Dapr-enabled Knative Service

For each expression function the controller SHALL apply one Knative Service that:
- is named after, and has as its Dapr app ID, the site's app ID;
- runs the configured `dws-jq` image as the configured `dws-jq` ServiceAccount;
- carries the version's labels plus `dws.io/step-type: jq`;
- is labelled `networking.knative.dev/visibility: cluster-local`;
- has a readiness probe on `GET /healthz` and no liveness probe.

Its env SHALL follow the `dws-jq` configuration contract:

| Variable | Value | Present |
|---|---|---|
| `JQ_EXPRESSION` | the site's expression | always |
| `JQ_VARIABLES` | the site's variables, as a JSON array in site order | when there is at least one |
| `JQ_TIMEOUT` | `5s` | always |
| `JQ_SECRET_STORE` | the version's secret store Component name | only when the site reads `$secrets` |
| `JQ_SITE` | the site's ID | always |
| `DWS_LOG_FORMAT` | the controller's configured log format | always |

The container SHALL receive every value verbatim, including `$(` and `$$`, which Kubernetes would
otherwise expand. `PORT`, `DAPR_HTTP_PORT` and `DAPR_API_TOKEN` SHALL NOT be rendered: Knative and the
Dapr injector set them. A test SHALL compare the names and value shapes with `dws-jq/testdata/contract/`.

#### Scenario: Plain site
- **GIVEN** a site with no variables and no secrets
- **WHEN** it is rendered
- **THEN** its env has neither `JQ_VARIABLES` nor `JQ_SECRET_STORE`

#### Scenario: Rendered env matches the contract fixtures
- **GIVEN** the sites described by the `dws-jq/testdata/contract/` fixtures
- **WHEN** they are rendered
- **THEN** every rendered `JQ_*` and `DWS_*` name appears in a fixture
- **AND** `JQ_EXPRESSION`, `JQ_VARIABLES` and `JQ_SITE` equal the fixture's values

#### Scenario: Functions are not workflow steps
- **WHEN** a deployed version with expression functions is read through `GET /workflows/{name}`
- **THEN** its step list does not contain the functions

### Requirement: Dapr invocation of a function is limited to its caller

Each function SHALL have exactly one Dapr Configuration, referenced by `dapr.io/config`. Its access
control SHALL deny by default and allow only `POST /run` from the caller's app ID, in the caller's
namespace, or in the version's namespace when the caller names none.

#### Scenario: Access policy
- **GIVEN** a site with caller `process-items`
- **WHEN** its Configuration is rendered for namespace `flows`
- **THEN** `accessControl.defaultAction` is `deny`
- **AND** its only policy names `process-items` in `flows`, denies by default, and allows `POST` on
  `/run`

### Requirement: A function can read only the secrets its expression names

When at least one site reads `$secrets`, the controller SHALL apply the version's secret store: a
`secretstores.kubernetes` Component named `<definition resource>-secrets`, scoped to the app IDs of the
sites that read secrets. When no site does, it SHALL NOT be created.

Every function's Configuration SHALL deny the sidecar's built-in `kubernetes` store. A function that
reads secrets SHALL also deny the version's store by default and allow exactly the names its expression
uses. The controller SHALL NOT read Secret values and SHALL NOT gain permission to read, or to grant
others permission to read, Secret objects.

#### Scenario: Site with secrets
- **GIVEN** a site that reads `$secrets["api-token"]`
- **WHEN** its Configuration is rendered
- **THEN** the version's store has `defaultAccess: deny` and `allowedSecrets: [api-token]`
- **AND** the `kubernetes` store has `defaultAccess: deny` and no allowed secrets

#### Scenario: Site without secrets
- **WHEN** a site that reads no secret is rendered
- **THEN** its Configuration denies the `kubernetes` store, and the site is not in the version store's
  scopes

### Requirement: Scale floor is one rule

The Knative `min-scale` of every expression function SHALL come from one rule in the controller. The
rule SHALL return `1` for every site until roadmap row 2.0d defines which sites are busy.

#### Scenario: Interim floor
- **WHEN** any site is rendered
- **THEN** its revision template has `autoscaling.knative.dev/min-scale: "1"`

### Requirement: A function that cannot start fails the version's deploy

The controller SHALL apply the functions before any other resource of the version, and SHALL then wait
until every function's latest revision is ready before it applies anything else or drains an older
version. One configurable timeout SHALL bound the wait for the whole version, whatever the number of
sites. Time spent reading statuses SHALL count towards it, and a status that arrives after it SHALL be
ignored. A status that describes an older generation of the Knative Service SHALL be ignored.

- A function that reports `Ready=False` for longer than a short grace period SHALL fail the deploy
  without waiting for the timeout.
- A function that is not ready when the timeout ends SHALL fail the deploy.
- The failure SHALL use the existing deploy-failed path, and its message SHALL name, for each failed
  function, the owner, the site and the reason Knative reports. For a crashed `dws-jq`, that reason is
  the end of its log. The message length SHALL be bounded.
- When a function that reads secrets is not ready at the timeout, the message SHALL also name those
  Secrets and the ServiceAccount that must be able to read them.
- A version without expression functions SHALL NOT wait.

#### Scenario: Bad expression
- **GIVEN** a function whose Knative Service reports `Ready=False` with a message that contains the
  `dws-jq` startup error
- **WHEN** the version is deployed
- **THEN** the deploy fails with a message that names the owner, the site and that error
- **AND** a deployment-failed event with the same message is published
- **AND** no resource of the version remains, its definition included, and the previous version is not
  drained

#### Scenario: Transient failure
- **GIVEN** a function that reports `Ready=False` and then `Ready=True` within the grace period
- **WHEN** the version is deployed
- **THEN** the deploy succeeds

#### Scenario: Nothing is ever reported
- **GIVEN** a function whose Knative Service never gets a `Ready` condition
- **WHEN** the version is deployed
- **THEN** the deploy fails when the timeout ends, naming the owner and the site

#### Scenario: Slow status reads
- **GIVEN** a version with 100 ready functions, whose statuses take one second each to read, and a 90 s
  timeout
- **WHEN** the version is deployed
- **THEN** the deploy fails after 90 s, naming the functions whose status was not read in time

#### Scenario: Stale status
- **GIVEN** an updated Knative Service whose status still describes the previous generation as ready
- **WHEN** the controller checks it
- **THEN** it does not count as ready

### Requirement: A failed function deploy is undone

When deploying the functions fails, the controller SHALL restore every function resource that existed
before to its previous content, and delete every one that did not. It SHALL NOT change a resource that
another deploy has replaced since. The original failure SHALL be the one reported.

#### Scenario: The new version breaks a site the running version uses
- **GIVEN** a running version with a site, and a new version whose expression for that site is invalid
- **WHEN** the new version is deployed
- **THEN** the deploy fails, and the site's Knative Service has the running version's content and labels

#### Scenario: A new site fails
- **GIVEN** a site that no deployed version has
- **WHEN** its function fails to start
- **THEN** its Knative Service and Configuration do not remain

### Requirement: A function is not taken from another deploy

A function whose name belongs to another workflow's Knative Service, to a step, the same workflow's
included, or to a Service the controller does not manage, SHALL fail the deploy before any resource is
applied, with a message that names the site and the owner. Likewise, a step whose name belongs to an
expression function SHALL fail the deploy before any resource is applied, whether or not the version has
functions. Each of these Service writes SHALL succeed only against the state that was checked, so that of
two overlapping deploys of different workflows the later write fails. When another version replaces a function during the wait, the deploy SHALL fail as
superseded and SHALL leave that version's resources unchanged.

#### Scenario: Another workflow owns the name
- **GIVEN** workflow `a` has a function `check-jq-if`
- **WHEN** workflow `b` is deployed with a site that has the same app ID
- **THEN** the deploy fails with a message that names workflow `a`, and the Service is unchanged

#### Scenario: Two workflows take the name at once
- **GIVEN** workflows `a` and `b` that both found the name `check-jq-if` free
- **WHEN** `a` writes the Service first
- **THEN** the deploy of `b` fails with a message that names `a`, and the Service of `a` is unchanged

#### Scenario: A step has the name
- **GIVEN** a running version with the step `prepareJqSet`, whose Service is `prepare-jq-set`
- **WHEN** a version of the same workflow with the site `prepare.jq.set` is deployed
- **THEN** the deploy fails, and the step's Service is unchanged

#### Scenario: A function has the name of a step
- **GIVEN** workflow `a` has a function `prepare-jq-set`
- **WHEN** workflow `b`, which has no functions, is deployed with the step `prepareJqSet`
- **THEN** the deploy fails with a message that names workflow `a`, and the Service is unchanged

#### Scenario: Superseded during the wait
- **GIVEN** a deploy that is waiting for a function
- **WHEN** the Knative Service is updated by another version and becomes ready
- **THEN** the waiting deploy fails, and neither drains nor changes the other version

### Requirement: Functions are removed with their version

Every resource created for expression functions SHALL carry the version's labels, so that collecting a
drained version, or deleting a workflow, removes its Knative Services, Configurations and secret store.

#### Scenario: Workflow deletion
- **GIVEN** a deployed version with a plain site and a secret-reading site
- **WHEN** the workflow is deleted
- **THEN** no Knative Service, Dapr Configuration or Dapr Component of that workflow remains

### Requirement: The v1 compiler plans functions only when it is switched on

The controller SHALL have a setting, off by default, that makes the v1 compiler put one expression
function per expression site into the deployment plan. The apply pass SHALL take the functions from the
plan and from nowhere else. With the setting on:
- the caller of every function SHALL be the version's orchestrator;
- the rest of the plan, the version included, SHALL be the same as with the setting off;
- every error of the expression-site finder SHALL be a compile error;
- a site that reads `$secrets` SHALL be a compile error that names the owner and the site, whether or
  not the secret is declared and whether or not an app API token is configured, until the chart pins a
  `dws-jq` release that checks the token. All such sites SHALL be reported together.

The v2 compiler SHALL NOT plan expression functions in this change.

#### Scenario: Plan shows the functions
- **GIVEN** the setting is on and a v1 definition with a `switch` condition `${ .inStock }`
- **WHEN** it is posted with `dryRun=true`
- **THEN** the plan lists one expression function with expression `.inStock`, whose caller is the
  orchestrator's app ID

#### Scenario: Planned functions are deployed
- **GIVEN** the same definition and setting
- **WHEN** it is posted
- **THEN** one `dws-jq` Knative Service exists for that site, and its access policy admits only the
  orchestrator

#### Scenario: Secret-reading site
- **GIVEN** the setting is on and a definition with two sites that read `$secrets`
- **WHEN** it is compiled
- **THEN** one compile error names both sites, and nothing is applied

### Requirement: Existing workflows are unaffected by default

With the setting off, no compiler SHALL plan expression functions or raise an expression-site error. For
a plan without functions, the plan JSON, the applied resources and their order SHALL be the same as
before.

#### Scenario: Plan JSON
- **GIVEN** the setting is off
- **WHEN** a definition that compiled before is compiled and serialized
- **THEN** the JSON has no expression-function field

### Requirement: The chart provides the image and the identity

Owning component: `charts/dws`.

The chart SHALL configure the controller with the `dws-jq` image and with a dedicated ServiceAccount,
`<fullname>-jq`, whose pull secrets are the image's override or the global list. The account SHALL have
no permissions by default. When the operator lists names in `controller.jq.secretNames`, the chart SHALL
grant the account `get` on exactly those Secrets, and nothing else. `controller.jq.v1Enabled`, `false` by
default, SHALL switch on planning in the v1 compiler.

The account's name SHALL end in `-jq` whatever the length of `<fullname>`, so that it is never another
component's account. The chart SHALL set the image only from a repository and a tag together: with
neither, the controller's own default applies, and with one of them the render SHALL fail.

#### Scenario: Default install
- **WHEN** the chart is rendered with default values
- **THEN** the `<fullname>-jq` ServiceAccount exists and no Role or RoleBinding refers to it
- **AND** the controller is not told to plan functions

#### Scenario: Planning switched on
- **WHEN** the chart is rendered with `controller.jq.v1Enabled: true`
- **THEN** the controller's env has `DWS_JQ_V1_ENABLED: "true"`

#### Scenario: Long fullname
- **WHEN** the chart is rendered with a 63-character `fullnameOverride`
- **THEN** the jq account's name differs from the task, task-override and orchestrator accounts'

#### Scenario: Reused values with only a pull Secret
- **WHEN** the chart is rendered with `controller.images.jq` holding only `imagePullSecrets`
- **THEN** the controller's env has no `DWS_IMAGES_JQ`

#### Scenario: Operator allows a Secret
- **WHEN** the chart is rendered with `controller.jq.secretNames: [api-token]`
- **THEN** a Role grants `get` on `secrets` with `resourceNames: [api-token]` and is bound only to
  `<fullname>-jq`
