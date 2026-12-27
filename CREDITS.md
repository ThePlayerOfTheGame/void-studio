# Credits

Void Studio exists because of the projects below. This file is generated from
[`third_party/credits.json`](third_party/credits.json) by `tools/credits.py`.

For each project: what Void Studio uses it for, how it reaches users, its license, what that license
asks of anyone distributing it, and how this project does that. Full license texts are in
[`third_party/licenses/`](third_party/licenses/).

**Void Studio itself** is licensed under the [GNU GPL v3.0](LICENSE): it is a fork of Termux:X11,
which is GPL-3.0, so the app as a whole is too. Its complete source is this repository.

Void Studio is an independent project. It is not affiliated with or endorsed by Roblox Corporation,
Microsoft, the Void Linux project, Termux, Bottles or any project listed here. Roblox and Roblox
Studio are trademarks of Roblox Corporation; all other names are the property of their owners.

## Built into the app

### [Termux:X11](https://github.com/termux/termux-x11)

The X server and display Void Studio is built on: the lorie module (native X server and renderer) and its API stub (lorie-stub). Void Studio is a fork of it.

- **License:** GPL-3.0
- **Reaches users:** compiled into the app
- **License text:** [`gpl-3.0.txt`](third_party/licenses/gpl-3.0.txt)
- **Asks of distributors:** Anything distributed that contains it is licensed under the GPL-3.0 as a whole, with its complete source code available to everyone who gets the app, its notices kept, and changes marked.
- **How Void Studio does that:** Void Studio is GPL-3.0 (LICENSE). This repository is the complete source; the git history shows every change made to Termux:X11's code.

### [X.Org Server and X11 libraries](https://gitlab.freedesktop.org/xorg)

xserver, libX11, libXau, libXdmcp, libXfont, libfontenc, libxkbfile, libxshmfence, xtrans, libxcvt, xkbcomp and xorgproto, compiled into Termux:X11's native library.

- **License:** MIT / X11 and similar permissive licenses
- **Reaches users:** compiled into the app
- **License text:** [`xorg.txt`](third_party/licenses/xorg.txt)
- **Asks of distributors:** Keep their copyright and permission notices with every copy.
- **How Void Studio does that:** Collected from the submodules by tools/collect-notices.sh and shipped inside the app (Credits screen).

### [pixman](https://gitlab.freedesktop.org/pixman/pixman)

Pixel compositing in the X server.

- **License:** MIT
- **Reaches users:** compiled into the app
- **License text:** [`pixman.txt`](third_party/licenses/pixman.txt)
- **Asks of distributors:** Keep the copyright and permission notice.
- **How Void Studio does that:** Shipped inside the app.

### [libepoxy](https://github.com/anholt/libepoxy)

OpenGL function loading for the display renderer.

- **License:** MIT
- **Reaches users:** compiled into the app
- **License text:** [`libepoxy.txt`](third_party/licenses/libepoxy.txt)
- **Asks of distributors:** Keep the copyright and permission notice.
- **How Void Studio does that:** Shipped inside the app.

### [libtirpc](https://git.linux-nfs.org/?p=steved/libtirpc.git)

RPC support the X server is built with.

- **License:** BSD-3-Clause
- **Reaches users:** compiled into the app
- **License text:** [`libtirpc.txt`](third_party/licenses/libtirpc.txt)
- **Asks of distributors:** Reproduce the copyright notice, conditions and disclaimer with binaries; do not use the authors' names to promote the app.
- **How Void Studio does that:** Shipped inside the app.

### [bzip2](https://gitlab.com/bzip2/bzip2)

Compressed font support in the X server.

- **License:** bzip2-1.0.6 (BSD-style)
- **Reaches users:** compiled into the app
- **License text:** [`bzip2.txt`](third_party/licenses/bzip2.txt)
- **Asks of distributors:** Reproduce the copyright notice, conditions and disclaimer with binaries.
- **How Void Studio does that:** Shipped inside the app.

### [xkeyboard-config](https://gitlab.freedesktop.org/xkeyboard-config/xkeyboard-config)

Keyboard layout data for the X server (assets/xkb.zip).

- **License:** MIT / X11 style
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`xkeyboard-config.txt`](third_party/licenses/xkeyboard-config.txt)
- **Asks of distributors:** Keep the copyright and permission notices.
- **How Void Studio does that:** Shipped inside the app.

