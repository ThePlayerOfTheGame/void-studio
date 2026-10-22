# Roblox Studio inside the app's PRoot rootfs.
#   studio.sh install     download Roblox's official installer and run it (bring your own installer)
#   studio.sh run [ARG]   start the newest installed Studio (optionally on a file or roblox-studio: link)
# Both keep running until every Wine process of the prefix has exited: PRoot ends the whole session
# when this script ends, and the installer exits right after it has launched Studio.
. /opt/studio-droid/scripts/env.sh

INSTALLER_URL=https://setup.rbxcdn.com/RobloxStudioInstaller.exe

# Web links Studio opens go to Android's browser (see xdg-open); keep it current after app updates.
install -m 755 /opt/studio-droid/scripts/xdg-open /usr/local/bin/xdg-open 2>/dev/null

# Studio's UI scale follows Windows' DPI: the app passes SD_DPI (see Runtime.studioDpi), the same DPI
# the X server reports; if the two differ Wine scales every window by their ratio.
# Applied before Studio starts; Wine reads it when the session starts.
set_dpi() {
    local dpi=${SD_DPI:-96}
    printf 'REGEDIT4\n\n[HKEY_CURRENT_USER\\Control Panel\\Desktop]\n"LogPixels"=dword:%08x\n\n[HKEY_LOCAL_MACHINE\\System\\CurrentControlSet\\Hardware Profiles\\Current\\Software\\Fonts]\n"LogPixels"=dword:%08x\n' "$dpi" "$dpi" > /tmp/studio-droid-dpi.reg
    # Soda enables Proton's mode emulation by default. On a resizable Android display it
    # retains stale virtual dimensions and overflows Wine's fractional DPI calculation.
    # In this Wine tree EmulateModelist is inverted: Y selects the actual X mode list.
    cat >> /tmp/studio-droid-dpi.reg <<'REG'

[HKEY_CURRENT_USER\Software\Wine\X11 Driver]
"EmulateModeset"="N"
"EmulateModelist"="Y"
REG
    $WINE regedit /S /tmp/studio-droid-dpi.reg
    say "UI scale: $dpi DPI"
}

# Studio's flag overrides (ClientSettings/ClientAppSettings.json in the version folder, merged, so
# other overrides survive). Roblox A/B-tests the sign-in screen: installs outside the rollout get a
# WebView2 dialog, which keeps dying here; inside it they get the built-in page with QR quick
# sign-in. Put every install in the rollout. Studio updates into a new folder: done on every start.
set_flags() {
    python3 - "$1/ClientSettings/ClientAppSettings.json" <<'PY'
import json, os, sys
path = sys.argv[1]
try:
    flags = json.load(open(path))
except (OSError, ValueError):
    flags = {}
flags['FIntStudioLoginPageRolloutPercent4'] = 100
os.makedirs(os.path.dirname(path), exist_ok=True)
json.dump(flags, open(path, 'w'), indent=1)
PY
}

# The touch layout plugin (scripts/StudioDroidTouch.luau): written into the prefix's Plugins folder on
# every start with the installed Studio's Foundation tokens (read by WebStudio's studiotheme.py) and this
# screen's scale (Android dp per Studio GUI unit) and size. It turns itself on in mobile mode (the 3D view
# then covers the display); Studio's Plugins tab > Touch UI turns it on or off otherwise.
install_touch() {
    local dir="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/Plugins"
    local src=/opt/studio-droid/scripts/StudioDroidTouch.luau
    local scale
    scale=$(python3 -c "print(round(${SD_DENSITY:-160} / 160 / (${SD_DPI:-96} / 96), 3))")
    mkdir -p "$dir"
    { (cd /opt/webstudio 2>/dev/null && WEBSTUDIO_PLATFORM=android WEBSTUDIO_PREFIX="$WINEPREFIX" \
        python3 studiotheme.py --plugin "$src" app) || cat "$src"; } \
        | sed -e "s/--\[\[SD_UISCALE\]\] nil/$scale/" -e "s/--\[\[SD_DPI\]\] nil/${SD_DPI:-96}/" \
              -e "s/--\[\[SD_DISPLAY\]\] nil/{ ${SD_DISPLAY_W:-0}, ${SD_DISPLAY_H:-0} }/" > "$dir/StudioDroidTouch.lua.part" \
        && mv "$dir/StudioDroidTouch.lua.part" "$dir/StudioDroidTouch.lua"
}

