#!/usr/bin/env bash
# Builds the GitHub release APKs split per ABI and writes dist/github/<version>/ with SHA256SUMS.
# Names (UpdateChecker.parseRelease): arm64-v8a keeps the legacy name kirok-<v>-github-release.apk, which app
# versions before the split also pick; the 32-bit build is kirok-<v>-github-release-armeabi-v7a.apk.
# Signing comes from KIROK_STORE_FILE / KIROK_STORE_PASSWORD / KIROK_KEY_ALIAS / KIROK_KEY_PASSWORD (build.gradle.kts).
# The Play AAB is unchanged: ./gradlew bundlePlayRelease (no split property).
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
cd "$ROOT/android"
./gradlew --no-daemon -Dorg.gradle.jvmargs=-Xmx2g -Pkirok.abiSplit=true assembleGithubRelease
VERSION=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts | head -1)
OUT="$ROOT/dist/github/$VERSION"
mkdir -p "$OUT"
APKS=app/build/outputs/apk/github/release
cp "$APKS/app-github-arm64-v8a-release.apk" "$OUT/kirok-$VERSION-github-release.apk"
cp "$APKS/app-github-armeabi-v7a-release.apk" "$OUT/kirok-$VERSION-github-release-armeabi-v7a.apk"
BT="${ANDROID_HOME:-$HOME/Android/Sdk}/build-tools/36.0.0"
for f in "$OUT"/*.apk; do
  "$BT/apksigner" verify "$f"
  echo "$(basename "$f"): $(du -h "$f" | cut -f1)"
done
(cd "$OUT" && sha256sum kirok-*.apk > SHA256SUMS && cat SHA256SUMS)
