# Files

- [Agent sandbox and isolated code execution](agent-sandbox.md) - DWS separates long-lived OpenSandbox development sessions from the mandatory, gateway-mediated sandbox profile used to build, test, or run a dws-* component.
- [Console OIDC login](console-auth.md) - How dws-console performs additive browser OIDC Authorization Code plus PKCE login against a configured provider, including Helm Dex defaults and the deferred bundled-provider acceptance gap.
- [Deployed workflow lifecycle](deployed-workflow.md) - How DWS compiles a workflow definition into Kubernetes resources and runs it through a pinned, generic Dapr Workflow interpreter.
- [DWS jq expression service](dws-jq.md) - Contract and operational limits for dws-jq, the Go service that evaluates one deployment-fixed jq expression with startup validation, scoped secret reads, and a documented gojq dialect.
- [DWS Flow workflow host](flow-host.md) - Runtime and contract for dws-flow, the .NET Dapr Workflow host that loads one immutable flow-node definition and sequences its child tasks.
- [Helm chart packaging](helm-chart-roadmap.md) - How the charts/dws Helm application chart installs DWS control-plane services and optional infrastructure, including the disabled-by-default Dex identity provider, and how chart changes are verified and released.
- [OWS DSL feature roadmap](roadmap.md) - Gap analysis of Open Workflow Spec DSL 1.0 coverage against the current controller/orchestrator implementation, phased into build order.
