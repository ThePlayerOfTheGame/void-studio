# Void-Studio — notes

Roblox Studio as an Android app: Soda Wine inside a PRoot Linux userland, drawn by an embedded
Termux:X11 server, with two ways to use it — the full Studio window (desktop mode) and the
WebStudio touch editor (mobile mode).

## How it fits together

| Layer | What | Where it comes from |
|---|---|---|
| Display | Termux:X11 `lorie` X server, started by the app in a child process (`app_process`) | built into the APK (GPL-3) |
| Linux userland | Void Linux glibc aarch64 / x86_64 ROOTFS 20250202, run through PRoot (no root) | downloaded on first run, SHA-256 pinned |
| Wine | Soda 11.0-10 (Bottles' Proton-based Wine, same as the desktop bottle) | Bottles' GitHub release, SHA-256 pinned |
| Direct3D | DXVK 2.3.1 (the version the desktop bottle settled on) | DXVK's GitHub release, SHA-256 pinned |
| x86 on ARM | FEX-2610 ARM64EC on ARMv8.1+ CPUs, Box64 0.4.4 on older CPUs | Void-compatible builds in `rootfs-extra-void-aarch64.tgz` |
| GPU on Adreno | Mesa 26.2.5 Turnip with the kgsl backend | built for the app |
| GPU elsewhere | Mesa lavapipe (software Vulkan) | Void's `mesa-vulkan-lavapipe` package |
| Roblox Studio | Roblox's own `RobloxStudioInstaller.exe` | downloaded from `setup.rbxcdn.com` on the device |
| Touch editor | WebStudio, `android` branch (`WEBSTUDIO_PLATFORM=android`), 127.0.0.1 only | bundled `webstudio.tgz` |

Everything lives in the app's private directory (`/data/data/player.studiodroid/files`):
`rootfs-void/` (Linux, Wine, the Wine prefix with Studio in `rootfs-void/root/prefix`), `bin/` (PRoot),
`tmp/` (X socket), `logs/`, `downloads/`.

Phones are detected, not assumed. FEX needs ARMv8.1 LSE atomics (Wine's ARM64 `ntdll` contains
`casal`), so ARMv8.0 chips (Cortex-A53/A57/A72/A73) use box64 and Soda's x86_64 build. Turnip only
drives Adreno through kgsl, so Mali and PowerVR phones use Mesa's software Vulkan. Both fallbacks
are for compatibility, not speed: box64 translates every x86 instruction and lavapipe renders on
the CPU.

Storage is the other limit on cheap phones (a 32 GB Galaxy A20 had 1.4 GB free). Setup leaves out
what Studio never uses: wine-mono (Studio imports no `mscoree`; `WINEDLLOVERRIDES=mscoree=` also
stops wineboot from installing it, 330 MB), XBPS's package cache and man/doc/locale files (about
300 MB), Soda's 32-bit Windows files under box64 (270 MB; this box64 has no 32-bit support), and
WebView2's non-English UI translations and DRM module (150 MB). Before Wine, WebView2 and Studio
are downloaded, setup checks the free space and says how much is needed instead of failing halfway
through unpacking.

Phones under 6 GB (less than the POCO F1) run with `SD_LOW_MEMORY=2`: no `tabtip.exe`, single-process
WebView2, a 256 MB DXVK memory budget, 4 lavapipe threads, edit quality 3, a lean built-in plugin set
in desktop mode, and `MininumRequiredMemoryInMB=0`. Studio refuses to start when its reading of total
RAM is below that flag (2560 MB in 0.745/0.746, check at 0x143b6d24e in 0.746) and shows "This system
does not meet the minimum requirements" behind the loading cover. With the flag at 0 a 2.7 GB Galaxy
A20 (Exynos 7904, box64 + lavapipe) reaches Studio's sign-in page in about 70 s, but Studio then
holds about 2.1 GB (≈900 MB native heap under box64, ≈600 MB Studio's own heap, ≈320 MB translated
code, 240 MB of PE sections Wine copies because they are not page-aligned in the file). With Android's
own use that fills RAM and the 2 GB zram swap, and lmkd kills the whole app. 3 GB phones are not usable
yet; 4 GB phones should get past this point.

