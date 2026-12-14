# Void Studio runtime setup, run inside the app's PRoot rootfs.
#   setup.sh packages    (as PRoot's fake root) system libraries Wine needs, from the distro's mirrors
#   setup.sh components  (as the app user) Soda Wine and DXVK, checksum-pinned, then the Wine prefix
#   setup.sh audio       (as PRoot's fake root) PulseAudio, for installs set up before Studio had sound
set -e
. /opt/studio-droid/scripts/env.sh

# Pinned downloads: the app only accepts these exact files.
SODA_VERSION=soda-11.0-39-experimental
SODA_X86_64_URL=https://github.com/bottlesdevs/wine/releases/download/$SODA_VERSION/$SODA_VERSION-x86_64.tar.xz
SODA_X86_64_SHA=2183f6b5789c3c19b8aa6d843b7fdcf427261ac2973f1a012c9eb9502162b120
SODA_AARCH64_URL=https://github.com/bottlesdevs/wine/releases/download/$SODA_VERSION/$SODA_VERSION-aarch64.tar.xz
SODA_AARCH64_SHA=3326b70192992d99d82d3dd4559301af7f28d69b0ad24b78a3e4a415e824cfbd
# Microsoft's Fixed Version WebView2 runtime (x64, all 64-bit): Studio's sign-in page needs WebView2,
# and the usual installer is a 32-bit program, which Wine under box64 cannot run here.
WEBVIEW2_VERSION=155.0.4283.62
WEBVIEW2_URL=https://msedge.sf.dl.delivery.mp.microsoft.com/filestreamingservice/files/232cf50b-3980-4531-afbb-779f446d7de1/Microsoft.WebView2.FixedVersionRuntime.$WEBVIEW2_VERSION.x64.cab
WEBVIEW2_SHA=cf54aa717a0ebd05b40e87620724583cb6eb0a5b8b64764cc11e42822f68bf6c
# Wine's sound goes to a PulseAudio server in the rootfs; the app plays its output (studio.sh audio).
AUDIO="pulseaudio pulseaudio-utils"
DXVK_URL=https://github.com/doitsujin/dxvk/releases/download/v2.3.1/dxvk-2.3.1.tar.gz
DXVK_SHA=c51416d873ced17a6a52d1fb288f887148e9ab7841f25233b6aae24853956d2c

LIBS="libX11 libXext libXrandr libXrender libXi libXfixes libXcursor libXinerama libXcomposite libXxf86vm
      freetype fontconfig gnutls libunwind vulkan-loader libgcc libstdc++"

fetch() {  # fetch URL SHA256 FILE
    say "downloading $(basename "$3")"
    # Survives a dropped or switched connection: the partial file is kept and every retry resumes it
    # (-C -), and a connection that stalls (under 2 KB/s for 30 s) counts as dropped instead of
    # hanging until --max-time. If all retries fail, running setup again resumes from the same .part.
    local tries=0
    until curl -fL -C - --connect-timeout 30 --speed-limit 2048 --speed-time 30 \
            --retry 5 --retry-delay 3 --retry-all-errors -o "$3.part" "$1"; do
        tries=$((tries + 1))
        [ "$tries" -lt 3 ] || { say "download interrupted: $(basename "$3") (connection lost?); run setup again to continue"; exit 1; }
        say "connection lost; resuming $(basename "$3")"
        sleep 5
    done
    echo "$2  $3.part" | sha256sum -c --quiet || { rm -f "$3.part"; say "checksum mismatch for $1"; exit 1; }
    mv "$3.part" "$3"
}

need_space() {  # need_space MB WHAT: stop with a clear message instead of failing halfway through unpacking
    local free
    free=$(df -Pm /root 2>/dev/null | awk 'NR == 2 { print $4 }')
    [ -z "$free" ] || [ "$free" -ge "$1" ] && return 0
    say "not enough storage for $2: it needs about $1 MB and the phone has $free MB free. Free up space, then run setup again"
    exit 1
}

