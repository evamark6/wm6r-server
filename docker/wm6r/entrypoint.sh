#!/bin/bash
# The custom server's start in its container (docker/wm6r/Dockerfile, docs/wm6r/w9-remote-server.md):
#  1. the server's certificate, made once into the data volume (make-pki.sh): every deployment its own;
#  2. the game's message classes, made once from the deployer's own wmn6r.exe (the image holds nothing of the
#     game's): extracted, checked against the version the server was built for (proto.sha256), compiled, kept in the
#     data volume by that hash;
#  3. the server (Wm6rServer: WM6R_* from the image's environment, docs/wm6r/w9-remote-server.md).
set -euo pipefail

GAME=${WM6R_GAME:-/game}
DATA=${WM6R_DATA:-/data}
PKI=${WM6R_PKI:-$DATA/pki}
export WM6R_GAME=$GAME WM6R_DATA=$DATA WM6R_PKI=$PKI

if [[ ! -f $GAME/wmn6r.exe ]]; then
    echo "wm6r-server: no $GAME/wmn6r.exe: mount your own game (3.05.03) there, read-only (-v <game>:$GAME:ro)" >&2
    exit 1
fi

mkdir -p "$DATA/cache"
/app/make-pki.sh "$PKI" >/dev/null
echo "wm6r-server: certificate $(openssl x509 -in "$PKI/server.crt" -noout -fingerprint -sha256 | cut -d= -f2)"

expected=$(cat /app/proto.sha256)
classes=$DATA/cache/protos-$expected.jar
if [[ ! -s $classes ]]; then
    echo "wm6r-server: making the game's message classes from $GAME/wmn6r.exe (once)"
    tmp=$(mktemp -d)
    trap 'rm -rf "$tmp"' EXIT
    python3 -I /app/extract-protos.py "$GAME/wmn6r.exe" "$tmp/proto" >/dev/null
    found=$(python3 -I /app/protohash.py "$tmp/proto")
    if [[ $found != "$expected" ]]; then
        echo "wm6r-server: $GAME/wmn6r.exe has other messages than the version this server is built for" \
            "(3.05.03 JPN): $found, not $expected" >&2
        exit 1
    fi
    cp /app/proto/*.proto "$tmp/proto/"
    mkdir "$tmp/java" "$tmp/classes"
    protoc -I"$tmp/proto" --java_out="$tmp/java" "$tmp"/proto/*.proto
    find "$tmp/java" -name '*.java' > "$tmp/sources"
    protobuf=(/app/lib/protobuf-java-*.jar)
    javac -nowarn -encoding UTF-8 --release 17 -cp "${protobuf[0]}" -d "$tmp/classes" @"$tmp/sources"
    jar cf "$classes.tmp" -C "$tmp/classes" .
    mv "$classes.tmp" "$classes"
    rm -rf "$tmp"
    trap - EXIT
fi

exec java ${JAVA_OPTS:-} -cp "/app/lib/*:$classes" dev.wm6rport.server.MainKt
