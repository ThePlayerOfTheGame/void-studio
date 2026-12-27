#!/usr/bin/env bash
# Fetch official Void Linux aarch64 glibc development packages into a local sysroot
# for cross-compiling the independent Mali PanVK Vulkan ICD with host clang + lld.
set -euo pipefail

SYSROOT="${1:-/tmp/void-mali-independent/sysroot}"
REPO_URL="${VOID_REPO_URL:-https://repo-default.voidlinux.org/current/aarch64}"
CACHE_DIR="${SYSROOT}/.xbps-cache"

mkdir -p "${SYSROOT}" "${CACHE_DIR}"

if [ ! -f "${CACHE_DIR}/aarch64-repodata" ]; then
    echo ">>> Fetching Void aarch64 repodata..."
    curl -fsSL "${REPO_URL}/aarch64-repodata" -o "${CACHE_DIR}/aarch64-repodata"
fi

# Minimal set of official Void Linux aarch64 glibc + X11/XCB + DRM + C++ dev packages
PACKAGES=(
    glibc
    glibc-devel
    vulkan-loader
    kernel-libc-headers
    libgcc
    libgcc-devel
    libstdc++
    libstdc++-devel
    gcc
    zlib
    zlib-devel
    libzstd
    libzstd-devel
    expat
    expat-devel
    elfutils-devel
    libelf
    libdrm
    libdrm-devel
    libpciaccess
    libpciaccess-devel
    libX11
    libX11-devel
    libXext
    libXext-devel
    libXfixes
    libXfixes-devel
    libXrandr
    libXrandr-devel
    libXrender
    libXrender-devel
    libXxf86vm
    libXxf86vm-devel
    libxcb
    libxcb-devel
    xcb-proto
    libxshmfence
    libxshmfence-devel
    xorgproto
    libXau
    libXau-devel
    libXdmcp
    libXdmcp-devel
    libXpresent
    libXpresent-devel
    wayland
    wayland-devel
)

python3 - "${CACHE_DIR}" "${SYSROOT}" "${REPO_URL}" "${PACKAGES[@]}" <<'PY'
import os
import plistlib
import subprocess
import sys
import tarfile
import urllib.request

cache_dir = sys.argv[1]
sysroot = sys.argv[2]
repo_url = sys.argv[3]
wanted = sys.argv[4:]

repodata = os.path.join(cache_dir, "aarch64-repodata")
index_plist = os.path.join(cache_dir, "index.plist")
if not os.path.exists(index_plist):
    subprocess.check_call(["tar", "--zstd", "-xf", repodata, "-C", cache_dir, "index.plist"])

with open(index_plist, "rb") as f:
    idx = plistlib.load(f)

for pkg in wanted:
    if pkg not in idx:
        print(f"WARNING: package {pkg} not found in index", file=sys.stderr)
        continue
    pkgver = idx[pkg]["pkgver"]
    fname = f"{pkgver}.aarch64.xbps"
    dst = os.path.join(cache_dir, fname)
    if not os.path.exists(dst):
        url = f"{repo_url}/{fname}"
        print(f"  GET {fname}")
        urllib.request.urlretrieve(url, dst)
    marker = os.path.join(cache_dir, f".extracted-{fname}")
    if not os.path.exists(marker):
        # Extract only usr/ and lib* entries, skip XBPS metadata files
        subprocess.check_call([
            "tar", "--zstd", "--no-same-owner", "--no-same-permissions",
            "-xf", dst, "-C", sysroot,
            "--exclude=./props.plist", "--exclude=./files.plist",
            "--exclude=./INSTALL", "--exclude=./REMOVE",
            "--exclude=./rindex.plist"
        ])
        open(marker, "w").close()

print("Extracted Void aarch64 packages successfully.")
PY

# Rewrite absolute symlinks inside sysroot so clang --sysroot resolves them cleanly,
# and fix linker scripts (libc.so, libm.so) that contain absolute /usr/lib paths.
python3 - "${SYSROOT}" <<'PY'
import os
import re
import sys

sysroot = os.path.abspath(sys.argv[1])

for root, dirs, files in os.walk(sysroot):
    if ".xbps-cache" in root:
        continue
    for name in files + dirs:
        path = os.path.join(root, name)
        if os.path.islink(path):
            target = os.readlink(path)
            if os.path.isabs(target):
                real_target = os.path.join(sysroot, target.lstrip("/"))
                rel = os.path.relpath(real_target, os.path.dirname(path))
                os.unlink(path)
                os.symlink(rel, path)

# Fix GNU ld linker scripts in usr/lib (e.g., libc.so, libm.so) that hardcode /usr/lib/...
usr_lib = os.path.join(sysroot, "usr", "lib")
if os.path.isdir(usr_lib):
    for fn in os.listdir(usr_lib):
        p = os.path.join(usr_lib, fn)
        if os.path.isfile(p) and not os.path.islink(p) and fn.endswith(".so"):
            if os.path.getsize(p) < 1024:
                data = open(p, "rb").read()
                if b"GROUP" in data or b"INPUT" in data:
                    text = data.decode("utf-8", errors="ignore")
                    fixed = text.replace("/usr/lib/", "")
                    fixed = fixed.replace("/lib/", "")
                    if fixed != text:
                        open(p, "w").write(fixed)
                        print(f"  Rewrote linker script: {p}")

# Ensure sysroot/usr/lib64 -> lib symlink exists for aarch64-linux-gnu clang driver
lib64 = os.path.join(sysroot, "usr", "lib64")
if not os.path.exists(lib64) and not os.path.islink(lib64):
    os.symlink("lib", lib64)

# Ensure sysroot/lib -> usr/lib symlink exists if missing
top_lib = os.path.join(sysroot, "lib")
if not os.path.exists(top_lib) and not os.path.islink(top_lib):
    os.symlink("usr/lib", top_lib)
PY

echo ">>> Void aarch64 sysroot ready at ${SYSROOT}"
