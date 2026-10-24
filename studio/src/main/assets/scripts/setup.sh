# Studio Droid runtime setup, run inside the app's PRoot rootfs.
#   setup.sh packages    (as PRoot's fake root) system libraries Wine needs, from the distro's mirrors
#   setup.sh components  (as the app user) Soda Wine and DXVK, checksum-pinned, then the Wine prefix
set -e
. /opt/studio-droid/scripts/env.sh

# Pinned downloads: the app only accepts these exact files.
SODA_VERSION=soda-11.0-10
SODA_X86_64_URL=https://github.com/bottlesdevs/wine/releases/download/$SODA_VERSION/$SODA_VERSION-x86_64.tar.xz
SODA_X86_64_SHA=14633fabd180d308d2c1ebcb84a16f36d0484dded5809c64f8a7c93e654d7296
SODA_AARCH64_URL=https://github.com/bottlesdevs/wine/releases/download/$SODA_VERSION/$SODA_VERSION-aarch64.tar.xz
SODA_AARCH64_SHA=c277585a98989ea05c8f76f0f6f907ee718c7f5a90e222f302eaff8aa5fe50c1
# Microsoft's Fixed Version WebView2 runtime (x64, all 64-bit): Studio's sign-in page needs WebView2,
# and the usual installer is a 32-bit program, which Wine under box64 cannot run here.
WEBVIEW2_VERSION=155.0.4283.62
WEBVIEW2_URL=https://msedge.sf.dl.delivery.mp.microsoft.com/filestreamingservice/files/232cf50b-3980-4531-afbb-779f446d7de1/Microsoft.WebView2.FixedVersionRuntime.$WEBVIEW2_VERSION.x64.cab
WEBVIEW2_SHA=cf54aa717a0ebd05b40e87620724583cb6eb0a5b8b64764cc11e42822f68bf6c
DXVK_URL=https://github.com/doitsujin/dxvk/releases/download/v2.3.1/dxvk-2.3.1.tar.gz
DXVK_SHA=c51416d873ced17a6a52d1fb288f887148e9ab7841f25233b6aae24853956d2c

LIBS="libx11 libxext libxrandr libxrender libxi libxfixes libxcursor libxinerama libxcomposite libxxf86vm
      freetype2 fontconfig gnutls libunwind vulkan-icd-loader"

fetch() {  # fetch URL SHA256 FILE
    say "downloading $(basename "$3")"
    curl -fL --retry 3 -o "$3.part" "$1"
    echo "$2  $3.part" | sha256sum -c --quiet || { rm -f "$3.part"; say "checksum mismatch for $1"; exit 1; }
    mv "$3.part" "$3"
}

pacman_prepare() {
    # PRoot has no real root: pacman must not drop privileges, sandbox itself or check mounts.
    sed -i -e 's/^DownloadUser/#DownloadUser/' -e 's/^CheckSpace/#CheckSpace/' \
           -e 's/^#DisableSandbox/DisableSandbox/' /etc/pacman.conf
    [ -f /etc/pacman.d/mirrorlist ] && sed -i 's/^#Server = https:\/\/geo/Server = https:\/\/geo/' /etc/pacman.d/mirrorlist
    if [ "$SD_ARCH" = aarch64 ]; then
        # mirror.archlinuxarm.org redirects every request to some mirror, and they lag differently:
        # an index from one names packages another doesn't have (404). Use fixed HTTPS mirrors.
        printf 'Server = https://fl.us.mirror.archlinuxarm.org/$arch/$repo\nServer = https://ca.us.mirror.archlinuxarm.org/$arch/$repo\n' > /etc/pacman.d/mirrorlist
        # The ALARM image is a full system: its kernel and firmware (~400 MB to upgrade) are never
        # used in the app, and their install hooks cannot run under PRoot.
        # setup can run again on a rootfs it already trimmed, so a package that is gone must not
        # make pacman -Qq fail (under set -e that ended setup silently before it printed anything).
        old=$( { pacman -Qq linux-aarch64 mkinitcpio 2>/dev/null || true
                 pacman -Qq 2>/dev/null | grep '^linux-firmware' || true; } )
        if [ -n "$old" ]; then
            pacman -Rdd --noconfirm $old
        fi
    fi
    rm -f /etc/resolv.conf
    printf 'nameserver 8.8.8.8\nnameserver 1.1.1.1\n' > /etc/resolv.conf
    if [ ! -d /etc/pacman.d/gnupg ]; then
        pacman-key --init
        pacman-key --populate
    fi
}

