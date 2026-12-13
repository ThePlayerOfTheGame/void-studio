<p align="center">
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="docs/images/banner-light.svg">
    <img src="docs/images/banner-dark.svg" width="100%" alt="Void Studio — Roblox Studio on Android">
  </picture>
</p>

Void Studio runs the Windows version of Roblox Studio locally on Android phones and tablets. Build experiences, write Luau, use plugins and playtest with multi-touch controls without root or a separate computer.

Mobile mode adapts Studio's workspace for touch with layouts for phones and tablets. Desktop mode gives you the full Studio window for use with a mouse and keyboard.

<p align="center">
  <img src="docs/images/preview.gif" width="100%" alt="Editing Happy Home in Robloxia on a phone, alongside the tablet and phone home screens">
</p>

> [!WARNING]
> This is an unofficial, experimental project. Roblox Studio updates can break compatibility. Back up local places before uninstalling the app, since Android removes its private storage.

## Features

- **Touch-first workspace:** Studio-style ribbon, transform tools and resizable Explorer and Properties panels. Phones adapt to portrait and landscape; tablets (`600 dp` or wider in landscape) open a three-pane layout with Toolbox on the left and Explorer, Properties, Terrain Editor and Comments on the right.
- **Building and scripting:** Edit Luau scripts in tabs alongside the place, view Output and adjust part colors with the BrickColor palette, RGB/hex inputs or a magnified viewport eyedropper.
- **Multi-touch playtesting:** Playtest directly on the device with real multi-touch input in Play mode.
- **Plugins and add-ons:** Automatic Roblox cloud plugin loading plus built-in mobile adaptations for Moon Animator 2, Eclipse Animator, Studio Build Suite and Rojo ([add-on guide](docs/ADDONS.md)).
- **Places and offline editing:** Create or open local `.rbxl` / `.rbxlx` files, open experiences from Roblox, handle `roblox-studio:` *Edit in Studio* links and keep working on local places offline using cached assets.
- **Studio dialogs:** Open Studio's own windows and settings, including Beta Features in a touch-friendly tab.
- **Accounts and updates:** Sign in and switch Roblox accounts, install Studio updates from the home screen when you choose, and access a Void Linux **Terminal** or **Repair Void** tool if needed.
- **Desktop mode:** Switch to the complete Studio window from the home screen when using a mouse, keyboard or larger display, and return to mobile mode from the File menu.

## Requirements

| Component | Requirements |
|---|---|
| **Android** | Android 8.0 or newer (API 26+) |
| **CPU** | 64-bit ARM (`arm64-v8a`); ARMv8.1+ chips with LSE atomics use FEX, older ARM64 chips fall back to box64. `x86_64` emulators are also supported. |
| **GPU** | Supported Adreno GPU recommended (Turnip Vulkan). Mali, PowerVR and emulators fall back to slower software rendering (lavapipe). |
| **RAM** | **4 GB or more recommended** (6 GB+ preferred). 3 GB devices are best suited to small local places with memory optimizations enabled. |
| **Storage** | **6 GB free recommended** for initial setup, plus extra space for local places, cached assets and Studio updates. |
| **Display** | Phones in portrait or landscape; tablets (`600 dp` smallest width or wider) use the three-pane layout in landscape. |
| **Network** | Required for initial setup and online features. Local places can be edited offline using cached assets. |
| **Root** | Not required |

## Getting started

1. [Build and install the APK](#building).
2. Open Void Studio while connected to the internet. First setup downloads the runtime and installs Roblox Studio directly from Roblox's servers. This can take several minutes.
3. Sign in with your Roblox account.
4. Choose **File → On this phone → New File** for a local baseplate, or **Open from Roblox** for an existing place.

## Performance

Chipset, GPU driver and available RAM have a large effect on loading times and frame rate. Observed results on tested hardware:

| Device | Hardware | Observed result |
|---|---|---|
| POCO F1 | Snapdragon 845, Adreno 630, 6 GB | FEX + Turnip; ~55 fps while rotating the camera |
| Galaxy A20 | Exynos 7884, Mali, 3 GB | box64 + lavapipe; ~4 min to open *Happy Home in Robloxia* (practical floor) |
| Android emulator | `x86_64`, lavapipe, 4–8 GB | Phone and tablet layouts tested cleanly with software rendering |

**Memory optimizations** are enabled by default on devices with ~3 GB of RAM and can be configured in Studio Settings. They lower graphics budgets and trim optional plugins, which can disable panels such as Toolbox, Asset Manager and the Terrain Editor. Large places, Team Create and playtesting can still hit Android memory limits on 3 GB phones.

## How it works

Void Studio runs everything locally inside Android's app sandbox:

- **PRoot and Void Linux** provide a glibc Linux userland without root.
- **Wine** runs Windows Studio, with **FEX** or **box64** translating x86 code on ARM devices.
- **DXVK** translates Direct3D to Vulkan, using **Turnip** on supported Adreno GPUs or **lavapipe** for software rendering.
- **Termux:X11** renders Studio inside the Android app while Void Studio layers touch controls and mobile layouts over its windows.

## Building

From the repository root, with the Android SDK, NDK and JDK 17 or newer installed:

```sh
git submodule update --init --recursive
tools/fetch-proot.sh
./gradlew :studio:assembleDebug
adb install -r studio/build/outputs/apk/debug/studio-droid-debug.apk
```

Run the test suite with:

```sh
python3 -m unittest discover -s tests
```

## Documentation

- [Building](docs/BUILDING.md) — Toolchain versions, runtime assets, signing and on-device debugging.
- [Architecture](docs/ARCHITECTURE.md) — Repository layout and how the components fit together.
- [Development notes](docs/NOTES.md) — Performance measurements, design choices and known issues.
- [Mobile add-ons](docs/ADDONS.md) — Adapting Roblox Studio plugins for touchscreens.

## License and credits

Void Studio is a fork of [Termux:X11](https://github.com/termux/termux-x11) under the [GNU GPL v3.0](LICENSE). See [credits](CREDITS.md) and [third-party licenses](third_party/licenses/).

Roblox and Roblox Studio are trademarks of Roblox Corporation. Void Studio is independent of Roblox, Microsoft, Void Linux, Termux and the other projects listed in the credits. Roblox Studio is downloaded separately and is subject to [Roblox's Terms of Use](https://en.help.roblox.com/hc/en-us/articles/115004647846). Void Studio changes some Studio settings and loads helper DLLs for menus and multi-touch input.