### [XZ for Java 1.10](https://tukaani.org/xz/java.html)

Unpacks the Void Linux image during setup.

- **License:** 0BSD
- **Reaches users:** compiled into the app
- **License text:** [`xz-java.txt`](third_party/licenses/xz-java.txt)
- **Asks of distributors:** Nothing.
- **How Void Studio does that:** Credited here anyway.

### [Termux terminal-view and terminal-emulator 0.118.3](https://github.com/termux/termux-app)

The terminal the AI assistants run on.

- **License:** Apache-2.0
- **Reaches users:** compiled into the app
- **License text:** [`apache-2.0.txt`](third_party/licenses/apache-2.0.txt)
- **Asks of distributors:** Include the Apache License and any NOTICE text with copies; state changes made to their files (none are made).
- **How Void Studio does that:** The Apache License ships inside the app. Used unmodified, from JitPack.

### [Markwon 4.6.2](https://github.com/noties/Markwon)

Formatting in the AI assistants' chat (with commonmark-java, BSD-2-Clause, which reads the Markdown).

- **License:** Apache-2.0
- **Reaches users:** compiled into the app
- **License text:** [`apache-2.0.txt`](third_party/licenses/apache-2.0.txt), [`commonmark-java.txt`](third_party/licenses/commonmark-java.txt)
- **Asks of distributors:** Include the Apache License and any NOTICE text with copies, and commonmark-java's copyright notice.
- **How Void Studio does that:** Both licenses ship inside the app. Used unmodified, from Maven Central.

### [Simple Icons](https://simpleicons.org)

The Claude, OpenAI and OpenCode logos on the AI Assistants screen. The logos are their owners' trademarks, as are GitHub Copilot's and Kimi's, from the Agent Client Protocol registry, and Pi's and Oh My Pi's, taken from those projects. They only say which assistant is meant: none of their owners is behind this app or endorses it.

- **License:** CC0-1.0
- **Reaches users:** compiled into the app
- **Asks of distributors:** Nothing.
- **How Void Studio does that:** Credited here anyway.

### [AndroidX (AppCompat, Preference, Lifecycle) and the Kotlin standard library](https://developer.android.com/jetpack/androidx)

Android support libraries used by Termux:X11 and the app.

- **License:** Apache-2.0
- **Reaches users:** compiled into the app
- **License text:** [`apache-2.0.txt`](third_party/licenses/apache-2.0.txt)
- **Asks of distributors:** Include the Apache License and any NOTICE text with copies; state changes made to their files (none are made).
- **How Void Studio does that:** The Apache License ships inside the app.

## Shipped with the app (prebuilt binaries)

### [PRoot (Termux's fork) 5.1.107.98](https://github.com/termux/proot)

Runs the Void Linux userland without root (assets/bin, as libproot.so and its loaders).

- **License:** GPL-2.0-or-later
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`gpl-2.0.txt`](third_party/licenses/gpl-2.0.txt)
- **Asks of distributors:** Pass on the GPL-2.0 text and make the exact source of the shipped binaries available to everyone who gets them.
- **How Void Studio does that:** The binaries are Termux's own packages, fetched with checksums by tools/fetch-proot.sh. Their source: https://github.com/termux/proot (build recipe: https://github.com/termux/termux-packages/tree/master/packages/proot). The only change is the library name it loads (libtalloc.so.2 -> libtalloc.so), made by that script.

### [talloc 2.5.0](https://talloc.samba.org)

Memory allocator PRoot needs (libtalloc.so).

- **License:** LGPL-3.0-or-later
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`lgpl-3.0.txt`](third_party/licenses/lgpl-3.0.txt), [`gpl-3.0.txt`](third_party/licenses/gpl-3.0.txt)
- **Asks of distributors:** Pass on the LGPL-3.0 and GPL-3.0 texts, make its source available, and let users replace the library (it is a separate shared library).
- **How Void Studio does that:** Termux's package, fetched by tools/fetch-proot.sh. Source: https://www.samba.org/ftp/talloc/talloc-2.5.0.tar.gz (recipe: https://github.com/termux/termux-packages/tree/master/packages/libtalloc). Shipped as its own .so; renamed, not modified.

### [libandroid-shmem 0.7](https://github.com/termux/libandroid-shmem)

