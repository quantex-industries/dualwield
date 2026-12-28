#!/usr/bin/env bash
# Builds libeglantine.so from Eglantine source (GPL-3.0-or-later) and eglantine.patch. Run it on Linux.
# Needs NDK r28c in $ANDROID_NDK_HOME, CMake 3.31, Ninja, glslangValidator, pkg-config and about 7 GB of memory.
set -euo pipefail
cd "$(dirname "$0")/.."
REPO=https://github.com/Eglantine-Community/Eglantine.git
COMMIT=5e60a33f137aebff3001e67fee433ccbe235c3b6   # v1.2.0
OUT="$PWD/app/src/main/jniLibs/arm64-v8a"; WORK="${1:-$HOME/dualwield-eglantine}"
[ -d "$WORK/eglantine" ] || git clone "$REPO" "$WORK/eglantine"
git -C "$WORK/eglantine" checkout -q "$COMMIT"
patch -N -p1 -d "$WORK/eglantine" < scripts/eglantine.patch || true
patch -N -p1 -d "$WORK/eglantine" < scripts/eglantine-net.patch || true
cmake -S "$WORK/eglantine" -B "$WORK/out" -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static -DANDROID_ARM_NEON=true \
  -DENABLE_QT=0 -DENABLE_WEB_SERVICE=1 -DYUZU_USE_CPM=ON -DCPMUTIL_FORCE_BUNDLED=ON -DYUZU_USE_BUNDLED_FFMPEG=ON \
  -DBUILD_TESTING=OFF -DYUZU_TESTS=OFF -DDYNARMIC_TESTS=OFF
ninja -C "$WORK/out" yuzu-android
mkdir -p "$OUT"
"$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip --strip-unneeded \
  -o "$OUT/libeglantine.so" "$(find "$WORK/out" -name libyuzu-android.so | head -1)"
