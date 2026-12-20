#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
bt="$sdk/build-tools/${BUILD_TOOLS:-35.0.0}"
jar="$sdk/platforms/android-35/android.jar"
mkdir -p out
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
mkdir "$tmp/classes" "$tmp/dex"
find src -name '*.java' > "$tmp/list"
javac --release 8 -encoding UTF-8 -cp "$jar" -d "$tmp/classes" @"$tmp/list"
(cd "$tmp" && find classes -name '*.class' > classes.txt && "$bt/d8" --release --min-api 26 --lib "$jar" --output dex @classes.txt)
"$bt/aapt2" compile --dir res -o "$tmp/res.zip"
mkdir "$tmp/assets"
if [[ -n "${MAP_DIR:-}" ]]; then
  cp "$MAP_DIR/roads-chongqing.bin" "$tmp/assets/"
  (cd "$tmp/assets" && echo "e0e06651b83001b644f87fd29b179f370fef2aaa56ad4d94c3a921fa34b2a520  roads-chongqing.bin" | shasum -a 256 -c -)
fi
"$bt/aapt2" link -A "$tmp/assets" -0 bin -o "$tmp/app.apk" -I "$jar" --manifest AndroidManifest.xml "$tmp/res.zip" --min-sdk-version 26 --target-sdk-version 30 --version-code 13 --version-name 12.1.0
(cd "$tmp/dex" && zip -q ../app.apk classes*.dex)
"$bt/zipalign" -f -p 4 "$tmp/app.apk" out/EagleMap-12.1.0-unsigned.apk