Emulator check (2026-11-07, x86_64, native Wine without a translator, lavapipe, signed in, a cloud
place with a model pack): the Android 17 image refuses less than 4096 MB, so "3 GB" is 4 GB plus an
unkillable adb-shell process holding 1 GiB of incompressible, constantly touched memory (2.9 GB of zram
swap in both runs, the A20 has 2 GB).
- 4 GB: place open in about 1 min; editing and Play work. Studio peaked at 2.1 GB (1.5 GB RAM +
  0.65 GB swap); the tightest moment still had 0.7 GB RAM and 0.8 GB swap free.
- "3 GB": place open after about 7 min of heavy swapping; editing and Play work. Studio peaked at
  1.9 GB (0.8 GB RAM + 1.1 GB swap) with 0.27 GB RAM and 0.57 GB swap free at the tightest moment.
So 4 GB is comfortable without a translator. 3 GB only survives with ~3 GB of swap and is very slow;
on ARM, box64's extra ~1 GB (native heap + translated code) is what pushed the A20 over.

The Void build never mixes packages with the former Arch root: an existing `rootfs/` is not reused
or deleted. Its image marker is distro/version-specific, and setup uses XBPS with the image's
trusted repository keys. The base ROOTFS does not include a kernel or booted init system;
Android still supplies the kernel. See `docs/BUILDING.md` for native library compatibility.

## Bundling Studio vs. bring-your-own-installer

Roblox's Terms of Use (version effective November 1, 2026, "Restrictions of Use"):

> Users may not (a) lease, lend, sell, redistribute, or sublicense any part of the Services;
> (b) copy, modify, distribute, publicly perform or display, reverse engineer, disassemble, modify,
> or create derivative works of the Services or related or implemented technology; …

"Services" covers Roblox's applications, Studio included. Shipping an APK with Studio inside
would be redistribution, so the app never contains Studio: it downloads Roblox's own installer
from Roblox's CDN on the user's device, the user signs in under Roblox's terms, and Studio's
files are not modified (the app only writes Studio's own settings files, e.g. turning on
"Enable Studio as MCP server"). This is the model Vinegar (the long-standing open-source
Linux launcher for Studio) uses. Not legal advice; if this were published, ask Roblox.

Other licences if the APK is ever shared: Termux:X11 is GPL-3 (so is this app, source must be
offered), PRoot GPL-2, talloc LGPL-3, box64/Mesa/FEX/DXVK MIT/zlib; Soda (Wine) is LGPL and is
downloaded, not bundled. Microsoft's WebView2 is installed by Roblox's installer, not by the app.
Don't use Roblox's logo as the app icon (trademark); "for Roblox Studio" in text is descriptive.

## Keeping the sign-in through updates

Studio keeps its sign-in in Wine's Credential Manager, i.e. the prefix's `user.reg`
(`RobloxStudioAuth.ROBLOSECURITY<userid>`, an access token, cookies). It survives:

- **Studio's own updates** — new `Versions/version-*` folders, registry untouched; the app always
  starts the newest version.
- **App updates** — Android keeps app data when the new APK has the same signature. Every build is
  signed with one key (`/mnt/storage/Android/keys/studio-droid-player.jks`, outside git). Losing that key
  means the next version must be installed after an uninstall, which deletes the sign-in.
  Verified on the emulator: 0.1.0 → 0.1.6 in place, `user.reg` byte-identical.
- **Wine (Soda) updates** — Wine updates a prefix in place (`wineboot -u`); the registry stays.
  Setup never recreates an existing prefix; "Repair setup" only adds what is missing.

It does not survive: uninstalling, "Clear storage" in Android settings, or a different signing key.
`android:allowBackup="false"`, so the tokens are not copied into Google backups.

## Uninstall

Nothing is written outside the app's private directory (no shared storage, no other apps), so
Android's uninstall removes all of it: verified on the emulator — 4.2 GB of app data, 4.18 GB freed,
no PRoot/Wine/X processes left, nothing in shared storage. One thing an uninstall cannot do is sign
out on Roblox's side: the session stays valid until it expires. Sign out in Studio first if that
matters (a "Sign out and remove" button could do this later).

