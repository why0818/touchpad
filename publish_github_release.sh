#!/usr/bin/env bash
set -euo pipefail

cd "$(dirname "$0")"

REPO="${GITHUB_REPO:-}"
if [ -z "$REPO" ] && [ "${1:-}" != "" ] && [[ "${1}" == *"/"* ]]; then
  REPO="$1"
  shift
fi
NOTES="${1:-功能优化与问题修复}"

if [ -z "$REPO" ]; then
  echo "用法: GITHUB_REPO=owner/repo ./publish_github_release.sh \"更新说明\""
  echo "或:   ./publish_github_release.sh owner/repo \"更新说明\""
  exit 1
fi

VERSION=$(grep -m1 'val APP_VERSION = ' phone/build.gradle.kts | sed -E 's/.*"([^"]+)".*/\1/')
if [ -z "$VERSION" ]; then
  VERSION=$(grep -m1 'versionName = ' phone/build.gradle.kts | sed -E 's/.*"([^"]+)".*/\1/')
fi
VERSION_CODE=$(grep -m1 'versionCode = ' phone/build.gradle.kts | sed -E 's/.*= *([0-9]+).*/\1/')
PHONE_NAME="TouchpadPhone-v${VERSION}.apk"
TABLET_NAME="TouchpadTablet-v${VERSION}.apk"
PHONE_APK="apks/${PHONE_NAME}"
TABLET_APK="apks/${TABLET_NAME}"

if [ ! -f "$PHONE_APK" ] || [ ! -f "$TABLET_APK" ]; then
  echo "缺少构建产物：$PHONE_APK 或 $TABLET_APK"
  echo "请先构建并复制到 apks/ 目录"
  exit 1
fi

MANIFEST="apks/latest.json"
python3 - "$REPO" "$VERSION" "$VERSION_CODE" "$PHONE_APK" "$TABLET_APK" "$PHONE_NAME" "$TABLET_NAME" "$NOTES" "$MANIFEST" <<'PY'
import sys, json, hashlib

repo, version, code, phone_apk, tablet_apk, phone_name, tablet_name, notes, manifest = sys.argv[1:]

def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()

data = {
    "phone": {
        "versionCode": int(code),
        "versionName": version,
        "url": f"https://github.com/{repo}/releases/latest/download/{phone_name}",
        "sha256": sha256(phone_apk),
        "notes": notes,
    },
    "tablet": {
        "versionCode": int(code),
        "versionName": version,
        "url": f"https://github.com/{repo}/releases/latest/download/{tablet_name}",
        "sha256": sha256(tablet_apk),
        "notes": notes,
    },
}
with open(manifest, "w", encoding="utf-8") as f:
    json.dump(data, f, ensure_ascii=False, indent=2)
print(open(manifest, encoding="utf-8").read())
PY

if [ "${DRY_RUN:-0}" = "1" ]; then
  echo "DRY_RUN=1：已生成 ${MANIFEST}，未上传 GitHub"
  exit 0
fi

if ! command -v gh >/dev/null 2>&1; then
  echo "缺少 gh 命令。请先安装 GitHub CLI 并登录（gh auth login），或设置 GH_TOKEN 环境变量。"
  exit 1
fi

gh release create "v${VERSION}" "$PHONE_APK" "$TABLET_APK" "$MANIFEST" \
  --repo "$REPO" \
  --title "v${VERSION}" \
  --notes "$NOTES" \
  --latest

echo "已发布 v${VERSION} 到 https://github.com/${REPO}/releases"
