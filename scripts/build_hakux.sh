#!/usr/bin/env bash
# Builds libcore_hakux.so from hakuX-lr (GPL-3.0-or-later) and hakux.patch. Run it on Linux.
# Needs NDK r29 in $ANDROID_NDK_HOME, CMake 3.31, Ninja and Python 3.
set -euo pipefail
cd "$(dirname "$0")/.."
COMMIT=fab4aacd7533f6c3d284305dde1e20946465287e   # after 0.39.1
OUT="$PWD/app/src/main/jniLibs/arm64-v8a"; PATCH="$PWD/scripts/hakux.patch"; WORK="${1:-$HOME/dualwield-hakux}"
[ -d "$WORK/hakux" ] || git clone --filter=blob:none https://github.com/portare-ch/hakuX-lr "$WORK/hakux"
cd "$WORK"
git -C hakux checkout -q "$COMMIT"
patch -N -p1 -d hakux < "$PATCH" || true
patch -N -p1 -d hakux < "${PATCH%.patch}-net.patch" || true
python3 hakux/tools/native/linux-deps.py --dest deps
cmake -S hakux/native -B out -G Ninja -DCMAKE_BUILD_TYPE=Release \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 -DNC_DEPS="$WORK/deps" -DHAKUX_FEX_DIR="$WORK/deps/fex" \
  -DHAKUX_BUILD_TESTS=OFF -DHAKUX_BUILD_LIBRETRO=ON -DHAKUX_DSP_JIT=OFF -DHAKUX_VERSION=0.39.1-dw
ninja -C out hakux_libretro
mkdir -p "$OUT"
"$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip \
  -o "$OUT/libcore_hakux.so" out/hakux-lr_libretro_android.so
