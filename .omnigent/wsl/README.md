# Omnigent config for a local WSL/Linux host

Same orchestrator, tools, skills, and 12 sub-agents as [`../config.yaml`](../config.yaml),
which targets the agent-sandbox image (omnigent 0.21.0). Only `os_env.sandbox` differs.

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

## Unsandboxed sub-agents (`frontend-developer`, `nodejs-developer`)

omnigent 0.24's `antigravity` and `copilot` harnesses cannot install its sandbox
and reject every `os_env.sandbox.type` except `none` ("The selected harness cannot
enforce os_env.sandbox. Choose a sandbox-capable harness."). Those two agents use
`type: none`, so they run **unconfined** on the host with your user's full file
access. To confine them again, switch `executor.harness` to `claude-sdk` or `codex`
and restore the `type: auto` / `write_paths: ["."]` block the other writers use.

## Codex sub-agents (`dotnet-developer`, `go-developer`)

omnigent runs the codex harness inside its bwrap sandbox, which mounts only `/usr`,
`/lib*`, `/bin`, `/sbin` and the `codex` binary's own directory. A Homebrew/npm
install puts `codex` on `PATH` as `codex.js` (`#!/usr/bin/env node`), and
linuxbrew's `node` is not visible in the sandbox. The wrapper exits with
`/usr/bin/env: 'node': No such file or directory` and the turn fails with
`Codex app-server closed stdout`.

Point omnigent at the static native binary that ships in the same npm package
(`codex.js` only execs it), through the **`OMNIGENT_CODEX_PATH` environment
variable**. Add it to `~/.zshenv` so every shell that can start omnigent has it:

```sh
_omnigent_codex=/home/linuxbrew/.linuxbrew/lib/node_modules/@openai/codex/node_modules/@openai/codex-linux-x64/vendor/x86_64-unknown-linux-musl/bin/codex
[ -x "$_omnigent_codex" ] && export OMNIGENT_CODEX_PATH="$_omnigent_codex"
unset _omnigent_codex
```

Then restart omnigent from a new shell, because the host daemon keeps the
environment it started with and every runner inherits it:

```sh
omnigent stop
omnigent run .omnigent/wsl/config.yaml
```

To check that the running daemon has it (the first line of `host.pid` is its pid):
`tr '\0' '\n' < /proc/$(head -1 ~/.omnigent/host.pid)/environ | grep OMNIGENT_CODEX_PATH`.

A `harness.codex.command` entry in `~/.omnigent/config.yaml` is **not** enough.
In omnigent 0.24 that key is read only for CLI-side native launches
(`omnigent run --harness codex`). Sub-agent turns resolve codex in
`omnigent/inner/codex_executor.py` (`_find_codex_cli`), which checks
`OMNIGENT_CODEX_PATH` and then `PATH`. Without the variable they still get the
`codex.js` wrapper.

The path contains no version, so it survives `npm`/`brew` upgrades of `@openai/codex`.

## Keeping in sync

`agents/*/config.yaml` are copies of `../agents/*/config.yaml` with only the
`os_env.sandbox` block changed. When you edit a prompt, model, skill, or tool there,
make the same edit here.