void_prepare() {
    . /etc/os-release
    [ "$ID" = void ] || { say "refusing to install Void packages into a different distribution"; exit 1; }
    # PRoot uses Android's kernel and networking; no base-system, kernel, firmware or init is needed.
    # The pinned ROOTFS includes Void's repository signing keys. Keep signature/TLS checks enabled.
    export XBPS_ARCH="$SD_ARCH" CONNECTION_TIMEOUT=60000 XBPS_SYSLOG=false
    mkdir -p /etc/xbps.d
    repo=https://repo-default.voidlinux.org/current
    [ "$SD_ARCH" = aarch64 ] && repo="$repo/aarch64"
    printf 'repository=%s\n' "$repo" > /etc/xbps.d/00-repository-main.conf
    # Nobody reads man pages or program translations in here, and phone storage is short (a 32 GB
    # phone had 1.4 GB left): don't unpack them (about 120 MB).
    printf 'syslog=false\nnoextract=/usr/share/man/*\nnoextract=/usr/share/doc/*\nnoextract=/usr/share/info/*\nnoextract=/usr/share/locale/*\n' \
        > /etc/xbps.d/90-studio-droid.conf
    rm -f /etc/resolv.conf
    printf 'nameserver 8.8.8.8\nnameserver 1.1.1.1\n' > /etc/resolv.conf
    ensure_machine_id
}

ensure_machine_id() {
    # Wine, PulseAudio, and Mesa look up /etc/machine-id and log a scary-looking error when absent.
    # Void's minimal rootfs has no systemd/dbus init, so create a 32-hex ID once.
    if [ ! -s /etc/machine-id ]; then
        local mid=
        if [ -r /proc/sys/kernel/random/uuid ]; then
            mid=$(tr -d '-\n' < /proc/sys/kernel/random/uuid 2>/dev/null) || mid=
        fi
        if [ -z "$mid" ] && command -v python3 >/dev/null 2>&1; then
            mid=$(python3 -c 'import uuid; print(uuid.uuid4().hex)' 2>/dev/null) || mid=
        fi
        [ -n "$mid" ] || mid=00000000000000000000000000000001
        printf '%s\n' "$mid" > /etc/machine-id 2>/dev/null || true
    fi
}

