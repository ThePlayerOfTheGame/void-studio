#!/bin/bash
# Build only user-authored AMD64 PE assets, then run the portable C protocol tests.
set -euo pipefail
repo=$(cd "$(dirname "$0")/../.." && pwd)
source="$repo/tools/studiomultitouch"
assets="$repo/studio/src/main/assets/scripts"
compiler=${MINGW_CC:-x86_64-w64-mingw32-gcc}
python=${PYTHON:-python3}
temporary=${TMPDIR:-/tmp/opencode}
if [ ! -d "$temporary" ]; then temporary=/tmp; fi
work=$(mktemp -d "$temporary/studiomultitouch-build.XXXXXX")
cleanup() {
    rm -f "$work/studiomultitouch.dll" "$work/studiomultitouch-load.exe" "$work/studiomultitouch-check.exe"
    rmdir "$work"
}
trap cleanup EXIT
flags=(-std=c11 -O2 -Wall -Wextra -Werror -D_WIN32_WINNT=0x0601
       -D__USE_MINGW_ANSI_STDIO=1 -static-libgcc -s
       -Wl,--no-insert-timestamp,--dynamicbase,--nxcompat)
"$compiler" "${flags[@]}" -shared -Wl,--exclude-all-symbols \
    "$source/studiomultitouch.c" "$source/protocol.c" \
    -lws2_32 -o "$work/studiomultitouch.dll"
"$compiler" "${flags[@]}" "$source/loader.c" -o "$work/studiomultitouch-load.exe"
# The same search as the DLL, on a Studio exe on disk: the app's check of a Studio update (studioupdate.py).
"$compiler" "${flags[@]}" "$source/check.c" "$source/protocol.c" -o "$work/studiomultitouch-check.exe"
PYTHONDONTWRITEBYTECODE=1 "$python" -m unittest discover -s "$repo/tests" \
    -p test_native_touch_protocol.py -v
install -m 644 "$work/studiomultitouch.dll" "$assets/studiomultitouch.dll"
install -m 644 "$work/studiomultitouch-load.exe" "$assets/studiomultitouch-load.exe"
install -m 644 "$work/studiomultitouch-check.exe" "$assets/studiomultitouch-check.exe"
sha256sum "$assets/studiomultitouch.dll" "$assets/studiomultitouch-load.exe" "$assets/studiomultitouch-check.exe"