## Studio updates and the mobile GUI

Studio updates itself; nothing in the app pins a Studio version. What a Studio update can break:

- **Studio's own MCP tools** (`StudioMCP.exe`: `execute_luau`, captures, input) — WebStudio's
  bridge depends on them. These are Roblox's public AI-assistant interface and change slowly.
- **Engine APIs WebStudio's bridge uses** (ReflectionService, ScriptEditorService, CaptureService,
  StudioDeviceSimulatorService): public, deprecated slowly. Explorer and Properties are built from
  ReflectionService at run time, so new classes and properties show up without changes.
- **Wine compatibility**: a Studio that needs a newer Windows feature can need a newer Soda; that
  is a pinned version bump in `setup.sh`.

The "mobile GUI as a theme" question: Studio's themes are colours only. The new UI's ribbon,
Explorer and Properties are Luau built-in plugins (`BuiltInPlugins/*.rbxm`), replaced on every
update, so editing them would not last. What lasts: a saved docking layout, user plugins, and
a touch layer outside Studio — which is what mobile mode is.

## Known problems (2026-10-22)

- **Phone (POCO F1, SD845, Android 11, kernel 4.9, 39-bit address space):**
  FEX arm64ec — Soda's bundled FEX crashes in a new thread (access violation in ntdll, then an
  endless unwind); FEX-2610 hangs at the same installer step. box64 0.4.4 runs the installer, and
  Studio starts only with the JIT off below `0x140000000` (`BOX64_NODYNAREC`, set in env.sh); with
  the JIT everywhere Studio's heap is corrupted within 15 s (crash in Qt5Core). Studio inside the
  app on the phone is untested (the phone was locked); the chroot test lost its X connection under
  Xvfb, which the app's own X server does not share.
- **Memory:** Studio + WebView2 needed more than a 4 GB emulator (Android's low-memory killer took
  the app). The phone has 5.5 GB.
- **Emulator graphics** use Mesa's software Vulkan (lavapipe); a gfxstream driver would use the PC's
  GPU.


## Portrait rotation (0.2.17, 2026-10-22)

Desktop mode has a Portrait/Landscape button next to Mobile and remembers the choice.
Rotation resizes the existing Studio process; it does not close or restart the editor.
The X server reports the same DPI as Wine, supplies a preferred native mode and its
transposed alternative, and computes physical height from pixel height.

Soda's Proton-derived mode emulation must be disabled in HKCU\Software\Wine\X11 Driver:
EmulateModeset=N and EmulateModelist=Y. The latter is intentionally inverted in this
Wine source (dlls/win32u/sysparams.c). Otherwise Wine retains stale virtual dimensions
and monitor_get_dpi asserts after rotation. studio.sh applies these settings at startup.
The Windows helper uses per-monitor DPI awareness and resizes via Windows APIs.

Validation: offline debug build passed, shell syntax and git diff whitespace checks passed.
Installed 0.2.17 on emulator-5554 as an in-place update. Portrait -> landscape -> portrait
kept the same Studio PID (21782), preserved the signed-in account, and produced no DPI
assertion. The welcome dialog fully fit in portrait, and tapping Back to Home dismissed it.
The emulator was left in portrait. This build has not been installed or tested on the phone.
An earlier restart-on-rotation experiment caused Android LOW_MEMORY termination; that
restart action was removed. Removed only the earlier disposable root/ptest Wine prefix
(521 MB) to make room for the APK update; root/prefix with Studio and credentials remains.


## Floating square workaround (0.2.18)

Adapted the working bottle's stray-window cleanup for the embedded X server. Studio leaves
hidden Win32 windows mapped in X: three tool squares (150 x 150 at 150% DPI), plus a closed
dialog with a stale WS_VISIBLE bit in _WINE_HWND_STYLE. The latter defeats X-only detection.

