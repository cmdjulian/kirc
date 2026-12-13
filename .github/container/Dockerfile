# syntax=docker/dockerfile:1
# The kirc CLI image (release.yml, job container): ghcr.io/cmdjulian/kirc and docker.io/cmdjulian/kirc, linux/amd64 and
# linux/arm64. The build context holds the release binaries kirc-linux-amd64 (fully static, musl) and kirc-linux-arm64
# (glibc, --static-nolibc, needs glibc >= 2.34; GraalVM supports musl on amd64 only), so the base needs glibc:
# distroless/base, nonroot (uid 65532, HOME=/home/nonroot). The JDK trust store is compiled into the binary, so TLS needs
# no CA bundle from the image.
# COPY only, no RUN: buildx builds the arm64 variant on an amd64 runner without emulation. --chmod restores the
# executable bit that the artifact upload drops.
FROM gcr.io/distroless/base-debian13:nonroot@sha256:90ec1ffea069bc956aefca8e868eaf22db7126950e25fc63913c07a5c518ec75
ARG TARGETARCH
# `docker run -t` sets TERM=xterm (16 colors) unless the image sets it; every current terminal does 256 colors. Output is
# only colored with a TTY (-t), so piped output and --json stay plain; `-e TERM` / `-e COLORTERM=truecolor` override it.
ENV TERM=xterm-256color
# the interactive `kirc dive` switches the terminal to raw mode with the stty program, which distroless lacks: busybox's
# static musl binary picks its applet from argv[0], so copied as /usr/bin/stty it is stty (and nothing else)
COPY --from=busybox:1.37-musl@sha256:f6a95d611e0a8780fabdb2aec43e31275b2720dfefa3e41b16835bfc42454478 /bin/busybox /usr/bin/stty
COPY --chmod=0755 kirc-linux-${TARGETARCH} /usr/local/bin/kirc
ENTRYPOINT ["/usr/local/bin/kirc"]
