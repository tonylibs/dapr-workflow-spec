FROM node:24-bookworm-slim AS node
FROM eclipse-temurin:25-jdk-noble AS java-node
COPY --from=node /usr/local/ /usr/local/
# The Maven wrapper (./mvnw, distributionType=only-script) downloads the .tar.gz distribution when
# `unzip` is missing, then checks it against the .zip's distributionSha256Sum, so every build fails.
RUN apt-get update \
 && apt-get install -y --no-install-recommends unzip \
 && rm -rf /var/lib/apt/lists/*
