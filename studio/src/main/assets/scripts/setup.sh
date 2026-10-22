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
    extra="python curl xz"
    [ "$SD_ARCH" = x86_64 ] && extra="$extra vulkan-swrast"
    pacman -Syu --noconfirm --needed $LIBS $extra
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
    say "packages done"
    ;;
components)
    mkdir -p /opt/downloads
    cd /opt/downloads
    if [ ! -x /opt/soda/bin/wine ]; then
        case "$SD_ENGINE" in
            fex) fetch "$SODA_AARCH64_URL" "$SODA_AARCH64_SHA" soda.tar.xz ;;
            *)   fetch "$SODA_X86_64_URL" "$SODA_X86_64_SHA" soda.tar.xz ;;
        esac
        say "unpacking Soda"
        rm -rf /opt/soda /opt/$SODA_VERSION-*
        tar xJf soda.tar.xz -C /opt && mv /opt/$SODA_VERSION-* /opt/soda && rm soda.tar.xz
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
    if [ ! -f "$WINEPREFIX/system.reg" ]; then
        say "creating the Wine prefix (this takes a minute or two)"
        $WINE wineboot -i
    fi
    cp /opt/dxvk/x64/*.dll "$WINEPREFIX/drive_c/windows/system32/"
    {
        printf 'REGEDIT4\n\n[HKEY_CURRENT_USER\\Software\\Wine\\DllOverrides]\n'
        for d in d3d11 d3d10core dxgi d3d9; do printf '"%s"="native"\n' $d; done
        if [ "$SD_ENGINE" = fex ]; then
            printf '\n[HKEY_LOCAL_MACHINE\\Software\\Microsoft\\Wow64\\amd64]\n@="libarm64ecfex.dll"\n'
            printf '\n[HKEY_LOCAL_MACHINE\\Software\\Microsoft\\Wow64\\x86]\n@="libwow64fex.dll"\n'
        fi
    } > /tmp/studio-droid.reg
    $WINE regedit /S /tmp/studio-droid.reg
    $WINESERVER -w 2>/dev/null || true
    say "components done"
    ;;
*)
    echo "usage: setup.sh packages|components" >&2
    exit 2
    ;;
esac
