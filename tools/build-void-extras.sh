#!/bin/bash
# Cross-build the two distro-sensitive ARM components against a Void glibc sysroot.
# Existing FEX PE/Unix libraries are retained; their ABI requirements fit Void glibc.
set -euo pipefail
repo=$(cd "$(dirname "$0")/.." && pwd)
: "${VOID_SYSROOT:?set VOID_SYSROOT to an aarch64 Void root with development packages}"
: "${CROSS_COMPILE:?set CROSS_COMPILE to the aarch64 GNU toolchain executable prefix}"
: "${BOX64_SOURCE:?set BOX64_SOURCE to box64 v0.4.4 sources}"
: "${MESA_SOURCE:?set MESA_SOURCE to unpacked Mesa 26.2.5 sources}"
: "${VOID_BUILD_DIR:?set VOID_BUILD_DIR to a dedicated build directory}"
sysroot=$(realpath "$VOID_SYSROOT")
work=$(realpath -m "$VOID_BUILD_DIR")
mkdir -p "$work"
# Keep the compiler's C++ headers before the C headers (cstdlib uses include_next),
# but omit its old glibc-specific include-fixed directory entirely.
cpp_command=$(python3 - "$sysroot" "${CROSS_COMPILE}gcc" "${CROSS_COMPILE}g++" <<'PY'
import shlex, subprocess, sys
root, cc, cxx = sys.argv[1:]
search = subprocess.run([cxx, '-E', '-x', 'c++', '-v', '-'], input='', text=True, capture_output=True, check=True)
directories = [line.strip() for line in search.stderr.splitlines()
               if line.strip().startswith('/') and '/include/c++/' in line]
if not directories:
    raise SystemExit('cannot locate the cross compiler C++ headers')
directories += [subprocess.check_output([cc, '-print-file-name=include'], text=True).strip(), root + '/usr/include']
args = [cxx, '--sysroot=' + root, '-nostdinc', '-nostdinc++']
for directory in directories:
    args += ['-isystem', directory]
print('exec ' + shlex.join(args) + ' "$@"')
PY
)
# Meson strips paths it considers default compiler include directories. Put the
# explicit search order in a wrapper so -nostdinc cannot lose those directories.
cat > "$work/cxx-void" <<EOF
#!/bin/sh
$cpp_command
EOF
chmod +x "$work/cxx-void"

cmake -S "$BOX64_SOURCE" -B "$work/box64" -G Ninja \
    -DCMAKE_SYSTEM_NAME=Linux -DCMAKE_SYSTEM_PROCESSOR=aarch64 \
    -DCMAKE_C_COMPILER="${CROSS_COMPILE}gcc" -DCMAKE_SYSROOT="$sysroot" \
    -DCMAKE_C_FLAGS="-isystem $sysroot/usr/include" \
    -DCMAKE_BUILD_TYPE=Release -DSD845=1
cmake --build "$work/box64" --parallel "${BUILD_JOBS:-4}"

# pkg-config must never pick up the build host's X11/DRM/SPIR-V libraries.
cat > "$work/pkg-config-void" <<EOF
#!/bin/sh
export PKG_CONFIG_SYSROOT_DIR='$sysroot'
export PKG_CONFIG_LIBDIR='$sysroot/usr/lib/pkgconfig:$sysroot/usr/share/pkgconfig'
exec pkg-config "\$@"
EOF
chmod +x "$work/pkg-config-void"
cat > "$work/void-aarch64.ini" <<EOF
[binaries]
c = '${CROSS_COMPILE}gcc'
cpp = '$work/cxx-void'
ar = '${CROSS_COMPILE}ar'
strip = '${CROSS_COMPILE}strip'
pkg-config = '$work/pkg-config-void'
[host_machine]
system = 'linux'
cpu_family = 'aarch64'
cpu = 'armv8-a'
endian = 'little'
[properties]
needs_exe_wrapper = true
sys_root = '$sysroot'
[built-in options]
# Prefer Void's headers to a prebuilt toolchain's older include-fixed/pthread.h.
# glibc 2.41 changed the time64 feature macros; mixing these headers mislinks pthreads.
c_args = ['--sysroot=$sysroot', '-isystem', '$sysroot/usr/include']
cpp_args = []
c_link_args = ['--sysroot=$sysroot']
cpp_link_args = ['--sysroot=$sysroot']
EOF

# Patch a private source copy, not the caller's Mesa tree.
if [ ! -d "$work/mesa-source" ]; then
    mkdir "$work/mesa-source"
    cp -a "$MESA_SOURCE/." "$work/mesa-source/"
    patch -d "$work/mesa-source" -p1 < "$repo/tools/turnip/cached-export.patch"
fi
turnip="$work/turnip-void"
reconfigure=()
[ ! -f "$turnip/meson-private/coredata.dat" ] || reconfigure=(--reconfigure)
meson setup "${reconfigure[@]}" "$turnip" "$work/mesa-source" --cross-file "$work/void-aarch64.ini" \
    --prefix=/opt/turnip --libdir=lib --buildtype=release \
    -Dvulkan-drivers=freedreno -Dfreedreno-kmds=kgsl,msm -Dgallium-drivers= \
    -Dplatforms=x11 -Dglx=disabled -Degl=disabled -Dgles1=disabled -Dgles2=disabled \
    -Dopengl=false -Dllvm=disabled -Dcpp_args=[]
ninja -C "$turnip" -j "${BUILD_JOBS:-4}" src/freedreno/vulkan/libvulkan_freedreno.so

stage=$(mktemp -d "$work/pack.XXXXXX")
tar -xzf "$repo/studio/src/main/assets/rootfs-extra-aarch64.tgz" -C "$stage"
install -m 755 "$work/box64/box64" "$stage/usr/bin/box64"
install -m 755 "$turnip/src/freedreno/vulkan/libvulkan_freedreno.so" "$stage/opt/turnip/lib/libvulkan_freedreno.so"
"${CROSS_COMPILE}strip" --strip-unneeded "$stage/usr/bin/box64" "$stage/opt/turnip/lib/libvulkan_freedreno.so"
output="$repo/studio/src/main/assets/rootfs-extra-void-aarch64.tgz"
tar -czf "$output.part" -C "$stage" usr opt
mv "$output.part" "$output"
sha256sum "$output"