case "$1" in
packages)
    pacman_prepare
    say "installing system libraries"
    extra="python curl xz xdotool xorg-xwininfo xorg-xdpyinfo"
    if [ "$SD_ARCH" = x86_64 ]; then
        extra="$extra vulkan-swrast"
        # Soda runs 32-bit Windows programs (WebView2's setup is one; without it Studio has no
        # sign-in page) through 32-bit unix libraries, which Arch keeps in its multilib repository.
        grep -q '^\[multilib\]' /etc/pacman.conf ||
            printf '\n[multilib]\nInclude = /etc/pacman.d/mirrorlist\n' >> /etc/pacman.conf
        for l in glibc $LIBS; do extra="$extra lib32-$l"; done
    fi
    if [ "$SD_ARCH" = aarch64 ]; then
        # The bundled Turnip links these X/DRM/SPIR-V libraries. A minimal rootfs lacks them, the
        # Vulkan loader then silently ignores the ICD, and DXVK starts without VK_KHR_surface.
        extra="$extra libdrm libxshmfence xcb-util-keysyms libdisplay-info spirv-tools"
    fi
    pacman -Syyu --noconfirm --needed $LIBS $extra
    if [ "$SD_ENGINE" = box64 ]; then
        # x86_64 libraries for box64, installed from Arch's x86_64 repositories into their own root.
        say "installing x86_64 libraries for box64"
        mkdir -p /opt/x86_64/var/lib/pacman
        cat > /etc/pacman-x86_64.conf <<'CONF'
[options]
Architecture = x86_64
SigLevel = Required DatabaseOptional
DisableSandbox
[core]
Server = https://geo.mirror.pkgbuild.com/$repo/os/$arch
[extra]
Server = https://geo.mirror.pkgbuild.com/$repo/os/$arch
CONF
        pacman-key --populate archlinux
        pacman --config /etc/pacman-x86_64.conf --root /opt/x86_64 --noscriptlet -Sy --noconfirm --needed glibc $LIBS
    fi
    # Links Studio opens (sign-in via browser) go to Android's browser through the app.
    install -m 755 /opt/studio-droid/scripts/xdg-open /usr/local/bin/xdg-open
    say "packages done"
    ;;
components)
    mkdir -p /opt/downloads
    cd /opt/downloads
    # The Wine build is tied to the translator selected by the app. A previous installation may
    # have used box64; replace it before installing the ARM64EC/FEX build so the two runtimes are
    # never mixed.
    engine_changed=0
    if [ -x /opt/soda/bin/wine ] && [ "$(cat /opt/studio-droid/.engine 2>/dev/null || true)" != "$SD_ENGINE" ]; then
        say "switching Wine engine to $SD_ENGINE"
        rm -rf /opt/soda
        engine_changed=1
    fi
    if [ ! -x /opt/soda/bin/wine ]; then
        case "$SD_ENGINE" in
            fex) fetch "$SODA_AARCH64_URL" "$SODA_AARCH64_SHA" soda.tar.xz ;;
            *)   fetch "$SODA_X86_64_URL" "$SODA_X86_64_SHA" soda.tar.xz ;;
        esac
        say "unpacking Soda"
        rm -rf /opt/soda /opt/$SODA_VERSION-*
        tar xJf soda.tar.xz -C /opt && mv /opt/$SODA_VERSION-* /opt/soda && rm soda.tar.xz
    fi
    if [ "$SD_ENGINE" = box64 ] && [ -d /opt/soda/lib/wine/i386-unix ]; then
        # This box64 has no 32-bit x86 support (box32): Wine would try to start its 32-bit side
        # and box64 crashes on the failed exec. Without i386-unix Wine runs 64-bit only.
        mv /opt/soda/lib/wine/i386-unix /opt/soda/lib/wine/i386-unix.off
    fi
    if [ "$SD_ENGINE" = fex ] && [ -d /opt/studio-droid/fex ]; then
        # FEX built from a newer release than the one bundled with Soda (see the app's notes).
        cp /opt/studio-droid/fex/*.dll /opt/soda/lib/wine/aarch64-windows/
        cp /opt/studio-droid/fex/*.so /opt/soda/lib/wine/aarch64-unix/
    fi
    if [ ! -d /opt/dxvk ]; then
        fetch "$DXVK_URL" "$DXVK_SHA" dxvk.tar.gz
        tar xzf dxvk.tar.gz && mv dxvk-2.3.1 /opt/dxvk && rm dxvk.tar.gz
    fi
    # Registry files contain Wine's engine-specific builtin mappings. Recreate them when switching
    # translators, while retaining drive_c so the installed Studio and local settings survive.
    if [ "$engine_changed" = 1 ]; then
        rm -f "$WINEPREFIX/system.reg" "$WINEPREFIX/user.reg" "$WINEPREFIX/userdef.reg"
    fi
    if [ ! -f "$WINEPREFIX/system.reg" ]; then
        say "creating the Wine prefix (this takes a minute or two)"
        $WINE wineboot -i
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
        fetch "$WEBVIEW2_URL" "$WEBVIEW2_SHA" webview2.cab
        say "unpacking WebView2 $WEBVIEW2_VERSION"
        rm -rf "$WEBVIEW2_VERSION.tmp" && mkdir "$WEBVIEW2_VERSION.tmp"
        bsdtar -xf webview2.cab -C "$WEBVIEW2_VERSION.tmp" && rm webview2.cab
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
    echo "usage: setup.sh packages|components" >&2
    exit 2
    ;;
esac
