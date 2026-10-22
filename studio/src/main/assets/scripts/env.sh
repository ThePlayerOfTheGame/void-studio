# Sourced inside the app's PRoot rootfs by every Studio Droid script.
# The app passes SD_ARCH (x86_64 or aarch64) and SD_ENGINE (native, box64 or fex).

export HOME=/root USER=user LOGNAME=user LANG=C.UTF-8 TERM=xterm TMPDIR=/tmp
export PATH=/opt/soda/bin:/usr/local/bin:/usr/bin
export DISPLAY=:0
export WINEPREFIX=/root/prefix WINEARCH=win64 WINEDEBUG=${WINEDEBUG:--all}
# No /dev/shm or futex_waitv to rely on inside an app: Wine's server-side sync works everywhere.
export WINEESYNC=0 WINEFSYNC=0 WINENTSYNC=0
# Proton-based Soda names windows steam_app_<id> when this is set (and warns without it).
export SteamGameId=robloxstudio
# Studio's sign-in page is WebView2 (Edge). Its GPU process dies on software or translated
# Direct3D here ("WebView2 process ended unexpectedly"), so let it draw on the CPU.
export WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS="${WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS---disable-gpu}"

case "$SD_ENGINE" in
    box64)
        # x86_64 Wine run by box64; x86_64 libraries box64 cannot wrap come from a foreign-arch sysroot.
        export BOX64_LD_LIBRARY_PATH=/opt/x86_64/usr/lib:/opt/soda/lib/wine/x86_64-unix
        export BOX64_PATH=/opt/soda/bin BOX64_NOBANNER=1 BOX64_LOG=${BOX64_LOG:-0}
        # box64 0.4.4's JIT mistranslates something below Studio's image base (Wine's x86_64 unix
        # libraries live there): Studio's heap gets corrupted and it dies in Qt5Core within 15 s.
        # Interpreting that range only (not the whole process) lets Studio start in about 20 s.
        export BOX64_NODYNAREC=${BOX64_NODYNAREC-0x0-0x140000000}
        WINE="box64 /opt/soda/bin/wine"
        WINESERVER="box64 /opt/soda/bin/wineserver"
        ;;
    *)
        WINE="/opt/soda/bin/wine"
        WINESERVER="/opt/soda/bin/wineserver"
        ;;
esac

# Vulkan: Turnip (kgsl) on Adreno phones; the rootfs' own Mesa drivers elsewhere.
if [ -f /opt/turnip/share/vulkan/icd.d/freedreno_icd.aarch64.json ] && [ -e /dev/kgsl-3d0 ]; then
    export VK_ICD_FILENAMES=/opt/turnip/share/vulkan/icd.d/freedreno_icd.aarch64.json
fi

# Newest installed Studio (it updates itself into a new Versions/version-<hash> folder).
studio_dir() {
    ls -td "$WINEPREFIX"/drive_c/users/$USER/AppData/Local/Roblox/Versions/version-*/ 2>/dev/null |
        while read -r d; do [ -f "$d/RobloxStudioBeta.exe" ] && { echo "$d"; break; }; done
}

say() { echo "[studio-droid] $*"; }
