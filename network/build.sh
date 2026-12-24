#!/bin/sh
set -eu
cd "$(dirname "$0")"
export CGO_ENABLED=0 GOTOOLCHAIN=local GOENV=off
[ "$(go env GOVERSION)" = go1.27.5 ] || { echo 'Go 1.27.5 required' >&2; exit 1; }
go mod verify
go test -count=1 -mod=readonly -trimpath -tags ts_omit_logtail ./...
out=build/coredoit-tsnet-android-arm64
mkdir -p build
# tsnet uses its in-process local API for both CertPair and ListenTLS.
# Upstream omits the handler on Android. Only change the build constraint
# of these reviewed files, never mutate the shared module cache.
src="$(go list -mod=readonly -m -f '{{.Dir}}' tailscale.com)/ipn/localapi/cert.go"
echo "2aae2a120ba27e8f2b29f776a91a6e0ebb53215e345363e5fe7edd4f56e1af7c  $src" | shasum -a 256 -c -
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cp go.mod go.sum *.go "$tmp/"
# Only what the device runs. The Mac's side (engine, local, cmd, wire) stays out of the app.
for part in catalog device link local outside pair; do
  mkdir "$tmp/$part"
  cp "$part"/* "$tmp/$part/"
  rm -f "$tmp/$part"/*_test.go
done
(
  cd "$tmp"
  go mod vendor
  sed '/^\/\/go:build/s/!android && //' "$src" > vendor/tailscale.com/ipn/localapi/cert.go
  stub=vendor/tailscale.com/ipn/localapi/disabled_stubs.go
  echo "f75141b0038b1b239dd5baeddeb878580b5a008488dffc92caef20ec80f22a94  $stub" | shasum -a 256 -c -
  mv "$stub" "$stub.disabled"
  GOOS=android GOARCH=arm64 go build -mod=vendor -tags ts_omit_logtail -trimpath -buildvcs=false -ldflags='-s -w' -o coredoit-tsnet .
)
mv "$tmp/coredoit-tsnet" "$out"
shasum -a 256 "$out"
