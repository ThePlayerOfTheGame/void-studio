#!/usr/bin/env bash
# Reproducible clean-room build script for Void Studio's independent Mali-G57
# (Valhall v9 JM) Vulkan ICD targeting ARM64 glibc PRoot on Android 16 (/dev/mali0).
#
# Combines:
#   1. Unmodified upstream Mesa 26.3.2 (verified by SHA-256)
#   2. Original clean-room void_kbase backend & Valhall v9 JM emitters in tools/mali/
#   3. Minimal integration hook patch in tools/mali/patches/
#
# Outputs under OUT_BASE (default /tmp/void-mali-independent):
#   - out/opt/panvk/lib/libvulkan_panfrost.so          (stripped ARM64 glibc ICD)
#   - out/opt/panvk/share/vulkan/icd.d/panfrost_icd.aarch64.json
#   - out/void-mali-panvk-aarch64.tgz                  (tarball for APK integration)
#   - out/void-mali-panvk-aarch64.tgz.sha256
#   - host-install/lib/libvulkan_panfrost.so           (host x86_64 ICD for testing)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
WORK_DIR="${VOID_MALI_WORK_DIR:-/tmp/void-mali-independent}"
SYSROOT="${WORK_DIR}/sysroot"
UPSTREAM_DIR="${WORK_DIR}/upstream"
MESA_VERSION="26.3.2"
MESA_TARBALL="${UPSTREAM_DIR}/mesa-${MESA_VERSION}.tar.xz"
MESA_SHA256="a517285df253e605b5f5cb3ed600c2b2d44540e32ce46aa118d244bec89b103d"
MESA_SRC="${WORK_DIR}/mesa-src"
VENV_BIN="${WORK_DIR}/venv/bin"
HOST_BUILD="${WORK_DIR}/build/host"
HOST_INSTALL="${WORK_DIR}/host-install"
ARM64_BUILD="${WORK_DIR}/build/aarch64"
OUT_DIR="${WORK_DIR}/out"

mkdir -p "${UPSTREAM_DIR}" "${WORK_DIR}/build" "${OUT_DIR}"

# 1) Verify/download unmodified upstream Mesa tarball
if [ ! -f "${MESA_TARBALL}" ]; then
    echo ">>> Downloading upstream Mesa ${MESA_VERSION}..."
    curl -fsSL "https://archive.mesa3d.org/mesa-${MESA_VERSION}.tar.xz" -o "${MESA_TARBALL}"
fi
echo "${MESA_SHA256}  ${MESA_TARBALL}" | sha256sum -c -

# 2) Ensure isolated Python build venv (meson, mako, pyyaml, packaging)
if [ ! -x "${VENV_BIN}/meson" ]; then
    echo ">>> Creating isolated build venv..."
    python3 -m venv "${WORK_DIR}/venv"
    "${VENV_BIN}/pip" install -q meson mako pyyaml packaging
fi

# 3) Ensure Void Linux aarch64 glibc sysroot
if [ ! -f "${SYSROOT}/usr/lib/libvulkan.so.1" ]; then
    "${SCRIPT_DIR}/fetch-void-sysroot.sh" "${SYSROOT}"
fi

# 4) Stage clean Mesa source + original tools/mali code + hook patch
if [ "${VOID_MALI_RESTAGE:-0}" = "1" ] || [ ! -f "${MESA_SRC}/src/panfrost/lib/kmod/void_kbase/void_kbase_kmod.c" ]; then
    echo ">>> Staging unmodified Mesa ${MESA_VERSION} + tools/mali/ sources..."
    rm -rf "${MESA_SRC}"
    mkdir -p "${MESA_SRC}"
    tar -xf "${MESA_TARBALL}" -C "${MESA_SRC}" --strip-components=1
    mkdir -p "${MESA_SRC}/src/panfrost/lib/kmod/void_kbase"
    cp "${SCRIPT_DIR}/include/mali_kbase_uapi.h" "${MESA_SRC}/src/panfrost/lib/kmod/void_kbase/"
    cp "${SCRIPT_DIR}/src/void_kbase_"*.[ch] "${MESA_SRC}/src/panfrost/lib/kmod/void_kbase/"
    cp "${SCRIPT_DIR}/src/panvk_v9_jm_"*.c "${MESA_SRC}/src/panfrost/vulkan/jm/"
    patch -d "${MESA_SRC}" -p1 < "${SCRIPT_DIR}/patches/0001-panvk-void-kbase-and-v9-jm.patch"
