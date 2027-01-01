# The Docker CLI and buildx plugin (static binaries). Sandboxes get Docker Desktop's socket from
# `sandbox_binds` in opensandbox.toml, so `docker build` in a sandbox runs on Docker Desktop.
FROM docker:29.10.0-cli AS docker-cli

FROM node:24-bookworm-slim AS node

FROM golang:1.26-bookworm AS go
COPY --from=docker-cli /usr/local/bin/docker /usr/local/bin/docker
COPY --from=docker-cli /usr/local/libexec/docker/cli-plugins/docker-buildx /usr/local/libexec/docker/cli-plugins/docker-buildx

FROM eclipse-temurin:25-jdk-noble AS java-node
COPY --from=node /usr/local/ /usr/local/
COPY --from=docker-cli /usr/local/bin/docker /usr/local/bin/docker
COPY --from=docker-cli /usr/local/libexec/docker/cli-plugins/docker-buildx /usr/local/libexec/docker/cli-plugins/docker-buildx
# The Maven wrapper (./mvnw, distributionType=only-script) downloads the .tar.gz distribution when
# `unzip` is missing, then checks it against the .zip's distributionSha256Sum, so every build fails.
RUN apt-get update \
 && apt-get install -y --no-install-recommends unzip \
 && rm -rf /var/lib/apt/lists/*
