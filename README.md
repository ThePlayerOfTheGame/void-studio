<p align="center">
  <picture>
    <source media="(prefers-color-scheme: light)" srcset="docs/images/banner-light.svg">
    <img src="docs/images/banner-dark.svg" width="100%" alt="Void Studio — Roblox Studio on Android">
  </picture>
</p>

Void Studio runs the Windows version of Roblox Studio locally on Android. You can build, write Luau and playtest on a phone or tablet without root or a separate computer.

<p align="center">
  <img src="docs/images/preview.gif" width="100%" alt="Editing Happy Home in Robloxia on a phone, alongside the tablet and phone home screens">
</p>

This is an unofficial, experimental project. Studio updates can break compatibility. Back up local places before uninstalling the app, since Android removes its private storage.

## Getting started

You'll need Android 8 or later, a 64-bit ARM device or an x86_64 emulator, and several GB of free storage. **4 GB of RAM or more is recommended.** On a 3 GB phone, start with a small local place and leave memory optimizations enabled.

1. [Build and install the APK](#building).
2. Open Void Studio while connected to the internet. The first setup downloads the runtime and runs Roblox's own Studio installer. This can take several minutes.
3. Sign in with your Roblox account. Choose **File → On this phone → New File** for a local baseplate, or **Open from Roblox** for an existing place.

## Editing on a touchscreen

On a phone, open Explorer and Properties together and drag the divider to give either panel more room. Turn the phone sideways to keep them beside the 3D view. On a tablet in landscape, Toolbox opens on the left and Properties and Explorer open on the right.

Scripts open in tabs alongside the place. To change a part's color, select it in Explorer and tap the swatch in Properties. **BrickColor** opens the palette. **Color** lets you enter RGB or hex values or sample a pixel from the viewport.

For a mouse and keyboard, choose **Desktop mode** on the home screen. You can switch back to mobile mode from the File menu.

## Performance

Chipset and available memory make a big difference. A POCO F1 with a Snapdragon 845 and 6 GB of RAM managed about 55 fps while turning the camera. A 3 GB Galaxy A20 took about four minutes just to open Happy Home in Robloxia.

Void Studio runs Wine inside Void Linux using PRoot. On ARM devices, FEX or box64 translates x86 code. DXVK handles graphics through Vulkan. Supported Adreno GPUs use Turnip, while software rendering on other devices can be much slower.

If Android closes Studio when loading a place, try **Memory optimizations** in Studio Settings. Trimming plugins can disable panels such as Toolbox and the Terrain Editor.

## Building

From the repository root, with the Android SDK, NDK and JDK 17 or newer installed, run

```sh
git submodule update --init --recursive
tools/fetch-proot.sh
./gradlew :studio:assembleDebug
adb install -r studio/build/outputs/apk/debug/studio-droid-debug.apk
```

See the [build guide](docs/BUILDING.md) for toolchain versions, runtime assets and signing. Run the tests with `python3 -m unittest discover -s tests`.

The [architecture guide](docs/ARCHITECTURE.md), [development notes](docs/NOTES.md) and [mobile add-on guide](docs/ADDONS.md) cover the internals and plugin support.

## License and credits

Void Studio is a fork of [Termux:X11](https://github.com/termux/termux-x11) under the [GNU GPL v3.0](LICENSE). See [credits](CREDITS.md) and [third-party licenses](third_party/licenses/).

Roblox and Roblox Studio are trademarks of Roblox Corporation. Void Studio is independent of Roblox, Microsoft, Void Linux, Termux and the other projects listed in the credits. Roblox Studio is downloaded separately and is subject to [Roblox's Terms of Use](https://en.help.roblox.com/hc/en-us/articles/115004647846). Void Studio changes some Studio settings and loads helper DLLs for menus and multi-touch input.
