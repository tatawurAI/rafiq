#!/usr/bin/env bash
# Makes a throwaway CA and a server certificate for `localhost`, for smoke-testing scripts/perf on an emulator.
# Usage: make-test-ca.sh <output folder>
# Build the benchmark app with -Prafiq.perfCa=<folder>/ca.pem so it trusts this CA, then start the fake bridge with
# --cert <folder>/server.pem --key <folder>/server.key. The key never leaves your machine and is not in the repo.
set -euo pipefail
out="${1:?Usage: make-test-ca.sh <output folder>}"
mkdir -p "$out"
cd "$out"
openssl req -x509 -newkey rsa:2048 -nodes -days 30 -subj "/CN=rafiq perf test CA" \
  -keyout ca.key -out ca.pem >/dev/null 2>&1
openssl req -newkey rsa:2048 -nodes -subj "/CN=localhost" -keyout server.key -out server.csr >/dev/null 2>&1
printf 'subjectAltName=DNS:localhost,IP:127.0.0.1\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n' > ext.cnf
openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 30 -extfile ext.cnf \
  -out server.pem >/dev/null 2>&1
chmod 600 ca.key server.key
echo "Wrote $out/ca.pem, $out/server.pem and $out/server.key"
