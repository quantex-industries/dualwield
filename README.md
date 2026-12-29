# DualWield

A standalone DS, GBA (also GB/GBC), N64, PS2 and Xbox emulator for the AYN Thor and other dual-screen Android handhelds. It is one app with one Vulkan presenter that drives both screens.

![A DS game running across both screens](docs/dual-screen.png)

*Captured in an Android emulator set to the Thor's two screen sizes, running the homebrew game [Traffic Escape DS](https://github.com/Warioware64/Traffic-Escape-DS).*

> **Status:** early. DS and GBA were tested in an Android emulator. PS2 runs on a real Thor. The N64 driver change in 0.1.3 still needs confirming on one. No games or BIOS files are included.

| System | Core | Rendering |
|---|---|---|
| DS | melonDS DS | software, native resolution |
| GBA / GB / GBC | mGBA | software |
| N64 | Mupen64Plus-Next + ParaLLEl-RDP | Vulkan, 4x by default |
| PS2 | ARMSX2 (PCSX2 for ARM64) | Vulkan, 3x by default |
| Xbox (experimental) | hakuX-lr | Vulkan, up to 2x by default |

Xbox needs no BIOS. It was tested on a Pixel with free test programs, not with real games yet. Xbox 360 and PS4 games are listed too, but open in a separate app that you install yourself: Xendroid+ or Bachata S4. Opening games there is untested.

