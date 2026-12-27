#!/usr/bin/env bash
# Run after build.sh to update the flat assets copied by RuntimeService.
set -eu
cd "$(dirname "$0")/../.."
work=${VOID_MALI_WORK_DIR:-/tmp/void-mali-independent}
root=$work/sysroot
assets=studio/src/main/assets/scripts
glslangValidator -V -Os --vn pattern_spv tools/mali/pattern.comp -o "$work/pattern.h"
for s in flat.vert flat.frag vb.vert vb.frag tex.vert tex.frag ubo.vert ubo.frag; do
    vn="st_${s//./_}_spv"
    glslangValidator -V -Os --vn "$vn" "tools/mali/selftest/$s" -o "$work/${vn}.h"
done
clang --target=aarch64-linux-gnu --sysroot="$root" --gcc-toolchain="$root/usr" \
    -fuse-ld=lld -O2 -Wall -Werror -I"$work" -I"$work/mesa-src/include" tools/mali/probe.c \
    -l:libvulkan.so.1 -o "$assets/panvk-probe-aarch64"
cp "$work/out/opt/panvk/lib/libvulkan_panfrost.so" "$assets/"
sed 's|/opt/panvk/lib/|/opt/studio-droid/scripts/|' \
    "$work/out/opt/panvk/share/vulkan/icd.d/panfrost_icd.aarch64.json" \
    > "$assets/panfrost_icd.aarch64.json"
clang --target=aarch64-linux-gnu --sysroot="$root" --gcc-toolchain="$root/usr" \
    -fuse-ld=lld -shared -fPIC -fvisibility=hidden -O2 -Wall -Wextra -Werror \
    -Wl,-z,relro,-z,now -s tools/mali/wine_panvk.c -ldl -o "$assets/wine-panvk-aarch64.so"