case "$1" in
packages)
    void_prepare
    say "updating Void's package manager"
    xbps-install -Syu xbps
    say "updating the minimal Void runtime"
    xbps-install -Syu
    say "installing Void system libraries"
    extra="python3 curl xz xdotool xwininfo xdpyinfo bsdtar ca-certificates dejavu-fonts-ttf fastfetch $AUDIO"
    if [ "$SD_ARCH" = x86_64 ]; then
        extra="$extra mesa-vulkan-lavapipe"
        printf 'repository=https://repo-default.voidlinux.org/current/multilib\n' > /etc/xbps.d/10-repository-multilib.conf
        # Native x86 Wine's WoW64 side needs Void's multilib packages, named NAME-32bit.
        for l in glibc $LIBS; do extra="$extra $l-32bit"; done
    fi
    if [ "$SD_ARCH" = aarch64 ]; then
        # The bundled Turnip links these X/DRM/SPIR-V libraries. A minimal rootfs lacks them, the
        # Vulkan loader then silently ignores the ICD, and DXVK starts without VK_KHR_surface.
        extra="$extra libdrm libxshmfence xcb-util-keysyms libdisplay-info eudev-libudev libelf SPIRV-Tools"
        # Turnip only drives Adreno through kgsl. Phones with Mali or PowerVR have no Vulkan ICD
        # in the rootfs, so DXVK cannot start at all. Mesa's software Vulkan is slow but works.
        [ -e /dev/kgsl-3d0 ] || extra="$extra mesa-vulkan-lavapipe"
    fi
    xbps-install -Sy $LIBS $extra
    if [ "$SD_ENGINE" = box64 ]; then
        # Do not run a foreign architecture's package hooks in the ARM root. Keys come from the
        # SHA256-pinned Void image, and the foreign tree gets its own repository configuration.
        say "installing x86_64 libraries for box64"
        mkdir -p /opt/x86_64/var/db/xbps/keys /opt/x86_64/etc/xbps.d
        cp /var/db/xbps/keys/*.plist /opt/x86_64/var/db/xbps/keys/
        printf 'repository=https://repo-default.voidlinux.org/current\n' > /opt/x86_64/etc/xbps.d/00-repository-main.conf
        XBPS_ARCH=x86_64 XBPS_TARGET_ARCH=x86_64 xbps-install -r /opt/x86_64 -Syu glibc $LIBS
    fi
    # Downloaded packages stay in XBPS's cache (170 MB) and docs unpacked before noextract existed
    # stay on disk; neither is needed once installed.
    rm -f /var/cache/xbps/*.xbps /var/cache/xbps/*.sig* /opt/x86_64/var/cache/xbps/*.xbps /opt/x86_64/var/cache/xbps/*.sig*
    rm -rf /usr/share/man/* /usr/share/doc/* /usr/share/info/* /usr/share/locale/*
    # Links Studio opens (sign-in via browser) go to Android's browser through the app.
    install -m 755 /opt/studio-droid/scripts/xdg-open /usr/local/bin/xdg-open
    say "packages done"
    ;;
audio)
    void_prepare
    xbps-install -Sy $AUDIO
    say "audio done"
    ;;
components)
    ensure_machine_id
    mkdir -p /opt/downloads
    cd /opt/downloads
    # The two Soda artifacts have different trees: ARM64EC/FEX ships aarch64-unix, x86_64 (box64
    # or native) ships x86_64-unix. Test the tree rather than the .engine marker, which older
    # installs lack, so an existing Wine is kept instead of being downloaded again.
    if [ "$SD_ENGINE" = fex ]; then soda_unix=aarch64-unix; else soda_unix=x86_64-unix; fi
    pending="$WINEPREFIX/.studio-droid-prefix-pending"
    engine_changed=0
    if [ -x /opt/soda/bin/wine ] && [ ! -d "/opt/soda/lib/wine/$soda_unix" ]; then
        say "switching Wine engine to $SD_ENGINE"
        engine_changed=1
        # Persist recovery before touching Soda, even if the next run sees the new tree.
        rm -f /opt/studio-droid/.ready
        mkdir -p "$WINEPREFIX"
        : > "$pending"
        rm -rf /opt/soda
    fi
    if [ ! -x /opt/soda/bin/wine ]; then
        need_space 1000 "Wine"   # the archive plus its unpacked tree
        case "$SD_ENGINE" in
            fex) fetch "$SODA_AARCH64_URL" "$SODA_AARCH64_SHA" soda.tar.xz ;;
            *)   fetch "$SODA_X86_64_URL" "$SODA_X86_64_SHA" soda.tar.xz ;;
        esac
        say "unpacking Soda"
        rm -rf /opt/soda /opt/$SODA_VERSION-*
        tar xJf soda.tar.xz -C /opt && mv /opt/$SODA_VERSION-* /opt/soda && rm soda.tar.xz
    fi
    # Record the engine now, before the prefix work below: a failure there used to leave the
    # marker missing, so the next attempt deleted this Wine and downloaded it all over again.
    printf '%s\n' "$SD_ENGINE" > /opt/studio-droid/.engine
    if [ "$SD_ENGINE" = box64 ] && [ -d /opt/soda/lib/wine/i386-unix ]; then
        # This box64 has no 32-bit x86 support (box32): Wine would try to start its 32-bit side
        # and box64 crashes on the failed exec. Without i386-unix Wine runs 64-bit only.
        mv /opt/soda/lib/wine/i386-unix /opt/soda/lib/wine/i386-unix.off
    fi
    if [ "$SD_ENGINE" = box64 ]; then
        # ...and its 32-bit Windows files are then never loaded (270 MB). A box64 install only ever
        # switches to FEX, which downloads the other Soda build anyway.
        rm -rf /opt/soda/lib/wine/i386-unix.off /opt/soda/lib/wine/i386-windows
    fi
    # wine-mono is turned off (env.sh) and Studio has no .NET code: drop Soda's copy and the one
    # earlier setups installed into the prefix (C:\windows\mono and its cached .msi), plus C headers
    # and static .a import libs (~423 MB in Soda 11.0-39, only needed for compiling Wine programs).
    rm -rf /opt/soda/share/wine/mono /opt/soda/include /opt/soda/lib/wine/*/*.a "$WINEPREFIX/drive_c/windows/mono"
    for msi in "$WINEPREFIX"/drive_c/windows/Installer/*.msi; do
        [ -f "$msi" ] && grep -aqi "wine mono" "$msi" && rm -f "$msi"
    done
    if [ "$SD_ENGINE" = fex ] && [ -d /opt/studio-droid/fex ]; then
        # FEX built from a newer release than the one bundled with Soda (see the app's notes).
        cp /opt/studio-droid/fex/*.dll /opt/soda/lib/wine/aarch64-windows/
        cp /opt/studio-droid/fex/*.so /opt/soda/lib/wine/aarch64-unix/
    fi
    # Distro changes can otherwise look successful until Wine or the Vulkan loader silently
    # fails to load an Arch-built binary. Check native dependencies before creating the prefix.
    say "checking native runtime compatibility"
    $WINE --version
    python3 - "$SD_ARCH" "$SD_ENGINE" <<'PY'
import ctypes
import os
import sys

libraries = ["libX11.so.6", "libvulkan.so.1", "libgnutls.so.30"]
if sys.argv[1] == "aarch64":
    libraries.append("/opt/turnip/lib/libvulkan_freedreno.so")
    if sys.argv[2] == "fex":
        libraries.append("/opt/studio-droid/fex/libarm64ecfex.so")
# Without Adreno's kgsl, Studio draws with lavapipe (env.sh), whichever processor and translator.
if not os.path.exists("/dev/kgsl-3d0"):
    libraries.append("/usr/lib/libvulkan_lvp.so")
for library in libraries:
    ctypes.CDLL(library)
print("[studio-droid] native runtime libraries loaded successfully", flush=True)
PY
    if [ ! -d /opt/dxvk ]; then
        fetch "$DXVK_URL" "$DXVK_SHA" dxvk.tar.gz
        tar xzf dxvk.tar.gz && mv dxvk-2.3.1 /opt/dxvk && rm dxvk.tar.gz
    fi
    # Registry files and drive_c/windows contain Wine's engine-specific builtins (ARM64EC under FEX,
    # x86_64 under box64). Recreate them when switching translators, while retaining drive_c/users and
    # drive_c/webview2 so the installed Studio, WebView2 and local settings survive; leaving the old
    # system32/kernel32.dll behind makes wineboot -i fail with status c000007b (invalid image format).
    # Also remove .update-timestamp and .studio-droid-dpi: if .update-timestamp survives, wineboot -i
    # thinks wine.inf already ran and leaves a 204-line skeleton system.reg without crypto providers.
    if [ "$engine_changed" = 1 ]; then
        rm -rf "$WINEPREFIX/drive_c/windows"
        rm -f "$WINEPREFIX/system.reg" "$WINEPREFIX/user.reg" "$WINEPREFIX/userdef.reg" \
              "$WINEPREFIX/.update-timestamp" "$WINEPREFIX/.studio-droid-dpi"
    fi
    # Android may kill wineboot part-way when memory runs short (a 3 GB Galaxy A20 with other apps open,
    # 2026-11-12: exit 137). By then system.reg exists, so a check for it alone took the half-made prefix
    # for a finished one. The pending marker covers the entire engine transition: left behind, it means start
    # the prefix Windows tree and registry again (also self-heals a retry after a failed engine switch
    # where /opt/soda already matches the new engine so engine_changed is 0). Also check that wine.inf
    # actually populated system.reg (an earlier retry where .update-timestamp survived left a skeleton
    # system.reg missing CryptoAPI Provider Types, causing Studio's libcurl to fail every HTTPS request
    # with HttpError: Unknown/-1).
    if [ "$engine_changed" = 0 ] && [ -f "$pending" ]; then
        rm -rf "$WINEPREFIX/drive_c/windows"
        rm -f "$WINEPREFIX/system.reg" "$WINEPREFIX/user.reg" "$WINEPREFIX/userdef.reg" \
              "$WINEPREFIX/.update-timestamp" "$WINEPREFIX/.studio-droid-dpi"
    elif [ -f "$WINEPREFIX/system.reg" ] \
            && ! grep -Fq '[Software\\Microsoft\\Cryptography\\Defaults\\Provider Types\\Type 001]' "$WINEPREFIX/system.reg"; then
        say "repairing incomplete Wine registry"
        rm -f "$WINEPREFIX/system.reg" "$WINEPREFIX/.update-timestamp" "$WINEPREFIX/.studio-droid-dpi"
    fi
    if [ ! -f "$WINEPREFIX/system.reg" ]; then
        say "creating the Wine prefix (this takes a minute or two)"
        mkdir -p "$WINEPREFIX"
        : > "$pending"
        # No Gecko (mshtml) installer either: Studio doesn't use it, and it is one more program at the
        # moment memory is tightest.
        status=0
        WINEDLLOVERRIDES="$WINEDLLOVERRIDES;mshtml=" $WINE wineboot -i || status=$?
        if [ "$status" != 0 ]; then
            [ "$status" = 137 ] && say "Android stopped setup to free memory (close other apps, then continue)"
            say "wineboot -i exited $status (arch=$SD_ARCH engine=$SD_ENGINE wine=$WINE)"
            say "soda dirs: $(ls /opt/soda/lib/wine 2>/dev/null | tr '\n' ' ')"
            if [ -f "$WINEPREFIX/drive_c/windows/system32/kernel32.dll" ]; then
                k32=$(python3 -c 'import struct,sys; d=open(sys.argv[1],"rb").read(1024); pe=struct.unpack_from("<I",d,60)[0]; print(hex(struct.unpack_from("<H",d,pe+4)[0]))' "$WINEPREFIX/drive_c/windows/system32/kernel32.dll" 2>/dev/null || echo unreadable)
                say "prefix kernel32.dll machine=$k32"
            else
                say "prefix kernel32.dll: absent"
            fi
            say "storage/mem: free=$(df -Pm /root 2>/dev/null | awk 'NR==2{print $4}')MB $(awk '/MemAvailable/{print $1 $2 $3}' /proc/meminfo 2>/dev/null)"
            exit "$status"
        fi
        $WINESERVER -w 2>/dev/null || true
        if ! grep -Fq '[Software\\Microsoft\\Cryptography\\Defaults\\Provider Types\\Type 001]' "$WINEPREFIX/system.reg" 2>/dev/null; then
            say "Wine prefix registry is incomplete (Android may have stopped wineboot to free memory)"
            exit 1
        fi
        rm -f "$pending"
    fi
    # A prefix made while 32-bit programs could not run (PRoot without its 32-bit loader) has an
    # empty syswow64; rebuild its Windows files in place, keeping the registry and the sign-in.
    if [ "$SD_ARCH" = x86_64 ] && [ "$(ls "$WINEPREFIX/drive_c/windows/syswow64" 2>/dev/null | wc -l)" -lt 100 ]; then
        say "repairing the Wine prefix's 32-bit side"
        rm -f "$WINEPREFIX/.update-timestamp"
        $WINE wineboot -u
    fi
    # Both halves of DXVK, and "native,builtin": 32-bit programs (WebView2's setup among them) must
    # still find a d3d11/dxgi, or they fail with STATUS_DLL_NOT_FOUND and Studio has no sign-in page.
    cp /opt/dxvk/x64/*.dll "$WINEPREFIX/drive_c/windows/system32/"
    [ -d "$WINEPREFIX/drive_c/windows/syswow64" ] && cp /opt/dxvk/x32/*.dll "$WINEPREFIX/drive_c/windows/syswow64/"
    {
        printf 'REGEDIT4\n\n[HKEY_CURRENT_USER\\Software\\Wine\\DllOverrides]\n'
        for d in d3d11 d3d10core dxgi d3d9; do printf '"%s"="native,builtin"\n' $d; done
        if [ "$SD_ENGINE" = fex ]; then
            printf '\n[HKEY_LOCAL_MACHINE\\Software\\Microsoft\\Wow64\\amd64]\n@="libarm64ecfex.dll"\n'
            printf '\n[HKEY_LOCAL_MACHINE\\Software\\Microsoft\\Wow64\\x86]\n@="libwow64fex.dll"\n'
        fi
    } > /tmp/studio-droid.reg
    $WINE regedit /S /tmp/studio-droid.reg
    if [ "$SD_ENGINE" != native ] && [ ! -f "$WINEPREFIX/drive_c/webview2/$WEBVIEW2_VERSION/msedgewebview2.exe" ]; then
        need_space 850 "WebView2"   # 300 MB archive, 520 MB unpacked
        fetch "$WEBVIEW2_URL" "$WEBVIEW2_SHA" webview2.cab
        say "unpacking WebView2 $WEBVIEW2_VERSION"
        rm -rf "$WEBVIEW2_VERSION.tmp" && mkdir "$WEBVIEW2_VERSION.tmp"
        # 674 MB unpacked; 150 MB of it are the 100-odd UI translations (Wine's locale is en-US, the
        # fallback Chromium always keeps) and the DRM module. Leave those out.
        bsdtar -xf webview2.cab -C "$WEBVIEW2_VERSION.tmp" --exclude '*/Locales/*' --exclude '*/WidevineCdm/*'
        bsdtar -xf webview2.cab -C "$WEBVIEW2_VERSION.tmp" '*/Locales/en-US.pak'
        rm webview2.cab
        mkdir -p "$WINEPREFIX/drive_c/webview2"
        rm -rf "$WINEPREFIX/drive_c/webview2/$WEBVIEW2_VERSION"
        mv "$WEBVIEW2_VERSION.tmp"/Microsoft.WebView2.FixedVersionRuntime.* "$WINEPREFIX/drive_c/webview2/$WEBVIEW2_VERSION"
        rm -rf "$WEBVIEW2_VERSION.tmp"
    fi
    $WINESERVER -w 2>/dev/null || true
    printf '%s\n' "$SD_ENGINE" > /opt/studio-droid/.engine
    say "components done"
    ;;
*)
    echo "usage: setup.sh packages|components|audio" >&2
    exit 2
    ;;
esac
