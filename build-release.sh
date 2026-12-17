#!/bin/bash
# 打正式签名包（release keystore 在 orakr 上，用完即删）。
# 用法：
#   ./build-release.sh                 只打包到 dist/
#   ./build-release.sh --upload "更新说明"   打包 + 传到 dl.889969.xyz + 更新 pium-latest.json
set -e

DIR="$(cd "$(dirname "$0")" && pwd)"
HOST="${SIGN_HOST:-orakr}"
JDK="${JDK25:-$HOME/.local/opt/jdk-25}"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
DL_DIR='~/dockerdata/nginx/dl'
NOTES="${2:-修复与改进}"
UPLOAD=0
[ "${1:-}" = "--upload" ] && UPLOAD=1

TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

echo "==> 取签名密钥"
scp -q "$HOST:~/android-signing/release.keystore" "$TMP/keystore.jks"
ssh "$HOST" 'cat ~/.hyperosmod-signing.env' > "$TMP/sign.env"
chmod 600 "$TMP/keystore.jks" "$TMP/sign.env"
set -a
. "$TMP/sign.env"
set +a

VCODE=$(sed -n 's/^[[:space:]]*versionCode = \([0-9]*\).*/\1/p' "$DIR/app/build.gradle.kts" | head -1)
VNAME=$(sed -n 's/^[[:space:]]*versionName = "\([^"]*\)".*/\1/p' "$DIR/app/build.gradle.kts" | head -1)

echo "==> 编译 $VNAME ($VCODE)"
cp "$TMP/keystore.jks" "$DIR/keystore.jks"
trap 'rm -f "$DIR/keystore.jks"; rm -rf "$TMP"' EXIT
cd "$DIR"
ANDROID_HOME="$SDK" JAVA_HOME="$JDK" PATH="$JDK/bin:$PATH" \
    ./gradlew :app:assembleRelease --console=plain -q

APK="$DIR/dist/PackageInstaller-hyper-$VNAME.apk"
mkdir -p "$DIR/dist"
cp app/build/outputs/apk/release/app-release.apk "$APK"

echo "==> 校验签名"
JAVA_HOME="$JDK" PATH="$JDK/bin:$PATH" \
    "$SDK/build-tools/37.0.0/apksigner" verify --print-certs "$APK" | head -3

SIZE=$(stat -c %s "$APK")
SHA=$(sha256sum "$APK" | cut -d' ' -f1)
echo "APK: $APK"
echo "大小: $((SIZE / 1024)) KB"
echo "SHA256: $SHA"

[ "$UPLOAD" = 1 ] || exit 0

echo "==> 上传到 $HOST"
NAME=$(basename "$APK")
scp -q "$APK" "$HOST:$DL_DIR/$NAME"
ssh "$HOST" "cd $DL_DIR && chmod 644 '$NAME'
python3 - '$NAME' '$VCODE' '$VNAME' '$NOTES' <<'PY'
import json, sys, time, os
name, code, vname, notes = sys.argv[1:5]
data = {
    'versionCode': int(code),
    'versionName': vname,
    'url': 'https://dl.889969.xyz/' + name,
    'notes': notes,
    'publishedAt': time.strftime('%Y-%m-%dT%H:%M:%S%z'),
}
open('pium-latest.json', 'w', encoding='utf-8').write(json.dumps(data, ensure_ascii=False, indent=2))
print('清单已更新')
PY
chmod 644 pium-latest.json
ls -1t PackageInstaller-hyper-*.apk | tail -n +4 | xargs -r rm -f"

echo "==> 回读公网链接"
curl -sS -o /dev/null -w "APK: %{http_code} %{size_download} bytes\n" "https://dl.889969.xyz/$NAME"
curl -sS https://dl.889969.xyz/pium-latest.json | head -6
