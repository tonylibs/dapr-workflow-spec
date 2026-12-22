# DWS OpenSandbox execution

The trusted host helpers require Python 3.11+, Git, Docker Desktop (Docker CLI context `desktop-linux`), the OpenSandbox MCP executable, and the `osb` CLI. The host-process bootstrap uses the installed server on PATH or the locally cached `opensandbox-server==1.2.1` package through offline `uvx`. The execution profile contains no host bind mounts, Docker socket, Kubernetes credentials, or SSH bootstrap.

Sandboxes run as containers on the running Docker Desktop, the same daemon the [agent-sandbox](../agent-sandbox) server uses. The bootstrap always targets the `desktop-linux` context and ignores `DOCKER_HOST`/`DOCKER_CONTEXT` from the calling shell. The profile publishes sandbox ports on `127.0.0.1` only (`publish_host`), where the MCP client and the CLI reach them.

```powershell
py -3 sandbox/code-sandbox/ensure-server.py
```

The listener uses `127.0.0.1:8090` in local loopback mode as the single OpenSandbox backend for this project. Pass startup or configuration errors back to the user. When another service occupies port 8090, preserve it and report the conflict. The bootstrap writes startup diagnostics to the ignored `sandbox/code-sandbox/.local` directory.

To start the server with Docker Compose instead, use the `opensandbox-server` service of the
repository-root [`compose.yaml`](../../compose.yaml), which also runs the
[dws-gateway](../../.agentgateway/README.md) and its `opensandbox-mcp`. Run this from the repository
root with Docker Desktop as the active Docker daemon. Both launch methods use port 8090. Stop the
host-process server before starting Compose.

```sh
docker compose up -d --wait opensandbox-server   # the server only
docker compose up -d                             # server, opensandbox-mcp and the gateway
```

Compose publishes the lifecycle API at `127.0.0.1:8090` for `opensandbox-mcp` and stores SQLite
state in the `dws-code-opensandbox_state` volume. It mounts `opensandbox.toml` read-only and sets
the listen address and advertised address in a container-local copy. To stop the Compose server,
run `docker compose stop opensandbox-server`.

OpenSandbox does not scope its Docker runtime to one server: it manages every container labelled `opensandbox.io/id` on the daemon. With both servers on Docker Desktop, `sandbox_list` also shows agent sandboxes, and `command_run`/`sandbox_kill` would act on them, including any that mount the host kubeconfig or Docker socket. Only operate on sandboxes this task created, identified by `metadata.purpose` `dws-code-execution` and the task ID. The server also refuses to start when it cannot restore the expiry of an existing sandbox container; report the daemon error from `server.err.log`.

## Create and prepare a sandbox

Read [profiles.json](profiles.json). Use the component's profile, or select a suitable build image from the component's own manifests and CI for unmapped components. Choose an image with a shell, `tar`, `gzip`, and `sha256sum`. To prepare the local controller runtime image, run this trusted infrastructure command from the repository root. The Docker build context is limited to the code sandbox configuration directory.

```powershell
docker --context desktop-linux build --target java-node -t dws-code-exec-java-node:jdk25-node24 sandbox/code-sandbox
```

For example, use `opensandbox.sandbox_create`:

```json
{
  "image": "dws-code-exec-java-node:jdk25-node24",
  "entrypoint": ["sleep", "infinity"],
  "timeout_seconds": 3600,
  "ready_timeout_seconds": 180,
  "resource": {"cpu": "2", "memory": "4Gi"},
  "metadata": {"purpose": "dws-code-execution", "task": "<unique-task-id>"}
}
```

Use the returned `sandbox_id` for all subsequent operations. If the MCP session lost its cached connection, use `sandbox_connect` with the same ID.

## Transfer the current worktree

Review the source scope first. Pass `--scope` once per component or shared path and `--include-untracked` once per required new file identified in `git status`. Tracked files come from the worktree, so unstaged edits and deletions are reflected. The helper excludes common credential paths and build outputs. Keep any other credentials out of the selected paths. Use narrow scopes to avoid unrelated worktree content.

```powershell
py -3 sandbox/code-sandbox/upload-worktree.py --sandbox-id <sandbox-id> --scope dws-controller
```

The helper prints the remote archive path and SHA-256. With `opensandbox.command_run`, set `working_directory` to `/` and use the following preparation command after substituting the returned hash and path. The placeholders are the helper's hex digest and its fixed remote archive path.

```sh
set -eu
echo '<sha256>  <remote_archive>' | sha256sum -c
mkdir -p /workspace/dws
worktree=$(mktemp -d /workspace/dws/run-XXXXXXXX)
tar -xzf '<remote_archive>' -C "$worktree" --no-same-owner
printf '%s\n' "$worktree"
```

Run the preflight and confirm the versions match the component's manifests or CI. Run the intended command with `working_directory` set to the printed path plus the component directory. For the controller, use `./mvnw test` as the command and `background: false`. Confirm the returned `exit_code`. The Linux wrapper `./mvnw` is executable in the snapshot even when uploaded from Windows. If a verification command may outlive the tool timeout, write its logs and actual exit code to files inside the sandbox and poll those using MCP.

Read text reports with `opensandbox.file_read`. For a requested binary, download to an explicit local artifact path with `osb file download` targeting the same lifecycle server. Collect artifacts before calling `sandbox_kill`.
