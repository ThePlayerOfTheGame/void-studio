# Roblox Studio inside the app's PRoot rootfs.
#   studio.sh install     download Roblox's official installer and run it (bring your own installer)
#   studio.sh run [ARG]   start the newest installed Studio (optionally on a file or roblox-studio: link)
# Both keep running until every Wine process of the prefix has exited: PRoot ends the whole session
# when this script ends, and the installer exits right after it has launched Studio.
. /opt/studio-droid/scripts/env.sh

INSTALLER_URL=https://setup.rbxcdn.com/RobloxStudioInstaller.exe

case "$1" in
install)
    mkdir -p /opt/downloads && cd /opt/downloads
    say "downloading RobloxStudioInstaller.exe from Roblox"
    curl -fL --retry 3 -o RobloxStudioInstaller.exe "$INSTALLER_URL" || exit 1
    say "running Roblox's installer"
    $WINE RobloxStudioInstaller.exe
    say "installer exited ($?)"
    ;;
run)
    dir=$(studio_dir)
    [ -n "$dir" ] || { say "Roblox Studio is not installed yet"; exit 1; }
    arg=$2
    case "$arg" in /*) arg="Z:$(printf '%s' "$arg" | tr '/' '\\')" ;; esac
    say "starting $(basename "$dir")"
    cd "$dir" && $WINE RobloxStudioBeta.exe ${arg:+"$arg"}
    say "Studio exited ($?)"
    ;;
*)
    echo "usage: studio.sh install | run [file|link]" >&2
    exit 2
    ;;
esac
$WINESERVER -w 2>/dev/null
say "Wine session ended"
