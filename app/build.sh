#!/bin/bash
# Manual APK build (no Gradle). Needs: JDK 17, Android SDK build-tools + platform android-29.
set -e
SDK="${ANDROID_SDK:-/opt/android-sdk}"
BT="$SDK/build-tools/36.0.0"
PLAT="$SDK/platforms/android-29/android.jar"
APP="$(cd "$(dirname "$0")" && pwd)"
OUT="$APP/build"
rm -rf "$OUT"; mkdir -p "$OUT/gen/com/qqcache/cleaner" "$OUT/classes" "$OUT/dex"
# Distro aapt (v1) is used because SDK aapt2 here is x86_64; android-29 is the newest platform jar it can parse.
aapt package -f -m -J "$OUT/gen" -M "$APP/AndroidManifest.xml" -S "$APP/res" -A "$APP/assets" -I "$PLAT" -F "$OUT/base.apk" --min-sdk-version 26 --target-sdk-version 29 --version-code 13 --version-name 1.4.2
find "$APP/java" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
javac --release 8 -encoding UTF-8 -cp "$PLAT" -d "$OUT/classes" @"$OUT/sources.txt"
jar cf "$OUT/app.jar" -C "$OUT/classes" .
"$BT/d8" --release --lib "$PLAT" --min-api 26 --output "$OUT/dex" "$OUT/app.jar"
KS="$APP/qqcache.keystore"
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias qqcache -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass qqcache123 -keypass qqcache123 -dname "CN=QQCache, OU=Dev, O=Dev, C=CN" >/dev/null 2>&1
fi
cp "$OUT/base.apk" "$OUT/unaligned.apk"
cd "$OUT" && zip -q -j unaligned.apk dex/classes.dex
zl="$(command -v zipalign || true)"; [ -n "$zl" ] || zl="$BT/zipalign"
"$zl" -f 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"
asg="$(command -v apksigner || true)"; [ -n "$asg" ] || asg="$BT/apksigner"
"$asg" sign --ks "$KS" --ks-pass pass:qqcache123 --key-pass pass:qqcache123 --out "$OUT/qqcache.apk" "$OUT/aligned.apk"
echo "APK: $OUT/qqcache.apk"
ls -la "$OUT/qqcache.apk"
