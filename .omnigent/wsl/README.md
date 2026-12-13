# Omnigent config for a local WSL/Linux host

Same orchestrator, tools, skills, and 12 sub-agents as [`../config.yaml`](../config.yaml),
which targets the agent-sandbox image (omnigent 0.21.0). Only `os_env.sandbox` and the
MCP entries under `tools:` differ (see [Network and MCP servers](#network-and-mcp-servers-claude-sdk-agents)).

## Why a separate config

omnigent 0.24+ validates every uploaded spec, including through the local server
`omnigent run` starts: `read_paths`, `write_paths` and `write_files` must be paths
relative to the workspace. Absolute paths, `~` and `..` are rejected. The
sandbox config uses `~/.config/gh`, `~/.kube-local/config` and the absolute `.git`
paths of linked worktrees, so it fails with:

```
agent os_env.sandbox.read_paths entries must be relative paths within the workspace ...
```

In this variant:

- `write_paths: ["."]` for writer agents. The checkout's `.git` is under the
  workspace, so `.` covers it. Read-only agents keep `write_paths: []`.
- `KUBECONFIG` is not passed through. On this host it lists non-local
  (production) clusters. Without it, kubectl falls back to `~/.kube/config`
  (docker-desktop).
- Host-only paths go in the host's own config instead (below).

## Run

From the repository root (the workspace is the current directory):

```sh
omnigent run .omnigent/wsl/config.yaml
```

## Host grants (`~/.omnigent/config.yaml`)

The trusted host can add absolute grants. They apply to **every** sandbox in the
session, including all sub-agents. Entries must be absolute paths, not `~`:

```yaml
runner:
  sandbox_grants:
    read_paths:
      - /home/<you>/.kube/config   # platform-deployment-developer: kubectl/helm against docker-desktop
      # - /home/<you>/.config/gh   # only if gh/copilot inside the sandbox needs gh's hosts.yml
```

The copilot harness here uses its native login (`~/.copilot`). The sandbox's
`omnigent-copilot-bootstrap.sh` workaround isn't needed, so leave the gh grant
out unless copilot fails to authenticate. If you add it, every sub-agent can read
your GitHub token.

## Turn off the conversation auto-open

An interactive `omnigent run` opens each conversation's page in a browser by
default. Python's `webbrowser` opens it with `gio open` when there is no
`xdg-open`, `wslview`, Linux browser or `$BROWSER`. `gio` has no `http` handler
there either, so it falls back to the `text/html` default, GNOME Text Editor.
That GTK4 app can't initialize Mesa under WSLg and writes to the omnigent
terminal:

```
libEGL warning: failed to get driver name for fd -1
MESA: error: ZINK: failed to choose pdev
libEGL warning: egl: failed to create dri2 screen
```

These are warnings only: the session keeps running, but they overwrite the
terminal display. Turn the auto-open off in `~/.omnigent/config.yaml`
(`omnigent run` has no `--no-open` flag):

```yaml
auto_open_conversation: false
```

Open conversations by hand at `http://127.0.0.1:6767/c/<id>`. Or, to keep the
auto-open, set `BROWSER=explorer.exe` (Windows browser) for `omnigent`. Without
`BROWSER`, an installed Linux browser would still be launched through `gio`, and
its GPU warnings would reach the terminal the same way.

## Unsandboxed sub-agents (`frontend-developer`, `nodejs-developer`)

omnigent 0.24's `antigravity` and `copilot` harnesses cannot install its sandbox
and reject every `os_env.sandbox.type` except `none` ("The selected harness cannot
enforce os_env.sandbox. Choose a sandbox-capable harness."). Those two agents use
`type: none`, so they run **unconfined** on the host with your user's full file
access. To confine them again, switch `executor.harness` to `claude-sdk` or `codex`
and restore the `type: auto` / `write_paths: ["."]` block the other writers use.

## Codex sub-agents (`dotnet-developer`, `go-developer`)

omnigent runs the codex harness inside its bwrap sandbox. Every codex turn there
failed with `Codex app-server closed stdout` (or `401 Unauthorized`) until all four
host-side fixes below were in place. Each fix addresses a separate cause:

| Symptom (runner log, `OMNIGENT_LOG_LEVEL=DEBUG`) | Cause | Fix |
|---|---|---|
| `/usr/bin/env: 'node': No such file or directory` | `codex` on `PATH` is the npm `codex.js` wrapper; linuxbrew's `node` is not mounted in the sandbox | `OMNIGENT_CODEX_PATH` → native binary |
| `failed to open memories DB … memories_1.sqlite … (code: 14)` | omnigent symlinks `~/.codex/memories_1.sqlite` into the private codex home; `~/.codex` is not writable in the sandbox, and codex opens that DB even with `features.memories=false` | `CODEX_SQLITE_HOME` → a granted directory |
| `401 Unauthorized: Missing bearer or basic authentication` | omnigent symlinks `~/.codex/auth.json` the same way; the link dangles in the sandbox (`codex login status`: "Not logged in") | read grant on `~/.codex/auth.json` |
| `Cannot validate trusted runtime: mutable hard-link alias` (any sandboxed harness) | omnigent was installed with uv's default hard links into its cache | reinstall with `--link-mode copy` |

A `harness.codex.command` entry in `~/.omnigent/config.yaml` does **not** help.
omnigent 0.24 reads that key only for CLI-side native launches
(`omnigent run --harness codex`). Sub-agent turns resolve codex in
`omnigent/inner/codex_executor.py` (`_find_codex_cli`), which checks
`OMNIGENT_CODEX_PATH` and then `PATH`.

### 1. Install omnigent with copied files

```sh
uv tool install --force --link-mode copy \
  --with 'omnigent[antigravity]' --with 'omnigent[copilot]' omnigent
```

Use `--link-mode copy` on every reinstall or upgrade. Check with
`find ~/.local/share/uv/tools/omnigent -type f -links +1 | wc -l` (must be `0`).

### 2. Host grants (`~/.omnigent/config.yaml`)

```yaml
runner:
  sandbox_grants:
    write_paths:
      - /home/<you>/.local/state/omnigent-codex-sqlite   # create it: mkdir -m 700
    read_paths:
      - /home/<you>/.codex/auth.json
```

These apply to **every** sandboxed sub-agent. All of them can then read your
codex ChatGPT token. Refreshed tokens can't be written back from inside the
sandbox, so run `codex` on the host now and then to keep `auth.json` fresh.

### 3. Daemon environment

The host daemon passes only an allowlist of variables to runners. It keeps the
environment of whichever `omnigent` command started it. Set the variables on
`omnigent` only, not globally, so your interactive `codex` keeps its state in
`~/.codex`. Add to `~/.zshrc`:

```sh
omnigent() {
  OMNIGENT_CODEX_PATH=/home/linuxbrew/.linuxbrew/lib/node_modules/@openai/codex/node_modules/@openai/codex-linux-x64/vendor/x86_64-unknown-linux-musl/bin/codex \
  CODEX_SQLITE_HOME="$HOME/.local/state/omnigent-codex-sqlite" \
  OMNIGENT_RUNNER_ENV_PASSTHROUGH=CODEX_SQLITE_HOME,CONTEXT7_API_KEY,EXA_API_KEY \
  command omnigent "$@"
}
```

`OMNIGENT_RUNNER_ENV_PASSTHROUGH` forwards `CODEX_SQLITE_HOME` (and the context7/exa
keys, see [Network and MCP servers](#network-and-mcp-servers-claude-sdk-agents))
from the CLI to the daemon and runners. The agents' `os_env.sandbox.env_passthrough: [CODEX_SQLITE_HOME]`
forwards it into the codex sandbox. The binary path contains no version, so it
survives `npm`/`brew` upgrades of `@openai/codex`.

Restart from a new terminal, or run `source ~/.zshrc` first, because a shell
opened before the edit keeps the old `omnigent()`. Then check the daemon (names
only):

```sh
omnigent stop
omnigent run .omnigent/wsl/config.yaml
tr '\0' '\n' < /proc/$(head -1 ~/.omnigent/host.pid)/environ | cut -d= -f1 \
  | grep -E 'OMNIGENT_CODEX_PATH|CODEX_SQLITE_HOME|CONTEXT7_API_KEY|EXA_API_KEY'
```

All four names must be listed. The daemon takes the environment of the
`omnigent` command that *starts* it: a reused daemon keeps its own, and a command
run through `script -c` or a non-interactive shell bypasses the wrapper.

If `omnigent stop` reports a "stale daemon record … (pid recycled)" after a
reinstall, the old daemon is still running. Stop it with `kill <pid>`.

## Network and MCP servers (`claude-sdk` agents)

### Egress is allow-listed

omnigent brokers the Claude login of `claude-sdk` agents (the orchestrator and 8
sub-agents). It then routes the sandbox through its own egress proxy and turns
off direct network access, whatever `allow_network` says. The proxy denies every
host not in `os_env.sandbox.egress_rules`, apart from the model endpoint:

```
Proxy refused to open a tunnel: 403 Forbidden           # Claude's MCP log
403 Forbidden - GET https://registry.npmjs.org/...      # npm inside the sandbox
```

`egress_rules` (`"<METHODS> <host>/<path glob>"`) require `sandbox.type:
linux_bwrap`, which is what `auto` picks on Linux. Every `claude-sdk` agent here
allows `mcp.context7.com` and `mcp.exa.ai`. Two also allow their build's package
hosts:

| Agent | Extra hosts (GET only) |
|---|---|
| `nestjs-developer` | `registry.npmjs.org` (pnpm, pinned by `packageManager`, and packages) |
| `python-developer` | `pypi.org`, `files.pythonhosted.org`; GitHub release downloads for uv's Python 3.13 (`.python-version`), which the host lacks |

Not covered:

- **Maven** (`java-spring-developer`, `quarkus-developer`). The proxy sets only
  `HTTP(S)_PROXY` and CA-bundle variables (`SSL_CERT_FILE`,
  `NODE_EXTRA_CA_CERTS`, ...). The JVM reads neither, so a Maven Central rule
  alone can't make `./mvnw` download.
- **`kubectl` to docker-desktop** (`platform-deployment-developer`). Not tested.
  The proxy intercepts TLS (it re-signs with its own CA), which is likely to
  break kubeconfig client-certificate auth. The chart's dependencies are
  vendored in `charts/dws/charts/`, so `helm template` and `helm lint` need no
  network.

`codex` sandboxes weren't checked.

### context7 and exa come from `.mcp.json`

`claude-sdk` agents use the checkout's `.mcp.json` servers, with your keys, the
same as interactive Claude Code. Four settings carry them there:

1. **Host, `~/.omnigent/config.yaml`.** Keep only these two inherited servers:

   ```yaml
   harness:
     claude-sdk:
       mcp:
         inherit: false
         allow: [context7, exa]
   ```

   omnigent passes `allowedMcpServers: [omnigent, context7, exa]` to each launch.
   That drops `notion` (browser OAuth) and `opensandbox*` (local ports), which
   can't work in the sandbox, and any MCP servers in `~/.claude.json`. Project
   config can't set this.
2. **Each agent's `egress_rules`** open the two hosts (above).
3. **Each agent's `env_passthrough: [CONTEXT7_API_KEY, EXA_API_KEY]`** gives
   `claude` the keys that `.mcp.json` headers reference.
4. **The `omnigent()` wrapper** lists both keys in
   `OMNIGENT_RUNNER_ENV_PASSTHROUGH` (see [Daemon environment](#3-daemon-environment)).
   Without that, the CLI's allowlist strips them from the daemon.

Any code a `claude-sdk` agent runs can read both keys. The egress rules limit
where it can send them.

Why not omnigent's own `tools:` MCP entries:

- omnigent 0.24 expands `${VAR}` only in operator-authored server agents, never
  in a config passed to `omnigent run`. A `'Bearer ${CONTEXT7_API_KEY}'` header
  is sent literally, and every tool call returns `Invalid API key`.
- Its keyed alternative, the server-side MCP registry, needs AWS KMS or a Vault
  server to encrypt stored keys.

The `codex`, `copilot` and `antigravity` agents don't read `.mcp.json`. They keep
an anonymous (rate-limited) omnigent `context7` entry. `exa: inherit` under
`tools:` does nothing in 0.24: non-mapping entries are skipped.

Check after a restart. On the daemon (names only):

```sh
tr '\0' '\n' < /proc/$(head -1 ~/.omnigent/host.pid)/environ | cut -d= -f1 | grep -E 'CONTEXT7|EXA'
```

In a sub-agent's Claude MCP log, under its sandbox home
(`/tmp/omnigent-osenv-*/home/.cache/claude-cli-nodejs/*/mcp-logs-context7/`),
there should be no `403` and no "unset environment variables".

## Keeping in sync

`agents/*/config.yaml` are copies of `../agents/*/config.yaml` with only the
`os_env.sandbox` and `tools:` blocks changed (see [Network and MCP servers](#network-and-mcp-servers-claude-sdk-agents)). When you edit a prompt,
model, skill, or tool there, make the same edit here.
