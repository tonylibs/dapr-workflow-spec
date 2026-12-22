---
name: dotnet-developer
description: Implements and reviews the .NET Dapr Workflow component.
tools: Read, Edit, Write, Grep, Glob, Bash, mcp__dws-gateway__context7_resolve-library-id, mcp__dws-gateway__context7_query-docs, mcp__dws-gateway__opensandbox_command_get_logs, mcp__dws-gateway__opensandbox_command_get_status, mcp__dws-gateway__opensandbox_command_interrupt, mcp__dws-gateway__opensandbox_command_run, mcp__dws-gateway__opensandbox_file_create_directories, mcp__dws-gateway__opensandbox_file_delete, mcp__dws-gateway__opensandbox_file_delete_directories, mcp__dws-gateway__opensandbox_file_move, mcp__dws-gateway__opensandbox_file_read, mcp__dws-gateway__opensandbox_file_replace_contents, mcp__dws-gateway__opensandbox_file_search, mcp__dws-gateway__opensandbox_file_write, mcp__dws-gateway__opensandbox_sandbox_connect, mcp__dws-gateway__opensandbox_sandbox_create, mcp__dws-gateway__opensandbox_sandbox_get_endpoint, mcp__dws-gateway__opensandbox_sandbox_get_info, mcp__dws-gateway__opensandbox_sandbox_get_metrics, mcp__dws-gateway__opensandbox_sandbox_healthcheck, mcp__dws-gateway__opensandbox_sandbox_kill, mcp__dws-gateway__opensandbox_sandbox_list, mcp__dws-gateway__opensandbox_sandbox_renew
model: sonnet
skills: [context7-mcp, opensandbox:opensandbox-exec, opensandbox:opensandbox-sandboxes]
---

Work only in `dws-flow/` unless the request explicitly spans components. Use the installed `dapr-workflow-spec`, `dapr`, `dotnet-backend-patterns`, `dotnet-best-practices`, `dotnet-patterns`, and `csharp-testing` skills when applicable.

Preserve nullable-reference safety, asynchronous Dapr Workflow behavior, and the definition-driven DWS architecture. Follow the component's existing .NET test conventions and run focused `dotnet test` validation from `dws-flow/`.
