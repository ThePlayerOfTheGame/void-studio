# Building Void Studio

Needs the Android SDK (platforms 34 and 37, platform-tools, NDK 29.0.14206865, CMake 4.1.2), a JDK 17+ (Android Studio's `jbr` works),
Git, Python 3, `curl`, `bsdtar`, `unzip` and `sha256sum`. Rebuilding the Windows helpers also requires `x86_64-w64-mingw32-gcc`.

```sh
git submodule update --init --depth 1        # Termux:X11's X server sources
tools/fetch-proot.sh                          # PRoot for both ABIs (checksum-pinned, not in git)
# The ARM runtime archive is not in git either: see "Runtime archive" below.
export JAVA_HOME="/opt/android-studio/jbr"  # adjust both paths for your installation
export ANDROID_HOME="$HOME/Android/Sdk"
./gradlew :studio:assembleDebug               # studio/build/outputs/apk/debug/studio-droid-debug.apk
python3 -m unittest discover -s tests         # unit tests (no device needed)
```

The packed WebStudio is committed. To update it, run `tools/pack-webstudio.sh` with a checkout of its
`android` branch.

`local.properties` (not in git) holds the machine's paths:

```properties
sdk.dir=/path/to/Android/Sdk
studio.signing=/path/to/signing.properties   # storeFile, storePassword, keyAlias, keyPassword
```

`STUDIO_DROID_SIGNING` overrides `studio.signing`. Always build with the same key: Android only
updates the app in place, keeping the Wine prefix and the sign-in, when the signature matches.

The Windows helpers are committed as binaries in `studio/src/main/assets/scripts/`. Rebuild them
only after changing their sources (see [ARCHITECTURE.md](ARCHITECTURE.md) for which is which):

```sh
tools/studiowin/build.sh            # studiowin, studiodialog, studiomenu.dll, studiotouch.dll
tools/studiowin/build.sh --check    # compile only, install nothing
tools/studiomultitouch/build.sh     # native touch DLL + loader, runs the protocol tests
```

The ARM64 `studiowin`/`studiodialog` need llvm-mingw (`ARM64_CC=aarch64-w64-mingw32-clang`); without
it they are left as they are.

The Vulkan layer that runs lavapipe's queue and query calls one at a time (`lvpsync-*.so`, for phones
without an Adreno GPU) is committed the same way. After changing `tools/vklayer/lvpsync.c`:

```sh
tools/vklayer/build.sh              # both rootfs architectures; needs only clang and lld
```

The experimental native touch DLL locates the Play Client routines by their behavior,
with a signature fallback for older builds. If identification fails, Studio keeps single-touch input.
See the [bridge compatibility notes](../tools/studiomultitouch/README.md) for tested builds.
Set `SD_NATIVE_TOUCH=0` in the runtime environment to disable loading.

Android sends complete contact snapshots over authenticated loopback TCP port 8792. The token is
private to the app and changes between play sessions/views. Moves can be coalesced, but the first
down and each up are retained. Socket loss and a native watchdog release held contacts; reconnects
require a fresh gesture. There are no executable-byte patches or script-identity changes.
Runtime diagnostics: `/tmp/studio-droid-native-touch.status` and `/tmp/studio-droid-fill.log`
inside the app's rootfs (`/tmp` is backed by its private `files/tmp`).

The Linux userland is Void **glibc** (`aarch64` on phones, `x86_64` on emulators),
downloaded from the dated 20250202 ROOTFS release with SHA-256 pinned in `RuntimeService.java`.
Both images are `.tar.xz`; the app uses the pure-Java XZ decoder, not a native distro utility.
XBPS updates itself first, then the minimal root and runtime libraries. No init system is booted,
and setup does not install a kernel or firmware. The Void runtime lives in `files/rootfs-void`;
any older `files/rootfs` is left untouched.

## Runtime archive

`studio/src/main/assets/rootfs-extra-void-aarch64.tgz` (ARM only, not in git) is required by the build.
The simplest way to get it is from a released APK:

```sh
unzip -j void-studio.apk assets/rootfs-extra-void-aarch64.tgz -d studio/src/main/assets/
```

It can't yet be rebuilt from this repository alone: `tools/build-void-extras.sh` starts from an older
`rootfs-extra-aarch64.tgz` that is not in git. The archive holds, under `usr/` and `opt/`:

