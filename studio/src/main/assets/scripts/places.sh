# The app's place picker asks here (see places.py); output is JSON on stdout.
. /opt/studio-droid/scripts/env.sh
exec python3 /opt/studio-droid/scripts/places.py "$@"
