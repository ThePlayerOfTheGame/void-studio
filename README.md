<p align="center">
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="docs/images/banner-light.svg">
    <img src="docs/images/banner-dark.svg" width="100%" alt="Void Studio: Roblox Studio on your Android phone">
  </picture>
</p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPL--3.0-478061?style=flat-square&labelColor=1a2a20" alt="License: GPL-3.0"></a>
  <img src="https://img.shields.io/badge/Android-8.0%2B-478061?style=flat-square&labelColor=1a2a20&logo=android&logoColor=white" alt="Android 8.0 or newer">
  <img src="https://img.shields.io/badge/arch-arm64%20%7C%20x86__64-478061?style=flat-square&labelColor=1a2a20" alt="Architectures: arm64 and x86_64">
  <img src="https://img.shields.io/badge/RAM-4%20GB%2B-478061?style=flat-square&labelColor=1a2a20" alt="4 GB of RAM or more">
  <img src="https://img.shields.io/badge/root-not%20needed-478061?style=flat-square&labelColor=1a2a20" alt="No root needed">
  <img src="https://img.shields.io/badge/status-experimental-b5893a?style=flat-square&labelColor=1a2a20" alt="Status: experimental">
</p>

<p align="center">
  <a href="#what-it-does">Features</a> &nbsp;•&nbsp;
  <a href="#requirements">Requirements</a> &nbsp;•&nbsp;
  <a href="#performance">Performance</a> &nbsp;•&nbsp;
  <a href="#how-it-works">How it works</a> &nbsp;•&nbsp;
  <a href="#building">Building</a> &nbsp;•&nbsp;
  <a href="CREDITS.md">Credits</a>
</p>

<br>

Roblox Studio on Android phones. The real Windows Studio runs under Wine inside a small
Void Linux userland, and it is drawn by a built-in X server. You can edit with a touch-first
layout or use the full desktop window. No root needed.

<p align="center">
  <img src="docs/images/home.png" width="270" alt="Void Studio's home screen: the Void Studio mark, 'Ready to create', and the Open Studio and Desktop mode buttons">
  &nbsp;&nbsp;
  <img src="docs/images/handoff.gif" width="270" alt="Opening Studio: the mark hops to the middle of the screen, swivels and punches through its ring into Studio's start page">
</p>

> [!WARNING]
> This is an experimental, unofficial project. It is not made by or affiliated with Roblox. Expect rough
> edges, slow first starts on older phones, and breakage when Roblox ships a Studio update.

## What it does

- **Installs everything on the phone itself.** The first setup downloads Void Linux, Wine,
  DXVK and WebView2, then runs Roblox's own Studio installer from Roblox's servers. The app
  never contains Roblox Studio. You sign in with your own Roblox account.
- **Runs on many kinds of phones.** It checks what the phone can do instead of assuming:
  - **x86 translation:** FEX (ARM64EC) on ARMv8.1+ CPUs, and box64 on older ARMv8.0 chips.
  - **Graphics:** Turnip Vulkan on Adreno GPUs, and Mesa's software Vulkan (lavapipe) on Mali,
    PowerVR and emulators.
  - **Memory:** phones under 6 GB of RAM run with leaner settings.
- **Has two ways to edit:**
  - **Mobile mode:** Studio's 3D view with a touch layout, a script editor, plugin menus and
    multi-touch in Play. Studio's own dialogs open over the place, as on a desktop, or as the
    app's own sheet. Explorer, Properties, Output, the Toolbox, the Asset Manager, Comments and
    the Assistant are tabs. Their lists scroll with the finger, pixel for pixel, and a panel that
    is still being made shows Studio's own three-square loading mark instead of a black screen.
  - **Animator add-on:** Moon Animator 2 and Eclipse Animator are laid out for a phone, with the
    timeline along the top and touch buttons for play, frame steps, increments and move/rotate.
  - **Studio Build Suite add-on:** when SBS is open, its toolbar gets finger-sized buttons, sits
    below the tab strip, and can collapse to a small tab or scroll when the screen is short. The
    plugin itself is not changed, and its layout is restored when you leave mobile mode.
  - **Native Beta Features:** Studio's Beta Features window is shown as a phone-sized tab with
    search, filters, the Auto-Enable switch, and Save/Cancel that go through Studio.
  - **Creator Hub pages:** Studio's web panels need WebView2, which is too heavy for a phone. Manage
    Audience after a publish opens instead in Android's own WebView, signed in as your Studio account.
  - **Desktop mode:** the complete Studio window, for a mouse and keyboard or a larger screen.
