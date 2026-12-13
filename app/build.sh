#!/bin/sh
# 构建 设备地图.apk
# 版本号自动写入（AndroidManifest + 运行时 BuildInfo），文件名带版本和时间，
# 这样装完一眼能确认是不是新包。
set -e

cd "$(dirname "$0")" || exit 1

VER="${1:-1.4.0}"
CODE="${2:-5}"
STAMP="$(date +%m%d-%H%M)"
BUILT="$(date '+%Y-%m-%d %H:%M')"
SDK=/usr/lib/android-sdk
BT="$SDK/build-tools/debian"
JAR="$SDK/platforms/android-31/android.jar"
DX="$BT/dx"

echo "构建 设备地图 v$VER (code $CODE) @ $BUILT"

# 1. 版本号写进清单与源码
sed -i "s/android:versionCode=\"[0-9]*\"/android:versionCode=\"$CODE\"/" AndroidManifest.xml
sed -i "s/android:versionName=\"[^\"]*\"/android:versionName=\"$VER\"/" AndroidManifest.xml
sed -i "s/return \"[0-9][0-9.]*\";/return \"$VER\";/" src/com/zjkl/devicemap/MainActivity.java
sed -i "s/BUILD_TIME = \"[^\"]*\"/BUILD_TIME = \"$BUILT\"/" src/com/zjkl/devicemap/MainActivity.java

# 1.5 同步前端资源
mkdir -p assets/web/icons
cp ../python/web/app.js            assets/web/
cp ../python/web/app.css           assets/web/
cp ../python/web/manifest.webmanifest assets/web/
cp ../python/web/sw.js             assets/web/
cp ../python/web/vendor/leaflet.js  assets/web/
cp ../python/web/vendor/leaflet.css assets/web/
cp ../python/web/icons/*.png        assets/web/icons/
cp ../python/web/index.html         assets/
# 可选：首次启动预置账号（自己放本地文件，不入库）
[ -f ../secrets/acc_seed.json ] && cp ../secrets/acc_seed.json assets/seed_account.json
[ -f ../secrets/oppo_seed.json ] && cp ../secrets/oppo_seed.json assets/seed_oppo.json

# 2. 资源
rm -f res.zip
aapt2 compile --dir res -o res.zip >/dev/null
aapt2 link -o base.apk -I "$JAR" \
  --manifest AndroidManifest.xml -R res.zip --auto-add-overlay \
  -A assets >/dev/null

# 3. 代码
rm -rf classes classes.dex
mkdir -p classes
javac -source 8 -target 8 -bootclasspath "$JAR" -d classes \
  src/com/zjkl/devicemap/*.java 2>&1 | grep -vE "obsolete|Xlint|deprecat|^Note|warning" || true
"$DX" --dex --output=classes.dex classes >/dev/null

# 4. 打包 + 签名（缺 keystore 时自动生成一个本地调试签名）
if [ ! -f debug.keystore ]; then
  echo "生成 debug.keystore"
  keytool -genkeypair -keystore debug.keystore -alias devicemap \
    -storepass android -keypass android -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=DeviceMap, OU=Dev, O=DeviceMap, L=NA, ST=NA, C=CN" >/dev/null 2>&1
fi

cp base.apk stage.apk
zip -q stage.apk classes.dex
zipalign -f 4 stage.apk aligned.apk
apksigner sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --ks-key-alias devicemap --out DeviceMap.apk aligned.apk

# 5. 校验
apksigner verify DeviceMap.apk >/dev/null || { echo "签名校验失败"; exit 1; }

# 6. 带版本名的副本 + 部署
OUT="DeviceMap-v$VER-$STAMP.apk"
cp DeviceMap.apk "$OUT"
OUTDIR="${OUTDIR:-.}"
cp DeviceMap.apk "$OUTDIR/$OUT"

rm -f stage.apk aligned.apk res.zip

SIZE=$(wc -c < DeviceMap.apk)
MD5=$(md5sum DeviceMap.apk | cut -d' ' -f1)
echo
echo "完成  v$VER  code=$CODE  ${SIZE}B"
echo "  MD5  $MD5"
echo "  文件 $OUT"
