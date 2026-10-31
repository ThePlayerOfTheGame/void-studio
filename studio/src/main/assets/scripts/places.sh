# The app's place picker asks here (see places.py); output is JSON on stdout.
# env.sh prints device diagnostics on ARM; keep stdout reserved for the JSON response.
. /opt/studio-droid/scripts/env.sh >&2
exec python3 /opt/studio-droid/scripts/places.py "$@"