System V shared memory for PRoot on Android.

- **License:** BSD-3-Clause
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`libandroid-shmem.txt`](third_party/licenses/libandroid-shmem.txt)
- **Asks of distributors:** Reproduce the copyright notice, conditions and disclaimer with binaries.
- **How Void Studio does that:** Shipped inside the app.

### [box64 0.4.4](https://github.com/ptitSeb/box64)

Runs x86_64 Wine on ARM phones without ARMv8.1 atomics (assets/rootfs-extra-void-aarch64.tgz).

- **License:** MIT
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`box64.txt`](third_party/licenses/box64.txt)
- **Asks of distributors:** Keep the copyright and permission notice.
- **How Void Studio does that:** Built unmodified from the v0.4.4 tag (docs/BUILDING.md, tools/build-void-extras.sh); notice shipped inside the app.

### [FEX (FEX-2610)](https://github.com/FEX-Emu/FEX)

ARM64EC and WOW64 x86 translation for Wine on ARMv8.1+ phones (libarm64ecfex, libwow64fex).

- **License:** MIT, with bundled BSD/MIT/Boost/public-domain libraries
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`fex.txt`](third_party/licenses/fex.txt)
- **Asks of distributors:** Keep FEX's notice and those of the libraries built into it (vixl, SoftFloat, xxHash, Zydis, fmt, range-v3, cephes, tiny-json, unordered_dense, rpmalloc).
- **How Void Studio does that:** Built with FEX's own Wine recipe (docs/BUILDING.md); all of those notices are in one file shipped inside the app.

### [Mesa 26.3.2 (PanVK Vulkan driver)](https://mesa3d.org)

Experimental hardware rendering on Mali-G52, Mali-G57, Mali-G68 and Mali-G76.

- **License:** MIT
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`mesa.txt`](third_party/licenses/mesa.txt)
- **Asks of distributors:** Keep the copyright and permission notice.
- **How Void Studio does that:** Built from Mesa with Void Studio's Mali changes in tools/mali. The app includes the Mesa notice.

### [Mesa 26.2.5 (Turnip Vulkan driver)](https://mesa3d.org)

Vulkan on Adreno GPUs through kgsl (opt/turnip in the extras archive).

- **License:** MIT
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`mesa.txt`](third_party/licenses/mesa.txt)
- **Asks of distributors:** Keep the copyright and permission notice.
- **How Void Studio does that:** Built from the 26.2.5 release with one patch, tools/turnip/cached-export.patch (in this repository); notice shipped inside the app.

### [mingw-w64 and LLVM/GCC runtimes](https://www.mingw-w64.org)

Compilers for Void Studio's small Windows helpers (studiomenu.dll, studiomultitouch.dll, studiowin.exe, ...); parts of their runtimes are linked into them.

- **License:** mingw-w64 runtime license (public domain / ZPL / BSD-style); GCC runtime exception; Apache-2.0 WITH LLVM-exception
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`mingw-w64-runtime.txt`](third_party/licenses/mingw-w64-runtime.txt)
- **Asks of distributors:** Keep the mingw-w64 runtime's notices. The GCC and LLVM runtime exceptions put no conditions on compiled programs.
- **How Void Studio does that:** The helpers' source is in tools/; the runtime notice ships inside the app.

### WebStudio

The browser-based touch editor bundled as assets/webstudio.tgz, by the author of Void Studio (built from its android branch by tools/pack-webstudio.sh). It vendors CodeMirror 5 and two typefaces, credited below.

- **License:** GPL-3.0 (as part of Void Studio)
- **Reaches users:** shipped in the app as a prebuilt file
- **Asks of distributors:** The same as Void Studio.
- **How Void Studio does that:** Its source is in the archive itself.

### [CodeMirror 5](https://codemirror.net/5/)

The script editor in the bundled WebStudio.

- **License:** MIT
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`codemirror.txt`](third_party/licenses/codemirror.txt)
- **Asks of distributors:** Keep the copyright and permission notice.
- **How Void Studio does that:** Shipped inside the app.

### [Bricolage Grotesque](https://github.com/ateliertriay/bricolage)

A typeface in the bundled WebStudio.

