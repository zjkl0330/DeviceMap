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
cp ../vivo_distance/web/app.js            assets/web/
cp ../vivo_distance/web/app.css           assets/web/
cp ../vivo_distance/web/manifest.webmanifest assets/web/
cp ../vivo_distance/web/sw.js             assets/web/
cp ../vivo_distance/web/vendor/leaflet.js  assets/web/
cp ../vivo_distance/web/vendor/leaflet.css assets/web/
cp ../vivo_distance/web/icons/*.png        assets/web/icons/
cp ../vivo_distance/web/index.html         assets/
# 预置真实账号（首次启动自动导入）
[ -f /root/workspace/acc_seed.json ] && cp /root/workspace/acc_seed.json assets/seed_account.json
[ -f /root/workspace/oppo_seed.json ] && cp /root/workspace/oppo_seed.json assets/seed_oppo.json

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

# 4. 打包 + 签名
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
mkdir -p /sdcard/Download/DSH-Go 2>/dev/null || true
cp DeviceMap.apk /sdcard/Download/DSH-Go/DeviceMap.apk 2>/dev/null || true
cp DeviceMap.apk "/sdcard/Download/DSH-Go/$OUT" 2>/dev/null || true

rm -f stage.apk aligned.apk res.zip

SIZE=$(wc -c < DeviceMap.apk)
MD5=$(md5sum DeviceMap.apk | cut -d' ' -f1)
echo
echo "完成  v$VER  code=$CODE  ${SIZE}B"
echo "  MD5  $MD5"
echo "  文件 $OUT"
echo "  部署 /sdcard/Download/DSH-Go/DeviceMap.apk"
