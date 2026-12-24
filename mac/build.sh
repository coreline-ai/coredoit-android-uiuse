#!/bin/sh
# Builds "Coredoit Android Use.app" for this kind of Mac into mac/build/, signed with a certificate that is made once and
# kept outside the project. No Apple account. macOS knows a new version by this certificate: with another one the owner
# has to allow the local network again.
set -eu
cd "$(dirname "$0")"
root=$(cd .. && pwd)
id=com.coredoit.android-use.mac
name='Coredoit Android Use'
version=$(sed -n 's/^version: *\([0-9.]*\)+\([0-9]*\).*/\1/p' "$root/pubspec.yaml")
number=$(sed -n 's/^version: *\([0-9.]*\)+\([0-9]*\).*/\2/p' "$root/pubspec.yaml")
[ -n "$version" ] && [ -n "$number" ]
export CGO_ENABLED=0 GOTOOLCHAIN=local GOENV=off
[ "$(go env GOVERSION)" = go1.27.5 ] || { echo 'Go 1.27.5 required' >&2; exit 1; }

mkdir -p build
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
app="$tmp/$name.app"
mkdir -p "$app/Contents/MacOS" "$app/Contents/Helpers" "$app/Contents/Resources" "$tmp/icon.iconset"

(cd "$root/network" && for part in coredoit-engine coredoit-mcp; do
  GOOS=darwin go build -mod=readonly -tags ts_omit_logtail -trimpath -buildvcs=false -ldflags='-s -w' -o "$app/Contents/Helpers/$part" "./cmd/$part"
done)
swift build -c release --product Coredoit --scratch-path "${SWIFT_SCRATCH:-$PWD/.build}" >&2
cp "${SWIFT_SCRATCH:-$PWD/.build}/release/Coredoit" "$app/Contents/MacOS/Coredoit"
swift icon.swift "$tmp/icon.iconset"
iconutil -c icns -o "$app/Contents/Resources/AppIcon.icns" "$tmp/icon.iconset"

cat > "$app/Contents/Info.plist" <<P
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleIdentifier</key><string>$id</string>
<key>CFBundleName</key><string>$name</string>
<key>CFBundleDisplayName</key><string>$name</string>
<key>CFBundleExecutable</key><string>Coredoit</string>
<key>CFBundleIconFile</key><string>AppIcon</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleInfoDictionaryVersion</key><string>6.0</string>
<key>CFBundleDevelopmentRegion</key><string>ko</string>
<key>CFBundleLocalizations</key><array><string>ko</string></array>
<key>CFBundleShortVersionString</key><string>$version</string>
<key>CFBundleVersion</key><string>$number</string>
<key>LSMinimumSystemVersion</key><string>14.0</string>
<key>LSMultipleInstancesProhibited</key><true/>
<key>NSPrincipalClass</key><string>NSApplication</string>
<key>NSHighResolutionCapable</key><true/>
<key>NSLocalNetworkUsageDescription</key><string>같은 Wi-Fi에 있는 내 Android 기기를 찾아 연결합니다.</string>
<key>NSBonjourServices</key><array><string>_coredoit-use._tcp</string></array>
</dict></plist>
P
plutil -lint -s "$app/Contents/Info.plist"

# The certificate, in a keychain file of its own. The login keychain and the list of keychains stay as they are.
keep="${COREDOIT_SIGN:-$HOME/Library/Application Support/Coredoit/sign}"
keys="$keep/sign.keychain-db"
if [ ! -e "$keep/password" ]; then
  (umask 077 && mkdir -p "$keep")
  chmod 700 "$keep"
  # Left over from a first run that was interrupted: without its password it is of no use.
  [ ! -e "$keys" ] || mv "$keys" "$keys.unfinished-$(date +%s)"
  (
    umask 077
    /usr/bin/openssl rand -hex 24 > "$tmp/password"
    word=$(cat "$tmp/password")
    printf '%s\n' '[req]' 'distinguished_name=dn' 'x509_extensions=v3' 'prompt=no' '[dn]' 'CN=Coredoit Android Use (self-signed)' '[v3]' \
      'basicConstraints=critical,CA:false' 'keyUsage=critical,digitalSignature' 'extendedKeyUsage=critical,codeSigning' > "$tmp/c.cnf"
    /usr/bin/openssl req -x509 -newkey rsa:2048 -nodes -keyout "$tmp/k.pem" -out "$tmp/c.pem" -days 7300 -config "$tmp/c.cnf" 2>/dev/null
    /usr/bin/openssl pkcs12 -export -inkey "$tmp/k.pem" -in "$tmp/c.pem" -out "$tmp/id.p12" -passout "file:$tmp/password"
    security create-keychain -p "$word" "$keys"
    security set-keychain-settings "$keys"
    security unlock-keychain -p "$word" "$keys"
    security import "$tmp/id.p12" -k "$keys" -P "$word" -T /usr/bin/codesign >/dev/null
    rm -f "$tmp/k.pem" "$tmp/id.p12"
    security set-key-partition-list -S apple-tool:,apple:,codesign: -s -k "$word" "$keys" >/dev/null 2>&1
    mv "$tmp/password" "$keep/password" # last: with it the folder is complete
  )
  echo "New signing certificate in $keep. Keep a copy of this folder." >&2
fi
security unlock-keychain -p "$(cat "$keep/password")" "$keys"
who=$(security find-identity -p codesigning "$keys" | grep -oE '[0-9A-F]{40}' | head -1)
[ -n "$who" ]
# codesign only looks into listed keychains. A home of its own has a list of its own.
mkdir -p "$tmp/home/Library/Preferences"
HOME="$tmp/home" security list-keychains -d user -s "$keys"
sign() { HOME="$tmp/home" /usr/bin/codesign -f -o runtime --timestamp=none -s "$who" "$@" 2>&1 | grep -v 'replacing existing signature' >&2 || true; }
sign -i "$id.engine" "$app/Contents/Helpers/coredoit-engine"
sign -i "$id.mcp" "$app/Contents/Helpers/coredoit-mcp"
sign "$app"
codesign --verify --strict --deep "$app"
for part in "$app" "$app/Contents/Helpers/coredoit-engine" "$app/Contents/Helpers/coredoit-mcp"; do
  codesign --verify --strict -R "=certificate leaf = H\"$who\"" "$part" || { echo "not signed with the certificate: $part" >&2; exit 1; }
done

rm -rf "build/$name.app"
mv "$app" "build/$name.app"
echo "$PWD/build/$name.app"
