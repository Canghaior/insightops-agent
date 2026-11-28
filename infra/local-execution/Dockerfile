ARG BASE_IMAGE=debian:bookworm-slim
FROM ${BASE_IMAGE}
RUN apt-get update \
    && apt-get install -y --no-install-recommends cmake g++ gcc make python3-pytest \
    && rm -rf /var/lib/apt/lists/*
