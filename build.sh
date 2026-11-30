#!/bin/bash
set -e
PROJ="$(cd "$(dirname "$0")" && pwd)"

# ── 工具链位置（开源版：用环境变量覆盖）
#    export ANDROID_SDK=/path/to/android-sdk
SDK="${ANDROID_SDK:-$HOME/Documents/openclaw/android-sdk/sdk}"
BT="${BUILD_TOOLS:-$SDK/build-tools/30.0.3}"
AJAR="$SDK/platforms/android-30/android.jar"

if [ ! -x "$BT/aapt2" ] || [ ! -f "$AJAR" ]; then
  echo "✗ 找不到 Android 工具链：$BT / $AJAR"
  echo "  装好 SDK Platform 30 + Build-Tools 30.0.3 后，用 ANDROID_SDK=... 指定路径"
  exit 1
fi

OUT="$PROJ/build"
rm -rf "$OUT"; mkdir -p "$OUT/classes" "$OUT/dex"

find "$PROJ/src" -name '*.java' > "$OUT/srcs.txt"
javac --release 8 -encoding UTF-8 -nowarn -cp "$AJAR" -d "$OUT/classes" @"$OUT/srcs.txt"
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$BT/d8" --release --min-api 26 --lib "$AJAR" --output "$OUT/dex" @"$OUT/classes.txt"

# ── assets（路网数据）
#   有就打包进去（自用方便），没有也能编 —— App 会去
#   /sdcard/Android/data/<包名>/files/roads.bin 找外部路网。
ASSETS_ARG=""
if [ -d "$PROJ/assets" ] && [ -n "$(ls -A "$PROJ/assets" 2>/dev/null)" ]; then
  ASSETS_ARG="-A $PROJ/assets"
  echo "· 打包 assets: $(du -h "$PROJ/assets" | cut -f1)"
else
  echo "· assets 为空 → APK 不含路网，运行时读外部 roads.bin"
fi

RES_ARG=""
if [ -d "$PROJ/res" ]; then
  "$BT/aapt2" compile --dir "$PROJ/res" -o "$OUT/res.zip"
  RES_ARG="-R $OUT/res.zip"
  echo "· 编译 res"
fi

"$BT/aapt2" link -o "$OUT/base.apk" -I "$AJAR" \
    --manifest "$PROJ/AndroidManifest.xml" \
    $ASSETS_ARG \
    $RES_ARG --auto-add-overlay \
    --min-sdk-version 26 --target-sdk-version 30 --version-code 11 --version-name 11.0-native

cp "$OUT/dex/classes.dex" "$OUT/classes.dex"
( cd "$OUT" && zip -q -u base.apk classes.dex )
"$BT/zipalign" -f -p 4 "$OUT/base.apk" "$OUT/aligned.apk"

# ── 签名
#   有 AOSP platform testkey 就用它（车机上权限更顺）；
#   没有就用本地 debug keystore，保证谁 clone 下来都能编。
KEYDIR="${EAGLE3_KEYDIR:-$HOME/.local/opt/aosp-testkeys}"
if [ -f "$KEYDIR/platform.pk8" ] && [ -f "$KEYDIR/platform.x509.pem" ]; then
  echo "· 签名: $KEYDIR (AOSP testkey)"
  "$BT/apksigner" sign --key "$KEYDIR/platform.pk8" --cert "$KEYDIR/platform.x509.pem" \
      --out "$PROJ/Eagle3.apk" "$OUT/aligned.apk"
else
  KS="$HOME/.android/debug.keystore"
  if [ ! -f "$KS" ]; then
    echo "· 生成 debug keystore"
    keytool -genkey -keystore "$KS" -storepass android -keypass android \
        -alias androiddebugkey -dname "CN=Android Debug,O=Android,C=US" \
        -keyalg RSA -keysize 2048 -validity 10000 >/dev/null 2>&1
  fi
  echo "· 签名: debug keystore"
  "$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --key-pass pass:android \
      --out "$PROJ/Eagle3.apk" "$OUT/aligned.apk"
fi

echo "OK: $PROJ/Eagle3.apk  ($(du -h "$PROJ/Eagle3.apk" | cut -f1))"
