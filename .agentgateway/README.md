# DWS MCP gateway

From the repository root, with Docker Desktop and the existing DWS OpenSandbox server on port 8090:

```powershell
docker compose up -d
```

- MCP: http://127.0.0.1:17321/mcp (`dws-gateway`)
- UI: http://127.0.0.1:17322/ui
- Compose reads `EXA_API_KEY` and `CONTEXT7_API_KEY` from the launching environment or a Compose `--env-file` outside the repo. Do not commit keys. If a key is missing or rejected, that upstream may be unavailable; OpenSandbox is independent.
- The image holds only agentgateway and the package runners (`npx`, `uvx`, `python3`). Stdio targets are fetched on first spawn by the pinned command in `agentgateway.yaml` (e.g. `uvx opensandbox-mcp@1.3.0`), so the container needs outbound network; to bump one, change that pin and restart. Rebuild only to bump agentgateway, uv or a base image (tag and `@sha256:` digest in the `Dockerfile`).
- Exa and Context7 are remote HTTPS MCP targets, matching their entries in `../.mcp.json`: Exa at `https://mcp.exa.ai/mcp` with `x-api-key`, Context7 at `https://mcp.context7.com/mcp` with a bearer token. Only `web_search_exa` and `web_fetch_exa` are allowed through for Exa.
- OpenSandbox talks to the existing backend through Docker Desktop's `host.docker.internal:8090`.
- Native Docker Engine inside WSL (no Docker Desktop): run `docker compose -f compose.yaml -f compose.wsl.yaml up -d` (Compose 2.24+). The override puts the gateway on the host network, binds its listeners to `127.0.0.1` and maps `host.docker.internal` to `127.0.0.1`, because a native engine does not route to the 127.0.0.1-only publish of opensandbox-server. Do not use it with Docker Desktop, including a WSL distro using Desktop integration (`docker info` shows "Docker Desktop"): the plain command works there. No workspace mount or Docker socket is needed. The gateway exposes only `opensandbox_sandbox_list`. For DWS component builds/tests, use the direct project `opensandbox` entry with the `opensandbox-exec` skill. Both paths use the same backend on 8090; the gateway does not expose execution tools.
- Notion keeps its existing direct browser OAuth path and is not proxied by this gateway.
- `docker compose stop` stops only this Compose project. Use `docker compose up -d --build` after updating the Dockerfile. The gateway YAML is mounted read-only; use `docker compose restart agentgateway` after changing it, or recreate if the environment changed.

## Clients

| Client | Project connection |
| --- | --- |
| Claude Code | `.mcp.json`; open Claude in this checkout, approve `dws-gateway`, then `/mcp`. |
| Codex | `.codex/config.toml`; use a trusted project and check `codex mcp get dws-gateway`. |
| Antigravity | `.agents/mcp_config.json`; reopen the project if it was already open. |
| Copilot CLI | `copilot --additional-mcp-config '@.agentgateway/copilot.json'`; then `/mcp show dws-gateway`. |
| OmniGent | `dws_gateway` is the only external MCP declared by the root profiles. For a WSL launch without inherited Claude/Codex MCPs, see [the DWS-specific policy](../.omnigent/wsl/README.md#network-and-mcp-servers-claude-sdk-agents). |

Existing direct MCPs are kept for fallback and agent profiles that explicitly name them. Smoke prompt: “Use only the dws-gateway MCP server. Call `opensandbox_sandbox_list` without creating or modifying any sandbox, then report the exact tool name and whether it succeeded. Do not fall back to another connection.”
