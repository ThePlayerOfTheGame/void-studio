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

Roblox Studio on Android phones and tablets. The real Windows Studio runs under Wine inside a
small Void Linux userland, and it is drawn by a built-in X server. You can edit with a touch-first
layout (a phone layout, or a three-pane layout on tablets) or use the full desktop window. No root
needed.

<p align="center">
  <img src="docs/images/home.png" width="270" alt="Void Studio's home screen on a phone: the Void Studio mark, 'Ready to create · v0.749', the Open Studio button, and the Desktop mode, Terminal and Repair Void links">
  &nbsp;&nbsp;
  <img src="docs/images/handoff.gif" width="270" alt="Opening Studio: the mark hops to the middle of the screen, swivels and punches through its ring into Studio's start page">
</p>

<p align="center">
  <img src="docs/images/home-tablet.png" width="560" alt="Void Studio's home screen on a tablet in landscape: the same mark, status line, Open Studio button and links, centred">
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
  - **Memory:** tiered **Memory optimizations** menu (auto-enabled on ≤ 3 GB devices, optional on
    4–5 GB devices, normal settings on 6 GB+), with an expandable dropdown in Studio Settings and
    in the Places low-memory popup so you can toggle all optimizations or individual trims.
- **Has two ways to edit:**
  - **Mobile mode:** Studio's 3D view with a touch layout, a script editor, plugin menus, automatic
    Roblox cloud plugin loading (toggleable in Settings or the Places popup), and multi-touch in
    Play. Studio's own dialogs open over the place, as on a desktop, or as the app's own sheet.
    Panel lists scroll with the finger, pixel for pixel, and a panel that is still being made
    shows Studio's own three-square loading mark instead of a black screen.
    - **The layout:** Studio-style ribbon tabs along the top (File, Home, Avatar, Script, Model,
      Plugins) with undo, redo and Play. Under them is a tab strip of open documents: the place,
      with Output docked under its 3D view, and each open script. Explorer and Properties
      open together from the strip's icons, split by a handle you can drag. Select, Move, Scale,
      Rotate and Box Select stay in a row at the bottom (the **Tools** button hides or shows it).
      Turned sideways, a phone keeps this layout and puts Explorer and Properties in a pane beside
      the 3D view.
    - **Tablet layout** (screens 600 dp wide or more, held in landscape): the transform tools move
      into the Home ribbon, and the screen is split into three panes. The **Toolbox** sits in a left
      pane, and **Explorer, Properties, the Terrain Editor and Comments** are tabs in a right pane.
      Drag the edge of either pane to resize it (a grey preview shows the new size) or the
      Explorer/Properties divider to share the height. The 3D view, Output, scripts and wider panels
      such as the Asset Manager, the Assistant and Manage Plugins open as document tabs in the
      middle. Floating dialogs stay card-sized, and Studio's 3D view renders at half resolution to
      keep a large screen fast.
    - **Remembers the mode:** Android can restart the app in the background; it comes back in the
      mode you were using (mobile or desktop) instead of falling back to the desktop window.
  - **Modular mobile add-ons (`_G.VoidStudioAddons`):** a versioned add-on framework so built-in
    and community plugin add-ons can adapt desktop plugins to the phone layout without modifying
    the plugins themselves ([`docs/ADDONS.md`](docs/ADDONS.md)). Shipped add-ons include:
    - **Moon Animator 2 & Eclipse Animator:** timeline along the top and touch buttons for play,
      frame steps, increments and move/rotate.
    - **Studio Build Suite (SBS):** finger-sized toolbar below the tab strip that can collapse to
      a small tab or scroll on short screens, restored when leaving mobile mode.
    - **Rojo:** floating connection panel with automatic IME keyboard anchoring so the port/connect
      controls stay visible while typing, plus live connect/disconnect feedback.
  - **Native Beta Features:** Studio's Beta Features window is shown as a phone-sized tab with
    search, filters, the Auto-Enable switch, and Save/Cancel that go through Studio.
  - **Creator Hub pages:** Studio's web panels need WebView2, which is too heavy for a phone. Manage
    Audience after a publish opens instead in Android's own WebView, signed in as your Studio account.
  - **Desktop mode:** the complete Studio window, for a mouse and keyboard or a larger screen.
- **Signs in on the phone.** After the first setup Studio's own sign-in page (QR code or one-time
  code) opens in the mobile layout. Once you're signed in, that Studio closes to free its memory
  before you pick a place. Studio's startup sign-in check gets longer time limits, so a slow phone
  doesn't lose a saved sign-in by timing out.
- **Opens "Edit in Studio" links.** Android offers Void Studio for Roblox's `roblox-studio:` links,
  from the website or another app, and opens the place in it.
- **Updates Studio when you choose.** The home screen offers new Studio versions (**Update to …**).
  Void Studio prepares the new version first: if multi-touch can't be wired into it, or there isn't
  enough storage for it, you stay on the version you have.
- **Keeps your sign-in and places through updates** to Studio, Wine or the app.
- **Has a terminal and a repair button.** **Terminal** opens a shell in the Void Linux userland, and
  **Repair Void** runs the runtime setup again (it asks Studio to close first if it is running).