- **Opens "Edit in Studio" links.** Android offers Void Studio for Roblox's `roblox-studio:` links,
  from the website or another app, and opens the place in it.
- **Keeps your sign-in and places through updates** to Studio, Wine or the app.
- **Opens local places offline.** While online it caches what your local places use; without a
  connection a loopback-only proxy answers Studio from that cache.

## Requirements

| | |
|---|---|
| Android | 8.0 or newer (API 26+) |
| CPU | 64-bit ARM (arm64-v8a), or an x86_64 emulator |
| RAM | **4 GB or more.** On 3 GB phones setup works, but Studio usually runs out of memory at sign-in. Warning provided for those with less than adequate memory. |
| Storage | Several GB free. Setup checks the space before each big download and says how much it needs. |
| Network | Needed for the first setup and for Studio itself |

The project has been tested on these:

| Device | Hardware | Result |
|---|---|---|
| POCO F1 | Snapdragon 845, 6 GB | FEX + Turnip; works |
| Android emulator | x86_64 with lavapipe, 4 GB | Works |
| Galaxy A20 | Exynos 7904, Mali, 3 GB | box64 + lavapipe; reaches sign-in, runs out of memory |

## Performance

Studio is a desktop program translated from x86 and drawn through a translated Direct3D, so a phone has
to work hard. What the app does to keep it usable:

| | |
|---|---|
| **Rest when idle** | After 20 s without a touch, and whenever the app leaves the screen, Studio is told it lost the focus, which starts its own render throttle. When the app leaves the screen Studio is also told the monitor went off, so it stops drawing until you come back (on software rendering, about 1.5 cores down to a third of one). An idle Studio otherwise kept a POCO F1's big cores busy until they overheated and dropped to half speed. |
| **GPU path** | Turnip draws straight to memory (no tile flicker), frames are presented with MAILBOX so none tears, and the X server's copy reads cached buffers. About 55 frames/s while turning the camera on a Snapdragon 845. |
| **Memory tiers** | Under 6 GB, or with *Memory saver* on: fewer DXVK and software-rendering threads, a small video-memory budget, single-process WebView2, a plainer edit view and a lean built-in plugin set. |
| **Less to load** | Mobile mode sets aside Studio's built-in plugins it never shows, and Studio's crash uploader is stopped once Studio is up (about 100 MB). |
| **No hidden browser** | The Toolbox's Creator Store web page is switched off on the phone: it started a WebView2 browser of about 1.1 GB as a place opened, swapped a 6 GB phone for half a minute, and always failed to load. The Toolbox shows its regular asset list instead. |
| **Panels when needed** | The Toolbox, Asset Manager, Comments and Assistant are made the first time their tab is opened, not as every place opens; each one made at startup was another window and another resize of the 3D view. |
| **Turning the phone** | The panel strip beside Studio's window is sized for both orientations, so rotating only reshapes the 3D view: about 0.6 s to landscape and 2 s back, where Studio's window used to be relaid out twice (8 to 11 s). |

## How it works

```
 Android app (Java)            home screen, Places screen, touch overlay, settings
   └─ lorie X server           Termux:X11's X11 server, drawing into an Android surface
       └─ PRoot                runs a Linux userland without root
           └─ Void Linux       glibc root filesystem, managed with XBPS
               └─ Soda Wine    + FEX or box64 (x86 → ARM), DXVK (D3D → Vulkan), Turnip or lavapipe
                   └─ Roblox Studio (installed on the phone by Roblox's own installer)
```

