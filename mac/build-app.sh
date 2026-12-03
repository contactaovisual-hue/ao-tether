#!/bin/bash
# Construit "AO Tether.app" (macOS) à partir du paquet Swift.
set -euo pipefail
cd "$(dirname "$0")"
swift build -c release
BIN="$(swift build -c release --show-bin-path)/AOTether"
rm -rf build
APP="build/AO Tether.app"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp "$BIN" "$APP/Contents/MacOS/AOTether"

SRC=../app/src/main/res/drawable-nodpi/logo_ao.png
ICONSET=build/AppIcon.iconset
mkdir -p "$ICONSET"
for s in 16 32 128 256 512; do
  sips -z $s $s "$SRC" --out "$ICONSET/icon_${s}x${s}.png" >/dev/null
  sips -z $((s*2)) $((s*2)) "$SRC" --out "$ICONSET/icon_${s}x${s}@2x.png" >/dev/null
done
iconutil -c icns "$ICONSET" -o "$APP/Contents/Resources/AppIcon.icns"

cat > "$APP/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleName</key><string>AO Tether</string>
<key>CFBundleDisplayName</key><string>AO Tether</string>
<key>CFBundleIdentifier</key><string>com.aovisual.tether.mac</string>
<key>CFBundleExecutable</key><string>AOTether</string>
<key>CFBundleIconFile</key><string>AppIcon</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleShortVersionString</key><string>1.0.0</string>
<key>CFBundleVersion</key><string>1</string>
<key>LSMinimumSystemVersion</key><string>13.0</string>
<key>NSHighResolutionCapable</key><true/>
<key>NSCameraUsageDescription</key><string>AO Tether communique avec ton appareil photo Sony en USB.</string>
<key>NSPicturesFolderUsageDescription</key><string>AO Tether enregistre les photos importees dans Images/AO Tether.</string>
</dict></plist>
PLIST

codesign --force --deep -s - "$APP"
echo "OK : $APP"