- **Opens local places offline.** While online it caches what your local places use; without a
  connection a loopback-only proxy answers Studio from that cache.

## Requirements

| | |
|---|---|
| Android | 8.0 or newer (API 26+) |
| CPU | 64-bit ARM (arm64-v8a), or an x86_64 emulator |
| Screen | Phones in portrait or landscape; tablets (600 dp or wider) use the tablet layout in landscape |
| RAM | **4 GB or more recommended.** **3 GB (~2.6 GB usable) is the practical lower limit of usability:** devices under 4 GB show a low-memory warning on the Home screen and enable Memory optimizations by default. Simple local places can open with zram, while heavier places, Team Create, and Play tests are swap-bound and prone to Android OOM kills. |
| Storage | Several GB free. Setup checks the space before each big download and says how much it needs. |
| Network | Needed for the first setup and for Studio itself |

The project has been tested on these:

| Device | Hardware | Result |
|---|---|---|
| POCO F1 | Snapdragon 845, 6 GB | FEX + Turnip; works (~55 fps turning camera) |
| Android emulator | x86_64 with lavapipe, 4–8 GB | Works cleanly (Soda 11.0-39 + DXVK 2.3.1) |
| Pixel Tablet emulator | x86_64 with lavapipe, 6 GB, 2560×1600 | Tablet layout works (Studio 0.749); also used for the phone layout at 1080×2400 |
| Pixel phone emulator | x86_64 with lavapipe, 8 GB, 1080×2400 | Phone layout in portrait and landscape works on Studio 0.749, Play touches included |
| Android emulator | x86_64 with lavapipe, 3 GB | Works for light editing (~495 MB RAM headroom, ~33 fps) |
| Android emulator | x86_64 with lavapipe, 2.2 GB | Opens light places in ~54 s (~31 fps); heavy templates (e.g. Racing) open but saturate zram |
| Galaxy A20 (SM-S205DL) | Exynos 7884, Mali, 3 GB (2.6 GB usable), Linux 4.4 | box64 + native Vulkan (lavapipe); **lower limit of usability**. Opens simple local places (e.g. 2007 Happy Home in ~4 min, ~1.85 GB RSS+swap), but stays very slow and near the OOM cliff due to 2.6 GB usable RAM (forces single-threaded lavapipe and ~1 GB zram swap) and Linux 4.4 (no `fsync`/`ntsync`, server-side Wine sync through PRoot). |

## Performance

Studio is a desktop program translated from x86 and drawn through a translated Direct3D, so a phone has
to work hard. What the app does to keep it usable:

| | |
|---|---|
| **Rest when idle** | After 20 s without a touch, and whenever the app leaves the screen, Studio is told it lost the focus, which starts its own render throttle. When the app leaves the screen Studio is also told the monitor went off, so it stops drawing until you come back (on software rendering, about 1.5 cores down to a third of one). An idle Studio otherwise kept a POCO F1's big cores busy until they overheated and dropped to half speed. |
| **GPU path** | Turnip draws straight to memory (no tile flicker), frames are presented with MAILBOX so none tears, DXVK tracks pipeline lifetimes & defragments memory across sessions, and the X server's copy reads cached buffers. About 55 frames/s while turning the camera on a Snapdragon 845. |
| **Wine 11 (Soda 11.0-39)** | Upgraded Soda Wine reduces Studio RSS by ~686 MB compared to Soda 11.0-10 while improving frame pacing; unused C headers and static libraries are stripped during setup (~423 MB saved on disk). |
| **Tiered Memory optimizations** | Auto-enabled on ≤ 3 GB phones, optional on 4–5 GB, and off by default on 6 GB+ (configurable via the expandable **Memory optimizations** menu in Studio Settings and the Places popup): low-VRAM mode, tighter 16 MB DXVK slabs (192 MB cap), trimming 10 heavy optional built-in plugins, optional cloud-plugin disable, and a 64 MB shader cache. With the memory saver on (the default on ≤ 3 GB) and plugin trimming on, the heavy panel plugins (Toolbox, Asset Manager, Manage Plugins, Animation and Terrain editors, publishing and game settings) are set aside too. In mobile mode Studio's over-the-air plugin updates are switched off, so trimmed plugins don't come back. |
| **Lighter sign-in on small phones** | With the memory saver on, the sign-in Studio runs with one software-rasterizer thread, a 128 MB texture budget, 15 frames/s and no audio server, then closes before a place opens. |
| **Quiet Wine services under box64** | Wine's idle helper processes (explorer, services, plugplay, svchost and others) run in box64's interpreter instead of its JIT. Each JIT reserved 65–170 MB, about 550–650 MB in all on a 3 GB Galaxy A20; Studio itself keeps the full-speed JIT. |
| **Lean helpers & fast startup** | Mobile mode batches plugin stashing, trims `fill.py`'s heap (`malloc_trim`) after scanning plugin icons, wakes `studiowin.exe` instantly on resize via `FindFirstChangeNotificationA`, and stops Studio's crash uploader once Studio is up (~100 MB). |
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
| &nbsp;&nbsp;`overlay/` | Mobile mode's layer over Studio: the phone and tablet layouts (ribbon, document tabs, side panes), touch controls, script editor, plugin menus, sign-in |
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
