# Build host for compiling Code - OSS into a vscode-reh-web server tree.
#
# Linux, not macOS: @vscode/ripgrep's postinstall branches on os.platform() and
# node-gyp picks its flavour from the host, so a macOS shell produces a tree that
# cannot run on the device.
#
# Left at the host's own architecture on purpose. Our target is
# vscode-reh-web-linux-arm64, so on an arm64 machine this builds natively and the
# remote/ native modules (which remote/.npmrc forces to build_from_source) need
# no qemu at all. Microsoft's own pipeline reaches for multiarch/qemu-user-static
# precisely because it builds arm64 on x64; we can skip that whole layer.
#
# The base image is pinned by digest, for the reason the Node tarball below is:
# a tag is whatever the registry serves that day, and this image compiles every
# server tree an APK ships. To move it, read the index digest the tag names now
# (`docker buildx imagetools inspect ubuntu:24.04`) and replace the one here.
FROM ubuntu:24.04@sha256:9c7f200c07e3d4a03e7249d2c16bf66a51120fb876aa2242cf31451412543289

ENV DEBIAN_FRONTEND=noninteractive

# Matches .nvmrc at the VS Code tag being built: the Node this build host runs.
# The Node that ends up on the device is Termux's nodejs-lts (download-node.sh),
# which has to match the tag's remote/package.json nativeBuild.target in the
# major. Read both at the tag rather than assuming.
ARG NODE_VERSION=24.22.3

# Matches packageManager in root package.json at the VS Code tag being built.
# pnpm 12's wrapper package resolves its native binary from @pnpm/exe.linux-<arch>,
# so pin both the wrapper and the per-architecture executable tarball for offline
# installation.
ARG PNPM_VERSION=12.16.0
ARG PNPM_SHA256=27711dcf64784549d4d617fcc114062e25c2b5d49d5ee53fede8895541967670
ARG PNPM_EXE_SHA256_ARM64=723fdc3b7fd07b76491babf49bbd6aca645a720509ca8007e0eb81f7ff82ebbf
ARG PNPM_EXE_SHA256_X64=b5485196241eb63259c9083384769ed1c011fdd14367ea22d44d9cc26f405a9d

RUN apt-get update && apt-get install -y --no-install-recommends \
        build-essential \
        ca-certificates \
        curl \
        git \
        jq \
        libkrb5-dev \
        libsecret-1-dev \
        libx11-dev \
        libxkbfile-dev \
        pkg-config \
        python3 \
        python3-setuptools \
        xz-utils \
    && rm -rf /var/lib/apt/lists/*

# What node-v$NODE_VERSION-linux-<arch>.tar.xz must hash to, one per build
# architecture this file accepts. Pinned here rather than read from the
# SHASUMS256.txt beside the tarball, because a file fetched from the same host
# as the tarball attests nothing the host could not also change. Moving
# NODE_VERSION means replacing both, from the release's SHASUMS256.txt; the
# arm64 one is the digest download-npm.sh pins while the two versions agree.
ARG NODE_SHA256_ARM64=6e51a2ada00f0011cc266f65d98922b403d7ad88f809ca2aa615a5fe1ce6e86c
ARG NODE_SHA256_X64=4f2b175a6d53a5c617a80dba2676238a0688cef28c6da4eba35c7d844e66fcfb

# Checked against the digest pinned above rather than piped straight into tar.
# download-npm.sh and build-native-addons.sh hold their nodejs.org artifacts to
# the same bar, and this one has further reach than either: it is the Node that
# compiles the server tree every APK ships, so a tampered host runtime is baked
# into the output rather than confined to a build step.
#
# An empty digest is refused before sha256sum sees it, so a build argument
# cleared by mistake fails closed rather than comparing against nothing.
RUN set -eux; \
    case "$(dpkg --print-architecture)" in \
        arm64) node_arch=arm64; node_sha256="$NODE_SHA256_ARM64"; pnpm_exe_sha256="$PNPM_EXE_SHA256_ARM64" ;; \
        amd64) node_arch=x64; node_sha256="$NODE_SHA256_X64"; pnpm_exe_sha256="$PNPM_EXE_SHA256_X64" ;; \
        *) echo "unsupported build arch: $(dpkg --print-architecture)" >&2; exit 1 ;; \
    esac; \
    test -n "$node_sha256"; \
    test -n "$PNPM_SHA256"; \
    test -n "$pnpm_exe_sha256"; \
    tarball="node-v${NODE_VERSION}-linux-${node_arch}.tar.xz"; \
    pnpm_tarball="pnpm-${PNPM_VERSION}.tgz"; \
    pnpm_exe_tarball="exe.linux-${node_arch}-${PNPM_VERSION}.tgz"; \
    cd /tmp; \
    curl -fsSL -o "$tarball" "https://nodejs.org/dist/v${NODE_VERSION}/$tarball"; \
    echo "$node_sha256  $tarball" | sha256sum -c -; \
    tar -xJf "$tarball" -C /usr/local --strip-components=1; \
    rm -f "$tarball"; \
    curl -fsSL -o "$pnpm_exe_tarball" "https://registry.npmjs.org/@pnpm/exe.linux-${node_arch}/-/$pnpm_exe_tarball"; \
    echo "$pnpm_exe_sha256  $pnpm_exe_tarball" | sha256sum -c -; \
    curl -fsSL -o "$pnpm_tarball" "https://registry.npmjs.org/pnpm/-/$pnpm_tarball"; \
    echo "$PNPM_SHA256  $pnpm_tarball" | sha256sum -c -; \
    npm install -g --offline --omit=optional "./$pnpm_exe_tarball"; \
    npm install -g --offline --omit=optional "./$pnpm_tarball"; \
    rm -f "$pnpm_exe_tarball" "$pnpm_tarball"; \
    node --version; \
    npm --version; \
    pnpm --version

# gulp is invoked with --max-old-space-size=8192 by VS Code's own npm script, so
# the container needs headroom well above the default.
ENV NODE_OPTIONS=--max-old-space-size=8192

WORKDIR /work
CMD ["/bin/bash"]
