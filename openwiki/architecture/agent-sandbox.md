---
type: Development Environment
title: Agent sandbox and isolated code execution
description: DWS separates long-lived OpenSandbox development sessions from the mandatory, gateway-mediated sandbox profile used to build, test, or run a dws-* component.
tags: [dws, development, opensandbox, mcp, docker, kubernetes, ci]
---

# Agent sandbox and isolated code execution

DWS has **two separate OpenSandbox uses**. They share a name and some tooling, but not a
lifecycle or exposure model:

| Need | Use | What it provides |
|---|---|---|
| A long-lived remote development workspace | `sandbox/agent-sandbox/` | A Kubernetes `Sandbox` template, or an optional local Docker-backed SSH environment with persistent caches. |
| Build, test, install dependencies, or run a DWS component | `sandbox/code-sandbox/` through the DWS gateway | The required isolated execution profile for every `dws-*` component. |

This is contributor infrastructure, not the DWS workflow runtime. It therefore remains separate
from the [deployed workflow lifecycle](deployed-workflow.md), where the controller creates the
resources that execute user workflows.

## Required component-execution route

**Today.** `AGENTS.md` requires all code execution in a `dws-*` directory to go through the
`opensandbox-exec` skill and the DWS OpenSandbox MCP server. This includes builds, tests, linters,
dependency installs, scripts, and running an application. Repository inspection, documentation,
edits, trusted sandbox setup, and workspace transfer stay on the host. If the profile is
unavailable, leave component execution pending rather than running it on the host.

The supported profile is documented in `sandbox/code-sandbox/execution.md`. `compose.yaml` runs:

- `opensandbox-server` on loopback port 8090, with Docker as its runtime;
- `opensandbox-mcp` on the host network, because it must reach each sandbox's loopback-advertised
  execution endpoint; and
- `agentgateway`, which exposes the consolidated DWS MCP endpoint on loopback port 17321 and
  proxies the OpenSandbox MCP service alongside other configured targets.

<!-- openwiki: mermaid parse failed and this diagram was converted to a text fence so it does not break rendering. Fix the diagram source and restore the mermaid fence. Parser error: Parse error on line 11: ...loopback Server->>Box: create or execu Expecting '+', '-', '()', 'ACTOR', got 'box' -->
```text
sequenceDiagram
  participant Agent
  participant Gateway as DWS MCP gateway
  participant MCP as OpenSandbox MCP service
  participant Server as OpenSandbox server
  participant Box as Component sandbox

  Agent->>Gateway: opensandbox command
  Gateway->>MCP: proxy request
  MCP->>Server: lifecycle request on loopback
  Server->>Box: create or execute
  Box-->>MCP: command result
  MCP-->>Gateway: tool result
  Gateway-->>Agent: tool result
```

This flow shows the gateway-mediated route required for component code execution; the agent
should use the OpenSandbox skills to create, transfer a workspace to, execute in, and clean up a
sandbox.

The code-execution server has no default host workspace mount, Docker socket, Kubernetes
credentials, or SSH bootstrap. The normal transfer is an uploaded worktree snapshot, not a mount.
Its profile map selects a suitable image for Java, Go, Node, Python, or .NET components. Operate
only on sandboxes created for the task: the Docker runtime can list OpenSandbox containers from
other profiles as well.

### Watch out

- The server profile allows a single developer-specific host path, but the documented component
  workflow uploads a snapshot instead. A mounted worktree would permit changes to local,
  including uncommitted, files.
- A snapshot must be uploaded again after host-side edits before rerunning a check.
- Do not use the long-lived SSH sandbox as an exception to the component-execution policy.
- The code-execution server publishes lifecycle and sandbox ports on loopback. Do not expose those
  endpoints casually.

## Long-lived agent sessions

**Today.** `sandbox/agent-sandbox/` supplies a common development image and two ways to run it:

- A **cluster-hosted** `agents.x-k8s.io/v1beta1` `Sandbox` skeleton. It mounts PVC-backed Maven,
  Go-module, and pnpm-store caches at `/workspace`; its registry image, namespace, RBAC, runtime
  class, storage class, CRD version, and workspace-hydration design are deliberately deployment
  decisions, not defaults.
- A **local Docker-backed** OpenSandbox profile for remote development. It creates Docker
  containers rather than Kubernetes `Sandbox` resources, uses bridge networking, persists server
  state in SQLite, and listens on `127.0.0.1:8080`.

The shared image includes the DWS build toolchains and agent CLIs. Its SSH entrypoint can clone the
DWS repository into an empty `/workspace`, refuses to replace an unrelated checkout, generates
fresh host keys on each container start, and accepts key-only SSH. Its `start-opensandbox.ps1`
launcher injects a read-only host kubeconfig. Host Docker access is an explicit opt-in; it is
root-equivalent control of the Docker daemon and bypasses the profile's usual containment.

```mermaid
flowchart TD
  Image["Shared agent image"] --> Cluster["Kubernetes Sandbox session"]
  Image --> Local["Docker remote-development sandbox"]
  Cluster --> Caches["Persistent build-cache PVCs"]
  Local --> SSH["Key-only SSH workspace"]
  Local -. separate profile .-> Exec["Code-execution OpenSandbox server"]
  Exec --> Gateway["DWS MCP gateway"]
```

This diagram distinguishes the optional long-lived session paths from the gateway-backed profile
that executes DWS component code.

### Watch out

- Check the installed Sandbox CRD version before applying `sandbox.yaml`: the manifest is a
  template and carries an explicit version TODO.
- Do not present a placeholder storage class, image reference, service account, or workspace
  hydration method as an install default.
- Keep the local lifecycle server and SSH port on a protected local or private network. Normal use
  requires `OPENSANDBOX_SERVER_API_KEY`; the insecure mode is for a strictly local experiment.
- Treat the Docker socket mount as privileged access. Use it only for agents trusted with the host.

## CI contract

The [agent-sandbox workflow](../../.github/workflows/agent-sandbox.yml) runs when
`sandbox/agent-sandbox/` changes. It builds the image and fails on its Dockerfile smoke test; only
`main` pushes publish `ghcr.io/<owner>/dws-agent-sandbox`. It does **not** run DWS component gates
on every sandbox change.

The separately dispatchable
[agent-sandbox-components workflow](../../.github/workflows/agent-sandbox-components.yml) builds
that image from the selected ref, mounts the CI checkout, and runs gates for `dws-controller`,
`dws-orchestrator`, `dws-step`, `dws-call-http`, `dws-run`, and `dws-call-openapi`. It does not
publish an image. The component-specific verification commands remain summarized in the
[quickstart](../quickstart.md).

## Under the hood and change guide

- Change the long-lived image, session template, Docker SSH profile, or its CI under
  `sandbox/agent-sandbox/`; keep the image smoke check aligned with what the image claims to
  provide.
- Change the mandatory execution route as a coordinated update to `AGENTS.md`,
  `sandbox/code-sandbox/`, `compose.yaml`, and `.agentgateway/`. The gateway's fixed subnet and
  the OpenSandbox target address must agree.
- Preserve the execution boundary: the gateway has no workspace mount or Docker socket, while the
  OpenSandbox lifecycle service alone owns the socket.
- Validate changes using the appropriate isolated component profile and that component's own gate;
  see [quickstart](../quickstart.md) for the canonical gate list.

Sources: `AGENTS.md`, `sandbox/code-sandbox/execution.md`, `sandbox/code-sandbox/profiles.json`,
`compose.yaml`, `.agentgateway/README.md`, `sandbox/agent-sandbox/README.md`, and the two sandbox
GitHub Actions workflows.
