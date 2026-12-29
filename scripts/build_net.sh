#!/bin/bash
# Builds libdwnet.so (folder net/) into app/src/main/jniLibs. Needs Rust with the Android targets and the NDK.
#   scripts/build_net.sh [arm64-v8a] [x86_64]        both when nothing is named
set -euo pipefail
cd "$(dirname "$0")/.."
SDK="${ANDROID_HOME:-$HOME/AppData/Local/Android/Sdk}"
NDK="${ANDROID_NDK_HOME:-$SDK/ndk/27.2.12479018}"
API=29
case "$(uname -s)" in
    Linux) host=linux-x86_64; cmd=""; exe="" ;;
    Darwin) host=darwin-x86_64; cmd=""; exe="" ;;
    *) host=windows-x86_64; cmd=.cmd; exe=.exe; NDK="$(cygpath -m "$NDK")" ;;
esac
BIN="$NDK/toolchains/llvm/prebuilt/$host/bin"
[ -d "$BIN" ] || { echo "NDK not found: $NDK" >&2; exit 1; }
[ $# -gt 0 ] || set -- arm64-v8a x86_64
for abi in "$@"; do
    case "$abi" in
        arm64-v8a) target=aarch64-linux-android ;;
        x86_64) target=x86_64-linux-android ;;
        *) echo "unknown ABI $abi" >&2; exit 1 ;;
    esac
    rustup target list --installed | grep -qx "$target" || rustup target add "$target"
    env_target=${target//-/_}
    upper=$(echo "$env_target" | tr a-z A-Z)
    export "CC_$env_target=$BIN/$target$API-clang$cmd" "AR_$env_target=$BIN/llvm-ar$exe"
    export "CARGO_TARGET_${upper}_LINKER=$BIN/$target$API-clang$cmd"
    # no paths of this computer in the library
    export "CARGO_TARGET_${upper}_RUSTFLAGS=--remap-path-prefix=$(cd ~ && (pwd -W 2>/dev/null || pwd))=~"
    cargo build --manifest-path net/Cargo.toml --locked --release --lib --target "$target" -j "${JOBS:-2}"
    out=app/src/main/jniLibs/$abi
    mkdir -p "$out"
    cp "${CARGO_TARGET_DIR:-net/target}/$target/release/libdwnet.so" "$out/libdwnet.so"
    align=$("$BIN/llvm-readelf$exe" -lW "$out/libdwnet.so" | awk '$1 == "LOAD" { print $NF }' | sort -u)
    [ "$align" = 0x4000 ] || { echo "$abi: pages are aligned to $align, not 16 KB" >&2; exit 1; }
    echo "$abi: $(stat -c %s "$out/libdwnet.so" 2>/dev/null || stat -f %z "$out/libdwnet.so") bytes"
done