studiowin.exe visibility-watch emits authoritative IsWindowVisible snapshots and the Wine
__wine_x11_whole_window X ids twice per second. hide-stray-windows.py enumerates root children
(no window manager or _NET_CLIENT_LIST), matches Wine class and exact X id, requires a fresh
snapshot and 1.5 seconds continuously hidden, then withdraws only mapped hidden windows.
Missing or stale helper data never hides anything. A file lock prevents duplicate watchers.
Both install/run launch the watcher with the configured Wine command (including box64).

Verified live on emulator-5554: the three squares and the stale 600 x 195 blank dialog vanished;
Place1 and Studio PID 21782 stayed running, with the viewport and editor panels visible.
Version 0.2.18 APK is built; installation is deferred while the user's place is open.

## Touch layout as a Studio plugin (experiment, 2026-10-22)

`scripts/StudioDroidTouch.luau` is a user plugin that draws a touch UI over Studio's 3D view (CoreGui):
top bar (undo, redo, place, Run, exit), bottom bar (Select/Move/Scale/Rotate via
`plugin:SelectRibbonTool`, Explorer, Properties, Insert), a selection chip (focus, duplicate, delete),
camera pads (zoom, orbit and pan drags) and a bottom sheet for Explorer / Properties / Insert. It uses
Studio's APIs directly (Selection, ChangeHistoryService, ReflectionService, StudioService class icons),
so it needs no MCP, WebView, web server or screenshots. Off by default; Plugins tab > Touch UI toggles it.

- Look: Foundation's Default theme tokens. User plugins cannot `require` CorePackages (it is nil at plugin
  level), so `studio.sh install_touch` runs WebStudio's `studiotheme.py --plugin` to write the installed
  Studio's tokens into the plugin, and the UI scale (Android dp per Studio GUI unit = density/160 ÷
  SD_DPI/96, 1.75 on a 420 dpi screen). Studio's theme (Dark/Light) is followed live; icons are Studio's
  own `rbxasset://studio_svg_textures/...` files.
- Studio loads local plugins only at startup (a new file in Plugins is ignored until a restart).
- Touch arrives as a mouse: GUI buttons get Activated; UserInputService InputBegan/Changed/Ended work in
  the edit datamodel, so lists drag-scroll and the pads drag. Frames must be Active or taps on their empty
  parts reach the 3D view (and change the selection).
- One Studio GUI unit = 1.5 px at 144 DPI. In X coordinates the 3D view's GUI origin was (386.5, 244.5) in
  that session (UserInputService:GetMouseLocation after an xdotool move is the reliable calibration).
- Camera.Focus sits ~2 studs in front of the lens in edit mode, so the pads pivot on the selection's
  centre or a raycast from the view centre, fixed for the whole drag.
- MCP's execute_luau runs inside a ChangeHistory recording: calling it between Undo and Redo empties the
  redo stack (a test artefact, not a plugin bug).
- Verified on the emulator through MCP (the same file without `plugin`): Explorer (select, expand,
  drag-scroll without stray taps), Properties (toggle, enum picker, text fields), Insert, Delete,
  Undo/Redo, orbit/zoom, Light theme. Not yet verified: running as a real plugin (needs a Studio restart),
  ribbon tools, opening scripts, Run/Stop.
- Space: with Studio's panels open the 3D view is only 296 x 1104 units in portrait; the layout shrinks to
  fit, but the intended use is Studio's window placed so the 3D view fills the screen (studiowin place).
- 2026-10-22 evening: the plugin now lays out like WebStudio's phone layout: tabs (View, Explorer,
  Properties, Insert, Output; a bottom bar in portrait, a rail in landscape), each window a full tab; the
  View tab keeps the tool pill, camera pads and selection chip. Scale = real dp (UI_SCALE), reduced only
  when the 3D view is under 340 dp across (portrait) or 330 dp down (landscape), never below 0.55. The
  Touch UI toolbar button's state is remembered (plugin setting).
- Tried and dropped: making Studio's 3D view cover the screen by moving the window so its panels hang off
  screen. Wine (Soda) places a child's Direct3D surface (vulkan client window, under a 1x1 holder) on the
  screen and does not follow a top-level move to negative coordinates (the ribbon surface stayed at x=0
  while the window went to x=-105), and caps framed windows at the screen size (a WS_POPUP style lifts
  that). So the touch UI gets the 3D view Studio's own layout leaves; closing Studio's side panels
  (Toolbox, Explorer, Properties...) gives it the full width.

