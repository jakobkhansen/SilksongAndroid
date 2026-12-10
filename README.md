# Silksong Android

**Hollow Knight: Silksong** Android port with dual-screen capabilites, optional
Steam integration for game files and cloud saves, and the same for the GOG version.

<p align="center">
  <img src="docs/icon.png" alt="Silksong Android app icon" width="180" />
  <br />
  <em>Thanks to Kaz Kirigiri for artwork and design sketches!</em>
</p>

<p align="center">
  <img width="676" height="751" alt="IMG_1698 (3)" src="https://github.com/user-attachments/assets/54d383c5-69fd-48d2-b201-54bbd94a2e43" />
</p>


## Features

- **Dual screen**: Full implementation of the in-game menu for dual screen devices. Show map, use items, change your crest and more
- **Steam integration (optional)**: Sign in to Steam if you want the app to download game files and/or your Steam cloud saves for you
- **GOG support**: Own the game on GOG? Sign in to GOG and the app downloads it and syncs your GOG cloud saves, or pick the Linux installer (`.sh`) yourself (see [GOG](#gog))
- **High performance**: Compiles to native arm64 via IL2CPP and uses Vulkan shaders
- **Fully open source and legal**: Supply your own game files manually, or sign in to Steam or GOG and the app downloads them for you
- **Compilation on device**: Download the APK and supply the game files, porting happens on device (20–30 min on Snapdragon 8 Gen 2)
- **Mod support (beta)**: BepInEx 5 plugin support (see [Mod support](#modsupport))
- **QoL settings**: Skip intro, set resolution, auto upload/download cloud saves etc.
- **Low input latency**: Direct present shows the newest frame at every refresh, about 30 ms less input lag at 60 Hz (can be turned off in settings)
- **Any device**: Any Android device works, single screen as well.

## Setup

1. Download the latest APK from
   [Releases](https://github.com/jakobkhansen/SilksongAndroid/releases/latest)
   and install it.
2. Supply your own game files. Either copy them across from your PC yourself,
   or let the app fetch them for you by signing in to Steam or GOG.
3. Press the button. The app fetches everything it needs and builds the game.
   The build takes 20–30 minutes on a Snapdragon 8 Gen 2.
4. Play!

Any device should do (tested on the AYN Thor and the Retroid Pocket Flip 2). Open an issue
if your device doesn't work.

### Supplying the game files yourself

If you'd rather not sign in, download the game's **Linux** depot on a PC with
[DepotDownloader](https://github.com/SteamRE/DepotDownloader). The Linux files are the
ones the port is built from; the Windows (1030301) and macOS (1030302) depots will not do,
and the app rejects them:

```sh
DepotDownloader -app 1030300 -depot 1030303 -username <your account> -password <your password> -dir silksong
```

Copy the whole `silksong` folder onto the device, as long as it is on
the device's own storage. Then press **More options** in the app, choose the folder option and
pick it.

```
silksong/                          <-- pick THIS one
├── Hollow Knight Silksong.x86_64
├── UnityPlayer.so
└── Hollow Knight Silksong_Data/
    ├── Managed/
    ├── MonoBleedingEdge/
    ├── Plugins/
    ├── Resources/
    ├── StreamingAssets/
    ├── globalgamemanagers
    ├── resources.assets
    └── ...
```

**The app copies the game files into its own storage** when you start porting, so you need
about 8 GB of free space for that. Once porting is done the app no longer needs it, so you
can delete it to get the space back.

If you set the game up with an earlier version of the app that didn't copy (2.2.0 or
earlier), it will copy the files on the next rebuild. After that you can delete that
folder too.

### GOG

If you own Silksong on GOG, press **More options → Sign in to GOG and download** in the app.
Sign in on GOG's own page; the app checks that your account owns the game, downloads its
**Linux** installer (about 2.5 GB) and unpacks it. That needs about 11 GB of free space while
it runs, and the installer is deleted once it has been unpacked.

You can also download the Linux installer (`hollow_knight_silksong_<version>.sh`) from your GOG
library yourself, put it on the device, press **More options**, choose **The Linux installer
from GOG** and pick the `.sh` file. Don't run or unpack the installer yourself; the app does that.

## Updating the game

When Silksong gets an update, port the new version:

1. Open **Settings → Reset and re-port** and tick **Also delete the game files**.
2. Download the game from Steam or GOG again, or choose a folder or GOG installer with the new
   Linux files (see above), and press **Start porting**.

Your saves and your Steam and GOG sign-ins are kept. The app's settings and the game's own settings
are reset.

## Freeing space

Once the game is ported, **Settings → Clear build cache** deletes the porting tools (Unity, the
C++ compiler and the Android sysroot, about 1.4 GB to download) and the compiled C++ cache. The game
stays playable. The next port or rebuild downloads the tools again and compiles everything from
scratch, so it takes longer.

## Mod support (beta)

BepInEx 5 plugins work, with one catch: since the games compiles to C++ code to get
maximum performance, mods need to be compiled too, so installing or removing a mod means
rebuilding. You can still enable/disable mods without rebuilding. 

1. Open **Mods** from the launcher and press **Install a mod from a folder**.
   Pick the folder the mod came in — the whole folder is copied in, so a mod
   that is a plugin plus its own libraries and config needs no sorting out.
2. Say yes when it offers to rebuild, or carry on and rebuild later.
3. Config files appear in `mods/config` after the first launch.

The Mods screen lists everything it found, marks each one **built** or **not built**, and
says how many patches it applied and every one it could not. The rebuild is incremental,
so installing a new mod should not take long.

**What does not work**: transpilers, patch targets computed at runtime,
`Reflection.Emit`, and loading a DLL discovered at runtime. There is no IL left
by the time the game runs, so nothing can be patched then. The mods screen
names every patch a plugin could not apply, before the build starts.
Plugins with definite missing APIs or required dependencies are marked failed
and left out, rather than breaking compilation for the other mods.

### The configuration menu

Mods that expose settings expect [BepInEx's Configuration
Manager](https://github.com/BepInEx/BepInEx.ConfigurationManager/releases) to be there to
draw them. Install it the same way as any other mod.

Open it with L3+R3. That binding lives in `mods/config/BepInEx.cfg` and because it is a
BepInEx setting like any other, the menu lists it, under Advanced settings.

### Tested mods

Built and played on device. Links go to the page each was downloaded from.

- [BepInEx 5 + Configuration Manager](https://www.nexusmods.com/hollowknightsilksong/mods/26) (only needed for configuration menu)
- [AutoMap](https://www.nexusmods.com/hollowknightsilksong/mods/31)
- [SaveScopedConfig](https://www.nexusmods.com/hollowknightsilksong/mods/1123) (required by AutoMap)
- [Bonfire Teleport](https://www.nexusmods.com/hollowknightsilksong/mods/156) (use the normal in-game map to teleport)
- [Stakes of Marika – Rebirth Anywhere](https://www.nexusmods.com/hollowknightsilksong/mods/46) (partial, no custom spawnpoint)
- [Healthbar & Damage Show](https://www.nexusmods.com/hollowknightsilksong/mods/28)
- [Completionist Map](https://www.nexusmods.com/hollowknightsilksong/mods/675)

If a mod is not working for you, feel free to open an issue, but I cannot guarantee that
all mods will be supported.

## Cloud Saves

Sign in to Steam or GOG on the launcher's **Sign in** button and you get that account's cloud
saves: Steam Cloud, or GOG's cloud saves (the ones GOG Galaxy syncs on Windows and macOS).
Pull before you play, push when you're done, or let the launcher do both automatically (see
settings). Save conflicts are handled, but back your saves up if you want to be certain nothing
is lost.

One account at a time: cloud saves sync with one place, so signing in to Steam signs you out of
GOG and the other way round, including when you sign in to download the game. To switch, sign
out and sign in to the other.

Signing in to Steam, by QR code or password, goes through
[JavaSteam](https://github.com/Longi94/JavaSteam), an open-source Steam client library. Signing
in to GOG happens on GOG's own login page. Your password is never stored: the only thing kept
is the login token Steam or GOG issues in return, encrypted, and it never leaves the device.

## AI assistance

Much of this project was written with AI assistance. Everything in it is reviewed and
tested on real hardware before release.

## Legal

This repository and the APK contain **no game content and nothing Unity-made**. Silksong
is © Team Cherry, and none of its code, art or audio is distributed here. The APK is a
build system: it downloads Unity's toolchain, takes *your* game files, and compiles a
playable build on your own device.

The tooling is MIT-licensed; see [LICENSE](LICENSE). Third-party open-source
components shipped in the APK are listed in [NOTICE.md](NOTICE.md), which also
records what the APK deliberately does *not* contain.

## Building from source

You don't need Unity or any game files to build the APK:

```bash
make player     # once: fetch Unity's Android player module (~642 MB)
make surgery    # once: build bundle-surgery
make dev        # rebuild, repackage, install
```

Requires an Android SDK, JDK 17+ and the .NET 8 SDK; on Windows use Git Bash.
`make docker-apk` does the same in a container. See [COPILOT.md](COPILOT.md)
for the full development loop.