# Desktop mode: keep Studio's main window filling the screen (see fill.py).
start_fill() {
    rm -f /tmp/studio-droid-crop   # mobile mode's crop is worked out again for this Studio
    # Same Wine hidden-window cleanup as the desktop bottle, adapted for X without a WM.
    # The watcher has its own singleton lock and waits before hiding transient windows.
    python3 /opt/studio-droid/scripts/hide-stray-windows.py --watch $WINE >/dev/null 2>&1 &
    pgrep -f '[f]ill.py' >/dev/null || python3 /opt/studio-droid/scripts/fill.py $WINE >/dev/null 2>&1 &
}

case "$1" in
install)
    mkdir -p /opt/downloads && cd /opt/downloads
    say "downloading RobloxStudioInstaller.exe from Roblox"
    curl -fL --retry 3 -o RobloxStudioInstaller.exe "$INSTALLER_URL" || exit 1
    set_dpi
    start_fill
    say "running Roblox's installer"
    $WINE RobloxStudioInstaller.exe
    say "installer exited ($?)"
    ;;
run)
    dir=$(studio_dir)
    [ -n "$dir" ] || { say "Roblox Studio is not installed yet"; exit 1; }
    arg=$2
    case "$arg" in /*) arg="Z:$(printf '%s' "$arg" | tr '/' '\\')" ;; esac
    # The touch editor talks to Studio through Studio's own MCP server, which is off until the
    # signed-in user enables it (Assistant > Settings > MCP Servers). Do that for every account that
    # has signed in here; it takes effect on this start, so the first sign-in needs one restart.
    python3 - "$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox" <<'PY'
import json, os, sys
root = sys.argv[1]
for uid in (d for d in os.listdir(root) if d.isdigit()) if os.path.isdir(root) else ():
    path = os.path.join(root, 'AssistantSettings', uid + '.json')
    try:
        data = json.load(open(path))
    except (OSError, ValueError):
        data = {}
    if data.get('mcp-server', {}).get('enabled') is not True:
        data.setdefault('mcp-server', {})['enabled'] = True
        os.makedirs(os.path.dirname(path), exist_ok=True)
        json.dump(data, open(path, 'w'))
        print('[studio-droid] enabled Studio as MCP server for user', uid)
PY
    # box64 0.4.4's JIT mistranslates something below Studio's image base (Wine's x86_64 unix
    # libraries live there): Studio's heap gets corrupted and it dies in Qt5Core within 15 s.
    # Interpreting that range lets Studio start; only for Studio, everything else stays fast.
    [ "$SD_ENGINE" = box64 ] && export BOX64_NODYNAREC=${BOX64_NODYNAREC-0x0-0x140000000}
    set_dpi
    set_flags "$dir"
    install_touch
    start_fill
    say "starting $(basename "$dir")"
    cd "$dir" && $WINE RobloxStudioBeta.exe ${arg:+"$arg"}
    say "Studio exited ($?)"
    ;;
link)
    # A roblox-studio: or roblox-studio-auth: link from Android (e.g. the browser after signing in):
    # hand it to Studio the way Windows would, as an argument to RobloxStudioBeta.exe.
    dir=$(studio_dir)
    [ -n "$dir" ] || exit 1
    [ "$SD_ENGINE" = box64 ] && export BOX64_NODYNAREC=${BOX64_NODYNAREC-0x0-0x140000000}
    cd "$dir" && $WINE RobloxStudioBeta.exe "$2"
    exit 0
    ;;
close)
    # Close Studio like its close button (it asks about unsaved changes first).
    $WINE /opt/studio-droid/scripts/studiowin.exe close
    exit 0
    ;;
align)
    # Mobile mode: put Studio's 3D view under the touch editor's view box.
    # Args: box x y w h and the overlay's size, in Android pixels (scaled here to X pixels).
    exec python3 /opt/studio-droid/scripts/align.py "${@:2}"
    ;;
*)
    echo "usage: studio.sh install | run [file|link] | link URI | align X Y W H VIEW_W VIEW_H" >&2
    exit 2
    ;;
esac
$WINESERVER -w 2>/dev/null
say "Wine session ended"
