#!/bin/bash
# The certificate of the app's built-in WMMT6RR server (W5, docs/wm6r/w5-server.md), made once per build machine and
# kept out of the repository (build/wm6r-pki): a self-signed CA certificate under the name of the game's trusted root
# ("NAMCO BANDAI Games Inc - NSD CA Root", RSA-1024 / SHA-1 like the original), which the server presents and the app
# writes over the game's data_jp/network/certs/v388-ca-cert.pem, so the game trusts its own server. The community
# servers do the same (Bayshore's server_wangan.crt, which OpenParrot writes there); this one has its own key.
#   scripts/wm6r/make-pki.sh [output dir]      # default build/wm6r-pki: server.crt (PEM), server.key (PKCS#8 PEM)
set -euo pipefail

REPO_DIR=$(cd "$(dirname "$0")/../.." && pwd)
OUT=${1:-$REPO_DIR/build/wm6r-pki}
[[ -s $OUT/server.crt && -s $OUT/server.key ]] && exit 0
mkdir -p "$OUT"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

SUBJECT="/C=JP/ST=Tokyo/O=NAMCO BANDAI Games Inc./OU=Network Server Department/CN=NAMCO BANDAI Games Inc - NSD CA Root"
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:1024 -out "$tmp/key.pem" 2>/dev/null
openssl req -new -x509 -sha1 -key "$tmp/key.pem" -subj "$SUBJECT" -days 36500 \
    -addext "basicConstraints=critical,CA:TRUE,pathlen:0" -out "$tmp/server.crt"
openssl pkcs8 -topk8 -nocrypt -in "$tmp/key.pem" -out "$tmp/server.key"
mv "$tmp/server.crt" "$tmp/server.key" "$OUT/"
openssl x509 -in "$OUT/server.crt" -noout -subject -enddate
