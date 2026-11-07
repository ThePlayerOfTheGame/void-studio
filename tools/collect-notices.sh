#!/bin/bash
# Gathers the license files of the X server and libraries that are compiled into the app (Termux:X11's
# submodules under lorie/src/main/cpp) into third_party/licenses/. Run after updating the submodules;
# the output is committed, so the app and the repository carry the notices without the submodules.
set -e
repo=$(cd "$(dirname "$0")/.." && pwd)
cpp=$repo/lorie/src/main/cpp
out=$repo/third_party/licenses

notice() {  # notice OUTPUT TITLE FILES...: one file, each part headed by where it came from
    local file=$out/$1 title=$2
    shift 2
    {
        echo "$title"
        echo "Collected from Termux:X11's submodules by tools/collect-notices.sh."
        for f in "$@"; do
            [ -f "$f" ] || { echo "missing: $f (initialise the submodules first)" >&2; exit 1; }
            printf '\n==== %s ====\n\n' "${f#"$cpp"/}"
            cat "$f"
        done
    } > "$file"
    echo "wrote ${file#"$repo"/}"
}

notice xorg.txt "X.Org Server, X11 libraries and protocol headers" \
    "$cpp"/xserver/COPYING "$cpp"/libx11/COPYING "$cpp"/libxau/COPYING "$cpp"/libxdmcp/COPYING \
    "$cpp"/libxfont/COPYING "$cpp"/libfontenc/COPYING "$cpp"/libxkbfile/COPYING "$cpp"/libxshmfence/COPYING \
    "$cpp"/libxtrans/COPYING "$cpp"/libxcvt/COPYING "$cpp"/xkbcomp/COPYING "$cpp"/xorgproto/COPYING-*
notice pixman.txt "pixman" "$cpp"/pixman/COPYING
notice libepoxy.txt "libepoxy" "$cpp"/libepoxy/COPYING
notice libtirpc.txt "libtirpc" "$cpp"/libtirpc/COPYING
notice bzip2.txt "bzip2" "$cpp"/bzip2/LICENSE
