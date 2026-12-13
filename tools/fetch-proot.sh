#!/bin/bash
# Fetch Termux's PRoot (+ libtalloc, libandroid-shmem) for both ABIs into studio/src/main/assets/bin.
# The binaries are not kept in git. Library names are made lib*.so-only (libtalloc.so.2 -> libtalloc.so).
# Termux hosts only the newest version of a package. When a pin below is gone, take the new file name and
# SHA256 from packages.termux.dev/apt/termux-main/dists/stable/main/binary-<arch>/Packages.
set -e
out=$(cd "$(dirname "$0")/.." && pwd)/studio/src/main/assets/bin
base=https://packages.termux.dev/apt/termux-main
work=$(mktemp -d); trap 'rm -rf "$work"' EXIT
while read -r abi deb sha; do
    curl -sfL -o "$work/p.deb" "$base/$deb" || { echo "cannot download $base/$deb (see the top of $0)" >&2; exit 1; }
    echo "$sha  $work/p.deb" | sha256sum -c --quiet
    rm -rf "$work/x"; mkdir "$work/x"
    bsdtar -xOf "$work/p.deb" 'data.tar.*' | bsdtar -xf - -C "$work/x"
    usr=$work/x/data/data/com.termux/files/usr
    mkdir -p "$out/$abi"
    [ -f "$usr/bin/proot" ] && cp "$usr/bin/proot" "$out/$abi/libproot.so" && cp "$usr/libexec/proot/loader" "$out/$abi/libproot_loader.so" && { [ ! -f "$usr/libexec/proot/loader32" ] || cp "$usr/libexec/proot/loader32" "$out/$abi/libproot_loader32.so"; }
    [ -f "$usr/lib/libtalloc.so.2.5.0" ] && cp "$usr/lib/libtalloc.so.2.5.0" "$out/$abi/libtalloc.so"
    [ -f "$usr/lib/libandroid-shmem.so" ] && cp "$usr/lib/libandroid-shmem.so" "$out/$abi/libandroid-shmem.so"
done <<'LIST'
arm64-v8a pool/main/p/proot/proot_5.1.107.105_aarch64.deb da329490a50b9708d3be17357013cb3cd1c20b84c1849b51d437cb19ea2b1439
arm64-v8a pool/main/libt/libtalloc/libtalloc_2.5.0_aarch64.deb 556591f43bb773ad8777e1a29522640866a55f95dab71914418b94a8c58ad5a7
arm64-v8a pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_aarch64.deb 0da3a24d558b93c92bcf8d611e0826a99ff96e396b148e6cdf33b47c47c57ff6
x86_64 pool/main/p/proot/proot_5.1.107.105_x86_64.deb 34ffe5451db21351365202c4932b0713d668628c34aad4a04046fe2dacc9e388
x86_64 pool/main/libt/libtalloc/libtalloc_2.5.0_x86_64.deb b8c6d95f20075dc1f9ec6573575b2444e8d526e48e0d8d6d5cf4e071e6e06530
x86_64 pool/main/liba/libandroid-shmem/libandroid-shmem_0.7_x86_64.deb ffa9e4c87467b158b148d0ff92dda796aa038276c2075af3269cdcdb06f25797
LIST
python3 - "$out" <<'PY'
import glob, sys
for f in glob.glob(sys.argv[1] + '/*/libproot.so') + glob.glob(sys.argv[1] + '/*/libtalloc.so'):
    b = open(f, 'rb').read()
    old, new = b'libtalloc.so.2\x00', b'libtalloc.so\x00\x00\x00'
    if b.count(old) == 1:
        open(f, 'wb').write(b.replace(old, new))
PY
ls -la "$out"/*