- **License:** OFL-1.1
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`bricolage-grotesque.txt`](third_party/licenses/bricolage-grotesque.txt)
- **Asks of distributors:** Ship the font with its copyright notice and the OFL text; do not sell the font by itself.
- **How Void Studio does that:** Shipped inside the app.

### [Commit Mono](https://github.com/eigilnikolajsen/commit-mono)

The code typeface in the bundled WebStudio.

- **License:** MIT
- **Reaches users:** shipped in the app as a prebuilt file
- **License text:** [`commit-mono.txt`](third_party/licenses/commit-mono.txt)
- **Asks of distributors:** Keep the copyright and permission notice.
- **How Void Studio does that:** Shipped inside the app.

## Downloaded or installed on the phone by setup

### [Void Linux and XBPS](https://voidlinux.org)

The Linux userland Wine runs in (glibc ROOTFS 20250202 and packages from Void's mirrors, including Python, PulseAudio and Mesa's lavapipe).

- **License:** Various open-source licenses (XBPS and void-packages: BSD-2-Clause)
- **Reaches users:** downloaded on the phone by setup (not shipped by Void Studio)
- **Asks of distributors:** Nothing of Void Studio: Void's servers distribute it, with its licenses inside the image (/usr/share/licenses).
- **How Void Studio does that:** Downloaded from Void's own servers with pinned checksums.

### [Soda (Bottles' Wine build) 11.0-10](https://github.com/bottlesdevs/wine)

Wine, which runs Roblox Studio.

- **License:** LGPL-2.1-or-later (Wine), plus its bundled components' licenses
- **Reaches users:** downloaded on the phone by setup (not shipped by Void Studio)
- **Asks of distributors:** Nothing of Void Studio: Bottles distributes it with its source.
- **How Void Studio does that:** Downloaded from Bottles' GitHub releases with a pinned checksum. The Wine project: https://www.winehq.org

### [DXVK 2.3.1](https://github.com/doitsujin/dxvk)

Direct3D on Vulkan for Roblox Studio.

- **License:** Zlib
- **Reaches users:** downloaded on the phone by setup (not shipped by Void Studio)
- **License text:** [`dxvk.txt`](third_party/licenses/dxvk.txt)
- **Asks of distributors:** Nothing of Void Studio (downloaded from DXVK's releases).
- **How Void Studio does that:** Downloaded with a pinned checksum; credited here.

### [Microsoft Edge WebView2 Runtime (Fixed Version)](https://developer.microsoft.com/microsoft-edge/webview2/)

Roblox Studio's embedded browser.

- **License:** Microsoft Software License Terms
- **Reaches users:** downloaded on the phone by setup (not shipped by Void Studio)
- **Asks of distributors:** Its terms are Microsoft's; Void Studio does not redistribute it.
- **How Void Studio does that:** Downloaded from Microsoft on the phone, with a pinned checksum.

### [Roblox Studio](https://create.roblox.com)

The editor Void Studio runs. Studio's own icons and colours shown by the app are read from the installed copy on the phone.

- **License:** Proprietary, (c) Roblox Corporation; Roblox Terms of Use
- **Reaches users:** downloaded on the phone by setup (not shipped by Void Studio)
- **Asks of distributors:** Use is governed by Roblox's Terms of Use; it may not be redistributed.
- **How Void Studio does that:** Never bundled: Studio is downloaded from Roblox's servers on each phone (bring your own install), and the user signs in with their own account.

## Ideas and tools

### [Termux and termux-packages](https://termux.dev)

The Android builds of PRoot, talloc and libandroid-shmem, and much of the know-how about running Linux userlands on Android.

- **License:** Various (packages under their own licenses)
- **Reaches users:** used to build or design Void Studio

### [Bottles](https://usebottles.com)

Soda, and the desktop setup Void Studio's Wine configuration started from.

- **License:** GPL-3.0
- **Reaches users:** used to build or design Void Studio

### [Vinegar](https://github.com/vinegarhq/vinegar)

The approach of installing Studio's packages directly from Roblox's package manifest (studioinstall.py is an independent implementation).

- **License:** GPL-3.0
- **Reaches users:** used to build or design Void Studio

### [Gradle wrapper](https://gradle.org)

Builds the app.

- **License:** Apache-2.0
- **Reaches users:** used to build or design Void Studio
- **License text:** [`apache-2.0.txt`](third_party/licenses/apache-2.0.txt)
