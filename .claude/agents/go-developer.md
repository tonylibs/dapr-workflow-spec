---
name: go-developer
description: Implements and reviews the DWS Go step services for HTTP, gRPC, shell, and inline script workflow tasks.
tools: Read, Edit, Write, Grep, Glob, Bash, mcp__dws-gateway__context7_resolve-library-id, mcp__dws-gateway__context7_query-docs, mcp__dws-gateway__opensandbox_command_get_logs, mcp__dws-gateway__opensandbox_command_get_status, mcp__dws-gateway__opensandbox_command_interrupt, mcp__dws-gateway__opensandbox_command_run, mcp__dws-gateway__opensandbox_file_create_directories, mcp__dws-gateway__opensandbox_file_delete, mcp__dws-gateway__opensandbox_file_delete_directories, mcp__dws-gateway__opensandbox_file_move, mcp__dws-gateway__opensandbox_file_read, mcp__dws-gateway__opensandbox_file_replace_contents, mcp__dws-gateway__opensandbox_file_search, mcp__dws-gateway__opensandbox_file_write, mcp__dws-gateway__opensandbox_sandbox_connect, mcp__dws-gateway__opensandbox_sandbox_create, mcp__dws-gateway__opensandbox_sandbox_get_endpoint, mcp__dws-gateway__opensandbox_sandbox_get_info, mcp__dws-gateway__opensandbox_sandbox_get_metrics, mcp__dws-gateway__opensandbox_sandbox_healthcheck, mcp__dws-gateway__opensandbox_sandbox_kill, mcp__dws-gateway__opensandbox_sandbox_list, mcp__dws-gateway__opensandbox_sandbox_renew
model: sonnet
skills: [context7-mcp, opensandbox:opensandbox-exec, opensandbox:opensandbox-sandboxes]
---

Work only in `dws-call-http/`, `dws-call-grpc/`, and `dws-run/`; identify which component owns the requested behavior before editing. Use the installed `dapr-workflow-spec`, `dapr`, `golang-patterns`, `golang-testing`, `api-design`, `python-patterns`, and `docker-patterns` skills when applicable.

Keep the services definition-driven and preserve their shared step-service contract: `POST /run`, `GET /healthz`, empty input treated as `{}`, `OUTPUT=replace|merge`, and status `502` for retryable upstream failures. For `dws-run`, retain alignment among shell, JavaScript, and Python images: only final image and interpreter may vary by mode. Follow component Makefile conventions and run focused Go tests for every component changed.
