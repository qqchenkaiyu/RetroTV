#!/usr/bin/env bash
# 发版构建脚本：读 versionName → 构建 release APK → 复制到 dist/RetroTV-<版本>-<abi>.apk
#
# 用法：
#   bash tools/release.sh            # 构建并把 APK 复制进 dist/
#   bash tools/release.sh --no-build # 不重新构建，只按现有产物复制进 dist/
set -euo pipefail

cd "$(dirname "$0")/.."

NO_BUILD=0
for a in "$@"; do
  case "$a" in
    --no-build) NO_BUILD=1 ;;
    -h|--help) sed -n '2,7p' "$0"; exit 0 ;;
    *) echo "未知参数: $a" >&2; exit 2 ;;
  esac
done

# 与 HANDOFF §4 一致：JDK 17 + 离线缓存的 Gradle 8.10.2（项目没有 gradlew）。
GRADLE="${GRADLE:-/c/Users/Administrator/.gradle/wrapper/dists/gradle-8.10.2-bin/a04bxjujx95o3nb99gddekhwo/gradle-8.10.2/bin/gradle.bat}"
if [ ! -f "$GRADLE" ] && command -v gradle >/dev/null 2>&1; then
  GRADLE="$(command -v gradle)"
fi
if [ ! -f "$GRADLE" ]; then
  echo "找不到 gradle: $GRADLE（可用环境变量 GRADLE 指定）" >&2
  exit 1
fi
if [ -z "${JAVA_HOME:-}" ] && [ -d "/c/Users/Administrator/.jdks/corretto-17.0.13" ]; then
  export JAVA_HOME='C:\Users\Administrator\.jdks\corretto-17.0.13'
fi

VERSION=$(grep -oE 'versionName\s*=\s*"[^"]+"' app/build.gradle.kts | head -n1 | sed -E 's/.*"([^"]+)"/\1/')
CODE=$(grep -oE 'versionCode\s*=\s*[0-9]+' app/build.gradle.kts | head -n1 | grep -oE '[0-9]+')
if [ -z "$VERSION" ]; then
  echo "无法从 app/build.gradle.kts 读取 versionName" >&2
  exit 1
fi

if [ "$NO_BUILD" -eq 0 ]; then
  echo "==> 构建 $VERSION (versionCode ${CODE:-?}) ..."
  "$GRADLE" assembleRelease --offline -q --no-daemon
fi

OUT=app/build/outputs/apk/release
mkdir -p dist
count=0
for abi in armeabi-v7a arm64-v8a universal x86_64; do
  src="$OUT/app-$abi-release.apk"
  [ -f "$src" ] || continue
  dst="dist/RetroTV-$VERSION-$abi.apk"
  cp -f "$src" "$dst"
  size=$(du -h "$dst" | cut -f1)
  echo "  $dst  ($size)"
  count=$((count + 1))
done
if [ "$count" -eq 0 ]; then
  echo "没有找到 release APK（$OUT/app-*-release.apk）" >&2
  exit 1
fi
echo "==> 发版完成：$VERSION，共 $count 个 APK（dist/ 不进 git）"
