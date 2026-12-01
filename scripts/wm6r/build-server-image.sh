#!/bin/bash
# Builds the Wangan custom server's Docker image (docker/wm6r, docs/wm6r/w9-remote-server.md) with nothing taken from
# the game in it (the red line: nothing extracted from the game leaves this machine):
#  - android/wm6rserver built here (against this machine's extracted messages, build/wm6r-proto), then its jar
#    stripped of the generated message classes (dev/wm6rport/proto, .../server/save, .../server/port), of the .proto
#    sources the protobuf plugin packs, and of this build's certificate and key (wm6r-pki/); the container makes the
#    classes from the deployer's own wmn6r.exe and its own certificate (docker/wm6r/entrypoint.sh);
#  - the SHA-256 of the extracted messages (docker/wm6r/protohash.py), for the container to check the deployer's game
#    against;
#  - a check that no jar of the image's context still holds any of it.
#   scripts/wm6r/build-server-image.sh [tag] [docker build options…]   # default tag wm6r-server:local
set -euo pipefail

REPO_DIR=$(cd "$(dirname "$0")/../.." && pwd)
TAG=${1:-wm6r-server:local}
shift || true
CONTEXT=$REPO_DIR/build/wm6r-server-image
export JAVA_HOME=${JAVA_HOME:-/opt/homebrew/opt/openjdk@17}

# docker build waits for an engine that is not running rather than failing.
if ! docker info >/dev/null 2>&1; then
    echo "build-server-image: Docker is not running (start Docker Desktop)" >&2
    exit 1
fi

(cd "$REPO_DIR/android" && ./gradlew -q :wm6rserver:installDist)

rm -rf "$CONTEXT"
mkdir -p "$CONTEXT/app/lib" "$CONTEXT/app/proto"
cp "$REPO_DIR"/android/wm6rserver/build/install/wm6rserver/lib/*.jar "$CONTEXT/app/lib/"
zip -q -d "$CONTEXT/app/lib/wm6rserver.jar" 'dev/wm6rport/proto/*' 'dev/wm6rport/server/save/*' \
    'dev/wm6rport/server/port/*' '*.proto' 'wm6r-pki/*'

# Nothing of the game's, nor this build's key, in any jar (protobuf-java's own google/protobuf/*.proto are Google's).
leaks=$(for jar in "$CONTEXT"/app/lib/*.jar; do
    unzip -Z1 "$jar" | grep -E '^(dev/wm6rport/proto/|dev/wm6rport/server/(save|port)/|wm6r-pki/)|\.proto$' |
        grep -v '^google/protobuf/' | sed "s|^|$(basename "$jar"): |" || true
done)
if [[ -n $leaks ]]; then
    echo "build-server-image: still in the image's jars:" >&2
    echo "$leaks" >&2
    exit 1
fi

# Our own message definitions (in the repository), the game's checked by hash.
cp "$REPO_DIR"/android/wm6rserver/src/main/proto/wm6r_save.proto "$REPO_DIR"/android/wm6rserver/src/main/proto/wm6r_port.proto \
    "$CONTEXT/app/proto/"
python3 -I "$REPO_DIR/docker/wm6r/protohash.py" "$REPO_DIR/build/wm6r-proto" > "$CONTEXT/app/proto.sha256"
cp "$REPO_DIR/scripts/wm6r/extract-protos.py" "$REPO_DIR/scripts/wm6r/make-pki.sh" "$REPO_DIR/docker/wm6r/protohash.py" \
    "$REPO_DIR/docker/wm6r/entrypoint.sh" "$CONTEXT/app/"
cp "$REPO_DIR/docker/wm6r/Dockerfile" "$CONTEXT/"

echo "build-server-image: context $CONTEXT ($(du -sh "$CONTEXT" | cut -f1)), messages $(cat "$CONTEXT/app/proto.sha256")"
docker build -t "$TAG" "$@" "$CONTEXT"