else
    # Keep original sources synchronized into staged tree
    cp "${SCRIPT_DIR}/include/mali_kbase_uapi.h" "${MESA_SRC}/src/panfrost/lib/kmod/void_kbase/"
    cp "${SCRIPT_DIR}/src/void_kbase_"*.[ch] "${MESA_SRC}/src/panfrost/lib/kmod/void_kbase/"
    cp "${SCRIPT_DIR}/src/panvk_v9_jm_"*.c "${MESA_SRC}/src/panfrost/vulkan/jm/"
fi

export PATH="${VENV_BIN}:${HOST_INSTALL}/bin:${PATH}"

# 5) Build host precomp tools (mesa_clc, panfrost_compile, vtn_bindgen2) + host ICD
if [ ! -x "${HOST_INSTALL}/bin/panfrost_compile" ] || [ "${VOID_MALI_REBUILD_HOST:-0}" = "1" ]; then
    echo ">>> Building host precomp tools & host x86_64 PanVK ICD..."
    if [ ! -f "${HOST_BUILD}/build.ninja" ]; then
        meson setup "${HOST_BUILD}" "${MESA_SRC}" \
            -Dbuildtype=release \
            -Dplatforms=x11 \
            -Dgallium-drivers= \
            -Dvulkan-drivers=panfrost \
            -Dglx=disabled \
            -Degl=disabled \
            -Dgles1=disabled \
            -Dgles2=disabled \
            -Dopengl=false \
            -Dllvm=enabled \
            -Dmesa-clc=enabled \
            -Dinstall-mesa-clc=true \
            -Dinstall-precomp-compiler=true \
            -Dlibunwind=disabled \
            -Dvalgrind=disabled \
            -Dzstd=enabled \
            -Dxmlconfig=disabled \
            -Dshader-cache=enabled \
            -Dvideo-codecs= \
            -Dtools= \
            -Dbuild-tests=false \
            -Dprefix="${HOST_INSTALL}"
    fi
    ninja -C "${HOST_BUILD}" install
fi

# 6) Generate aarch64 pkg-config wrapper & Meson cross file
PKG_WRAPPER="${WORK_DIR}/build/aarch64-pkg-config"
cat > "${PKG_WRAPPER}" <<EOF
#!/usr/bin/env bash
export PKG_CONFIG_SYSROOT_DIR="${SYSROOT}"
export PKG_CONFIG_LIBDIR="${SYSROOT}/usr/lib/pkgconfig:${SYSROOT}/usr/share/pkgconfig"
export PKG_CONFIG_PATH=""
exec pkg-config "\$@"
EOF
chmod +x "${PKG_WRAPPER}"

CROSS_FILE="${WORK_DIR}/build/aarch64-void-glibc.ini"
cat > "${CROSS_FILE}" <<EOF
[binaries]
c = ['clang', '--target=aarch64-linux-gnu', '--sysroot=${SYSROOT}', '--gcc-toolchain=${SYSROOT}/usr']
cpp = ['clang++', '--target=aarch64-linux-gnu', '--sysroot=${SYSROOT}', '--gcc-toolchain=${SYSROOT}/usr']
ar = 'llvm-ar'
strip = 'llvm-strip'
nm = 'llvm-nm'
pkg-config = '${PKG_WRAPPER}'
mesa_clc = '${HOST_INSTALL}/bin/mesa_clc'
vtn_bindgen2 = '${HOST_INSTALL}/bin/vtn_bindgen2'
panfrost_compile = '${HOST_INSTALL}/bin/panfrost_compile'

