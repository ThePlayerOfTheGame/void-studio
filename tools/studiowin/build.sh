#!/bin/bash
# Build the Windows helpers in this folder into the app's assets (studio/src/main/assets/scripts):
#   studiowin.exe, studiodialog.exe               x86-64, for the emulator and box64 phones
#   studiowin-arm64.exe, studiodialog-arm64.exe   ARM64, run natively by the ARM64EC Wine (no FEX)
#   studiotouch.dll, studiomenu.dll               x86-64, loaded into Studio itself
# usage: tools/studiowin/build.sh [--check]       --check compiles everything but installs nothing
# Compilers: X64_CC (default x86_64-w64-mingw32-gcc) and ARM64_CC (default aarch64-w64-mingw32-clang,
# from llvm-mingw). Without an ARM64 compiler the two ARM64 programs are left as they are.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
assets=$(cd "$here/../../studio/src/main/assets/scripts" && pwd)
x64=${X64_CC:-x86_64-w64-mingw32-gcc}
arm64=${ARM64_CC:-aarch64-w64-mingw32-clang}
check=0
[ "${1:-}" = --check ] && check=1
work=$(mktemp -d "${TMPDIR:-/tmp}/studiowin-build.XXXXXX")
trap 'rm -rf "$work"' EXIT

# No link timestamp: the same sources give the same files.
x64="$x64 -Wl,--no-insert-timestamp"
programs() {   # compiler, file suffix
    $1 -O2 -s -o "$work/studiowin$2.exe" "$here/studiowin.c" -luser32
    $1 -O2 -s -o "$work/studiodialog$2.exe" "$here/studiodialog.c" -lole32 -loleaut32 -luser32
}
programs "$x64" ""
if command -v "${arm64%% *}" >/dev/null 2>&1; then
    programs "$arm64" -arm64
else
    echo "no $arm64: studiowin-arm64.exe and studiodialog-arm64.exe not rebuilt" >&2
fi
$x64 -O2 -s -shared -o "$work/studiotouch.dll" "$here/studiotouch.c" -luser32
$x64 -O2 -s -shared -static-libgcc -o "$work/studiomenu.dll" "$here/studiomenu.c" -lws2_32 -luser32 -lgdi32

if [ "$check" = 1 ]; then
    ls -l "$work"
    exit 0
fi
built=$(cd "$work" && ls)
install -m 644 "$work"/* "$assets"/
(cd "$assets" && sha256sum $built)
