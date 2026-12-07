ARG BASE_IMAGE
ARG UV_VERSION=0.13.13

# wit-bindgen-scala (Scala.js WebAssembly component bindings, e.g. scala-wasm/scala-js-env-wasmtime) has no prebuilt
# binaries: build it with a throwaway Rust toolchain on the same Ubuntu release as the base image (glibc compatibility)
FROM ubuntu:22.04 AS wit-bindgen-scala
ARG WIT_BINDGEN_SCALA_VERSION=0.1.0
ARG RUST_VERSION=1.91.1
RUN apt-get update && apt-get install -y --no-install-recommends curl ca-certificates gcc libc6-dev && \
    curl -fsSL https://sh.rustup.rs | sh -s -- -y --profile minimal --default-toolchain $RUST_VERSION && \
    /root/.cargo/bin/cargo install --locked wit-bindgen-scala --version $WIT_BINDGEN_SCALA_VERSION --root /opt/wit-bindgen-scala

FROM ghcr.io/astral-sh/uv:${UV_VERSION} AS uv

FROM $BASE_IMAGE
LABEL org.opencontainers.image.source="https://github.com/VirtusLab/community-build3"
RUN apt install -y jq
ENV PATH="/root/.local/share/coursier/bin:${PATH}"
# mill 0.11.13 is the last published version of mill available in coursier
# Pin scalafix: 0.14.7 breaks loading file: rules with parentless types
# https://github.com/scalacenter/scalafix/issues/2462
RUN curl -fLo coursier https://github.com/coursier/launchers/raw/master/coursier && \
    chmod +x coursier && \
    ./coursier install mill:0.11.13 scalafix:0.14.6 scala-cli:1.9.1 --contrib \
    && sh -c "mill --version" \
    && sh -c "scalafix --version" \
    && sh -c "scala-cli --version" && \
    (echo 'println("warmup finished")' | sh -c 'scala-cli run -S 3.7.3 - --main-class stdin_sc')

# Project dependencies
RUN apt update && apt -y install git-lfs protobuf-compiler python3 xz-utils && rm -rf /var/lib/apt/lists/*

# uv (Python projects managed by uv, e.g. dimwit-dev tests) and wit-bindgen-scala
COPY --from=uv /uv /uvx /usr/local/bin/
COPY --from=wit-bindgen-scala /opt/wit-bindgen-scala/bin/wit-bindgen-scala /usr/local/bin/
# WebAssembly component tooling used by the Scala.js Wasm linker and its tests (scala-wasm/scala-js-env-wasmtime)
ARG WASM_TOOLS_VERSION=1.264.0
ARG WASMTIME_VERSION=48.0.11
ARG WAC_VERSION=0.12.0
RUN arch=$(uname -m) && \
    curl -fsSL "https://github.com/bytecodealliance/wasm-tools/releases/download/v${WASM_TOOLS_VERSION}/wasm-tools-${WASM_TOOLS_VERSION}-${arch}-linux.tar.gz" \
      | tar -xz -C /usr/local/bin --strip-components=1 "wasm-tools-${WASM_TOOLS_VERSION}-${arch}-linux/wasm-tools" && \
    curl -fsSL "https://github.com/bytecodealliance/wasmtime/releases/download/v${WASMTIME_VERSION}/wasmtime-v${WASMTIME_VERSION}-${arch}-linux.tar.xz" \
      | tar -xJ -C /usr/local/bin --strip-components=1 "wasmtime-v${WASMTIME_VERSION}-${arch}-linux/wasmtime" && \
    curl -fsSLo /usr/local/bin/wac "https://github.com/bytecodealliance/wac/releases/download/v${WAC_VERSION}/wac-cli-${arch}-unknown-linux-musl" && \
    chmod +x /usr/local/bin/wac

RUN uv --version && wit-bindgen-scala --help > /dev/null && node --version && npm --version && \
    wasm-tools --version && wasmtime --version && wac --version

RUN java -version
COPY . /build/
