#!/bin/sh
# 离线构建：javac -> D8 -> aapt2 -> apksigner
#
# 需要的本地工具（放在 .build-tools/，不入库）：
#   android.jar / android-link.jar   Android SDK 平台包（编译期与资源链接）
#   xposed-api.jar                   LSPosed legacy API（编译模块入口）
#   classes.jar                      pdfbox-android 2.0.27.0 的 classes.jar
#   r8.jar                           D8 所在的 r8 发行包
#   local-build.p12                  签名密钥（口令默认 android）
#   deb/                             aapt2 与 apksigner 的可执行/依赖目录
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
cd "$ROOT"
T="$ROOT/.build-tools"
OUT="$ROOT/dist"
BUILD="$ROOT/build"

[ -d "$T" ] || { echo "缺少 .build-tools 目录" >&2; exit 2; }
mkdir -p "$OUT" "$BUILD/classes" "$BUILD/dex" "$BUILD/gen"

# 1) 资源链接，同时生成 R.java
"$T/deb/usr/bin/aapt2" compile --dir src/main/res -o "$BUILD/res.zip"
"$T/deb/usr/bin/aapt2" link -A src/main/assets "$BUILD/res.zip" \
    --manifest src/main/AndroidManifest.xml -I "$T/android-link.jar" \
    --java "$BUILD/gen" -o "$BUILD/base.apk"

# 2) 编译
find src/main/java "$BUILD/gen" -name '*.java' > "$BUILD/sources"
javac --release 8 -encoding UTF-8 \
    -cp "$T/android.jar:$T/xposed-api.jar:$T/classes.jar" \
    -d "$BUILD/classes" @"$BUILD/sources"

# 3) dex
jar cf "$BUILD/classes.jar" -C "$BUILD/classes" .
java -cp "$T/r8.jar" com.android.tools.r8.D8 --min-api 30 --lib "$T/android.jar" \
    --output "$BUILD/dex" "$BUILD/classes.jar" "$T/classes.jar"
(cd "$BUILD/dex" && zip -q -0 ../base.apk classes.dex)

# 4) 签名
java -cp "$T/deb/usr/share/java/*" com.android.apksigner.ApkSignerTool sign \
    --ks "$T/local-build.p12" --ks-pass pass:android \
    --out "$BUILD/signed.apk" "$BUILD/base.apk"

VERSION=$(python3 - src/main/AndroidManifest.xml <<'PY'
import xml.etree.ElementTree as ET, sys
r = ET.parse(sys.argv[1]).getroot()
print(r.attrib['{http://schemas.android.com/apk/res/android}versionName'])
PY
)
cp "$BUILD/signed.apk" "$OUT/jingjing-$VERSION.apk"
echo "OK: $OUT/jingjing-$VERSION.apk"