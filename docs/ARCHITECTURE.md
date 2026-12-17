# Void Studio — architecture

Where things are and how the running pieces talk to each other. What the layers are (Wine, DXVK,
FEX, Turnip) and why they were chosen is in [NOTES.md](NOTES.md); how to build is in
[BUILDING.md](BUILDING.md).

## Repository map

| Path | What it is | Runs on |
|---|---|---|
| `studio/` | The app (package `player.studiodroid`): screens, setup, the mobile overlay | Android |
| `studio/src/main/assets/scripts/` | Everything that runs inside the Linux userland (see below) | the phone, inside PRoot |
| `lorie/` | Termux:X11's X server and renderer, with this project's changes (crop, regions, buffers) | Android |
| `lorie-stub/` | Hidden Android API signatures `lorie` compiles against. Compile-only | — |
| `tools/` | Things run on the build machine: sources of the Windows helpers, build and packaging scripts | PC |
| `tests/` | Python unit tests for the scripts and the touch protocol | PC |
| `third_party/` | `credits.json` (source of `CREDITS.md`) and license texts | — |
| `docs/` | This file, build steps, design notes, the original Termux:X11 README | — |

### The app (`studio/src/main/java/player/studiodroid/`)

| Package | Role | Start reading at |
|---|---|---|
| `home/` | Home screen, setup progress, the Void Linux terminal (the button beside Desktop mode) | `HomeActivity`, `TerminalActivity` |
| `runtime/` | Downloads and unpacks the userland, starts PRoot processes, the X server, audio | `RuntimeService`, `Runtime` |
| `places/` | The place picker shown instead of Studio's start page | `PlacesActivity` |
| `overlay/` | Mobile mode: the layer over Studio's picture (bars, panels, sheets, sign-in, plugin menus) | `MobileOverlay` |
| `input/` | Touches to Studio input: mouse/keys through X, real multi-touch in Play | `StudioInput`, `NativeTouchClient` |
| `settings/` | Studio settings and experience settings screens | |
| `ui/` | Shared colours and theme | `StudioTheme` |
| `debug/` (debug builds) | `DebugExecService`: run a script in the app's own domain | |

### Userland scripts (`studio/src/main/assets/scripts/`)

`RuntimeService.installAssets()` copies this folder to `/opt/studio-droid/scripts` in the rootfs on
every app update. **It must stay flat**: the copy lists one level, and the scripts find each other
by that fixed path. The Windows binaries here are build outputs; their sources are in `tools/`.

| Group | Files | Role |
|---|---|---|
| Entry points (started by the app) | `setup.sh`, `studio.sh`, `places.sh` | Setup; install/run/close Studio; place list as JSON |
| Shared environment | `env.sh` | Sourced by every script: Wine, DXVK, FEX, GPU driver, memory tiers |
| Install and settings | `studioinstall.py`, `studiosettings.py`, `places.py`, `settings_api.json` | Studio packages from Roblox's servers; flags and quality; accounts, recents, experience settings |
| Window keeper | `fill.py`, `xlib.py`, `align.py`, `hide-stray-windows.py` | Keeps Studio's windows where the app expects them and reports the picture's crop. `fill.py` is the hub: it also serves the local HTTP API below |
| Parts of the window keeper | `studiolog.py`, `studiodialogs.py`, `appcommands.py`, `webview2.py` | Imported by `fill.py`: Studio's log as events; dialogs read and answered for the app's sheet; the request/command files; ending leftover WebView2 helpers |
| Theme generation | `studiotheme.py` from `webstudio.tgz` | `studio.sh` generates touch plugin theme tokens without starting a WebStudio server |
| Touch plugin | `StudioDroidTouch.luau` | Studio plugin drawing the in-view controls; installed into the prefix by `studio.sh` |
| Plugin build inputs | `classindex.py`, `classgrid.py`, `classic_icons.py`, `classic_icons.json`, `pluginicons.py` | Icons and class indexes read from the user's own Studio install |
| Play input | `nativetouch.py`, `controlbridge.py`, `studiomcp.py` | Loads the multi-touch DLL into Studio; MCP probe of the game's control layout |
| Menus and dialogs | `studiomenu.py` | Loads `studiomenu.dll` into Studio |
| Device probes | `cpufeatures.py` | CPU features for FEX on old kernels |
| Glue | `xdg-open`, `studio-droid.pa`, `pulse-client.conf` | Links to Android's browser; PulseAudio null sink |

