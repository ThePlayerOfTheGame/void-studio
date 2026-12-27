<p align="center">
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="docs/images/banner-light.svg">
    <img src="docs/images/banner-dark.svg" width="100%" alt="Void Studio — unofficial app for running Roblox Studio on Android">
  </picture>
</p>

Void Studio is an **unofficial, community-made** app that runs the Windows version of Roblox Studio on Android phones and tablets, on the device itself: no root and no separate computer. Mobile mode lays Studio out for touch, and desktop mode gives you the full window for a mouse and keyboard.

> [!IMPORTANT]
> **Void Studio is not an official Roblox app.** It is not made, endorsed or supported by Roblox Corporation, and has no affiliation with it. Please don't contact Roblox support about Void Studio. Report problems [here on GitHub](https://github.com/ThePlayerOfTheGame/void-studio/issues) or on Discord.

[Join the Void Studio Discord](https://discord.gg/dPcaER842Q)

<p align="center">
  <img src="docs/images/preview.gif" width="100%" alt="Editing Happy Home in Robloxia on a phone, alongside the tablet and phone home screens">
</p>

> [!WARNING]
> Void Studio is experimental. Roblox Studio updates can break compatibility. Back up local places before uninstalling the app, since Android removes its private storage.

## Requirements

> [!NOTE]
> **Snapdragon / Adreno devices are supported first**, since that is the physical hardware currently available for testing. Support for Mali and PowerVR devices (MediaTek, Exynos, Tensor, etc.) is experimental. If you test on one, [exporting and sharing a diagnostic report](#debugging-and-performance-reports) helps us track down compatibility issues.

| Component | Requirements |
|---|---|
| **Android** | 8.0 or newer |
| **CPU** | 64-bit ARM; chips older than ARMv8.1 are noticeably slower. `x86_64` emulators also work. |
| **GPU** | Snapdragon / Adreno recommended (hardware Vulkan via Turnip). Mali, PowerVR and emulators render in software (lavapipe), which is much slower and still experimental. |
| **RAM** | 4 GB or more recommended, 6 GB or more preferred. 3 GB devices suit small local places. |
| **Storage** | 6 GB free for setup, plus room for places, cached assets and Studio updates. |
| **Network** | Needed for setup and online features. |
| **Root** | Not required |

## Getting started

1. Download the APK from [Releases](https://github.com/ThePlayerOfTheGame/void-studio/releases) and install it, or [build it yourself](#building).
2. Open Void Studio while connected to the internet. Tap **Set up Void Linux runtime**, then **Install Roblox Studio**. Studio comes from Roblox's own servers, and setup can take several minutes.
3. Sign in with your Roblox account.
4. Choose **File → On this phone → New File** for a local baseplate, or **File → Open from Roblox** for one of your experiences.

### Mouse and keyboard

With Studio closed, choose **Desktop mode** below **Open Studio** on the home screen.
Use a hardware keyboard for typing and shortcuts. Studio captures the mouse for camera
movement and Play mode so the pointer can move past the screen edges. Press **Escape**
to release it. Click or tap inside Studio to capture it again. Choose **Open Studio**
for Mobile mode and its on-screen touch controls.

## Features

**Editing**

- Studio-style ribbon, transform tools and resizable Explorer and Properties panels.
- Phones support portrait and landscape. Tablets (smallest width of at least 600 dp) use three panes in landscape, with Toolbox on the left, the 3D view in the middle and panels such as Explorer and Properties on the right.
- Turn on multi-select beside the **Explorer** search box. Tap an object to select it and tap again to deselect it.
- Edit Luau scripts in tabs beside your place. Pinch to resize the text. Open **Output** to check messages and errors.
- **Animation Editor** and **Accessory Fitting Tool** dock below the 3D view. Drag the divider to resize the panel.
- Part colors from the BrickColor palette, RGB or hex values, or an eyedropper on the 3D view.
- **Beta Features** and **Assistant Settings** open in tabs sized for your screen.
- Choose a preset or add your own flags under **File → Fast Flags**.

**Playtesting and plugins**

- Tap **Play** to test with multi-touch controls and **Stop** to return to editing.
- Your Roblox cloud plugins load automatically (off by default on 3 GB devices).
- **File → Community Add-ons** lets you manage [mobile add-ons](docs/ADDONS.md) for Moon Animator 2, Eclipse Animator, Studio Build Suite and Rojo.
- Use **+ Upload** to import a local `.lua` or `.luau` add-on, or **⋮ → Install from URL** to install one from an HTTPS link.

**Places and accounts**

- Create and open local `.rbxl` / `.rbxlx` files, open your experiences and follow Roblox's *Edit in Studio* links.
- Choose a group under **Groups** in the side menu to browse its experiences.
- Long-press a local file to start selecting, then duplicate or delete the selected files, or rename one.
- Run **File → Cache assets for offline** while connected. Then turn on **File → Offline mode** to edit local places without internet.
- Sign in and switch between Roblox accounts.

**Updates and tools**

- Choose **Auto**, **Light** or **Dark** under **File → Theme**.
- The app can update itself from GitHub Releases: tap the gear on the home screen to check, turn on auto-update or include pre-releases.
- Studio updates install from the home screen when you choose.
- A Void Linux **Terminal** and **Repair Void** are there when something breaks.

## Performance

Before opening a place, go to **File → Studio Settings** and look under **Performance**.

- Lower **Render resolution** for a smoother 3D view or raise it for a sharper image. The interface stays the same size. Changes take effect the next time Studio starts.
- Enable the **30 FPS** cap to save power when the battery is below 45% and the device isn’t charging.
- Turn off **Load cloud plugins** to start Studio without your Roblox cloud plugins.

Chipset, GPU driver and available RAM affect loading times and frame rate. Here’s what we measured on a few devices.

| Device | Hardware | Observed result |
|---|---|---|
| POCO F1 | Snapdragon 845, Adreno 630, 6 GB | FEX + Turnip, [about 51 fps at 40% render resolution and 55 fps at 10%](PERFORMANCE_REPORT.md) while rotating the camera |
| Galaxy A20 (earlier test) | Exynos 7884, Mali, 3 GB | box64 + lavapipe; ~4 min to open *Happy Home in Robloxia* (practical floor) |
| Android emulator | `x86_64`, lavapipe, 4–8 GB | Phone and tablet layouts tested cleanly with software rendering |

**Memory optimizations** are on by default on devices with about 3 GB of RAM and can be changed in Studio Settings. They lower graphics budgets and trim optional plugins, which can disable panels such as Toolbox, Asset Manager and the Terrain Editor. Large places, Team Create and playtesting can still hit Android's memory limits on 3 GB phones.

## How it works

Everything runs inside the app's own Android sandbox:

- **PRoot and Void Linux** provide a glibc Linux userland without root.
- **Wine** runs Windows Studio, with **FEX** (ARMv8.1+) or **box64** (older chips) translating x86 code.
- On Adreno, **DXVK** translates Direct3D to Vulkan through **Turnip**. Software rendering defaults to Studio's native Vulkan renderer through **lavapipe**, bypassing DXVK for Studio.
- **Termux:X11** draws Studio inside the app, and Void Studio lays touch controls and mobile layouts over its windows.

## Building

You need the Android SDK (platforms 34 and 37, platform-tools, NDK 29.0.14206865, CMake 4.1.2), JDK 17 or newer, Git, `curl`, `bsdtar`, `unzip`, `sha256sum` and Python 3, with `ANDROID_HOME` and `JAVA_HOME` set. One part of the Linux runtime (box64, Turnip and FEX) is not in git, so copy it out of a released APK:

```sh
git submodule update --init --depth 1
tools/fetch-proot.sh
unzip -j void-studio.apk assets/rootfs-extra-void-aarch64.tgz -d studio/src/main/assets/
./gradlew :studio:assembleDebug
adb install -r studio/build/outputs/apk/debug/studio-droid-debug.apk
```

Your build is signed with your own key, so Android will not install it over a released APK. Uninstalling that first removes its local places and sign-in.

Run the tests with `python3 -m unittest discover -s tests`.

## Debugging and performance reports

On the Void Studio home screen, open **Settings → Troubleshooting → Export logs**. Once the report is ready, choose a folder such as **Downloads** in Android’s Save dialog and tap **Save**. This runs the same diagnostic command as the built-in Terminal. It requires the installed Void runtime and saves a text file locally.

If Studio gets stuck after you tap **Stop**, wait about 15 seconds for the follow-up checks, then export from Home before restarting Studio if possible. The **Play / Stop timeline** shows how far the transition got, including the input mode, visible overlays and viewport changes. It also includes recent five-second frame counts if Android still has them. Include what you tapped and what stayed on screen. A screenshot or short recording helps show what the logs cannot.

**Review the file before sharing it.** The report includes device and graphics details, performance data and recent log excerpts. Automatic redaction can miss personal information, script names and error messages.

- **From the built-in Terminal**, run the following command to open the same Save dialog, even on builds without **Export logs**. Add `--print` to display the report in the Terminal too.
  ```sh
  ./debug-void-studio.sh
  ```
- **From a computer over ADB**, with Python 3 and platform-tools installed, run `./debug-void-studio.sh` from the repository root with your device connected to save `void-studio-debug-<timestamp>.txt` locally (device properties, memory/storage, and filtered `logcat`).

## Documentation

- [Building](docs/BUILDING.md): runtime assets, signing, releases and on-device debugging.
- [Architecture](docs/ARCHITECTURE.md): repository layout and how the components fit together.
- [Development notes](docs/NOTES.md): performance measurements, design choices and known issues.
- [Mobile add-ons](docs/ADDONS.md): adapting Roblox Studio plugins for touchscreens.
- [Security](SECURITY.md): how to report a problem.

## License and credits

Void Studio is a fork of [Termux:X11](https://github.com/termux/termux-x11) under the [GNU GPL v3.0](LICENSE). See [credits](CREDITS.md) and [third-party licenses](third_party/licenses/).

Roblox and Roblox Studio are trademarks of Roblox Corporation. Void Studio is an unofficial project, not affiliated with, endorsed by or sponsored by Roblox Corporation. It is also independent of Microsoft, Void Linux, Termux and the other projects listed in the credits. Roblox Studio is downloaded separately and is subject to [Roblox's Terms of Use](https://en.help.roblox.com/hc/en-us/articles/115004647846). Void Studio changes some Studio settings and loads helper DLLs for menus and multi-touch input.
