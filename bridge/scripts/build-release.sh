#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
version=${1:-${VERSION:-0.10.0}}
[[ $version =~ ^[a-zA-Z0-9._+-]+$ ]] || { echo 'Invalid version' >&2; exit 1; }
mkdir -p dist
files=()
for os in linux darwin windows; do
  for arch in amd64 arm64; do
    name=kirok-bridge-$os-$arch
    if [[ $os == windows ]]; then name+=.exe; fi
    echo "Building $name ($version)"
    CGO_ENABLED=0 GOOS=$os GOARCH=$arch go build -trimpath \
      -ldflags "-s -w -X main.Version=$version" -o "dist/$name" ./cmd/bridge
    files+=("$name")
  done
done
cd dist
if command -v sha256sum >/dev/null; then
  sha256sum "${files[@]}" > SHA256SUMS
else
  shasum -a 256 "${files[@]}" > SHA256SUMS
fi