`studio.sh` sets `FFlagFoundationPopoverOverlayShadow=false` to retain Foundation's
image-based popover shadows. Studio 0.746's native UIShadow path produced broad,
stepped bands below the Assistant menu at mobile scale; the image path was checked
on the emulator. This does not disable 3D shadows or apply a full-screen filter.

On phones, Assistant Settings keeps its native 720-pixel client width so MCP permission
labels fit between fixed-width controls. Tablets use the available tab area.
`AssistantSettingsNavigation` hides
the native sidebar (150 px and its 1 px rule) from the crop and draws, above the
page, a header in the Assistant's own look (hamburger + the open section's name,
like its "New chat" header) whose button slides in a drawer drawn as Foundation's
tab list (same colours, label-hugging pill, rule). Its choices click the existing
Studio rows (x 40, first centre y 28, spacing 40), so the pages stay native;
`fill.py` reads the selected row back off the X screen (the pill's colour) and
reports `assistnav N` for the header title. The mapping was verified against
Studio 0.746 and must follow upstream sidebar layout changes. `fill.py` sizes the
remaining content for the room under the 52 dp header. Drawer entries scroll on
short screens and Android Back closes the drawer.

Assistant Settings temporarily uses `PreferredTextSize.Largest`. This setting is
global, so the touch plugin restores it when Settings closes or the user returns
to Explorer. On tablets Explorer can stay docked alongside any other tab.
Before changing the preference, the plugin saves the original and temporary values
through `/plugin/textsize`. The plugin retries failed writes even when the stream
is idle. The backup keeps every temporary size used during a sequence of dialogs
until Studio writes the original value back to `GlobalSettings_13.xml`. After an
interruption, `studiosettings.py` restores the original only if the file still
contains one of those temporary sizes.

When Settings closes, `CloseBackdrop` holds the previous tab until the new crop
has visible content that differs from the old tab. The cover expires after
500 ms once the new crop arrives, even if the scenes look identical.

### Windows helpers (sources in `tools/`, binaries in `assets/scripts/`)

| Binary | Source | Built by | Where it runs |
|---|---|---|---|
| `studiowin.exe`, `studiowin-arm64.exe` | `tools/studiowin/studiowin.c` | `tools/studiowin/build.sh` | Own Wine process: window size, visibility, close |
| `studiodialog.exe`, `studiodialog-arm64.exe` | `tools/studiowin/studiodialog.c` | `tools/studiowin/build.sh` | Own Wine process: reads and presses Studio's dialogs |
| `studiomenu.dll` | `tools/studiowin/studiomenu.c` | `tools/studiowin/build.sh` | Inside Studio: Qt menus, panels, popups (port 8793) |
| `studiotouch.dll` | `tools/studiowin/studiotouch.c` | `tools/studiowin/build.sh` | Inside Studio: pairs mouse presses with releases (Wine pointer-release shim); loaded by `studiowin.exe visibility-watch` |
| `studiomultitouch.dll`, `studiomultitouch-load.exe` | `tools/studiomultitouch/` | `tools/studiomultitouch/build.sh` | Inside Studio: real touch contacts in Play (port 8792); the loader injects both DLLs |

The ARM64 programs need llvm-mingw's `aarch64-w64-mingw32-clang`; everything else builds with
`x86_64-w64-mingw32-gcc`.

## Processes at run time

```
Android app process (player.studiodroid)
 ├─ X server            app_process child (lorie), draws into the app's surface
 └─ PRoot sessions      one per script the app starts (Runtime.script)
     └─ studio.sh run
         ├─ fill.py                 window keeper + HTTP API (8791)
         ├─ hide-stray-windows.py   with studiowin.exe visibility-watch
         ├─ pulseaudio              null sink; the app plays its monitor (studio.sh audio)
         ├─ studioinstall.py --update   background check for a new Studio
         └─ wine RobloxStudioBeta.exe
             ├─ StudioDroidTouch plugin (Luau)
             ├─ studiomenu.dll (8793) and studiomultitouch.dll (8792), injected
             └─ StudioMCP.exe during Play
```

PRoot runs with `--kill-on-exit`: when a script ends, everything it started ends with it. That is
why `studio.sh` waits for the Wine session before it exits.

## How the pieces talk

Everything is loopback TCP or small files under the rootfs' `/tmp` (the app's `files/tmp`).

