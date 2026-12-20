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
"$bt/aapt2" link -o "$tmp/app.apk" -I "$jar" --manifest AndroidManifest.xml "$tmp/res.zip" --min-sdk-version 26 --target-sdk-version 30 --version-code 12 --version-name 12.0.0
(cd "$tmp/dex" && zip -q ../app.apk classes*.dex)
"$bt/zipalign" -f -p 4 "$tmp/app.apk" out/EagleMap-12.0.0-unsigned.apk
