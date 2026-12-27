# DualWield

A standalone DS, GBA (also GB/GBC), N64 and PS2 emulator for the AYN Thor and other dual-screen Android handhelds. It is one app with one Vulkan presenter that drives both screens.

![A DS game running across both screens](docs/dual-screen.png)

*Captured in an Android emulator set to the Thor's two screen sizes, running the homebrew game [Traffic Escape DS](https://github.com/Warioware64/Traffic-Escape-DS).*

> **Status:** early. DS and GBA were tested in an Android emulator. PS2 runs on a real Thor. The N64 driver change in 0.1.3 still needs confirming on one. No games or BIOS files are included.

| System | Core | Rendering |
|---|---|---|
| DS | melonDS DS | software, native resolution |
| GBA / GB / GBC | mGBA | software |
| N64 | Mupen64Plus-Next + ParaLLEl-RDP | Vulkan, 2x by default |
| PS2 | ARMSX2 (PCSX2 for ARM64) | Vulkan, 2x by default |

- The library uses both screens: games on top, the selected one on the lower screen.
- DS: top screen on the main display, touch screen on the lower one.
- One-screen games: the lower screen shows portrait art, logo, details, save slots and a star rating. These come from files already on the device; nothing is downloaded. Artwork is read from iiSU's media folder and ES-DE's `downloaded_media`; texts and ratings from ES-DE's `gamelist.xml`, also when it sits in the ROM folder. iiSU keeps the texts it scrapes itself in private storage, which other apps cannot read. Your own covers go in `/sdcard/DualWield/covers/<system>/<file name>.png`.
- Controls: one remappable layout for every system, with shortcuts for the menu, save states and fast forward. "Test buttons and sticks" shows what the controller sends. For games that ignore the sticks, the left stick can also work as the D-pad.
- PS2 BIOS: add a `.bin`, `.zip` or `.7z` dumped from your own console in Settings.
- Graphics driver: bundled Mesa Turnip for Adreno 6xx/7xx through libadrenotools, the system driver, or any AdrenoTools package. N64 has its own choice and its own bundled Turnip build, because ParaLLEl-RDP stays black on Adreno 740 with others. If a start crashes with a custom driver, that system uses the system driver next time.
- Files live in `/sdcard/DualWield`: `saves`, `states`, and `system/pcsx2/bios` for a PS2 BIOS dumped from your own console.

## Launching from a frontend

Component `dev.dualwield.emu/.LaunchActivity`. Pass the game as VIEW data (`content://` or `file://`) or as a path in the string extra `rom`. The optional extra `system` is `nds`, `gba`, `n64` or `ps2`.

    adb shell am start -n dev.dualwield.emu/.LaunchActivity -e system nds -e rom /sdcard/ROMs/nds/game.nds

For iiSU, use Settings > "Add DualWield to iiSU" in the app. It adds DualWield to iiSU's emulator lists and keeps the originals in `/sdcard/DualWield/iisu-backup`. Restart the device afterwards, then choose DualWield in each console's settings.

## Building

Needs JDK 17, Android SDK 35, NDK 27.2.12479018 and CMake 3.22.1.

    bash scripts/fetch_cores.sh          # prebuilt cores, Turnip and PS2 resources
    ./gradlew assembleRelease            # arm64
    ./gradlew assembleDebug -Pabi=x86_64 # Android emulator; fetch_cores.sh x86_64 first, no PS2

Libretro nightlies are rolling builds. `scripts/SHA256SUMS` records the ones last fetched.

## License

GPL-3.0. Cores and drivers keep their own licenses: melonDS DS (GPL-3.0), mGBA (MPL-2.0), Mupen64Plus-Next (GPL-2.0), ARMSX2 (GPL-3.0), Mesa Turnip (MIT), libadrenotools (BSD-2-Clause). The Inter typeface is under the SIL Open Font License (`licenses/Inter-OFL.txt`).