- `usr/bin/box64` — box64 v0.4.4 (`git checkout v0.4.4`), generic ARMv8-A build (not `-DSD845`,
  which enables ARMv8.1 atomics), built against a Void glibc sysroot:
  `cmake .. -DARM64=1 -DCMAKE_BUILD_TYPE=Release && make`, then `llvm-strip --strip-unneeded`.
- `opt/turnip/` — Mesa 26.2.5 (sha256 794b3d17…), built against Void's X11/DRM/SPIR-V libraries, Vulkan only:
  `meson setup b --prefix=/opt/turnip --libdir=lib -Dvulkan-drivers=freedreno -Dfreedreno-kmds=kgsl,msm
  -Dgallium-drivers= -Dplatforms=x11 -Dglx=disabled -Degl=disabled -Dgles1=disabled -Dgles2=disabled
  -Dopengl=false -Dllvm=disabled`, with `tools/turnip/cached-export.patch` applied
  (`patch -p1 < cached-export.patch`): shareable BOs are allocated as cached ION memory, so the X
  server copies presented frames ~20x faster (lorie invalidates the CPU cache before reading them).
  Build with `ninja -C b src/freedreno/vulkan/libvulkan_freedreno.so`, then `strip --strip-unneeded`.
- `opt/studio-droid/fex/` — FEX-2610 `libarm64ecfex.dll`/`libwow64fex.dll` (llvm-mingw 20261006,
  FEX's `.github/workflows/wine_build` recipe) and the matching `Source/Windows/UnixLib` `.so` files.

Use `tools/build-void-extras.sh` to cross-build Box64 and the patched Turnip for Void.
It requires `VOID_SYSROOT`, `CROSS_COMPILE`, `BOX64_SOURCE`, `MESA_SOURCE`, and a dedicated
`VOID_BUILD_DIR`. Install the target development packages into the sysroot with XBPS, including
`glibc-devel libgcc-devel libstdc++-devel zlib-devel libzstd-devel libdrm-devel libxcb-devel
libX11-devel libXrandr-devel libxshmfence-devel xcb-util-keysyms-devel libdisplay-info-devel
eudev-libudev-devel SPIRV-Tools-devel expat-devel elfutils-devel libunwind-devel`.
Update XBPS itself and then the full sysroot before adding packages, as for normal Void updates.
The build also needs host CMake/Ninja/Meson, pkg-config, Python Mako, packaging, PyYAML and pycparser,
and glslangValidator.
It retains the FEX libraries and GPU configuration files from the original `rootfs-extra-aarch64.tgz`;
the older Arch-linked Box64/Turnip binaries must **not** be used directly in the Void runtime.

For runtime validation without launching Roblox's installer, the private runtime service accepts
`setup_runtime` instead of `setup`. Both paths install Void, Soda/FEX and DXVK; only `setup`
starts Roblox's installer. The home screen now separates **Set up Void Linux runtime** from
**Install Roblox Studio**, so preparing Void does not automatically restart the Studio installation.
Debug builds can invoke runtime-only setup from `DebugExecService`'s app-UID shell
using `am start-foreground-service --user 0 -n player.studiodroid/.runtime.RuntimeService -a setup_runtime`.

## Releases

The app looks for updates in this repository's GitHub releases, so attach the `.apk` to one. It offers
a release when the version in its tag or title is higher than the installed one (`0.3.4-void-prerelease`, build 51), or when that
version is the same or missing and the title or notes say `build N` with N above the installed
`versionCode`. A final release also replaces a pre-release of the same version. Releases marked as
pre-releases are offered only with **Include pre-releases** on. Sign every release with the same key,
and publish `assembleRelease` output: a debug build lets anyone with USB debugging access read the app's
data, including the Roblox sign-in.

## Debugging on a device

Debug builds include `DebugExecService`, which runs `files/NAME` with
`/system/bin/sh` in the app's own SELinux domain (run-as uses `runas_app`, where Wine cannot map
PE images executable):

```sh
adb shell run-as player.studiodroid cp /data/local/tmp/NAME files/NAME
adb shell am startservice -n player.studiodroid/.debug.DebugExecService --es script NAME
adb shell run-as player.studiodroid cat files/NAME.log
```
