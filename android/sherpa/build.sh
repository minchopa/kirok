#!/usr/bin/env bash
# Builds the sherpa-onnx library of the app without the parts the app does not use (README.md next to this file).
#
#   android/sherpa/build.sh [--work DIR]     default DIR: ~/.cache/kirok-sherpa-build
#
# Writes DIR/out/sherpa-onnx-kirok-2.0.4.aar and prints its SHA-256. Every download is checked against a hash, and the
# result does not depend on DIR, the user or the PC (Linux x86_64 with python3, git, curl and the NDK below).
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
WORK=${HOME}/.cache/kirok-sherpa-build
[ "${1:-}" = --work ] && WORK=$2
mkdir -p "$WORK"; WORK=$(cd "$WORK" && pwd)

SHERPA_COMMIT=4d40f91e0ddedf4bc7937aee5a2ca5862785a745  # tag v2.0.4
NDK_VERSION=27.3.13750724                               # the clang that built the ONNX Runtime archive as well
NDK=${ANDROID_HOME:-$HOME/Android/Sdk}/ndk/$NDK_VERSION
API=21                                                  # as upstream builds it; the app itself starts at 33
JOBS=${JOBS:-6}                                         # NINJA=<program> runs that in place of ninja (e.g. to queue)
[ "$(sed -n 's/^Pkg.Revision *= *//p' "$NDK/source.properties")" = "$NDK_VERSION" ] || { echo "NDK $NDK_VERSION not found" >&2; exit 1; }

# ---- downloads: <sha256> <name CMake looks for> <url>
fetch() {
  local f=$WORK/dl/$2
  if ! echo "$1  $f" | sha256sum -c --status 2>/dev/null; then
    curl -sSL --fail -o "$f.part" "$3"
    echo "$1  $f.part" | sha256sum -c --status || { echo "SHA-256 mismatch: $3" >&2; exit 1; }
    mv "$f.part" "$f"
  fi
}
mkdir -p "$WORK/dl"
while read -r sum name url; do
  case $sum in ''|'#'*) ;; *) fetch "$sum" "$name" "$url" ;; esac
done < "$HERE/downloads.txt"
AAR=$WORK/dl/sherpa-onnx-static-link-onnxruntime-2.0.4.aar

# ---- tools: cmake and ninja from PyPI, by hash
[ -x "$WORK/tools/bin/ninja" ] || { python3 -m venv "$WORK/tools"; "$WORK/tools/bin/pip" -q install --require-hashes -r "$HERE/tools.txt"; }

# ---- source: the commit of the tag, then our patch
SRC=$WORK/src
rm -rf "$SRC"; git init -q "$SRC"
git -C "$SRC" fetch -q --depth 1 https://github.com/k2-fsa/sherpa-onnx "$SHERPA_COMMIT"
git -C "$SRC" -c advice.detachedHead=false checkout -q FETCH_HEAD
[ "$(git -C "$SRC" rev-parse HEAD)" = "$SHERPA_COMMIT" ]
git -C "$SRC" apply "$HERE/kirok.patch"

for ABI in arm64-v8a armeabi-v7a; do
  B=$WORK/build-$ABI; ORT=$WORK/ort-$ABI
  rm -rf "$B" "$ORT"; mkdir -p "$B" "$ORT"
  python3 -m zipfile -e "$WORK/dl/onnxruntime-android-$ABI-static_lib-1.28.2.zip" "$ORT"
  # CMake takes these before it looks for them in ~/Downloads, /tmp or on the web, and checks their hash again.
  find "$WORK/dl" -maxdepth 1 \( -name '*.tar.gz' -o -name 'kissfft-*.zip' \) -exec cp -t "$B" {} +
  # Paths end up in messages (__FILE__): neutral names for all three roots. No debug data, it would change the build ID.
  MAP="-g0 -ffile-prefix-map=$B=build -ffile-prefix-map=$SRC=sherpa-onnx -ffile-prefix-map=$NDK=ndk"
  # relr: the same relocations in a packed form, which Android reads since 11 (API 30; the app starts at 33).
  LINK="-Wl,--strip-debug -Wl,--pack-dyn-relocs=relr -Wl,-Map=$B/jni.map"
  export SHERPA_ONNXRUNTIME_LIB_DIR=$ORT/onnxruntime-android-$ABI-static_lib-1.28.2/lib
  export SHERPA_ONNXRUNTIME_INCLUDE_DIR=$ORT/onnxruntime-android-$ABI-static_lib-1.28.2/include
  "$WORK/tools/bin/cmake" -G Ninja -DCMAKE_MAKE_PROGRAM="$WORK/tools/bin/ninja" -S "$SRC" -B "$B" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=$ABI -DANDROID_PLATFORM=android-$API \
    -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DCMAKE_C_FLAGS="$MAP" -DCMAKE_CXX_FLAGS="$MAP" \
    -DCMAKE_SHARED_LINKER_FLAGS="$LINK" \
    -DSHERPA_ONNX_ENABLE_JNI=ON -DSHERPA_ONNX_ENABLE_SPEAKER_DIARIZATION=ON -DSHERPA_ONNX_ENABLE_TTS=OFF \
    -DSHERPA_ONNX_ENABLE_WEBSOCKET=OFF -DSHERPA_ONNX_ENABLE_C_API=OFF -DSHERPA_ONNX_ENABLE_BINARY=OFF \
    -DSHERPA_ONNX_ENABLE_PYTHON=OFF -DSHERPA_ONNX_ENABLE_TESTS=OFF -DSHERPA_ONNX_ENABLE_CHECK=OFF \
    -DSHERPA_ONNX_ENABLE_PORTAUDIO=OFF -DSHERPA_ONNX_ENABLE_RKNN=OFF -DSHERPA_ONNX_ENABLE_QNN=OFF \
    -DSHERPA_ONNX_LINK_LIBSTDCPP_STATICALLY=OFF > "$B/cmake.log" 2>&1 || { tail -30 "$B/cmake.log" >&2; exit 1; }
  "${NINJA:-$WORK/tools/bin/ninja}" -C "$B" -j "$JOBS" sherpa-onnx-jni > "$B/ninja.log" 2>&1 || { tail -30 "$B/ninja.log" >&2; exit 1; }
  mkdir -p "$WORK/out/$ABI"
  "$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-all -o "$WORK/out/$ABI/libsherpa-onnx-jni.so" "$B/lib/libsherpa-onnx-jni.so"
done

# ---- the AAR: Kotlin classes of the official one, our libraries, fixed order and dates
python3 "$HERE/pack.py" "$AAR" "$WORK/out" "$WORK/out/sherpa-onnx-kirok-2.0.4.aar"
(cd "$WORK/out" && sha256sum arm64-v8a/*.so armeabi-v7a/*.so ./*.aar)
