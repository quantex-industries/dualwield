#!/usr/bin/env bash
# Downloads the prebuilt open-source pieces that are bundled in the APK.
# Libretro nightlies are rolling builds; SHA256SUMS records what was fetched.
set -euo pipefail
cd "$(dirname "$0")/.."
ABI="${1:-arm64-v8a}"
case "$ABI" in arm64-v8a) CORES="melondsds mgba gpsp mupen64plus_next_gles3 armsx2";; *) CORES="melondsds mgba gpsp mupen64plus_next_gles3";; esac
OUT="app/src/main/jniLibs/$ABI"; TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
mkdir -p "$OUT"
# gpSP only runs GBA games that are played over the wireless adapter or cable, which mGBA's core can not do.
for c in $CORES; do
  curl -fL --retry 3 -o "$TMP/$c.zip" "https://buildbot.libretro.com/nightly/android/latest/$ABI/${c}_libretro_android.so.zip"
  mkdir "$TMP/$c"; unzip -q "$TMP/$c.zip" -d "$TMP/$c"
  cp "$TMP/$c/${c}_libretro_android.so" "$OUT/libcore_${c}.so"
done
if [ "$ABI" = arm64-v8a ]; then
  # Mesa Turnip for Adreno 6xx/7xx, AdrenoTools package format
  curl -fL --retry 3 -o app/src/main/assets/turnip.zip \
    https://github.com/K11MCH1/AdrenoToolsDrivers/releases/download/v26.0.0-rc08/Turnip_v26.0.0_R8.zip
  # ParaLLEl-RDP needs a build with working 8/16-bit storage: libretro/RetroArch#19955 tested this one on the Thor
  curl -fL --retry 3 -o app/src/main/assets/turnip_n64.zip \
    https://github.com/MrPurple666/purple-turnip/releases/download/vturnip_mrpurple_T30-toasted.adpkg/turnip_mrpurple_T30-toasted.adpkg.zip
  echo "f65b2d3353fd4aa7190bb5426b94468e99ffea7a58a830bc0c4651db89353227 *app/src/main/assets/turnip_n64.zip" | sha256sum -c
  # Runtime data the PS2 core requires (fonts, shaders, game database)
  git clone -q --depth 1 --filter=blob:none --sparse https://github.com/ARMSX2/ARMSX2 "$TMP/armsx2-src"
  git -C "$TMP/armsx2-src" sparse-checkout set --cone bin/resources
  rm -f app/src/main/assets/pcsx2_resources.zip
  python - "$TMP/armsx2-src/bin/resources" app/src/main/assets/pcsx2_resources.zip <<'PY'
import os,sys,zipfile
src,out=sys.argv[1:]
assert os.path.isfile(os.path.join(src,'GameIndex.yaml')), 'ARMSX2 resources missing'
with zipfile.ZipFile(out,'w',zipfile.ZIP_DEFLATED) as z:
    for r,_,fs in os.walk(src):
        for f in fs:
            p=os.path.join(r,f); z.write(p,os.path.relpath(p,src).replace(os.sep,'/'))
PY
  git -C "$TMP/armsx2-src" rev-parse HEAD > scripts/ARMSX2_RESOURCES_COMMIT
fi
sha256sum app/src/main/jniLibs/*/*.so app/src/main/assets/*.zip > scripts/SHA256SUMS
