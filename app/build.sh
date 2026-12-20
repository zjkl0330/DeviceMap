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
# SDK 定位：优先环境变量，其次常见安装路径
SDK="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
[ -z "$SDK" ] && for d in /usr/lib/android-sdk "$HOME/Android/Sdk" "$HOME/android-sdk"; do
  [ -d "$d" ] && SDK="$d" && break
done
[ -z "$SDK" ] && { echo "找不到 Android SDK，请设 ANDROID_SDK_ROOT"; exit 1; }

# build-tools：取版本号最大的一个
BT=""
for d in "$SDK"/build-tools/*/; do
  [ -x "$d/aapt2" ] || continue
  BT="${d%/}"
done
[ -z "$BT" ] && { echo "在 $SDK/build-tools 下找不到 build-tools"; exit 1; }

# platform jar：优先 android-31，否则取任意最新
JAR="$SDK/platforms/android-31/android.jar"
if [ ! -f "$JAR" ]; then
  for d in "$SDK"/platforms/*/; do [ -f "$d/android.jar" ] && JAR="$d/android.jar"; done
fi
[ -f "$JAR" ] && echo "SDK  $SDK" && echo "BT   $BT" && echo "JAR  $JAR"

AAPT2="$BT/aapt2"; [ -x "$AAPT2" ] || AAPT2=aapt2
DX="$BT/dx"; [ -x "$DX" ] || DX=$(command -v dx || true)
D8="$BT/d8"; [ -x "$D8" ] || D8=$(command -v d8 || true)
ZIPALIGN="$BT/zipalign"; [ -x "$ZIPALIGN" ] || ZIPALIGN=zipalign
APKSIGNER="$BT/apksigner"; [ -x "$APKSIGNER" ] || APKSIGNER=apksigner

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
"$AAPT2" compile --dir res -o res.zip >/dev/null
"$AAPT2" link -o base.apk -I "$JAR" \
  --manifest AndroidManifest.xml -R res.zip --auto-add-overlay \
  -A assets >/dev/null

# 3. 代码
rm -rf classes classes.dex
mkdir -p classes
# 注意：这里必须让编译失败真的失败。
# 之前写成 `| grep ... || true`，javac 报错被 grep 的退出码吞掉，
# 脚本照样往下走并产出一个基于空 classes 目录的坏 APK。
JAVAC_ERR=$(mktemp)
if ! javac -source 8 -target 8 -bootclasspath "$JAR" -d classes \
    src/com/zjkl/devicemap/*.java 2>"$JAVAC_ERR"; then
  echo "编译失败："
  grep -vE "obsolete|Xlint|deprecat|^Note|warning" "$JAVAC_ERR" || cat "$JAVAC_ERR"
  rm -f "$JAVAC_ERR"
  exit 1
fi
grep -vE "obsolete|Xlint|deprecat|^Note|warning" "$JAVAC_ERR" || true
rm -f "$JAVAC_ERR"

# 产物必须确实生成了，否则后面的 dex 会打出空包
if [ -z "$(find classes -name '*.class' -print -quit 2>/dev/null)" ]; then
  echo "编译没有产出任何 class 文件"; exit 1
fi
# dx 在新版 build-tools 里已被移除，回退到 d8
if [ -n "$DX" ]; then
  "$DX" --dex --output=classes.dex classes >/dev/null
elif [ -n "$D8" ]; then
  jar cf classes.jar -C classes .
  "$D8" --lib "$JAR" --min-api 26 --output . classes.jar >/dev/null
  rm -f classes.jar
else
  echo "找不到 dx 或 d8"; exit 1
fi

# 4. 打包 + 签名
#
# 关键：必须始终用同一个签名，否则新包装不上旧包（INSTALL_FAILED_UPDATE_INCOMPATIBLE）。
# 之前没 keystore 就现场生成一个，等于每台机器、每次 CI 都是新身份，
# 换机安装或覆盖安装必然冲突。
#
# 查找顺序：
#   1. $SIGN_KEYSTORE 环境变量（CI 用 secret 注入）
#   2. ../secrets/release.keystore（本地固定签名）
#   3. ./debug.keystore（旧版本遗留，保持兼容）
KS=""
for cand in "${SIGN_KEYSTORE:-}" ../secrets/release.keystore debug.keystore; do
  if [ -n "$cand" ] && [ -f "$cand" ]; then KS="$cand"; break; fi
done

if [ -z "$KS" ]; then
  # 一个也没有：生成到固定位置并明确告知，下次就不会再变
  mkdir -p ../secrets
  KS=../secrets/release.keystore
  echo "首次生成固定签名 $KS —— 请备份，丢掉后无法覆盖安装"
  keytool -genkeypair -keystore "$KS" -alias devicemap \
    -storepass devicemap -keypass devicemap -keyalg RSA -keysize 2048 -validity 10950 \
    -dname "CN=DeviceMap, OU=zjkl, O=zjkl, L=Beijing, ST=Beijing, C=CN" >/dev/null 2>&1
fi

KS_PASS="${SIGN_STOREPASS:-devicemap}"
KS_ALIAS="${SIGN_ALIAS:-devicemap}"
case "$KS" in
  *debug.keystore) KS_PASS=android ;;
esac
echo "签名  $KS (alias=$KS_ALIAS)"

cp base.apk stage.apk
zip -q stage.apk classes.dex
"$ZIPALIGN" -f 4 stage.apk aligned.apk
"$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --ks-key-alias "$KS_ALIAS" --out DeviceMap.apk aligned.apk

# 5. 校验
"$APKSIGNER" verify DeviceMap.apk >/dev/null || { echo "签名校验失败"; exit 1; }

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