Everything lives in the app's private storage. Uninstalling the app removes all of it.
[`docs/NOTES.md`](docs/NOTES.md) explains the design choices, memory measurements and known problems.

## Building

The app is built from source; there are no prebuilt releases yet. Clone with submodules, since the
X server sources are one:

```sh
git clone --recurse-submodules <repository URL>
```

You need the Android SDK and NDK, then:

```sh
tools/fetch-proot.sh                 # PRoot binaries (checksum-pinned, not kept in git)
./gradlew :studio:assembleDebug      # → studio/build/outputs/apk/debug/studio-droid-debug.apk
```

[`docs/BUILDING.md`](docs/BUILDING.md) covers the rest:
- signing,
- the prebuilt box64, Turnip and FEX bundle,
- the WebStudio assets,
- the native touch DLL,
- on-device debugging.

Run the tests with `python3 -m unittest discover -s tests`.

## Project layout

| Path | What's there |
|---|---|
| `studio/` | **The Void Studio app.** Java sources are in `studio/src/main/java/player/studiodroid/`. |
| &nbsp;&nbsp;`home/` | Home screen, setup progress, the logo hand-off animation (`LogoHandoff`) |
| &nbsp;&nbsp;`places/` | Studio's start page (Places) and the file picker |
| &nbsp;&nbsp;`runtime/` | Setup and the Linux/Wine runtime: downloads, PRoot, the X server service, audio |
| &nbsp;&nbsp;`overlay/` | Mobile mode's layer over Studio: touch controls, script editor, plugin menus, sign-in |
| &nbsp;&nbsp;`input/` | Turning touches into Studio input, including the native multi-touch client |
| &nbsp;&nbsp;`settings/` | Studio and experience settings screens |
| &nbsp;&nbsp;`ui/` | Shared colours, fonts and Studio-style drawing |
| `studio/src/main/assets/scripts/` | Scripts that run inside the Linux userland: setup, the Studio launcher, the window and dialog helpers |
| `lorie/`, `lorie-stub/` | Termux:X11's X server, which Void Studio is built on, and the API stub it compiles against |
| `tools/` | Sources of the Windows helpers, build helpers (PRoot, the Void extras, WebStudio) and the credits generator |
| &nbsp;&nbsp;`luau/` | Readers for Studio's signed built-in plugins: decompress an `.rbxm`, pull a script's bytecode, disassemble it (Luau bytecode v14) |
| `tests/` | Python unit tests for the scripts and the touch protocol |
| `third_party/` | The credits list and every third-party license text |
| `docs/` | [Architecture](docs/ARCHITECTURE.md), building, design notes, and the original Termux:X11 README |

## Credits

Void Studio is built on the work of many open-source projects, including:
- Termux:X11 and Termux
- PRoot
- Void Linux
- Wine and Bottles' Soda
- FEX-Emu, box64
- Mesa, DXVK
- the X.Org libraries

[**CREDITS.md**](CREDITS.md) lists every project with what it's used for, its license, and how
this project meets that license. The full license texts are in
[`third_party/licenses/`](third_party/licenses/).

## License

Void Studio is a fork of [Termux:X11](https://github.com/termux/termux-x11) and is licensed,
like it, under the **GNU General Public License v3.0**. See [`LICENSE`](LICENSE).

Roblox and Roblox Studio are trademarks of Roblox Corporation. This project is not affiliated
with or endorsed by Roblox Corporation, Microsoft, Void Linux, Termux or any other project listed
in the credits. Using Roblox Studio is subject to
[Roblox's Terms of Use](https://en.help.roblox.com/hc/en-us/articles/115004647846). Void Studio
does not ship or modify Studio's files. It does change some of Studio's settings, and it loads two helper
DLLs into the running Studio: one for its menus and one for multi-touch in Play. You use it at your own risk.
