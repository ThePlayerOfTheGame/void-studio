# WebStudio (the touch editor) inside the app's PRoot rootfs, on 127.0.0.1:8790 only.
. /opt/studio-droid/scripts/env.sh
export WEBSTUDIO_PLATFORM=android WEBSTUDIO_PREFIX="$WINEPREFIX" WEBSTUDIO_WINE="$WINE"
export ROBLOX_BOTTLE=app WEBSTUDIO_PORT=8790 PYTHONUNBUFFERED=1
cd /opt/webstudio || { say "WebStudio is not unpacked"; exit 1; }
exec python3 server.py