| Channel | Between | Carries |
|---|---|---|
| `127.0.0.1:8791/ws` (WebSocket) | `fill.py` → touch plugin | Camera motion, display state and editor commands |
| `127.0.0.1:8791` (HTTP, `fill.py`) | plugin ⇄ scripts, app → scripts | `/mode`, `/controls/*`, `/scriptdoc`, `/scriptedit`, `/plugincmd`, `/redraw`, `/camera/zoom`, `/theme/*`, `/keyboard/*` |
| `127.0.0.1:8792` (binary, `studiomultitouch.dll`) | app → Studio | Touch contact snapshots in Play, authenticated per session |
| `127.0.0.1:8793` (text, `studiomenu.dll`) | app, `fill.py` → Studio | Menu reading and clicks, panel float/dock, popups |
| `/tmp/studio-droid-mode` | app → scripts | Mode line: `desktop` or `mobile` plus the view geometry |
| `/tmp/studio-droid-crop` | `fill.py` → app | Where Studio's picture is on the X screen, dialogs, sign-in state |
| `/tmp/studio-droid-request`, `-command` | app ⇄ `fill.py` | One-line requests (menu items, panel switches) and their answers |
| `/tmp/studio-droid-screen` | `fill.py` → `studiowin.exe` | The rectangle Studio's main window must fill |
| `/tmp/studio-droid-theme` | app → scripts | `light`/`dark` and whether it follows the phone |
| `/tmp/studio-droid-input` | app → `controlbridge.py` | Play control state |
| `/tmp/studio-droid-open/` | `xdg-open` → app | Links for Android's browser |
| `/tmp/studio-droid-script*.json` | `fill.py` ⇄ app | Script text for the app's editor (currently disabled) |
| `/tmp/studio-droid-native-touch.*` | `nativetouch.py` ⇄ DLL | Session token and status |
| Studio's own log | Studio → `fill.py` | `[StudioDroid]` lines the plugin prints, sign-in and place events |
| `/root/.studio-droid-*` | developer → `env.sh` | Opt-in experiment switches (frame cap, Turnip flags, …) |

The touch plugin falls back to HTTP while the WebSocket reconnects. Only the
reader that claims the command file may deliver its contents. The offline proxy
allows local WebSocket upgrades for the touch bridge and Studio on port 13469.

Lorie defaults to gralloc synchronization for the root hardware buffer. The
POCO F1 (`beryllium`) uses the tested ARM64 cache flush over damaged rectangles.
`LORIE_FRAME_AHB_RELOCK=1` forces gralloc and `2` requests the optimized path
with a fallback to gralloc when unsupported.

## Where to make a change

| To change… | Look in |
|---|---|
| What Wine/DXVK/FEX are told | `env.sh` |
| Studio's flags, plugin trimming, launch order | `studio.sh` |
| Where windows sit, what the app crops to | `fill.py` (+ `MobileOverlay` for the app side) |
| The in-view controls | `StudioDroidTouch.luau` |
| Bars, sheets, panels tabs around the view | `overlay/MobileOverlay.java` |
| Anything read from Studio's Qt widgets | `tools/studiowin/studiomenu.c`, then rebuild |
| Setup steps and downloads | `setup.sh`, `runtime/RuntimeService.java` |

## Known weak spots

Three files hold most of the behaviour and are hard to change safely:
`overlay/MobileOverlay.java` (~2,800 lines), `StudioDroidTouch.luau` (~3,700 lines; a plugin must be
one file, so a split needs a concatenation step in `studio.sh`), and `fill.py` (~1,400 lines:
window keeping, the HTTP API, panel windows and menu jobs in one module; they share module globals,
so the next split needs that state gathered into an object first).
