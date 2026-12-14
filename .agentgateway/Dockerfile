# syntax=docker/dockerfile:1
#
# agentgateway plus the package runners its stdio MCP targets launch with:
# node/npm/npx, uv/uvx and python3. Targets are not baked in; each is fetched
# on first spawn by a pinned command in agentgateway.yaml, e.g.
# `uvx opensandbox-mcp@1.3.0 ...`. Base images are pinned by tag and digest.

FROM cr.agentgateway.dev/agentgateway:v1.8.1@sha256:d6298255637ec9712b02287d7eb097dc419dd2093b0946567714b51838b9b695 AS gateway
FROM ghcr.io/astral-sh/uv:0.13.15@sha256:9e1afff0fa28872489c48436636abdb8b81f1a7cb4ad2052e73cb28b834f0027 AS uv

FROM node:24-trixie-slim@sha256:dba4ec110a0d6a2f5c030319586a231e634325e344b80577e25f9cbf303aa6f7
RUN apt-get update \
    && apt-get install --no-install-recommends -y ca-certificates python3 \
    && rm -rf /var/lib/apt/lists/*
COPY --from=uv /uv /uvx /usr/local/bin/
COPY --from=gateway /app/agentgateway /usr/local/bin/agentgateway
# Writable home for the npm and uv caches of the non-root user.
ENV HOME=/tmp
USER 65532:65532
EXPOSE 17321 17322
ENTRYPOINT ["/usr/local/bin/agentgateway"]
# ../compose.yaml mounts .agentgateway/ read-only at /etc/dws-agentgateway.
CMD ["-f", "/etc/dws-agentgateway/agentgateway.yaml"]
