#!/bin/sh
# Builds the lavapipe lock layer (lvpsync.c) for both rootfs architectures into the app's scripts.
# Only clang and lld are needed: the source declares what it uses, and libc is bound at load time.
set -eu
here=$(cd "$(dirname "$0")" && pwd)
out=$here/../../studio/src/main/assets/scripts
for arch in aarch64 x86_64; do
    ${CLANG:-clang} --target=$arch-linux-gnu -shared -fuse-ld=lld -O2 -Wall -Wextra -fPIC -fvisibility=hidden \
        -ffreestanding -nostdlib -fno-stack-protector -Wl,--build-id=none -s \
        -o "$out/lvpsync-$arch.so" "$here/lvpsync.c"
    echo "built $out/lvpsync-$arch.so"
done
