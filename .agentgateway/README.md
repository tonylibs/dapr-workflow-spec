# DWS MCP gateway

From the repository root (Docker Desktop, or a native Docker engine in WSL; same command):

```sh
docker compose up -d
```

`../compose.yaml` runs the gateway, `opensandbox-mcp`, and the DWS OpenSandbox server (`opensandbox-server`, on `127.0.0.1:8090`; see [`execution.md`](../sandbox/code-sandbox/execution.md)). `opensandbox-mcp` starts once the server is healthy. Stop a host-process OpenSandbox server on port 8090 first.

- MCP: http://127.0.0.1:17321/mcp (`dws-gateway`)
- UI: http://127.0.0.1:17322/ui
- Compose reads `EXA_API_KEY`, `CONTEXT7_API_KEY` and `NOTION_TOKEN` from the launching environment or a Compose `--env-file` outside the repo. Do not commit keys. If a key is missing or rejected, that upstream may be unavailable; OpenSandbox needs no key.
- Exa and Context7 are remote HTTPS MCP targets, matching their entries in `../.mcp.json`: Exa at `https://mcp.exa.ai/mcp` with `x-api-key`, Context7 at `https://mcp.context7.com/mcp` with a bearer token.
- OpenSandbox: every `opensandbox_*` tool is exposed, including create, exec and file tools. The server publishes its API and each sandbox's execd port on `127.0.0.1` only and hands out `127.0.0.1:<port>` endpoints, so `opensandbox-mcp` runs as its own service on the host network (where that loopback is right) and serves MCP on this project's bridge gateway `172.31.250.1:17323`, reachable only from the engine host and its containers. agentgateway proxies it as a remote target. Neither it nor the gateway needs a workspace mount or the Docker socket; only `opensandbox-server` mounts the socket. If `172.31.250.0/24` clashes with a local network, change it in `../compose.yaml` and the `opensandbox` target in `agentgateway.yaml` together.
- The image holds only agentgateway and the package runners (`npx`, `uvx`, `python3`); `opensandbox-mcp` is fetched by `uvx` at service start, pinned in `../compose.yaml`, so the container needs outbound network. To bump it, change that pin and `docker compose up -d`. `up` always rebuilds the image (layer-cached); bump agentgateway, uv or a base image by changing tag and `@sha256:` digest in the `Dockerfile`.
- Notion: the gateway spawns Notion's self-hosted server (`npx @notionhq/notion-mcp-server`, pinned in `agentgateway.yaml`) over stdio, and it inherits `NOTION_TOKEN` from the gateway container. Create an internal integration at https://www.notion.so/profile/integrations, use its `ntn_` secret as `NOTION_TOKEN`, and share each page or database it should see with that integration (page menu → Connections). Tools are prefixed `notion_API-*`, e.g. `notion_API-post-search` and `notion_API-retrieve-page-markdown`; they differ from the hosted `mcp.notion.com` server's `notion-*` tools. That server needs browser OAuth, or an MCP token on Business/Enterprise plans, so it is not used here. Notion no longer actively maintains the self-hosted server; bump the pin deliberately.
- `docker compose stop` stops only this Compose project. `.agentgateway/` is mounted read-only as a directory, so edits to `agentgateway.yaml` are seen; run `docker compose restart agentgateway` to apply them, or `docker compose up -d` if `../compose.yaml` or the environment changed.

## Clients

| Client | Project connection |
| --- | --- |
| Claude Code | `.mcp.json`; open Claude in this checkout, approve `dws-gateway`, then `/mcp`. |
| Codex | `.codex/config.toml`; use a trusted project and check `codex mcp get dws-gateway`. |
| Antigravity | `.agents/mcp_config.json`; reopen the project if it was already open. |
| Copilot CLI | `copilot --additional-mcp-config '@.agentgateway/copilot.json'`; then `/mcp show dws-gateway`. |
| OmniGent | `dws_gateway` is the only external MCP declared by the root profiles. For a WSL launch without inherited Claude/Codex MCPs, see [the DWS-specific policy](../.omnigent/wsl/README.md#network-and-mcp-servers-claude-sdk-agents). |

Existing direct MCPs are kept for fallback and agent profiles that explicitly name them. Smoke prompt: “Use only the dws-gateway MCP server. Call `opensandbox_sandbox_list` without creating or modifying any sandbox, then report the exact tool name and whether it succeeded. Do not fall back to another connection.”
