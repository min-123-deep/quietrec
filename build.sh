#!/usr/bin/env bash
# 静录 APK 打包脚本（不依赖 Gradle，直接用 aapt2 + javac + d8 + apksigner）
set -euo pipefail

export JAVA_HOME=${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-arm64}
export PATH="$JAVA_HOME/bin:$PATH"

BASE=/root/workspace/android
BT=$BASE/sdk/android-14
PLAT=$BASE/sdk/android-36/android.jar
APP=$BASE/app
OUT=$BASE/out
KS=$BASE/quietrec.jks

echo "== 1/6 清理 =="
rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/dex" "$OUT/res"

chmod +x "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" 2>/dev/null || true

# 官方 build-tools 只有 x86_64 二进制；arm64 上用 qemu 用户态跑
QEMU=""
if [ "$(uname -m)" != "x86_64" ]; then
  QEMU="qemu-x86_64-static -L /usr/lib/x86_64-linux-gnu"
  echo "arm64 主机：aapt2/zipalign 将通过 qemu 运行"
fi

echo "== 2/6 编译资源 =="
$QEMU "$BT/aapt2" compile --dir "$APP/res" -o "$OUT/res/res.zip"

echo "== 3/6 链接资源 + 生成 R.java =="
$QEMU "$BT/aapt2" link -o "$OUT/base.apk" \
  -I "$PLAT" \
  --manifest "$APP/AndroidManifest.xml" \
  --java "$OUT/gen" \
  --min-sdk-version 29 \
  --target-sdk-version 34 \
  -R "$OUT/res/res.zip" \
  --auto-add-overlay

echo "== 4/6 编译 Java =="
find "$APP/java" "$OUT/gen" -name '*.java' > "$OUT/srcs.txt"
javac -encoding UTF-8 -source 11 -target 11 \
  -classpath "$PLAT" \
  -d "$OUT/classes" \
  @"$OUT/srcs.txt"

echo "== 5/6 dex =="
find "$OUT/classes" -name '*.class' > "$OUT/classlist.txt"
"$BT/d8" --lib "$PLAT" --min-api 29 --output "$OUT/dex" @"$OUT/classlist.txt"

python3 - "$OUT/base.apk" "$OUT/dex/classes.dex" "$OUT/unaligned.apk" <<'PY'
import sys, zipfile, shutil
src, dex, dst = sys.argv[1], sys.argv[2], sys.argv[3]
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, "w", zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, "classes.dex", compress_type=zipfile.ZIP_STORED)
print("打包 dex 完成")
PY

echo "== 6/6 对齐 + 签名 =="
if [ ! -f "$KS" ]; then
  keytool -genkeypair -keystore "$KS" -alias quietrec -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass quietrec -keypass quietrec \
    -dname "CN=QuietRec, O=DSH, C=CN" 2>/dev/null
  echo "已生成签名密钥"
fi

$QEMU "$BT/zipalign" -f -p 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:quietrec --key-pass pass:quietrec \
  --min-sdk-version 29 --out "$OUT/quietrec.apk" "$OUT/aligned.apk"
"$BT/apksigner" verify --min-sdk-version 29 "$OUT/quietrec.apk"

mkdir -p /sdcard/Download/DSH-Go
VERSION=1.3
cp "$OUT/quietrec.apk" "$OUT/quietrec-${VERSION}.apk"
cp "$OUT/quietrec.apk" "/sdcard/Download/DSH-Go/静录-${VERSION}.apk"
ls -lh "$OUT/quietrec.apk" "/sdcard/Download/DSH-Go/静录-${VERSION}.apk"
echo "== 完成 =="
