# DWS OpenSandbox execution

Running code in a sandbox needs Git, Docker Desktop (Docker CLI context `desktop-linux`), `uv`, and the OpenSandbox MCP tools (the `dws-gateway` `opensandbox_*` tools). The execution profile mounts Docker Desktop's [socket](#docker-in-a-sandbox) into every sandbox. It adds no other host bind mounts, Kubernetes credentials, or SSH bootstrap by default.

The server configuration allows one host folder to be mounted on request: `allowed_host_paths` in
[opensandbox.toml](opensandbox.toml) names `/home/tonix/projects/dapr-workflow-spec`, a checkout on
one developer's machine. A sandbox that mounts it can change or delete the files in it, including
uncommitted work. The server refuses every other host path. The steps below do not use a mount; they
[upload a snapshot](#transfer-the-current-worktree).

Sandboxes run as containers on the running Docker Desktop, the same daemon the [agent-sandbox](../agent-sandbox) server uses. The profile publishes sandbox ports on `127.0.0.1` only (`publish_host`), where the MCP client and the CLI reach them.

Start the server with the `opensandbox-server` service of the repository-root
[`compose.yaml`](../../compose.yaml), which also runs the
[dws-gateway](../../.agentgateway/README.md) and its `opensandbox-mcp`. Run this from the repository
root with Docker Desktop as the active Docker daemon. The server listens on `127.0.0.1:8090`, the
single OpenSandbox backend for this project. Pass startup or configuration errors back to the user.
When another service occupies port 8090, preserve it and report the conflict.

```sh
docker compose up -d --wait opensandbox-server   # the server only
docker compose up -d                             # server, opensandbox-mcp and the gateway
```

Compose publishes the lifecycle API at `127.0.0.1:8090` for `opensandbox-mcp` and stores SQLite
state in the `dws-code-opensandbox_state` volume. It mounts `opensandbox.toml` read-only and sets
the listen address and advertised address in a container-local copy. To stop the Compose server,
run `docker compose stop opensandbox-server`.

OpenSandbox does not scope its Docker runtime to one server: it manages every container labelled `opensandbox.io/id` on the daemon. With both servers on Docker Desktop, `sandbox_list` also shows agent sandboxes, and `command_run`/`sandbox_kill` would act on them, including any that mount the host kubeconfig or Docker socket. Only operate on sandboxes this task created, identified by `metadata.purpose` `dws-code-execution` and the task ID. The server also refuses to start when it cannot restore the expiry of an existing sandbox container; report the daemon error from `docker compose logs opensandbox-server`.

## Create and prepare a sandbox

Read [profiles.json](profiles.json). Use the component's profile, or select a suitable build image from the component's own manifests and CI for unmapped components. Choose an image with a shell and `tar`. The `java-node` and `go` profiles use local images. To prepare them, run these trusted infrastructure commands from the repository root. The Docker build context is limited to the code sandbox configuration directory.

```powershell
docker --context desktop-linux build --target java-node -t dws-code-exec-java-node:jdk25-node24 sandbox/code-sandbox
docker --context desktop-linux build --target go -t dws-code-exec-go:1.26 sandbox/code-sandbox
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

## Docker in a sandbox

`sandbox_binds` in [opensandbox.toml](opensandbox.toml) mounts `/var/run/docker.sock` into every sandbox,
so `docker` there drives Docker Desktop. Images it builds are on Docker Desktop, not in the sandbox. The
`go` and `java-node` images include the Docker CLI and buildx. For a component on another profile, run its
`docker build` in a sandbox with the `go` image.

- **The socket is full control of Docker Desktop.** A process in the sandbox can start a privileged
  container, mount host files that Docker Desktop shares, or remove any container, including the local
  cluster and other sandboxes. Do not run code in these sandboxes that you would not run on the host, and
  only change or remove images and containers that your task created.
- **`docker run -v <path>` reads `<path>` on Docker Desktop, not in the sandbox**, so the mount is empty.
  Use `docker build`, or `docker create` with `docker cp`.
- **A published port is not on the sandbox's `localhost`.** Use `host.docker.internal:<port>`.

Sandboxes get the socket when they are created. After a change to `opensandbox.toml`, recreate the server
(`docker compose up -d --force-recreate opensandbox-server`) and create a new sandbox.

## Transfer the current worktree

Use the `upload_workspace.py` script of the `opensandbox-sandboxes` skill (OpenSandbox plugin). It
uploads a snapshot, not a mount: host-path mounts do not work while the server runs in Docker. Pass
the component directory as `--workspace` to keep the upload narrow, and pass `--domain`, since the
script defaults to `localhost:8080`. Some packages' tests read files outside their own directory; their
`AGENTS.md` says so, and for those pass `--workspace .` and run from `/workspace/<package>`. Run the
script from the repository root:

```sh
uv run <opensandbox-sandboxes-skill>/scripts/upload_workspace.py \
  --sandbox-id <sandbox-id> --workspace dws-controller --domain 127.0.0.1:8090
```

It sends tracked files with their uncommitted edits, plus untracked files that git does not ignore,
and skips files whose names suggest credentials (pass `--include-sensitive` to send them). The
component's files land directly in `/workspace`. Run it again after each local edit: a re-upload
replaces only the files the last one brought, so build output in the sandbox stays. It refuses a
`/workspace` that already holds files it did not upload.

Run the preflight and confirm the versions match the component's manifests or CI. Run the intended command with `working_directory` set to `/workspace`. For the controller, use `./mvnw test` as the command and `background: false`. Confirm the returned `exit_code`. The Linux wrapper `./mvnw` is executable in the snapshot even when uploaded from Windows. If a verification command may outlive the tool timeout, write its logs and actual exit code to files inside the sandbox and poll those using MCP.

Read text reports with `opensandbox.file_read`. For a requested binary, download to an explicit local artifact path with `osb file download` targeting the same lifecycle server. Collect artifacts before calling `sandbox_kill`.