## Mobile mode: only Studio's 3D view (0.2.29)

Mobile mode shows nothing but Studio's 3D view, edge to edge and pixel for pixel, with the touch layout
plugin inside it. Studio itself is unchanged and fills its X screen as in desktop mode; the X screen is
made larger than the phone and the display shows only the 3D view's part of it:

- The app writes `mobile W H` to /tmp/studio-droid-mode (the view minus the extra-keys bar,
  LorieView.getAvailableRect; it is rewritten on every layout change, so rotation and the bar re-fit).
- fill.py keeps Studio's window on the screen, finds the 3D view (the largest viewable classless
  Direct3D surface; Wine puts those under a 1x1 holder in screen coordinates, not inside Studio's window),
  lowers any surface stacked over its top edge (Studio's 60 px document tab bar overlaps it), and works
  out the X screen size at which the 3D view is W x H (Studio shares extra room with its docks, the X
  server rounds widths down to 8 and Studio sizes the view in ~17 px steps, so a view up to 24 px larger
  is accepted and requests aim 12 px over). It reports `screen SW SH` and `crop X Y W H` (or `crop off`
  while a Studio dialog, a classed window of at least 200x90, is up) in /tmp/studio-droid-crop.
- The app sets that size as Termux:X11's custom resolution and calls LorieView.setCrop: the renderer
  (renderer.cpp, Renderer::setCrop) draws that rectangle over the available area and reports it as the
  source rectangle, so touches map through it like pinch zoom.
- studiowin fill now puts Studio's title bar above the screen. With it on screen Wine put the X window at
  the client area (y = 39) but Studio's Direct3D surfaces without that offset: touches landed 39 px below
  what they hit on screen (in desktop mode too).
- Studio's frame sits above and left of the screen (its window origin is -4,-30 here), and the 3D picture is
  drawn at the surface's reported position plus that origin. Cropping the reported rectangle showed Studio's
  bezel and command bar under the bottom and right edges. `picture_rect` in fill.py adds the origin; the crop
  then feeds the touch mapping and the drawn controls alike.
- Guards: a crop file is deleted when mobile mode starts and when Studio starts; mobile mode starts from
  the native resolution; a window or surface reaching past the screen (Studio's window is at least 960 px
  wide) first gets a screen big enough for it.

Verified on emulator-5554: start page and Baseplate cropped exactly (1080 x 2205 with the keys bar off,
1080 x 2008 with it), touches land on what they show, AutoRecovery dialog lifts the crop, desktop <->
mobile switching, landscape (2268 x 943, the plugin's rail layout). Mobile mode no longer starts WebStudio.

## Native multi-touch bridge (2026-10-28)

Wine/lorie already carry 20 XI2 contacts, but Studio's Windows executable has no `WM_POINTER`/`WM_TOUCH`
consumer: Studio's mouse-driven Device Simulator was the only touch source, so the game saw one finger.
However the engine has an internal input sink. `tools/studiomultitouch/` is a user-authored,
build-pinned DLL that calls Studio's native touch entry (`base+0x6a62fd0`, context `base+0x6a5c600`)
from a resident worker; no hooks, code patches or script-identity changes are involved. Android sends
whole contact snapshots over authenticated loopback TCP 8792 (`Java NativeTouchClient` -> DLL), so
touches never go through Python or MCP.

Verified on the phone (POCO F1, Studio sha256 781b36ed...):
three injected Android pointers produced three `UserInputService.TouchStarted` InputObjects, independent
moves, three releases, and a final native `active=0`, `watchdogReleases=0`. Each of three temporary GUI
buttons received its own touch. The DLL is loaded by a scoped loader after the running Studio's path and
SHA-256 (the runtime version, not a staged update) are verified; an unknown build reports unsupported and
keeps the old single-touch path. Play pause/stop and view switches rotate the nonce and release contacts.
The DLL unloads with Studio. Tests: `tests/test_native_touch_{client,manager,protocol}.py`.
