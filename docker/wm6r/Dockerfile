# The Wangan Midnight Maximum Tune 6RR custom server (docs/wm6r/w9-remote-server.md): android/wm6rserver on a desktop
# JVM, for the app's 自定义服务器. Built by scripts/wm6r/build-server-image.sh, whose context holds nothing taken from
# the game: the server's classes without the game's messages, which the container makes at its first start from the
# deployer's own wmn6r.exe (entrypoint.sh), and no certificate, which each deployment makes for itself.
FROM eclipse-temurin:17-jdk

ARG TARGETARCH
# A mirror for Ubuntu's packages where archive.ubuntu.com cannot be reached: it takes the place of every Ubuntu source.
# Ubuntu 26.04 keeps arm64 in the main archive too, so one mirror of it (http://<mirror>/ubuntu) serves both
# architectures; ports.ubuntu.com has arm64 only. Default: the image's own sources.
ARG APT_MIRROR=
# protoc 3.25.5, the build's (wm6rserver/build.gradle.kts), from Maven Central; SHA-256 of each architecture's.
RUN set -eu; \
    case "${TARGETARCH:-amd64}" in \
        amd64) arch=x86_64; sum=d69b0a9ac8264bb3d464ae22742430943aa0a6cdf3734180af5a607c0bf8adaa ;; \
        arm64) arch=aarch_64; sum=2eba532c2dfffc55c739e579309d2d13fa248e0f804b3c0c8acfe4a73a8132ce ;; \
        *) echo "no protoc for $TARGETARCH" >&2; exit 1 ;; \
    esac; \
    if [ -n "$APT_MIRROR" ]; then \
        sed -i -E "s#https?://(archive|security|ports)\.ubuntu\.com/ubuntu(-ports)?/?#${APT_MIRROR%/}/#g" \
            /etc/apt/sources.list.d/ubuntu.sources; \
    fi; \
    apt-get update; \
    apt-get install -y --no-install-recommends python3 openssl curl ca-certificates; \
    rm -rf /var/lib/apt/lists/*; \
    curl -fsSL -o /usr/local/bin/protoc \
        "https://repo1.maven.org/maven2/com/google/protobuf/protoc/3.25.5/protoc-3.25.5-linux-$arch.exe"; \
    echo "$sum  /usr/local/bin/protoc" | sha256sum -c -; \
    chmod +x /usr/local/bin/protoc; \
    useradd --system --uid 10001 --home-dir /data wm6r; \
    mkdir -p /data; \
    chown wm6r /data

COPY app /app

LABEL org.opencontainers.image.title="wm6r-server" \
      org.opencontainers.image.source="https://github.com/evamark6/wm6r-server" \
      org.opencontainers.image.licenses="AGPL-3.0-only" \
      org.opencontainers.image.description="A custom server for the Wangan Midnight Maximum Tune 6RR Android port: mount your own game (3.05.03 JPN) at /game; nothing of the game is in the image."

ENV WM6R_DATA=/data \
    WM6R_GAME=/game \
    WM6R_PKI=/data/pki \
    WM6R_BIND=0.0.0.0 \
    WM6R_EVENTS=calendar \
    WM6R_PORT_API=1

# ALL.Net (HTTP; the game's port 80, net_redirect.c maps it), mucha (HTTPS), the game's server (HTTPS).
EXPOSE 18080 10082 9002
VOLUME /data
USER wm6r
ENTRYPOINT ["/app/entrypoint.sh"]
