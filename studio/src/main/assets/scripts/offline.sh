# Offline mode asset cache & status helper (see offline.py); output is JSON on stdout.
. /opt/studio-droid/scripts/env.sh >&2
exec python3 /opt/studio-droid/scripts/offline.py "$@"