- The library uses both screens: games on top, the selected one on the lower screen. On top, the chosen game fills the screen, with shelves of saves and games below.
- Guide: the Xbox button (or the menu shortcut) opens it over any game and in the library, on the lower screen if there is one. It has recent games, party and chat, the game's own menu, captures and your account, and below them notifications, DW Pass, store, search and volume.
- Home button: on a handheld such as the AYN Thor it can open the guide as well. Turn it on under Settings > Controls > Home button opens the menu. Android only allows this through an accessibility service; this one gets no screen content, uses the home button only, and only while DualWield is in front. Press it twice quickly for your home screen.
- Captures: hold the menu or Xbox button for 3 seconds to record a clip, and again to stop. Clips and screenshots are saved to `Movies/DualWield` and `Pictures/DualWield` and shown on the guide's Share tab. Android asks before each recording. The microphone permission is only used to record the app's own sound.
- Store: DualWield and its own apps, and the apps it works with, such as iiSU. Packages come straight from each app's release page on GitHub, are checked against the checksum given there, and Android asks before each installation. There are no games in it.
- DualWield Network (off until you turn it on): friends, chat, parties and game invites straight from device to device. Pick a gamertag and a profile picture; no e-mail address or password. See [Playing together](#playing-together).
- Cover flow: with one screen, turn the device sideways to flick through your games. Settings > Library and iiSU turns it on or off, also with two screens.
- Save states show up in the library with a picture. Pick one to continue from there.
- DS: top screen on the main display, touch screen on the lower one. With one screen, choose side by side, stacked, large and small, one screen, or blended, where the touch screen fades into a corner of the big one.
- One-screen games: the lower screen shows portrait art, logo, details, save slots and a star rating. These come from files already on the device; nothing is downloaded. Artwork is read from iiSU's media folder and ES-DE's `downloaded_media`; texts and ratings from ES-DE's `gamelist.xml`, also when it sits in the ROM folder. iiSU keeps the texts it scrapes itself in private storage, which other apps cannot read. Your own covers go in `/sdcard/DualWield/covers/<system>/<file name>.png`.
- Updates: Settings > Updates and reports > Check for an update gets new versions from the releases here and installs them. It also looks for one when the app opens, every six hours at most; that can be switched off.
- Reports: Settings > Updates and reports > Report a problem opens a new issue here with the log of the last game filled in. Names of games, files and controllers are taken out first, and nothing is sent before you press Send.
- Controls: one remappable layout for every system, with shortcuts for the menu, save states and fast forward. "Test buttons and sticks" shows what the controller sends. 
- Widescreen (on by default): fills the screen in every system. PS2 games with a patch, and the N64 and DS games listed in `app/src/main/assets/widescreen.tsv`, also show a wider view. Everything else is stretched.
- Match screen resolution (on by default): N64 and PS2 draw at about the screen's own resolution. Turn it off if a game runs slowly. DS and GBA always draw at the console's resolution.
- The left stick works as the D-pad in DS and GBA games, which have no stick, and in the Budokai Tenkaichi games, whose menus only read the D-pad. Change this for all games in Controls, or for one game in its own menu > Controls.
- Test log: Settings > Updates and reports > Share log makes one text file with buttons, sticks, screens, graphics driver and errors. It includes game names and stays on the device until you share it.
- Saved shaders: where a system supports it, shaders are saved while you play and prepared at the next start, with a progress window. New places can still add new ones. "Prepare all shaders (test)" also builds likely ones ahead of time from the files of a game; it only guesses right for a part of them.
- PS2 BIOS: add a `.bin`, `.zip` or `.7z` dumped from your own console in Settings.
- Graphics driver: bundled Mesa Turnip for Adreno 6xx/7xx through libadrenotools, the system driver, or any AdrenoTools package. On PowerVR phones with Android 15 or newer, experimental [FreePVR](https://github.com/freesilicon/mesa) builds can be downloaded and installed with one tap; DualWield checks each file against a fixed SHA-256. N64 has its own choice and its own bundled Turnip build, because ParaLLEl-RDP stays black on Adreno 740 with others. If a start crashes with a custom driver, that system uses the system driver next time.
- Files live in `/sdcard/DualWield`: `saves`, `states`, and `system/pcsx2/bios` for a PS2 BIOS dumped from your own console.

## Playing together

Guide > Account > Gamertag gives you a name that friends can search for; Friends on the same page shows requests, sends new ones and lists everybody. Friend codes and QR codes still work. Only friends get your profile picture.

You don't have to be online at the same time to become friends. A request for somebody who is away waits on the same name server until they open DualWield. It is encrypted for them and signed by you; others can see that something waits, but not from whom. A modified app could delete it, so DualWield leaves it again if there is no answer. Chat and games still need both of you online.

A gamertag is a signed record on iroh's public name server, so it is public, together with your friend code. There is no owner of names behind it: DualWield never takes a name that is in use, but a name that was not online for a while can be taken by somebody else, and a modified app could overwrite one. So when you add somebody, make sure it is them.

Everybody needs their own copy of the same game file; games, BIOS files and saves are never sent. This is new and was only tested between one Android emulator and a PC so far.

| System | How | Good to know |
|---|---|---|
| N64 | up to 4 controllers in one game | everybody's game waits for the slowest connection |
| DS | the console's own wireless | made for one Wi-Fi network; over the internet only slow games such as trading are likely to work |
| GBA | link cable of some games, such as Pokémon Gen 3 and Advance Wars | uses the gpSP core |
| Xbox | system link | experimental |

Connections use [iroh](https://github.com/n0-computer/iroh). Its public servers help devices find each other and pass on encrypted data if they cannot connect directly, so they see IP addresses and times, but not the content. They are meant for hobby use and come without a guarantee. Friends can see your IP address unless you turn on "Use relays only". Only add people you know.

## Launching from a frontend

Component `dev.dualwield.emu/.LaunchActivity`. Pass the game as VIEW data (`content://` or `file://`) or as a path in the string extra `rom`. The optional extra `system` is `nds`, `gba`, `n64`, `ps2` or `xbox`.

    adb shell am start -n dev.dualwield.emu/.LaunchActivity -e system nds -e rom /sdcard/ROMs/nds/game.nds

For iiSU, use Settings > Library and iiSU > "Add DualWield to iiSU" in the app. It adds DualWield to iiSU's emulator lists and keeps the originals in `/sdcard/DualWield/iisu-backup`. Restart the device afterwards, then choose DualWield in each console's settings.

## Building

Needs JDK 17, Android SDK 35, NDK 27.2.12479018 and CMake 3.22.1.

    bash scripts/fetch_cores.sh          # prebuilt cores, Turnip and PS2 resources
    bash scripts/build_hakux.sh          # Xbox core, on Linux with NDK r29
    ./gradlew assembleRelease            # arm64
    ./gradlew assembleDebug -Pabi=x86_64 # Android emulator; fetch_cores.sh x86_64 first, no PS2

Libretro nightlies are rolling builds. `scripts/SHA256SUMS` records the ones last fetched.

## License

AGPL-3.0. Cores and drivers keep their own licenses: melonDS DS (GPL-3.0), mGBA (MPL-2.0), gpSP (GPL-2.0), Mupen64Plus-Next (GPL-2.0), ARMSX2 (GPL-3.0), hakuX-lr (GPL-3.0) with FEX (MIT), Mesa Turnip (MIT), libadrenotools (BSD-2-Clause). Widescreen codes come from [libretro-database](https://github.com/libretro/libretro-database) (CC BY-SA 4.0). The Inter typeface is under the SIL Open Font License (`licenses/Inter-OFL.txt`). DualWield Network uses iroh (MIT or Apache-2.0) and other Rust crates (`licenses/dwnet-crates.txt`). The app lists every bundled component under Settings > About > Licenses; full texts and build scripts are in `licenses` and `scripts`.
