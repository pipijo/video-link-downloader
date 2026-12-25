#!/bin/bash
# 手工构建 APK（不用 Gradle/AndroidX）：aapt2 + javac + d8 + zipalign + apksigner
set -eo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="${JAVA_HOME:-$HOME/workspace/tools/jdk17}"
export PATH="$JAVA_HOME/bin:$PATH"
export _JAVA_OPTIONS="-Xmx512m"
# 中文 APK 文件名需要 UTF-8 locale，否则 apksigner 会把文件名写成问号
export LANG=C.UTF-8 LC_ALL=C.UTF-8
SDK="${ANDROID_HOME:-$HOME/workspace/tools/android-sdk}"
BT="$SDK/build-tools/34.0.0"
ANDROID_JAR="$SDK/platforms/android-34/android.jar"
OUT=build
rm -rf "$OUT" && mkdir -p "$OUT/res" "$OUT/classes" "$OUT/dex"

echo "[1/6] aapt2 compile 资源"
"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res/compiled.zip"

echo "[2/6] aapt2 link 生成 APK 骨架"
"$BT/aapt2" link -o "$OUT/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest app/src/main/AndroidManifest.xml \
  "$OUT/res/compiled.zip"

echo "[3/6] javac 编译 Java"
find app/src/main/java -name '*.java' > "$OUT/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -classpath "$ANDROID_JAR" \
  -d "$OUT/classes" @"$OUT/sources.txt"

echo "[4/6] d8 转 dex"
"$BT/d8" --lib "$ANDROID_JAR" --min-api 29 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class')

echo "[5/6] 把 classes.dex 装入 APK 并 zipalign"
python3 - "$OUT/unsigned.apk" "$OUT/dex/classes.dex" <<'EOF'
import zipfile, sys
apk, dex = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(apk, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(dex, 'classes.dex')
EOF
"$BT/zipalign" -f 4 "$OUT/unsigned.apk" "$OUT/aligned.apk"

echo "[6/6] apksigner 签名（自签名 debug 密钥，侧载用）"
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Douyin Downloader,O=mf,C=CN" >/dev/null 2>&1
fi
mkdir -p "$HOME/workspace/your_files/douyin-downloader"
APK="$HOME/workspace/your_files/douyin-downloader/视频链接下载v4.0.apk"
"$BT/apksigner" sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out "$APK" "$OUT/aligned.apk"
"$BT/apksigner" verify --verbose "$APK" | head -5
ls -la "$APK"
echo "BUILD_OK $APK"
