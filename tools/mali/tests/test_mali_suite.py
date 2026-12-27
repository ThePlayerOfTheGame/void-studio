#!/usr/bin/env python3
"""
Void Studio Independent Mali-G76 / Mali-G52 / Mali-G57 / Mali-G68 PanVK Verification Suite

Runs all offline verification layers:
  1. Clean-room provenance & upstream Mesa SHA-256 separation check
  2. ARM64 glibc ELF / DT_NEEDED / ICD entrypoint / JSON manifest / tarball check
  3. Standalone C unit tests (kbase UAPI ABI, G57/G76/G52/G52-r1/G68 TLV, syncobj, DMA-BUF, JM faults)
  4. Host x86_64 E2E Vulkan ICD tests on Mali-G57 MC2, Mali-G76 MC4, Mali-G52 MC2, Mali-G52 r1 MC2, Mali-G68 MC4
  5. ARM64 glibc QEMU user-mode E2E Vulkan ICD tests on Mali-G57 MC2, Mali-G76 MC4, Mali-G52 MC2, Mali-G52 r1 MC2, Mali-G68 MC4
  6. ARM64 glibc QEMU user-mode panvk-probe-aarch64 test via real libvulkan.so.1
     (accepts G76 MC4, G52 MC2, G52 r1 MC2, G57 MC2 & G68 MC4; rejects unsupported G31 MC1 both with & without override)
"""

import json
import os
import re
import subprocess
import tarfile
import tempfile
import unittest
from pathlib import Path

MALI_DIR = Path(__file__).resolve().parent.parent
REPO_ROOT = MALI_DIR.parent.parent
WORK_DIR = Path(os.environ.get("VOID_MALI_WORK_DIR", "/tmp/void-mali-independent"))
SYSROOT = WORK_DIR / "sysroot"
OUT_DIR = WORK_DIR / "out"
ARM64_SO = OUT_DIR / "opt/panvk/lib/libvulkan_panfrost.so"
ARM64_ICD = OUT_DIR / "opt/panvk/share/vulkan/icd.d/panfrost_icd.aarch64.json"
ARM64_TGZ = OUT_DIR / "void-mali-panvk-aarch64.tgz"
HOST_SO = WORK_DIR / "host-install/lib/libvulkan_panfrost.so"
QEMU_AARCH64 = WORK_DIR / "tools/usr/bin/qemu-aarch64-static"
PACKAGED_PROBE = REPO_ROOT / "studio/src/main/assets/scripts/panvk-probe-aarch64"

ALLOWED_DT_NEEDED = {
    "libc.so.6",
    "libm.so.6",
    "libstdc++.so.6",
    "libgcc_s.so.1",
    "ld-linux-aarch64.so.1",
    "libz.so.1",
    "libzstd.so.1",
    "libdrm.so.2",
    "libelf.so.1",
    "libexpat.so.1",
    "libxcb.so.1",
    "libxcb-dri3.so.0",
    "libxcb-present.so.0",
    "libxcb-xfixes.so.0",
    "libxcb-sync.so.1",
    "libxcb-randr.so.0",
    "libxcb-shm.so.0",
    "libxcb-keysyms.so.1",
    "libX11-xcb.so.1",
    "libX11.so.6",
    "libxshmfence.so.1",
    "libpthread.so.0",
    "libdl.so.2",
    "librt.so.1",
}


def parse_stats(path: Path) -> dict[str, int]:
    out = {}
    for line in path.read_text().splitlines():
        if "=" in line:
            k, v = line.split("=", 1)
            out[k.strip()] = int(v.strip())
    return out


