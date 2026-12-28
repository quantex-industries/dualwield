#!/usr/bin/env bash
# Builds libyuzu-android.so from Eden source (GPL-3.0-or-later) and eden.patch. Run it on Linux.
# Needs NDK r28c in $ANDROID_NDK_HOME, CMake 3.31, Ninja, glslangValidator, pkg-config and about 7 GB of memory.
set -euo pipefail
cd "$(dirname "$0")/.."
REPO=https://git.eden-emu.dev/eden-emu/eden.git
COMMIT=58c1e20ee58efa3900ba616207d460886214480b   # v0.2.1
OUT="$PWD/app/src/main/jniLibs/arm64-v8a"; WORK="${1:-$HOME/dualwield-eden}"
[ -d "$WORK/eden" ] || git clone "$REPO" "$WORK/eden"
git -C "$WORK/eden" checkout -q "$COMMIT"
patch -N -p1 -d "$WORK/eden" < scripts/eden.patch || true
patch -N -p1 -d "$WORK/eden" < scripts/eden-net.patch || true
cmake -S "$WORK/eden" -B "$WORK/out" -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static -DANDROID_ARM_NEON=true \
  -DENABLE_QT=0 -DENABLE_WEB_SERVICE=1 -DYUZU_USE_CPM=ON -DCPMUTIL_FORCE_BUNDLED=ON -DYUZU_USE_BUNDLED_FFMPEG=ON \
  -DBUILD_TESTING=OFF -DYUZU_TESTS=OFF -DDYNARMIC_TESTS=OFF
ninja -C "$WORK/out" yuzu-android
mkdir -p "$OUT"
"$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip --strip-unneeded \
  -o "$OUT/libyuzu-android.so" "$(find "$WORK/out" -name libyuzu-android.so | head -1)"
