# Building Studio Droid

Needs the Android SDK on DEVDRIVE (`/mnt/storage/Android/Sdk`, NDK 29.0.14206865, CMake 4.1.2) and
the signing key in `/mnt/storage/Android/keys/` (or `STUDIO_DROID_SIGNING=<properties file>`).

```sh
git submodule update --init --depth 1        # Termux:X11's X server sources
tools/fetch-proot.sh                          # PRoot for both ABIs (checksum-pinned, not in git)
tools/pack-webstudio.sh ~/Projects/webstudio-android   # WebStudio android branch -> assets
export JAVA_HOME=/mnt/storage/Android/android-studio/jbr ANDROID_HOME=/mnt/storage/Android/Sdk
./gradlew :studio:assembleDebug               # studio/build/outputs/apk/debug/studio-droid-debug.apk
```

`studio/src/main/assets/rootfs-extra-aarch64.tgz` (ARM only, not in git) holds, under `usr/` and `opt/`:

- `usr/bin/box64` — box64 v0.4.4 (`git checkout v0.4.4`), built in an Arch Linux ARM chroot:
  `cmake .. -DSD845=1 -DCMAKE_BUILD_TYPE=RelWithDebInfo && make`, then `llvm-strip --strip-unneeded`.
- `opt/turnip/` — Mesa 26.2.5 (sha256 794b3d17…, matches Arch's PKGBUILD) Vulkan only:
  `meson setup b --prefix=/opt/turnip --libdir=lib -Dvulkan-drivers=freedreno -Dfreedreno-kmds=kgsl,msm
  -Dgallium-drivers= -Dplatforms=x11 -Dglx=disabled -Degl=disabled -Dgles1=disabled -Dgles2=disabled
  -Dopengl=false -Dllvm=disabled`.
- `opt/studio-droid/fex/` — FEX-2610 `libarm64ecfex.dll`/`libwow64fex.dll` (llvm-mingw 20261006,
  FEX's `.github/workflows/wine_build` recipe) and the matching `Source/Windows/UnixLib` `.so` files.

Debugging on a device: debug builds include `DebugExecService`, which runs `files/NAME` with
`/system/bin/sh` in the app's own SELinux domain (run-as uses `runas_app`, where Wine cannot map
PE images executable):

```sh
adb shell run-as player.studiodroid cp /data/local/tmp/NAME files/NAME
adb shell am startservice -n player.studiodroid/.DebugExecService --es script NAME
adb shell run-as player.studiodroid cat files/NAME.log
```