[built-in options]
c_args = ['-O2', '-D_GNU_SOURCE', '-Qunused-arguments']
cpp_args = ['-O2', '-D_GNU_SOURCE', '-Qunused-arguments']
c_link_args = ['-fuse-ld=lld', '-Wl,--build-id=sha1']
cpp_link_args = ['-fuse-ld=lld', '-Wl,--build-id=sha1']

[host_machine]
system = 'linux'
cpu_family = 'aarch64'
cpu = 'armv8-a'
endian = 'little'
EOF

# 7) Cross-compile ARM64 glibc libvulkan_panfrost.so (zero LLVM runtime dep)
echo ">>> Cross-compiling ARM64 glibc PanVK ICD (void_kbase + Valhall v9 JM)..."
if [ ! -f "${ARM64_BUILD}/build.ninja" ] || [ "${VOID_MALI_RECONFIGURE:-0}" = "1" ]; then
    rm -rf "${ARM64_BUILD}"
    meson setup "${ARM64_BUILD}" "${MESA_SRC}" \
        --cross-file "${CROSS_FILE}" \
        -Dbuildtype=release \
        -Dplatforms=x11 \
        -Dgallium-drivers= \
        -Dvulkan-drivers=panfrost \
        -Dglx=disabled \
        -Degl=disabled \
        -Dgles1=disabled \
        -Dgles2=disabled \
        -Dopengl=false \
        -Dllvm=disabled \
        -Dmesa-clc=system \
        -Dprecomp-compiler=system \
        -Dlibunwind=disabled \
        -Dvalgrind=disabled \
        -Ddisplay-info=disabled \
        -Dzstd=enabled \
        -Dxmlconfig=disabled \
        -Dshader-cache=enabled \
        -Dvideo-codecs= \
        -Dtools= \
        -Dbuild-tests=false \
        -Dprefix=/opt/panvk \
        -Dlibdir=lib
fi

ninja -C "${ARM64_BUILD}"
rm -rf "${OUT_DIR}/opt"
DESTDIR="${OUT_DIR}" ninja -C "${ARM64_BUILD}" install

# Strip debug symbols from deliverable .so while keeping BuildID & dynsym
llvm-strip --strip-unneeded "${OUT_DIR}/opt/panvk/lib/libvulkan_panfrost.so"

# Normalize ICD manifest path to Void Studio's /opt/panvk layout
ICD_JSON="${OUT_DIR}/opt/panvk/share/vulkan/icd.d/panfrost_icd.aarch64.json"
mkdir -p "$(dirname "${ICD_JSON}")"
cat > "${ICD_JSON}" <<'EOF'
{
    "ICD": {
        "api_version": "1.3.305",
        "library_path": "/opt/panvk/lib/libvulkan_panfrost.so"
    },
    "file_format_version": "1.0.0"
}
EOF

# Remove any extra Mesa-generated ICD filename variants so only the clean one ships
find "${OUT_DIR}/opt/panvk/share/vulkan/icd.d" -type f ! -name "panfrost_icd.aarch64.json" -delete

# Package APK-ready tarball
TARBALL="${OUT_DIR}/void-mali-panvk-aarch64.tgz"
tar -C "${OUT_DIR}" -czf "${TARBALL}" opt/panvk
(cd "${OUT_DIR}" && sha256sum "$(basename "${TARBALL}")" opt/panvk/lib/libvulkan_panfrost.so > "${TARBALL}.sha256")

echo ">>> ARM64 glibc PanVK ICD built successfully:"
ls -lh "${OUT_DIR}/opt/panvk/lib/libvulkan_panfrost.so" "${ICD_JSON}" "${TARBALL}"
file "${OUT_DIR}/opt/panvk/lib/libvulkan_panfrost.so"