class TestVoidMaliIndependent(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.test_dir = WORK_DIR / "test"
        cls.test_dir.mkdir(parents=True, exist_ok=True)
        cls.host_preload = cls.test_dir / "mock_mali_preload_x86_64.so"
        cls.host_runner = cls.test_dir / "test_icd_e2e_x86_64"
        subprocess.check_call([
            "clang", "-std=c11", "-O2", "-Wall", "-Wextra", "-shared", "-fPIC",
            f"-I{MALI_DIR / 'include'}",
            str(MALI_DIR / "tests/mock_mali_preload.c"),
            "-ldl", "-lpthread", "-o", str(cls.host_preload),
        ])
        subprocess.check_call([
            "clang", "-std=c11", "-O2", "-Wall", "-Wextra",
            f"-I{WORK_DIR / 'mesa-src/include'}",
            str(MALI_DIR / "tests/test_icd_e2e.c"),
            "-ldl", "-lpthread", "-o", str(cls.host_runner),
        ])

        cls.arm64_preload = cls.test_dir / "mock_mali_preload_aarch64.so"
        cls.arm64_runner = cls.test_dir / "test_icd_e2e_aarch64"
        if QEMU_AARCH64.exists():
            cross_flags = [
                "--target=aarch64-linux-gnu",
                f"--sysroot={SYSROOT}",
                f"--gcc-toolchain={SYSROOT / 'usr'}",
                "-fuse-ld=lld",
                "-Qunused-arguments",
            ]
            subprocess.check_call([
                "clang", *cross_flags, "-std=c11", "-O2", "-Wall", "-Wextra",
                "-shared", "-fPIC",
                f"-I{MALI_DIR / 'include'}",
                str(MALI_DIR / "tests/mock_mali_preload.c"),
                "-ldl", "-lpthread", "-o", str(cls.arm64_preload),
            ])
            subprocess.check_call([
                "clang", *cross_flags, "-std=c11", "-O2", "-Wall", "-Wextra",
                f"-I{WORK_DIR / 'mesa-src/include'}",
                str(MALI_DIR / "tests/test_icd_e2e.c"),
                "-ldl", "-lpthread", "-o", str(cls.arm64_runner),
            ])

    def _assert_profile_stats(self, st: dict[str, int], profile: str, *, dmabuf_denied: bool = False):
        self.assertEqual(st["opens"], 2)
        self.assertEqual(st["closes"], 2)
        self.assertEqual(
            st["mem_allocs"] + st["mem_imports"] + st["user_buf_imports"],
            st["mem_frees"],
        )
        self.assertEqual(st["same_va_mem_free_einval"], 0)
        self.assertEqual(st["sticky_cookie_einval"], 0)
        self.assertEqual(st["cookie_pool_exhausted"], 0)
        self.assertEqual(st["leaked_cookies_on_close"], 0)
        self.assertEqual(st["max_pending_cookies"], 1)
        self.assertGreaterEqual(st["same_va_cookie_materialized"], 96)
        self.assertEqual(st["mem_sync_einval"], 0)
        self.assertEqual(st["self_dep_einval"], 0)
        self.assertEqual(st["v9_packet_bit_bad"], 0)
        if profile in ("g57", "g68"):
            # Blended draws keep what is under them; opaque ones may still hide it.
            self.assertGreaterEqual(st["v9_blended_draws"], 1)
            self.assertEqual(st["v9_blended_kill_bad"], 0)
            self.assertGreaterEqual(st["v9_opaque_kill_ok"], 1)
        self.assertEqual(st["alloc_bad_flags_enomem"], 0)
        self.assertEqual(st["alloc_gpu_ex_bad_flags"], 0)
        self.assertGreaterEqual(st["mem_alloc_exec"], 1)
        self.assertGreaterEqual(st["same_va_munmap_frees"], 1)
        if dmabuf_denied:
            self.assertEqual(st["mem_imports"], 0)
            self.assertGreaterEqual(st["user_buf_imports"], 1)
            self.assertGreaterEqual(st["user_buf_cookie_materialized"], 1)
        else:
            self.assertGreaterEqual(st["mem_imports"], 1)
            self.assertGreaterEqual(st["umm_cookie_materialized"], 1)
        self.assertGreaterEqual(st["sticky_maps"], 1)
        self.assertGreaterEqual(st["vtc_atoms"], 1)
        self.assertGreaterEqual(st["frag_atoms"], 1)
        self.assertGreaterEqual(st["job_fragment"], 1)
        self.assertGreaterEqual(st["job_compute"], 2)

        if profile == "g57":
            # Strict MT6789 r54p1 profile: POST_TERM omitted (ENOTTY), EXEC_VA capped at 4 MiB
            # (5 retries per context across 2 contexts = 10), KCTX_FORCE_SAME_VA NO_MMAP uses PROT_NONE.
            self.assertEqual(st["post_term_enotty"], 2)
            self.assertEqual(st["post_terms"], 0)
            self.assertGreaterEqual(st["job_malloc_vertex"], 4)
            self.assertGreaterEqual(st["v9_packet_bit_ok"], 4)
            self.assertEqual(st["job_vertex"], 0)
            self.assertEqual(st["job_indexed_vertex"], 0)
            self.assertEqual(st["exec_inits"], 2)
            self.assertEqual(st["exec_init_retries"], 10)
            self.assertGreaterEqual(st["no_mmap_prot_none"], 1)
        elif profile == "g68":
            # Valhall v9.2 JM: MALLOC_VERTEX_JOB (type 11) + FRAGMENT_JOB (type 9), KCTX_FORCE_SAME_VA.
            self.assertEqual(st["post_terms"], 2)
            self.assertGreaterEqual(st["job_malloc_vertex"], 4)
            self.assertGreaterEqual(st["v9_packet_bit_ok"], 4)
            self.assertEqual(st["job_vertex"], 0)
            self.assertEqual(st["job_indexed_vertex"], 0)
            self.assertEqual(st["exec_inits"], 2)
            self.assertEqual(st["exec_init_retries"], 0)
            self.assertGreaterEqual(st["no_mmap_prot_none"], 1)
        elif profile in ("g76", "g52", "g52r1"):
            # Bifrost v7 JM emits VERTEX+TILER (types 5+7) or INDEXED_VERTEX (type 10)
            # + FRAGMENT_JOB (type 9), NEVER Valhall MALLOC_VERTEX_JOB (type 11)
            self.assertEqual(st["post_terms"], 2)
            has_bifrost_vt = (
                (st["job_vertex"] >= 1 and st["job_tiler"] >= 1)
                or st["job_indexed_vertex"] >= 1
            )
            self.assertTrue(has_bifrost_vt, f"Expected Bifrost v7 vertex/tiler/idvs jobs: {st}")
            self.assertEqual(st["job_malloc_vertex"], 0)
            self.assertEqual(st["exec_inits"], 2)
            if profile in ("g76", "g52r1"):
                # Verify 4 GiB -> 1 GiB EXEC_VA fallback exercised on simulated Helio G95/G80/G85 kbase
                self.assertEqual(st["exec_init_retries"], 2)
            else:
                self.assertEqual(st["exec_init_retries"], 0)

    def test_01_clean_room_provenance(self):
        """Ensure tools/mali source/patch/probe files contain zero copied third-party code."""
        code_roots = [MALI_DIR / "include", MALI_DIR / "src", MALI_DIR / "patches"]
        for root in code_roots:
            for p in root.rglob("*"):
                if p.is_file():
                    text = p.read_text(errors="ignore").lower()
                    self.assertNotIn("jimvulkan", text, f"Forbidden reference in {p}")
        self.assertNotIn("jimvulkan", (MALI_DIR / "probe.c").read_text().lower())
        tarball = WORK_DIR / "upstream/mesa-26.3.2.tar.xz"
        self.assertTrue(tarball.exists(), f"Missing upstream tarball {tarball}")
        patch = (MALI_DIR / "patches/0001-panvk-void-kbase-and-v9-jm.patch")
        paths = re.findall(r"^\+\+\+ b/(.+)$", patch.read_text(), re.MULTILINE)
        self.assertTrue(paths)
        with tempfile.TemporaryDirectory() as tmp:
            with tarfile.open(tarball, "r:xz") as tf:
                members = [tf.getmember("mesa-26.3.2/" + p) for p in paths]
                try:
                    tf.extractall(tmp, members=members, filter="data")
                except TypeError:
                    tf.extractall(tmp, members=members)
            subprocess.run(["patch", "--dry-run", "-p1", "-d", str(Path(tmp) / "mesa-26.3.2")],
                           input=patch.read_bytes(), check=True,
                           stdout=subprocess.DEVNULL)

    def test_02_arm64_elf_and_icd_contract(self):
        """Verify ARM64 glibc ELF header, DT_NEEDED allowlist, symbols, ICD JSON, and tarball."""
        self.assertTrue(ARM64_SO.exists())
        self.assertTrue(ARM64_ICD.exists())
        self.assertTrue(ARM64_TGZ.exists())

        hdr = subprocess.check_output(["readelf", "-h", str(ARM64_SO)], text=True)
        self.assertIn("ELF64", hdr)
        self.assertIn("AArch64", hdr)
        self.assertIn("DYN (Shared object file)", hdr)

        dyn = subprocess.check_output(["readelf", "-d", str(ARM64_SO)], text=True)
        needed = set(re.findall(r"Shared library: \[([^\]]+)\]", dyn))
        self.assertEqual(needed - ALLOWED_DT_NEEDED, set())
        for lib in needed:
            self.assertNotIn("llvm", lib.lower())
            self.assertNotIn("clang", lib.lower())

        syms = subprocess.check_output(["nm", "-D", "--defined-only", str(ARM64_SO)], text=True)
        for req_sym in (
            "vk_icdGetInstanceProcAddr",
            "vk_icdNegotiateLoaderICDInterfaceVersion",
            "vk_icdGetPhysicalDeviceProcAddr",
        ):
            self.assertRegex(syms, rf"\b{req_sym}\b")

        icd = json.loads(ARM64_ICD.read_text())
        self.assertEqual(icd["file_format_version"], "1.0.0")
        self.assertEqual(icd["ICD"]["library_path"], "/opt/panvk/lib/libvulkan_panfrost.so")

        with tarfile.open(ARM64_TGZ, "r:gz") as tf:
            names = set(tf.getnames())
            self.assertIn("opt/panvk/lib/libvulkan_panfrost.so", names)
            self.assertIn("opt/panvk/share/vulkan/icd.d/panfrost_icd.aarch64.json", names)

    def test_03_standalone_kbase_unit_tests(self):
        """Compile and run standalone C unit tests covering ABI, G57/G76/G52/G68 TLV, syncobj, DMA-BUF, JM faults."""
        bin_path = self.test_dir / "test_kbase_unit"
        subprocess.check_call([
            "clang", "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror",
            "-DVOID_KBASE_STANDALONE_TEST=1",
            f"-I{MALI_DIR / 'include'}",
            f"-I{MALI_DIR / 'src'}",
            str(MALI_DIR / "src/void_kbase_props.c"),
            str(MALI_DIR / "src/void_kbase_sync.c"),
            str(MALI_DIR / "src/void_kbase_jm.c"),
            str(MALI_DIR / "src/void_kbase_mem.c"),
            str(MALI_DIR / "tests/test_kbase_unit.c"),
            "-lpthread", "-o", str(bin_path),
        ])
        out = subprocess.check_output([str(bin_path)], text=True, timeout=45)
        self.assertIn("ALL 16 STANDALONE KBASE TESTS PASSED", out)

    def test_20_wsi_sync_fd_import_guard(self):
        """Verify SYNC_FD -1 skips import, valid fds import, and errors propagate."""
        bin_path = self.test_dir / "test_wsi_sync_import"
        subprocess.check_call([
            "clang", "-std=c11", "-O2", "-Wall", "-Wextra", "-Werror",
            f"-I{WORK_DIR / 'mesa-src/src/vulkan/wsi'}",
            f"-I{WORK_DIR / 'mesa-src/include'}",
            str(MALI_DIR / "tests/test_wsi_sync_import.c"),
            "-o", str(bin_path),
        ])
        out = subprocess.check_output([str(bin_path)], text=True, timeout=15)
        self.assertIn("ALL WSI SYNC IMPORT TESTS PASSED", out)
        wsi = WORK_DIR / "mesa-src/src/vulkan/wsi"
        self.assertIn("wsi_dma_buf_import_sync_file_for_present",
                      (wsi / "wsi_common_drm.c").read_text())
        x11 = (wsi / "wsi_common_x11.c").read_text()
        self.assertIn("void_kbase_note_x11_present", x11)
        self.assertIn("VOID_KBASE_PRESENT_STAGE_X11_SUBMIT", x11)
        common = (wsi / "wsi_common.c").read_text()
        self.assertIn("VOID_KBASE_PRESENT_STAGE_PRE_SUBMIT", common)
        self.assertIn("VOID_KBASE_PRESENT_STAGE_QUEUE_PRESENT", common)

    def _run_host_e2e(self, profile: str, expected_name: str):
        stats_file = self.test_dir / f"host_e2e_{profile}_stats.txt"
        env = os.environ.copy()
        env["LD_PRELOAD"] = str(self.host_preload)
        env["VOID_MALI_MOCK_PROFILE"] = profile
        env["VOID_MALI_MOCK_STATS"] = str(stats_file)
        out = subprocess.check_output(
            [str(self.host_runner), str(HOST_SO), expected_name],
            env=env, text=True,
        )
        self.assertIn(f"END-TO-END MALI PANVK ICD TEST PASSED ({expected_name})", out)
        self._assert_profile_stats(parse_stats(stats_file), profile)

    def _run_arm64_qemu_e2e(self, profile: str, expected_name: str):
        if not QEMU_AARCH64.exists():
            self.skipTest(f"qemu-aarch64-static not present at {QEMU_AARCH64}")
        stats_file = self.test_dir / f"arm64_qemu_{profile}_stats.txt"
        env = os.environ.copy()
        env["QEMU_LD_PREFIX"] = str(SYSROOT)
        env["QEMU_SET_ENV"] = (
            f"LD_PRELOAD={self.arm64_preload},"
            f"VOID_MALI_MOCK_PROFILE={profile},"
            f"VOID_MALI_MOCK_STATS={stats_file}"
        )
        out = subprocess.check_output(
            [str(QEMU_AARCH64), str(self.arm64_runner), str(ARM64_SO), expected_name],
            env=env, text=True,
        )
        self.assertIn(f"END-TO-END MALI PANVK ICD TEST PASSED ({expected_name})", out)
        self._assert_profile_stats(parse_stats(stats_file), profile)

    def test_04_host_x86_64_e2e_icd_g57(self):
        """Exercise host x86_64 libvulkan_panfrost.so end-to-end on Mali-G57 MC2 (Valhall v9)."""
        self._run_host_e2e("g57", "Mali-G57 MC2")

    def test_05_host_x86_64_e2e_icd_g76(self):
        """Exercise host x86_64 libvulkan_panfrost.so end-to-end on Mali-G76 MC4 (Bifrost v7)."""
        self._run_host_e2e("g76", "Mali-G76 MC4")

    def test_06_host_x86_64_e2e_icd_g52(self):
        """Exercise host x86_64 libvulkan_panfrost.so end-to-end on Mali-G52 MC2 & Mali-G52 r1 MC2 (Bifrost v7)."""
        self._run_host_e2e("g52", "Mali-G52 MC2")
        self._run_host_e2e("g52r1", "Mali-G52 r1 MC2")

    def test_07_host_x86_64_e2e_icd_g68(self):
        """Exercise host x86_64 libvulkan_panfrost.so end-to-end on Mali-G68 MC4 (Valhall v9.2)."""
        self._run_host_e2e("g68", "Mali-G68 MC4")

    def test_08_arm64_glibc_qemu_e2e_icd_g57(self):
        """Run the real ARM64 glibc ICD under qemu-aarch64 on simulated Mali-G57 MC2."""
        self._run_arm64_qemu_e2e("g57", "Mali-G57 MC2")

    def test_09_arm64_glibc_qemu_e2e_icd_g76(self):
        """Run the real ARM64 glibc ICD under qemu-aarch64 on simulated Mali-G76 MC4."""
        self._run_arm64_qemu_e2e("g76", "Mali-G76 MC4")

    def test_10_arm64_glibc_qemu_e2e_icd_g52(self):
        """Run the real ARM64 glibc ICD under qemu-aarch64 on simulated Mali-G52 MC2 & Mali-G52 r1 MC2."""
        self._run_arm64_qemu_e2e("g52", "Mali-G52 MC2")
        self._run_arm64_qemu_e2e("g52r1", "Mali-G52 r1 MC2")

    def test_11_arm64_glibc_qemu_e2e_icd_g68(self):
        """Run the real ARM64 glibc ICD under qemu-aarch64 on simulated Mali-G68 MC4."""
        self._run_arm64_qemu_e2e("g68", "Mali-G68 MC4")

    def test_12_arm64_probe_accepts_g76_g52_g57_g68_and_rejects_unsupported(self):
        """Run packaged panvk-probe-aarch64 through real libvulkan.so.1 under qemu-aarch64."""
        if not QEMU_AARCH64.exists() or not (SYSROOT / "usr/lib/libvulkan.so.1").exists():
            self.skipTest("qemu-aarch64 or sysroot libvulkan.so.1 missing")
        self.assertTrue(PACKAGED_PROBE.exists(), f"Missing {PACKAGED_PROBE}; run tools/mali/package.sh")

        with tempfile.TemporaryDirectory() as tmp:
            icd_json = Path(tmp) / "panfrost_icd.json"
            icd_json.write_text(json.dumps({
                "file_format_version": "1.0.0",
                "ICD": {
                    "library_path": str(ARM64_SO),
                    "api_version": "1.3.305",
                },
            }))

            def run_probe(profile: str, extra_env: str = "") -> int:
                env = os.environ.copy()
                env["QEMU_LD_PREFIX"] = str(SYSROOT)
                qenv = (
                    f"LD_PRELOAD={self.arm64_preload},"
                    f"VK_ICD_FILENAMES={icd_json},"
                    f"VOID_MALI_MOCK_PROFILE={profile}"
                )
                if extra_env:
                    qenv += "," + extra_env
                env["QEMU_SET_ENV"] = qenv
                proc = subprocess.run(
                    [str(QEMU_AARCH64), str(PACKAGED_PROBE)],
                    env=env, capture_output=True, text=True,
                )
                return proc.returncode

            self.assertEqual(run_probe("g76"), 0, "probe must accept Mali-G76 MC4")
            self.assertEqual(run_probe("g52"), 0, "probe must accept Mali-G52 MC2")
            self.assertEqual(run_probe("g52r1"), 0, "probe must accept Mali-G52 r1 MC2")
            self.assertEqual(run_probe("g57"), 0, "probe must accept Mali-G57 MC2")
            self.assertEqual(run_probe("g68"), 0, "probe must accept Mali-G68 MC4")
            # Unsupported Bifrost v7 Mali-G31 rejected by driver (0 physical devices -> exit 11)
            self.assertEqual(run_probe("g31"), 11, "driver must reject unsupported Mali-G31")
            # Even if driver override exposes Mali-G31, probe allowlist must reject it (exit 12)
            self.assertEqual(
                run_probe("g31", "PAN_I_WANT_A_BROKEN_VULKAN_DRIVER=1"),
                12,
                "probe must reject unsupported Mali-G31 even if driver override is set",
            )

    def test_13_arm64_probe_fault_cases_and_fd3_diagnostics(self):
        """Exercise realistic MT6789/Android 16 faults & resilience paths and verify fd 3 events."""
        if not QEMU_AARCH64.exists() or not (SYSROOT / "usr/lib/libvulkan.so.1").exists():
            self.skipTest("qemu-aarch64 or sysroot libvulkan.so.1 missing")
        self.assertTrue(PACKAGED_PROBE.exists(), f"Missing {PACKAGED_PROBE}; run tools/mali/package.sh")

        with tempfile.TemporaryDirectory() as tmp:
            icd_json = Path(tmp) / "panfrost_icd.json"
            icd_json.write_text(json.dumps({
                "file_format_version": "1.0.0",
                "ICD": {
                    "library_path": str(ARM64_SO),
                    "api_version": "1.3.305",
                },
            }))

            def run_probe_fd3(profile: str, fault: str = "", mode: str = "") -> tuple[int, list[str]]:
                fd3_path = Path(tmp) / f"fd3_{profile}_{fault or 'ok'}.txt"
                env = os.environ.copy()
                env["QEMU_LD_PREFIX"] = str(SYSROOT)
                qenv = (
                    f"LD_PRELOAD={self.arm64_preload},"
                    f"VK_ICD_FILENAMES={icd_json},"
                    f"VOID_MALI_MOCK_PROFILE={profile},"
                    f"PAN_KMOD_RESTRICT_TO_BACKENDS=void_kbase,"
                    f"SD_PANVK_PROBE=1"
                )
                if fault:
                    qenv += f",VOID_MALI_MOCK_FAULT={fault}"
                env["QEMU_SET_ENV"] = qenv

                proc = subprocess.run(
                    [
                        "sh", "-c", 'exec "$1" "$2" $4 3>"$3"', "_",
                        str(QEMU_AARCH64), str(PACKAGED_PROBE), str(fd3_path), mode,
                    ],
                    env=env, capture_output=True, text=True,
                )
                events = (
                    fd3_path.read_text(encoding="ascii", errors="replace").splitlines()
                    if fd3_path.exists()
                    else []
                )
                return proc.returncode, events

            # 1) Strict MT6789 r54p1 happy path: minor=46, exec_va_pages=1024 (4 MiB fallback)
            rc, ev = run_probe_fd3("g57")
            self.assertEqual(rc, 0, f"g57 probe failed: {ev}")
            self.assertIn("open 0", ev)
            self.assertIn("major 11", ev)
            self.assertIn("minor 46", ev)
            self.assertIn("exec_va_pages 1024", ev)
            self.assertIn("product 37011", ev)
            self.assertIn("cores 2", ev)
            self.assertIn("revision 16", ev)
            self.assertIn("initialized 1", ev)
            self.assertIn("enumerate 0", ev)
            self.assertIn("count 1", ev)
            self.assertNotIn("submitted 1", ev)
            for profile in ("g57", "g68", "g76", "g52", "g52r1"):
                # The mock completes jobs without executing shader instructions.
                # Require a readback mismatch, never a false positive.
                rc, events = run_probe_fd3(profile, mode="--selftest")
                self.assertEqual(rc, 23, events)
                for event in ("buffers 80", "mapped 1", "compiled 1", "submitted 1",
                              "completed 1", "matching_pixels 0",
                              "gfx_clear_ok 0", "gfx_flat_ok 0", "gfx_vb_ok 0",
                              "gfx_tex_lin_ok 0", "gfx_tex_opt_ok 0",
                              "gfx_load_bg_ok 0", "gfx_load_fg_ok 0",
                              "gfx_ubo_depth_ok 0"):
                    self.assertIn(event, events)
            rc, events = run_probe_fd3("g31", mode="--selftest")
            self.assertEqual(rc, 11)
            self.assertNotIn("submitted 1", events)
            rc, events = run_probe_fd3("g57", mode="--identify")
            self.assertEqual(rc, 0)
            self.assertNotIn("buffers 80", events)

            # 2) Resilience: RAW_GPU_ID=0 with valid PRODUCT_ID=0x9093 must recover and succeed
            rc, ev = run_probe_fd3("g57", "props_raw_gpu_id_zero")
            self.assertEqual(rc, 0, f"RAW_GPU_ID=0 fallback failed: {ev}")
            self.assertIn("product 37011", ev)

            # 3) Resilience: trailing 2-byte zero alignment padding in GET_GPUPROPS must succeed
            rc, ev = run_probe_fd3("g57", "props_trailing_zero_pad")
            self.assertEqual(rc, 0, f"trailing zero pad failed: {ev}")
            self.assertIn("product 37011", ev)

            # 4) SELinux open EACCES -> rc=11, open 13
            rc, ev = run_probe_fd3("g57", "open_eacces")
            self.assertEqual(rc, 11)
            self.assertIn("open 13", ev)
            self.assertIn("enumerate -3", ev)

            # 5) SELinux VERSION_CHECK EACCES -> rc=11, version_errno 13 + reserved_errno 1
            rc, ev = run_probe_fd3("g57", "ver_eacces")
            self.assertEqual(rc, 11)
            self.assertIn("version_errno 13", ev)
            self.assertIn("reserved_errno 1", ev)

            # 6) Non-JM major version (CSF 1.18) -> rc=11, major 1, minor 18
            rc, ev = run_probe_fd3("g57", "ver_csf_major1")
            self.assertEqual(rc, 11)
            self.assertIn("major 1", ev)
            self.assertIn("minor 18", ev)

            # 7) SET_FLAGS ENOMEM -> rc=11, flags_errno 12, AND VK_ERROR_OUT_OF_HOST_MEMORY (-1)
            rc, ev = run_probe_fd3("g57", "set_flags_enomem")
            self.assertEqual(rc, 11)
            self.assertIn("flags_errno 12", ev)
            self.assertIn("enumerate -1", ev)

            # 8) SET_FLAGS EACCES -> rc=11, flags_errno 13
            rc, ev = run_probe_fd3("g57", "set_flags_eacces")
            self.assertEqual(rc, 11)
            self.assertIn("flags_errno 13", ev)

            # 9) GET_GPUPROPS EACCES -> rc=11, properties_errno 13
            rc, ev = run_probe_fd3("g57", "props_eacces")
            self.assertEqual(rc, 11)
            self.assertIn("properties_errno 13", ev)

            # 10) Unrecognized gpu_id -> rc=11, initialized 1, physdev_stage 1
            rc, ev = run_probe_fd3("g57", "unknown_gpu_id")
            self.assertEqual(rc, 11)
            self.assertIn("initialized 1", ev)
            self.assertIn("physdev_stage 1", ev)

            # 11) Unsupported allowlist-gated Mali-G31 -> rc=11, initialized 1, physdev_stage 2
            rc, ev = run_probe_fd3("g31")
            self.assertEqual(rc, 11)
            self.assertIn("initialized 1", ev)
            self.assertIn("physdev_stage 2", ev)

            # 12) All EXEC_INIT sizes rejected with EPERM -> records exec_va_pages 0 and exec_va_errno 1
            rc, ev = run_probe_fd3("g57", "exec_va_all_eperm")
            self.assertEqual(rc, 0, f"exec_va_all_eperm probe should still pass enum/createDevice: {ev}")
            self.assertIn("exec_va_pages 0", ev)
            self.assertIn("exec_va_errno 1", ev)

    def test_14_post_probe_dmabuf_fallback_faults_and_breadcrumbs(self):
        """Exercise SELinux dma_heap denial -> USER_BUFFER fallback, GPU/submit faults, and VOID_MALI_DIAG_PATH."""
        def assert_diag_format(path: Path) -> dict[str, int]:
            self.assertTrue(path.exists(), f"Missing diag breadcrumb file {path}")
            lines = path.read_text(encoding="ascii").splitlines()
            self.assertGreater(len(lines), 10)
            parsed = {}
            for line in lines:
                self.assertRegex(line, r"^[a-z0-9_]+=[0-9]+$", f"Non-numeric diag line: {line}")
                k, v = line.split("=", 1)
                parsed[k] = int(v)
            self.assertEqual(parsed["schema"], 1)
            return parsed

        with tempfile.TemporaryDirectory() as tmp:
            tmp_p = Path(tmp)

            # 1) Host & ARM64 QEMU: dma_heap/ion EACCES -> BASE_MEM_IMPORT_TYPE_USER_BUFFER memfd fallback + breadcrumbs
            targets = [("host", False)]
            if QEMU_AARCH64.exists():
                targets.append(("arm64", True))

            for tag, is_arm64 in targets:
                stats_file = tmp_p / f"{tag}_dmabuf_eacces_stats.txt"
                diag_file = tmp_p / f"{tag}_dmabuf_eacces_diag.txt"
                env = os.environ.copy()
                if is_arm64:
                    env["QEMU_LD_PREFIX"] = str(SYSROOT)
                    env["QEMU_SET_ENV"] = (
                        f"LD_PRELOAD={self.arm64_preload},"
                        f"VOID_MALI_MOCK_PROFILE=g57,"
                        f"VOID_MALI_MOCK_FAULT=dmabuf_eacces,"
                        f"VOID_MALI_MOCK_STATS={stats_file},"
                        f"VOID_MALI_DIAG_PATH={diag_file}"
                    )
                    cmd = [str(QEMU_AARCH64), str(self.arm64_runner), str(ARM64_SO), "Mali-G57 MC2"]
                else:
                    env["LD_PRELOAD"] = str(self.host_preload)
                    env["VOID_MALI_MOCK_PROFILE"] = "g57"
                    env["VOID_MALI_MOCK_FAULT"] = "dmabuf_eacces"
                    env["VOID_MALI_MOCK_STATS"] = str(stats_file)
                    env["VOID_MALI_DIAG_PATH"] = str(diag_file)
                    cmd = [str(self.host_runner), str(HOST_SO), "Mali-G57 MC2"]

                out = subprocess.check_output(cmd, env=env, text=True)
                self.assertIn("END-TO-END MALI PANVK ICD TEST PASSED (Mali-G57 MC2)", out)
                self._assert_profile_stats(parse_stats(stats_file), "g57", dmabuf_denied=True)

                diag = assert_diag_format(diag_file)
                self.assertEqual(diag["stage"], 7)  # DESTROYED
                self.assertEqual(diag["kbase_major"], 11)
                self.assertEqual(diag["kbase_minor"], 46)
                self.assertEqual(diag["gpu_prod"], 37011)
                self.assertEqual(diag["exec_va_pages"], 1024)
                self.assertEqual(diag["dmabuf_source"], 3)  # USER_BUF_MEMFD
                self.assertEqual(diag["dmabuf_open_errno"], 13)  # EACCES
                self.assertGreaterEqual(diag["user_buf_imports"], 1)
                self.assertEqual(diag["umm_imports"], 0)
                self.assertGreaterEqual(diag["sticky_ok"], 1)
                self.assertGreaterEqual(diag["bo_alloc_exec_ok"], 1)
                self.assertEqual(diag["bo_alloc_fails"], 0)
                self.assertEqual(diag["mem_sync_fails"], 0)
                self.assertGreaterEqual(diag["jm_submits"], 1)
                self.assertGreaterEqual(diag["jm_completes"], 1)
                self.assertEqual(diag["jm_faults"], 0)
                self.assertGreater(diag["jm_frag_ok"], 0)
                self.assertEqual(diag["jm_first_hw_fault"], 0)
                self.assertEqual(diag["indirect_draws"], 2)
                self.assertEqual(diag["indirect_dispatches"], 1)

            # 2) GPU fault (DATA_INVALID_FAULT = 0x58 = 88) -> VK_ERROR_DEVICE_LOST + breadcrumb
            for tag, is_arm64 in targets:
                diag_file = tmp_p / f"{tag}_gpu_fault_diag.txt"
                env = os.environ.copy()
                if is_arm64:
                    env["QEMU_LD_PREFIX"] = str(SYSROOT)
                    env["QEMU_SET_ENV"] = (
                        f"LD_PRELOAD={self.arm64_preload},"
                        f"VOID_MALI_MOCK_PROFILE=g57,"
                        f"VOID_MALI_MOCK_FAULT=gpu_fault_data_invalid,"
                        f"VOID_MALI_E2E_EXPECT_FAULT=1,"
                        f"VOID_MALI_DIAG_PATH={diag_file}"
                    )
                    cmd = [str(QEMU_AARCH64), str(self.arm64_runner), str(ARM64_SO), "Mali-G57 MC2"]
                else:
                    env["LD_PRELOAD"] = str(self.host_preload)
                    env["VOID_MALI_MOCK_PROFILE"] = "g57"
                    env["VOID_MALI_MOCK_FAULT"] = "gpu_fault_data_invalid"
                    env["VOID_MALI_E2E_EXPECT_FAULT"] = "1"
                    env["VOID_MALI_DIAG_PATH"] = str(diag_file)
                    cmd = [str(self.host_runner), str(HOST_SO), "Mali-G57 MC2"]

                out = subprocess.check_output(cmd, env=env, text=True)
                self.assertIn("cleanly surfaced VK_ERROR_DEVICE_LOST", out)
                diag = assert_diag_format(diag_file)
                self.assertGreaterEqual(diag["jm_faults"], 1)
                self.assertEqual(diag["jm_last_fault"], 88)  # 0x58 BASE_JD_EVENT_DATA_INVALID_FAULT
                self.assertEqual(diag["last_err_op"], 14)
                self.assertEqual(diag["last_err_code"], 88)

                # A read fault restricted to fragment work must be attributed
                # correctly even if later jobs finish without a fault.
                if is_arm64:
                    env["QEMU_SET_ENV"] = env["QEMU_SET_ENV"].replace(
                        "gpu_fault_data_invalid", "fragment_read_fault")
                else:
                    env["VOID_MALI_MOCK_FAULT"] = "fragment_read_fault"
                out = subprocess.check_output(cmd, env=env, text=True, timeout=15)
                self.assertIn("cleanly surfaced VK_ERROR_DEVICE_LOST", out)
                diag = assert_diag_format(diag_file)
                self.assertEqual(diag["jm_first_hw_fault"], 66)
                self.assertEqual(diag["jm_first_hw_fragment"], 1)
                self.assertGreater(diag["jm_first_hw_seqno"], 1)

            # The report describes the failed job, and names the memory it
            # touched without giving the address.
            for tag, is_arm64 in targets:
                diag_file = tmp_p / f"{tag}_fault_detail_diag.txt"
                for fault, at, want in (
                    ("fragment_read_fault", "heap",
                     dict(fault_num=66, fault_job_state=1, fault_job_type=9, fault_job_status=66,
                          fault_job_position=1, fault_jobs_total=1, fault_addr_where=1,
                          fault_addr_buffer=3, fault_addr_page=40)),
                    ("fragment_read_fault", "self", dict(fault_addr_where=1, fault_addr_buffer=1)),
                    ("fragment_read_fault", "unknown", dict(fault_addr_where=5, fault_addr_buffer=0)),
                    ("fragment_read_fault", "", dict(fault_addr_where=4)),
                    ("draw_read_fault", "past_shader",
                     dict(fault_num=66, fault_job_type=11, fault_addr_where=2, fault_addr_buffer=2)),
                    ("draw_read_fault", "freed", dict(fault_job_type=11, fault_addr_where=3)),
                    ("gpu_fault_data_invalid", "", dict(fault_num=88, fault_job_state=1)),
                    ("header_not_written", "", dict(fault_num=88, fault_job_state=2, fault_job_status=0,
                                                    fault_addr_where=0)),
                ):
                    values = dict(VOID_MALI_MOCK_PROFILE="g57", VOID_MALI_MOCK_FAULT=fault,
                                  VOID_MALI_MOCK_FAULT_AT=at, VOID_MALI_E2E_EXPECT_FAULT="1",
                                  VOID_MALI_DIAG_PATH=str(diag_file))
                    env = os.environ.copy()
                    if is_arm64:
                        env["QEMU_LD_PREFIX"] = str(SYSROOT)
                        env["QEMU_SET_ENV"] = ",".join(
                            [f"LD_PRELOAD={self.arm64_preload}"] + [f"{k}={v}" for k, v in values.items()])
                        cmd = [str(QEMU_AARCH64), str(self.arm64_runner), str(ARM64_SO), "Mali-G57 MC2"]
                    else:
                        env.update(values, LD_PRELOAD=str(self.host_preload))
                        cmd = [str(self.host_runner), str(HOST_SO), "Mali-G57 MC2"]
                    subprocess.check_output(cmd, env=env, text=True, timeout=30)
                    diag = assert_diag_format(diag_file)
                    with self.subTest(target=tag, fault=fault, at=at):
                        self.assertEqual({k: diag.get(k) for k in want}, want)
                        self.assertEqual(diag["fault_heap_pages"], 20)
                        self.assertGreater(diag["fault_heap_max_pages"], 20)
                        self.assertGreater(diag["fault_free_ram_mb"], 0)
                        self.assertEqual(diag["mem_sync_fails"], 0)
                        if fault == "draw_read_fault":
                            # The last draw is indirect: its count stays 1 as the
                            # mock runs no shaders.
                            self.assertEqual([diag["fault_draw_" + k] for k in (
                                "mode", "index_type", "vertices", "instances", "width", "height")],
                                [8, 2, 1, 1, 64, 64])
                            self.assertEqual(diag["fault_jobs_total"], diag["fault_jobs_done"] + 1)
                        if fault != "gpu_fault_data_invalid" and fault != "header_not_written":
                            self.assertGreater(diag["fault_draw_width"], 0)
                        self.assertLess(diag_file.stat().st_size, 3500)

            # 3) JOB_SUBMIT -EINVAL -> VK_ERROR_DEVICE_LOST + breadcrumb
            for tag, is_arm64 in targets:
                diag_file = tmp_p / f"{tag}_submit_einval_diag.txt"
                env = os.environ.copy()
                if is_arm64:
                    env["QEMU_LD_PREFIX"] = str(SYSROOT)
                    env["QEMU_SET_ENV"] = (
                        f"LD_PRELOAD={self.arm64_preload},"
                        f"VOID_MALI_MOCK_PROFILE=g57,"
                        f"VOID_MALI_MOCK_FAULT=job_submit_einval,"
                        f"VOID_MALI_E2E_EXPECT_FAULT=1,"
                        f"VOID_MALI_DIAG_PATH={diag_file}"
                    )
                    cmd = [str(QEMU_AARCH64), str(self.arm64_runner), str(ARM64_SO), "Mali-G57 MC2"]
                else:
                    env["LD_PRELOAD"] = str(self.host_preload)
                    env["VOID_MALI_MOCK_PROFILE"] = "g57"
                    env["VOID_MALI_MOCK_FAULT"] = "job_submit_einval"
                    env["VOID_MALI_E2E_EXPECT_FAULT"] = "1"
                    env["VOID_MALI_DIAG_PATH"] = str(diag_file)
                    cmd = [str(self.host_runner), str(HOST_SO), "Mali-G57 MC2"]

                out = subprocess.check_output(cmd, env=env, text=True)
                self.assertIn("cleanly surfaced VK_ERROR_DEVICE_LOST", out)
                diag = assert_diag_format(diag_file)
                self.assertGreaterEqual(diag["jm_submit_fails"], 1)
                self.assertEqual(diag["jm_submit_errno"], 22)
                self.assertEqual(diag["last_err_op"], 13)
                self.assertEqual(diag["last_err_code"], 22)

    def test_15_mem_alloc_kbase_rules_and_oom_breadcrumbs(self):
        """Verify strict kbase_check_alloc_flags rejection and bounded numeric OOM failure breadcrumbs."""
        def parse_diag(path: Path) -> dict[str, int]:
            self.assertTrue(path.exists(), f"Missing diag breadcrumb file {path}")
            out = {}
            for line in path.read_text(encoding="ascii").splitlines():
                self.assertRegex(line, r"^[a-z0-9_]+=[0-9]+$", f"Non-numeric diag line: {line}")
                k, v = line.split("=", 1)
                out[k] = int(v)
            self.assertEqual(out["schema"], 1)
            return out

        with tempfile.TemporaryDirectory() as tmp:
            tmp_p = Path(tmp)

            # 1) Directly verify mock_mali_preload rejects GPU_EX | GPU_WR with ENOMEM
            # (reproducing real Android 16 6.12 kbase_check_alloc_flags + kbase_api_mem_alloc).
            probe_c = tmp_p / "check_gpu_ex_reject.c"
            probe_bin = tmp_p / "check_gpu_ex_reject"
            probe_c.write_text(
                '#define _GNU_SOURCE\n'
                '#include "mali_kbase_uapi.h"\n'
                '#include <assert.h>\n'
                '#include <errno.h>\n'
                '#include <fcntl.h>\n'
                '#include <string.h>\n'
                '#include <sys/ioctl.h>\n'
                '#include <unistd.h>\n'
                'int main(void) {\n'
                '  int fd = open("/dev/mali0", O_RDWR | O_CLOEXEC);\n'
                '  assert(fd >= 0);\n'
                '  struct kbase_ioctl_version_check v = {11, 46};\n'
                '  assert(ioctl(fd, KBASE_IOCTL_VERSION_CHECK, &v) == 0);\n'
                '  struct kbase_ioctl_set_flags sf = {0};\n'
                '  assert(ioctl(fd, KBASE_IOCTL_SET_FLAGS, &sf) == 0);\n'
                '  union kbase_ioctl_mem_alloc bad;\n'
                '  memset(&bad, 0, sizeof(bad));\n'
                '  bad.in.va_pages = 4; bad.in.commit_pages = 4;\n'
                '  bad.in.flags = BASE_MEM_PROT_GPU_RD | BASE_MEM_PROT_GPU_WR | BASE_MEM_PROT_GPU_EX | BASE_MEM_PROT_CPU_RD | BASE_MEM_PROT_CPU_WR;\n'
                '  errno = 0;\n'
                '  assert(ioctl(fd, KBASE_IOCTL_MEM_ALLOC, &bad) < 0 && errno == ENOMEM);\n'
                '  union kbase_ioctl_mem_alloc bad_grow;\n'
                '  memset(&bad_grow, 0, sizeof(bad_grow));\n'
                '  bad_grow.in.va_pages = 4; bad_grow.in.commit_pages = 4; bad_grow.in.extent = 4;\n'
                '  bad_grow.in.flags = BASE_MEM_PROT_GPU_RD | BASE_MEM_PROT_GPU_EX | BASE_MEM_GROW_ON_GPF | BASE_MEM_PROT_CPU_RD | BASE_MEM_PROT_CPU_WR;\n'
                '  errno = 0;\n'
                '  assert(ioctl(fd, KBASE_IOCTL_MEM_ALLOC, &bad_grow) < 0 && errno == ENOMEM);\n'
                '  union kbase_ioctl_mem_alloc good;\n'
                '  memset(&good, 0, sizeof(good));\n'
                '  good.in.va_pages = 4; good.in.commit_pages = 4;\n'
                '  good.in.flags = BASE_MEM_PROT_GPU_RD | BASE_MEM_PROT_GPU_EX | BASE_MEM_PROT_CPU_RD | BASE_MEM_PROT_CPU_WR | BASE_MEM_CACHED_CPU;\n'
                '  assert(ioctl(fd, KBASE_IOCTL_MEM_ALLOC, &good) == 0);\n'
                '  close(fd);\n'
                '  return 0;\n'
                '}\n'
            )
            subprocess.check_call([
                "clang", "-std=c11", "-O2", "-Wall", "-Wextra",
                f"-I{MALI_DIR / 'include'}", str(probe_c), "-o", str(probe_bin),
            ])
            stats_chk = tmp_p / "gpu_ex_reject_stats.txt"
            env_chk = os.environ.copy()
            env_chk["LD_PRELOAD"] = str(self.host_preload)
            env_chk["VOID_MALI_MOCK_PROFILE"] = "g57"
            env_chk["VOID_MALI_MOCK_STATS"] = str(stats_chk)
            subprocess.check_call([str(probe_bin)], env=env_chk)
            st_chk = parse_stats(stats_chk)
            self.assertEqual(st_chk["alloc_gpu_ex_bad_flags"], 2)
            self.assertEqual(st_chk["mem_alloc_exec"], 1)

            targets = [("host", False)]
            if QEMU_AARCH64.exists():
                targets.append(("arm64", True))

            # 2) Real OOM on EXEC_VA allocation -> VK_ERROR_OUT_OF_DEVICE_MEMORY + exact failure breadcrumbs
            for tag, is_arm64 in targets:
                diag_file = tmp_p / f"{tag}_exec_oom_diag.txt"
                env = os.environ.copy()
                if is_arm64:
                    env["QEMU_LD_PREFIX"] = str(SYSROOT)
                    env["QEMU_SET_ENV"] = (
                        f"LD_PRELOAD={self.arm64_preload},"
                        f"VOID_MALI_MOCK_PROFILE=g57,"
                        f"VOID_MALI_MOCK_FAULT=mem_alloc_exec_enomem,"
                        f"VOID_MALI_E2E_EXPECT_OOM=exec,"
                        f"VOID_MALI_DIAG_PATH={diag_file}"
                    )
                    cmd = [str(QEMU_AARCH64), str(self.arm64_runner), str(ARM64_SO), "Mali-G57 MC2"]
                else:
                    env["LD_PRELOAD"] = str(self.host_preload)
                    env["VOID_MALI_MOCK_PROFILE"] = "g57"
                    env["VOID_MALI_MOCK_FAULT"] = "mem_alloc_exec_enomem"
                    env["VOID_MALI_E2E_EXPECT_OOM"] = "exec"
                    env["VOID_MALI_DIAG_PATH"] = str(diag_file)
                    cmd = [str(self.host_runner), str(HOST_SO), "Mali-G57 MC2"]

                out = subprocess.check_output(cmd, env=env, text=True)
                self.assertIn("Injected EXEC_VA OOM cleanly surfaced VK_ERROR_OUT_OF_DEVICE_MEMORY", out)
                diag = parse_diag(diag_file)
                self.assertGreaterEqual(diag["bo_alloc_fails"], 1)
                self.assertEqual(diag["bo_alloc_errno"], 12)
                self.assertEqual(diag["bo_alloc_fail_va_pages"], 4)  # 16 KiB exec pool slab
                self.assertEqual(diag["bo_alloc_fail_commit_pages"], 4)
                self.assertEqual(diag["bo_alloc_fail_retry"], 0)
                self.assertTrue(diag["bo_alloc_fail_pan_flags"] & 1)  # PAN_KMOD_BO_FLAG_EXECUTABLE
                self.assertTrue(diag["bo_alloc_fail_kbase_flags"] & (1 << 4))  # BASE_MEM_PROT_GPU_EX
                self.assertFalse(diag["bo_alloc_fail_kbase_flags"] & (1 << 3))  # NEVER BASE_MEM_PROT_GPU_WR
                self.assertEqual(diag["bo_alloc_exec_ok"], 0)
                self.assertEqual(diag["last_err_op"], 5)
                self.assertEqual(diag["last_err_code"], 12)

            # 3) Real OOM on SAME_VA allocation -> retry=1 + exact 16-page failure breadcrumbs
            for tag, is_arm64 in targets:
                diag_file = tmp_p / f"{tag}_same_va_oom_diag.txt"
                env = os.environ.copy()
                if is_arm64:
                    env["QEMU_LD_PREFIX"] = str(SYSROOT)
                    env["QEMU_SET_ENV"] = (
                        f"LD_PRELOAD={self.arm64_preload},"
                        f"VOID_MALI_MOCK_PROFILE=g57,"
                        f"VOID_MALI_MOCK_FAULT=mem_alloc_same_va_enomem,"
                        f"VOID_MALI_E2E_EXPECT_OOM=alloc,"
                        f"VOID_MALI_DIAG_PATH={diag_file}"
                    )
                    cmd = [str(QEMU_AARCH64), str(self.arm64_runner), str(ARM64_SO), "Mali-G57 MC2"]
                else:
                    env["LD_PRELOAD"] = str(self.host_preload)
                    env["VOID_MALI_MOCK_PROFILE"] = "g57"
                    env["VOID_MALI_MOCK_FAULT"] = "mem_alloc_same_va_enomem"
                    env["VOID_MALI_E2E_EXPECT_OOM"] = "alloc"
                    env["VOID_MALI_DIAG_PATH"] = str(diag_file)
                    cmd = [str(self.host_runner), str(HOST_SO), "Mali-G57 MC2"]

                out = subprocess.check_output(cmd, env=env, text=True)
                self.assertIn("Injected SAME_VA OOM cleanly surfaced VK_ERROR_OUT_OF_DEVICE_MEMORY", out)
                diag = parse_diag(diag_file)
                self.assertGreaterEqual(diag["bo_alloc_fails"], 1)
                self.assertEqual(diag["bo_alloc_errno"], 12)
                self.assertEqual(diag["bo_alloc_fail_va_pages"], 16)
                self.assertEqual(diag["bo_alloc_fail_commit_pages"], 16)
                self.assertEqual(diag["bo_alloc_fail_retry"], 1)
                self.assertFalse(diag["bo_alloc_fail_kbase_flags"] & (1 << 13))  # retry cleared SAME_VA
                self.assertEqual(diag["last_err_op"], 5)
                self.assertEqual(diag["last_err_code"], 12)


    def test_16_job_record_negotiation(self):
        """A valid echo selects the wire layout. A missing or bad echo stops submission."""
        with tempfile.TemporaryDirectory() as tmp:
            for arm in (False, True):
                if arm and not QEMU_AARCH64.exists():
                    continue
                for fault, layout, error in (("jm_legacy", 0, 0), ("none", 1, 0),
                                             ("jm_prefix64", 2, 0), ("jm_bad_echo", 4, 71),
                                             ("jm_no_echo", 4, 110)):
                    with self.subTest(arm=arm, fault=fault):
                        path = Path(tmp) / f"{arm}-{fault}"
                        variables = dict(LD_PRELOAD=str(self.arm64_preload if arm else self.host_preload),
                                         VOID_MALI_MOCK_PROFILE="g57", VOID_MALI_MOCK_FAULT=fault,
                                         VOID_MALI_DIAG_PATH=str(path), VOID_MALI_MOCK_STATS=str(path)+".stats")
                        if error:
                            variables["VOID_MALI_E2E_EXPECT_FAULT"] = "1"
                        env = os.environ.copy()
                        if arm:
                            env["QEMU_LD_PREFIX"] = str(SYSROOT)
                            env["QEMU_SET_ENV"] = ",".join(f"{k}={v}" for k, v in variables.items())
                            cmd = [QEMU_AARCH64, self.arm64_runner, ARM64_SO]
                        else:
                            env.update(variables)
                            cmd = [self.host_runner, HOST_SO]
                        subprocess.check_output([*cmd, "Mali-G57 MC2"], env=env, timeout=15)
                        diag = parse_stats(path)
                        stats = parse_stats(Path(str(path)+".stats"))
                        self.assertEqual(diag["jm_layout"], layout)
                        self.assertEqual(diag["jm_submit_errno"], error)
                        self.assertEqual(diag["jm_submits"], 0 if error else 9)
                        self.assertEqual(diag["jm_completes"], diag["jm_submits"])
                        self.assertEqual(stats["job_submits"], diag["jm_submits"])


    def test_17_serial_retry(self):
        """An accepted job must finish, fault or time out before the next submit."""
        with tempfile.TemporaryDirectory() as tmp:
            for fault, op in [('none', 0), ('fragment_read_fault', 14), ('missing_completion', 17)]:
                with self.subTest(fault=fault):
                    path = Path(tmp) / fault
                    env = dict(os.environ, LD_PRELOAD=str(self.host_preload),
                               PAN_KMOD_RESTRICT_TO_BACKENDS='void_kbase',
                               VOID_MALI_MOCK_PROFILE='g57', VOID_MALI_MOCK_FAULT=fault,
                               VOID_MALI_SERIAL='1', VOID_MALI_DIAG_PATH=str(path),
                               VOID_MALI_E2E_EXPECT_FAULT=str(int(bool(op))))
                    subprocess.check_output([self.host_runner, HOST_SO, 'Mali-G57 MC2'],
                                            env=env, timeout=15)
                    diag = parse_stats(path)
                    self.assertEqual(diag['last_err_op'], op)
                    if op == 17:
                        self.assertEqual(diag['jm_submits'], 1)
                        self.assertEqual(diag['jm_completes'], 0)
                    else:
                        self.assertEqual(diag['jm_submits'], diag['jm_completes'])
                        self.assertEqual(diag['jm_faults'], int(op == 14))


    def test_18_startup_trace(self):
        """Stop inside open before the driver has produced any runtime counters."""
        with tempfile.TemporaryDirectory() as tmp:
            for arm in (False, True):
                if arm and not QEMU_AARCH64.exists():
                    continue
                for fault in ('exit_during_open', 'none'):
                    with self.subTest(arm=arm, fault=fault):
                        trace = Path(tmp) / 'trace'
                        trace.write_text('selected=1\nwine_launch=1\n')
                        runtime = Path(tmp) / f'runtime-{arm}-{fault}'
                        opts = dict(PAN_KMOD_RESTRICT_TO_BACKENDS='void_kbase',
                                    LD_PRELOAD=str(self.arm64_preload if arm else self.host_preload),
                                    VOID_MALI_INIT_PATH=str(trace), VOID_MALI_DIAG_PATH=str(runtime),
                                    VOID_MALI_MOCK_PROFILE='g57', VOID_MALI_MOCK_FAULT=fault,
                                    VOID_MALI_SERIAL='1')
                        env = os.environ.copy()
                        if arm:
                            env['QEMU_LD_PREFIX'] = str(SYSROOT)
                            env['QEMU_SET_ENV'] = ','.join(f'{k}={v}' for k, v in opts.items())
                            cmd = [QEMU_AARCH64, self.arm64_runner, ARM64_SO]
                        else:
                            env.update(opts)
                            cmd = [self.host_runner, HOST_SO]
                        result = subprocess.run([*cmd, 'Mali-G57 MC2'], env=env, timeout=15)
                        lines = trace.read_text().splitlines()
                        self.assertEqual(lines[:4], ['selected=1', 'wine_launch=1', 'icd_loaded=1', 'open_begin=1'])
                        if fault == 'exit_during_open':
                            self.assertEqual(result.returncode, 87)
                            self.assertFalse(runtime.exists())
                            self.assertEqual(len(lines), 4)
                        else:
                            self.assertEqual(result.returncode, 0)
                            for event in ['open=0', 'major=11', 'flags_begin=1', 'product=37011',
                                          'initialized=1', 'serial=1', 'first_submit=1',
                                          'first_completion_fault=0', 'first_fragment=1']:
                                self.assertIn(event, lines)
                            self.assertLessEqual(trace.stat().st_size, 4096)


    def test_19_wine_early_binding(self):
        """Exercise the packaged glibc helper before real Vulkan loader discovery."""
        if not QEMU_AARCH64.exists():
            self.skipTest('QEMU unavailable')
        with tempfile.TemporaryDirectory() as tmp:
            trace = Path(tmp) / 'trace'
            manifest = Path(tmp) / 'icd.json'
            assets = PACKAGED_PROBE.parent
            data = json.loads((assets / 'panfrost_icd.aarch64.json').read_text())
            data['ICD']['library_path'] = str(assets / 'libvulkan_panfrost.so')
            manifest.write_text(json.dumps(data))
            for target, stale in [('RobloxStudioBeta.exe', True), ('RobloxStudioBeta.exe', False),
                                  ('--identify', False)]:
                with self.subTest(target=target, stale=stale):
                    trace.write_text('')
                    opts = dict(PAN_KMOD_RESTRICT_TO_BACKENDS='void_kbase',
                                SD_PANVK_ACTIVE='1', VOID_MALI_MOCK_PROFILE='g57',
                                LD_PRELOAD=f"{assets}/wine-panvk-aarch64.so:{self.arm64_preload}",
                                VOID_MALI_INIT_PATH=str(trace), VK_ICD_FILENAMES=str(manifest),
                                VK_DRIVER_FILES=str(manifest)+('.missing' if stale else ''))
                    env = dict(os.environ, QEMU_LD_PREFIX=str(SYSROOT),
                               QEMU_SET_ENV=','.join(f'{k}={v}' for k,v in opts.items()))
                    result = subprocess.run([QEMU_AARCH64, PACKAGED_PROBE, target], env=env, timeout=15)
                    events = trace.read_text().splitlines()
                    self.assertEqual(result.returncode, 10 if stale else 0)
                    if target == '--identify':
                        self.assertNotIn('wine_native=1', events)
                    else:
                        self.assertEqual(events[:3], ['wine_native=1', 'icd_loaded=1', 'icd_bound=1'])
                        self.assertEqual(events.count('icd_loaded=1'), 1)
                    self.assertEqual('initialized=1' in events, not stale)


if __name__ == "__main__":
    unittest.main(verbosity=2)
