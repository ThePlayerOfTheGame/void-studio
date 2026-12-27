#!/usr/bin/env bash
# Void Studio diagnostic & performance report generator.
#
# Usage:
#   In Void Studio's built-in Terminal:   ./debug-void-studio.sh [--print] [--performance] [output.txt]
#   On a computer with ADB connected:     ./debug-void-studio.sh [--print] [--performance] [output.txt]
#
# Writes a redacted .txt report containing hardware, runtime, GPU/Vulkan, translator,
# FPS/memory performance, memory/storage, and recent log details.
# Pass --performance for a quick live FPS, memory, and CPU snapshot printed directly.

set -u
umask 077

PRINT=0
PERF_ONLY=0
OUT=""
for arg in "$@"; do
    case "$arg" in
        --print|-p) PRINT=1 ;;
        --performance|--perf) PERF_ONLY=1 ;;
        -h|--help)
            echo "Usage: ./debug-void-studio.sh [--print] [--performance] [output.txt]"
            echo "  --print, -p       Also print the full report to the terminal"
            echo "  --performance     Quick live FPS, memory, and CPU performance snapshot"
            exit 0
            ;;
        *) OUT="$arg" ;;
    esac
done

stamp=$(date +%Y%m%d-%H%M%S 2>/dev/null || echo "report")

redact_stream() {
    python3 -I -c '
import re, sys
s = sys.stdin.read()
if not s:
    sys.exit(1)
s = re.sub(r"-----BEGIN [A-Z ]*-----[\s\S]*?(?:-----END [A-Z ]*-----|\Z)", "...", s)
# Drop the whole line for sensitive keys, including escaped JSON and launch URLs.
sensitive = re.compile(
    r"(?i)cmdline|command[ _-]?line|https?[:%]|roblox(?:-studio|-player)?(?:-auth)?[:%]|authorization|bearer|"
    r"cookie|csrf|roblosecurity|do-not-share|rbx(?:session|event)tracker|rbxas|guestdata|"
    r"fast[ _-]?flags?|\b(?:d|sf)?f(?:flag|int|string|log)|token|ticket|secret|password|session[ _-]?id|auth[ _-]?code|game[ _-]?info|"
    r"(?:key|code)[\"\x27 ]*[:=]|(?:user|display)[ _-]?name|studio-droid-recent|"
    r"(?:user|account|creator|group|owner|author|place|universe|game)s?(?:[ _-]?ids?|[\x22\x27 /:=#-]+\d)|"
    r"\[void-studio\] export:|\beyJ[\w-]+\.[\w-]+\.[\w-]+")
s = "\n".join("[redacted]" if sensitive.search(line) else line for line in s.splitlines()) + "\n"
s = re.sub(r"[\w.+-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+", "...@...", s)
s = re.sub(r"(?i)([\\/]+(?:storage|sdcard|documents|downloads?|desktop)[\\/]+)[^\"\x27\r\n]+", r"\1...", s)
s = re.sub(r"(?i)[^\\/\"\x27\r\n:=]{1,100}(\.rbxlx?)\b", r"...\1", s)
sys.stdout.write(s)
' 2>/dev/null
}

save_report() {
    local part
    part=$(mktemp -- "$OUT.part.XXXXXXXX") || return 1
    if ! redact_stream > "$part" || [ ! -s "$part" ] || [ -d "$OUT" ] ||
            ! mv -f -- "$part" "$OUT" ||
            [ ! -f "$OUT" ] || [ ! -r "$OUT" ]; then
        rm -f -- "$part"
        return 1
    fi
}

fail() {
    echo "Error: could not redact, save or export the report. Check Python 3 and storage." >&2
    exit 1
}

section() {
    printf '\n=== %s ===\n' "$1"
}

collect_performance_rootfs() {
    python3 -I - <<'PY'
import json, os, socket, time

port = int(os.environ.get("SD_MENU_PORT", "8793") or "8793")
try:
    sample_sec = max(0.2, min(10.0, float(os.environ.get("SD_PERF_SECONDS", "2.0"))))
except ValueError:
    sample_sec = 2.0

def ask_framecap(timeout=1.5):
    try:
        with socket.create_connection(("127.0.0.1", port), timeout=timeout) as s:
            s.settimeout(timeout)
            s.sendall(b"framecap ?\n")
            data = b""
            while True:
                chunk = s.recv(4096)
                if not chunk:
                    break
                data += chunk
        return json.loads(data.decode("utf-8", "replace") or "{}")
    except (OSError, ValueError):
        return None

first = ask_framecap()
if first is None:
    print("studio_fps: unavailable (Studio not running or studiomenu bridge not listening on 127.0.0.1:%d)" % port)
else:
    t0 = time.monotonic()
    time.sleep(sample_sec)
    second = ask_framecap()
    dt = max(0.001, time.monotonic() - t0)
    if second is None:
        print("studio_fps: unavailable (Studio closed during sample)")
    else:
        presents = int(second.get("presents", 0) or 0)
        cap = int(second.get("cap", 0) or 0)
        hooked = int(second.get("hooked", 0) or 0)
        fps = presents / dt
        cap_s = "%d fps" % cap if cap > 0 else "off"
        idle_s = " (idle or not rendering)" if presents == 0 else ""
        print("studio_fps: %.1f fps (%d frames in %.2fs, frame_cap=%s, hooked=%d)%s"
              % (fps, presents, dt, cap_s, hooked, idle_s))

try:
    with open("/tmp/studio-droid-tudebug", "r", encoding="utf-8", errors="replace") as f:
        tu = f.read().strip()
    print("turnip_tu_debug: %s" % (tu if tu else "<empty/gmem>"))
except OSError:
    pass

mem = {}
try:
    with open("/proc/meminfo", "r", encoding="utf-8", errors="replace") as f:
        for line in f:
            if ":" not in line:
                continue
            k, v = line.split(":", 1)
            parts = v.strip().split()
            if parts and parts[0].isdigit():
                mem[k] = int(parts[0])
except OSError:
    pass

if "MemTotal" in mem:
    tot = mem["MemTotal"] / 1024.0
    avail = mem.get("MemAvailable", mem.get("MemFree", 0)) / 1024.0
    used = max(0.0, tot - avail)
    pct = (used / tot * 100.0) if tot > 0 else 0.0
    print("ram: used=%.0f MB / total=%.0f MB (%.1f%% used, avail=%.0f MB)" % (used, tot, pct, avail))
if mem.get("SwapTotal", 0) > 0:
    stot = mem["SwapTotal"] / 1024.0
    sfree = mem.get("SwapFree", 0) / 1024.0
    sused = max(0.0, stot - sfree)
    spct = (sused / stot * 100.0) if stot > 0 else 0.0
    print("swap: used=%.0f MB / total=%.0f MB (%.1f%% used)" % (sused, stot, spct))

procs = []
total_rss_kb = 0
total_swap_kb = 0
try:
    for entry in os.listdir("/proc"):
        if not entry.isdigit():
            continue
        try:
            with open("/proc/%s/status" % entry, "r", encoding="utf-8", errors="replace") as f:
                status = f.read()
        except OSError:
            continue
        name = ""
        rss_kb = anon_kb = swap_kb = 0
        for line in status.splitlines():
            if line.startswith("Name:"):
                name = line.split(":", 1)[1].strip()
            elif line.startswith("VmRSS:"):
                parts = line.split()
                if len(parts) >= 2 and parts[1].isdigit():
                    rss_kb = int(parts[1])
            elif line.startswith("RssAnon:"):
                parts = line.split()
                if len(parts) >= 2 and parts[1].isdigit():
                    anon_kb = int(parts[1])
            elif line.startswith("VmSwap:"):
                parts = line.split()
                if len(parts) >= 2 and parts[1].isdigit():
                    swap_kb = int(parts[1])
        if rss_kb > 0 or swap_kb > 0:
            total_rss_kb += rss_kb
            total_swap_kb += swap_kb
            procs.append((rss_kb, anon_kb, swap_kb, int(entry), name or "?"))
except OSError:
    pass

procs.sort(reverse=True)
if procs:
    print("app_processes: count=%d total_rss=%.0f MB total_swap=%.0f MB"
          % (len(procs), total_rss_kb / 1024.0, total_swap_kb / 1024.0))
    for rss_kb, anon_kb, swap_kb, pid, name in procs[:10]:
        print("  %s (pid=%d): rss=%.1f MB, anon=%.1f MB, swap=%.1f MB"
              % (name, pid, rss_kb / 1024.0, anon_kb / 1024.0, swap_kb / 1024.0))

try:
    with open("/proc/loadavg", "r", encoding="utf-8", errors="replace") as f:
        print("loadavg: %s" % f.read().strip())
except OSError:
    pass

freqs = []
for i in range(64):
    base = "/sys/devices/system/cpu/cpu%d/cpufreq" % i
    if not os.path.isdir(base):
        if i > 0:
            break
        continue
    try:
        cur = int(open(base + "/scaling_cur_freq").read().strip()) // 1000
        mx = int(open(base + "/scaling_max_freq").read().strip()) // 1000
        freqs.append("cpu%d=%d/%dMHz" % (i, cur, mx))
    except (OSError, ValueError):
        pass
if freqs:
    print("cpufreq: %s" % " ".join(freqs))

for psi_name, psi_path in (("psi_memory", "/proc/pressure/memory"), ("psi_cpu", "/proc/pressure/cpu")):
    try:
        with open(psi_path, "r", encoding="utf-8", errors="replace") as f:
            lines = [ln.strip() for ln in f if ln.strip()]
        if lines:
            print("%s: %s" % (psi_name, " | ".join(lines)))
    except OSError:
        pass

try:
    with open("/sys/block/zram0/mm_stat", "r", encoding="utf-8", errors="replace") as f:
        parts = f.read().split()
    if len(parts) >= 3 and all(p.isdigit() for p in parts[:3]):
        orig_mb = int(parts[0]) / (1024.0 * 1024.0)
        comp_mb = int(parts[1]) / (1024.0 * 1024.0)
        used_mb = int(parts[2]) / (1024.0 * 1024.0)
        print("zram0: orig=%.0f MB compressed=%.0f MB mem_used=%.0f MB" % (orig_mb, comp_mb, used_mb))
except OSError:
    pass
PY
}

collect_gpu_and_platform_rootfs() {
    python3 -I - <<'PY'
import ctypes, glob, json, os, re, subprocess

for key in ("SD_SOC_MODEL", "SD_BOARD_PLATFORM"):
    value = os.environ.get(key, "")
    if re.fullmatch(r"[a-zA-Z0-9_. +()-]{1,64}", value):
        print("%s: %s" % (key[3:].lower(), value))

# 1. GPU device nodes (Mali, PowerVR, DRM/Xclipse, Adreno) — metadata only, never open/ioctl.
nodes = []
candidates = ["/dev/kgsl-3d0", "/dev/mali0", "/dev/mali", "/dev/pvrsrvkm"]
candidates += sorted(glob.glob("/dev/dri/renderD*")) + sorted(glob.glob("/dev/dri/card*"))
for p in candidates:
    if os.path.exists(p):
        r = "r" if os.access(p, os.R_OK) else "-"
        w = "w" if os.access(p, os.W_OK) else "-"
        nodes.append("%s(%s%s)" % (p, r, w))
print("gpu_nodes: %s" % (" ".join(nodes) if nodes else "none visible"))

# 2. Kernel GPU driver & sysfs model hints (Exynos Mali/Xclipse, MediaTek Mali/PowerVR, Adreno).
drivers = []
for drv in sorted(glob.glob("/sys/class/drm/renderD*/device/driver")):
    try:
        drivers.append(os.path.basename(os.readlink(drv)))
    except OSError:
        pass
if drivers:
    print("kernel_drm_drivers: %s" % " ".join(sorted(set(drivers))))

for label, path in (
    ("mali_gpuinfo", "/sys/class/misc/mali0/device/gpuinfo"),
    ("kernel_gpu_model", "/sys/kernel/gpu/gpu_model"),
    ("kgsl_gpu_model", "/sys/class/kgsl/kgsl-3d0/gpu_model"),
):
    try:
        val = open(path, "r", encoding="utf-8", errors="replace").read().strip().splitlines()[0]
        if val:
            print("%s: %s" % (label, val[:120]))
    except (OSError, IndexError):
        pass

# 3. Android vendor GPU library basenames (allowlisted patterns only; helps identify Mali/Xclipse/PowerVR).
vendor_libs = []
patterns = (
    "/vendor/lib64/hw/vulkan.*.so",
    "/vendor/lib64/egl/libGLES_mali*.so",
    "/vendor/lib64/egl/libGLES_samsung*.so",
    "/vendor/lib64/egl/libGLES_powervr*.so",
    "/vendor/lib64/egl/libIMGegl*.so",
    "/vendor/lib64/egl/libEGL_adreno*.so",
    "/vendor/lib64/libvulkan_*.so",
)
for pat in patterns:
    for m in sorted(glob.glob(pat)):
        vendor_libs.append(os.path.basename(m))
print("android_vendor_gpu_libs: %s" % (" ".join(sorted(set(vendor_libs))) if vendor_libs else "none readable"))

# 4. Expected rootfs Vulkan backend (exact env.sh logic) + ICD JSON + library loadability.
arch = os.environ.get("SD_ARCH") or os.uname().machine
turnip_icd = "/opt/turnip/share/vulkan/icd.d/freedreno_icd.aarch64.json"
lvp_icd = "/usr/share/vulkan/icd.d/lvp_icd.%s.json" % arch
if os.path.exists("/dev/kgsl-3d0") and os.path.isfile(turnip_icd):
    expected = "turnip"
    expected_icd = turnip_icd
elif os.path.isfile(lvp_icd):
    expected = "lavapipe"
    expected_icd = lvp_icd
else:
    expected = "no_matching_bundled_icd"
    expected_icd = ""
# The export runs in its own process. Report the Studio launch decision separately.
try:
    with open("/root/.studio-droid-panvk-last") as f:
        result = f.read(32).strip()
except OSError:
    result = "unknown"
if result not in ("selected", "disabled", "unsupported", "recovery", "signin-software") and not (
        result.startswith("failed-") and result[7:].isascii() and result[7:].isdigit() and len(result) <= 10):
    result = "unknown"
print("panvk_last_launch: %s" % result)
try:
    with open("/root/.studio-droid-panvk-history", "rb") as f:
        launches = f.read(2048).decode("ascii", "replace").splitlines()[-5:]
except OSError:
    launches = []
for launch in launches:
    match = re.fullmatch(r"([0-9]{1,10}) (selected|disabled|unsupported|recovery|signin-software|failed-[0-9]{1,3}) "
                         r"(normal|serial|software) (running|clean|requested-stop|normal-shutdown|lost|exit-[0-9]{1,3}) "
                         r"([0-9]{1,10}) ([0-9]{1,10}) ([0-9]{1,10}) ([0-9]{1,10})", launch)
    if match:
        print("launch_history: start=%s gpu=%s mode=%s end=%s frames=%s jobs=%s faults=%s fault_num=%s" % match.groups())
# The first failed job: what it was, and what kind of memory it touched.
# The driver never records the address itself.
fault_fields = """fault_num fault_ms fault_job_state fault_job_type fault_job_status
    fault_job_task fault_job_position fault_jobs_done fault_jobs_total fault_addr_where
    fault_addr_buffer fault_addr_page fault_addr_buffer_pages fault_heap_pages
    fault_heap_max_pages fault_free_ram_mb fault_draw_mode fault_draw_vertices
    fault_draw_instances fault_draw_index_type fault_draw_varying_bytes fault_draw_flags0
    fault_draw_flags1 fault_draw_blends fault_draw_width fault_draw_height""".split()
values = {}
if result in ("selected", "recovery"):
    try:
        with open("/root/.studio-droid-panvk-session", "rb") as f:
            session = f.read(64).strip()
    except OSError:
        session = b"unknown"
    if re.fullmatch(rb"preparing|running|clean|requested-stop|normal-shutdown|exit-[0-9]{1,3}", session):
        if result == "recovery" and session == b"running":
            session = b"no-exit-record"
        print("panvk_%ssession: %s" % ("previous_" if result == "recovery" else "", session.decode("ascii")))
    try:
        with open("/root/.studio-droid-panvk-mode", "rb") as f:
            mode = f.read(32).strip()
        if mode in (b"normal", b"serial"):
            print("panvk_%smode: %s" % ("previous_" if result == "recovery" else "", mode.decode("ascii")))
    except OSError:
        pass
    try:
        with open("/root/.studio-droid-panvk-strikes", "rb") as f:
            match = re.match(rb"([0-9]) ([0-9]) ", f.read(80))
        if match:
            print("panvk_unexplained_ends: normal=%d serial=%d" % (int(match[1]), int(match[2])))
    except OSError:
        pass
    # Revalidate Wine's compact record independently of the local collector.
    seh_label = "panvk_previous_seh" if result == "recovery" else "panvk_seh"
    try:
        with open("/root/.studio-droid-panvk-seh", "rb") as f:
            seh = f.read(513)
    except OSError:
        seh = b""
    if len(seh) <= 512 and seh.startswith(b"schema=1\n") and seh.endswith(b"\n"):
        for field in seh.splitlines()[1:]:
            if re.fullmatch(rb"exception_seen=[01]|(?:exception|module)_count=[0-4]|"
                            rb"exception_code_[1-4]=[0-9a-f]{8}|module_id_[1-4]="
                            rb"(?:robloxstudiobeta|libvulkan_panfrost|libvulkan|libarm64ecfex|"
                            rb"libwow64fex|ntdll|kernelbase|kernel32|winex11|win32u|winevulkan|"
                            rb"ucrtbase|msvcrt|dxgi|d3d11|wined3d)", field):
                print("%s: %s" % (seh_label, field.decode("ascii")))
    # Keep ordered events separate from the probe and the last complete
    # snapshot. Reject unknown fields and incomplete writes after a kill.
    init_label = "panvk_previous_init" if result == "recovery" else "panvk_init"
    init_fields = set("""selected wine_launch wine_exit early_bind wine_native icd_loaded icd_bound bind_error open_begin open
        version_begin version_errno reserved_errno major minor flags_begin flags_errno
        tracking_begin tracking_errno exec_va_begin exec_va_pages exec_va_errno
        properties_begin properties_errno product revision cores coherency jm_begin jm_errno
        initialized physdev_stage serial first_submit first_completion_fault
        first_fragment snapshot_errno x11_present_ok x11_present_fail
        x11_present_fail_result x11_present_fail_stage x11_swapchain_error""".split())
    try:
        with open("/root/.studio-droid-panvk-init", "rb") as f:
            trace = f.read(4096)
    except OSError:
        trace = b""
    found = False
    for event in trace.split(b"\n")[:-1]:
        match = re.fullmatch(rb"([a-z0-9_]{1,32})=([0-9]{1,10})", event)
        if match and match[1].decode("ascii") in init_fields:
            print("%s: %s=%d" % (init_label, match[1].decode("ascii"), int(match[2])))
            found = True
    if not found:
        print("%s: unavailable" % init_label)
    # The driver updates this snapshot on milestones, errors and shutdown.
    # Counts can lag live rendering. Never copy raw device output into an export.
    fields = """schema stage kbase_major kbase_minor gpu_prod exec_va_pages
        bo_allocs bo_frees bo_alloc_live_pages bo_alloc_peak_pages same_va_mmaps
        bo_alloc_exec_ok bo_alloc_fails bo_alloc_errno
        bo_alloc_fail_va_pages bo_alloc_fail_commit_pages bo_alloc_fail_pan_flags
        bo_alloc_fail_kbase_flags bo_alloc_fail_retry same_va_mmap_fails same_va_mmap_errno
        bo_mmap_fails bo_mmap_errno dmabuf_source dmabuf_open_errno umm_imports
        umm_import_fails umm_import_errno user_buf_imports user_buf_import_fails
        user_buf_import_errno sticky_ok sticky_fails sticky_errno bo_exports
        bo_export_fails mem_sync_clean_ok mem_sync_inv_ok mem_sync_fails mem_sync_errno
        jm_layout jm_submits jm_submit_fails
        jm_submit_errno jm_completes jm_faults jm_last_fault jm_event_eof
        jm_first_hw_fault jm_first_hw_fragment jm_first_hw_seqno jm_frag_ok
        indirect_draws indirect_dispatches draws_total draws_indexed draws_instanced
        draws_varying_max draws_prim_mask rp_total rp_color_load rp_color_clear rp_layered
        last_err_op last_err_code
        presents last_present_ms last_complete_ms snapshot_ms""".split()
    fields += fault_fields
    try:
        with open("/root/.studio-droid-panvk-runtime", "rb") as f:
            snapshot = f.read(4096)
    except OSError:
        snapshot = b""
    values = {key.decode("ascii"): int(value) for key, value in
              re.findall(rb"^([a-z0-9_]+)=([0-9]{1,20})$", snapshot, re.M)}
    label = "panvk_previous_runtime" if result == "recovery" else "panvk_runtime"
    if values.get("schema") == 1:
        for key in fields:
            if key in values:
                # The export filter drops any line with "code=".
                print("%s: %s=%d" % (label, key.replace("err_code", "err_num"), values[key]))
    else:
        print("%s: unavailable" % label)
# The last session that was force closed or ended without a record, however many ran since.
try:
    with open("/root/.studio-droid-panvk-lost", "rb") as f:
        lost = dict(re.findall(rb"^([a-z0-9_]+)=([0-9]{1,20})$", f.read(4096), re.M))
except OSError:
    lost = {}
for key in """force_closed jm_submits jm_completes jm_faults jm_last_fault jm_first_hw_fault
        jm_first_hw_fragment jm_first_hw_seqno jm_frag_ok mem_sync_clean_ok mem_sync_inv_ok
        draws_total draws_indexed rp_total rp_color_load rp_color_clear rp_layered
        last_err_op last_err_code bo_alloc_live_pages
        bo_alloc_peak_pages presents last_present_ms last_complete_ms snapshot_ms""".split() + fault_fields:
    if lost.get(b"schema") == b"1" and key.encode() in lost:
        print("panvk_lost_session: %s=%d" % (key.replace("err_code", "err_num"), int(lost[key.encode()])))
if result in ("selected", "recovery") or result.startswith("failed-"):
    # Recovery skips the probe. Its file belongs to the interrupted GPU launch.
    label = "panvk_previous_probe" if result == "recovery" else "panvk_probe"
    try:
        with open("/root/.studio-droid-panvk-probe", "rb") as f:
            events = f.read(2048).splitlines()
    except OSError:
        events = []
    pattern = (rb"(open|version_errno|reserved_errno|major|minor|flags_errno|tracking_errno|"
               rb"exec_va_pages|exec_va_errno|properties_errno|product|jm_errno|initialized|"
               rb"physdev_stage|enumerate|count|cores|revision|coherency) (-?[0-9]{1,10})")
    for event in events:
        match = re.fullmatch(pattern, event)
        if match:
            print("%s: %s=%d" % (label, match[1].decode("ascii"), int(match[2])))

# Keep isolated diagnostic results separate from the Studio launch and its files.
# Never submit work on an unknown GPU, an opt-out, or after a recorded GPU fault.
def compatibility_check():
    if os.environ.get("SD_PANVK_REQUESTED") != "1":
        return
    if os.sysconf("SC_PAGE_SIZE") != 4096 or not os.access("/dev/mali0", os.R_OK | os.W_OK):
        print("panvk_check: unavailable")
        return
    # On first export the probe itself enforces the supported device list.
    mode = "--selftest" if result in ("unknown", "signin-software") else "--identify"
    if result == "selected" and values.get("schema") != 1:
        mode = "--selftest"
    if result in ("selected", "recovery") and values.get("schema") == 1:
        # A rejected first ioctl never queued work. Test the updated driver
        # even if the recovery snapshot came from the previous APK.
        rejected = (values.get("jm_submit_errno") == 22 and not values.get("jm_submits"))
        safe = not values.get("jm_faults") and not values.get("jm_event_eof")
        if safe and (rejected or (not values.get("jm_submit_fails") and (
                result == "selected" or (values.get("bo_alloc_fails") and not values.get("jm_submits"))))):
            mode = "--selftest"
    print("panvk_check: " + mode[2:])
    root = "/opt/studio-droid/scripts/"
    env = dict(PATH="/usr/bin:/bin", HOME="/root", SD_PANVK_PROBE="1",
               PAN_KMOD_RESTRICT_TO_BACKENDS="void_kbase", PANVK_DEBUG="wsi_no_afbc,noafbc",
               MESA_SHADER_CACHE_DISABLE="true", VK_DRIVER_FILES=root+"panfrost_icd.aarch64.json",
               VK_ICD_FILENAMES=root+"panfrost_icd.aarch64.json")
    try:
        proc = subprocess.run(["/bin/sh", "-c",
            'exec /lib/ld-linux-aarch64.so.1 "$1" "$2" 3>&1 >/dev/null',
            "check", root+"panvk-probe-aarch64", mode], env=env, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, timeout=8)
        status, data = proc.returncode, proc.stdout
    except subprocess.TimeoutExpired as exc:
        status, data = 124, exc.stdout or b""
    except OSError:
        status, data = 126, b""
    for line in data[:8192].splitlines():
        match = re.fullmatch(rb"(open|major|minor|product|revision|cores|coherency|exec_va_pages|"
            rb"version_errno|reserved_errno|flags_errno|tracking_errno|exec_va_errno|"
            rb"properties_errno|jm_errno|physdev_stage|initialized|enumerate|count|"
            rb"memory_types|memory_flags|buffers|mapped|compiled|submitted|completed|"
            rb"matching_pixels|vk_result|"
            rb"gfx_clear_ok|gfx_flat_ok|gfx_flat_xy|gfx_flat_got|gfx_flat_exp|"
            rb"gfx_vb_ok|gfx_vb_xy|gfx_vb_got|gfx_vb_exp|"
            rb"gfx_tex_lin_ok|gfx_tex_lin_xy|gfx_tex_lin_got|gfx_tex_lin_exp|"
            rb"gfx_tex_opt_ok|gfx_tex_opt_xy|gfx_tex_opt_got|gfx_tex_opt_exp|"
            rb"gfx_load_bg_ok|gfx_load_fg_ok|gfx_load_xy|gfx_load_got|gfx_load_exp|"
            rb"gfx_ubo_depth_ok|gfx_ubo_xy|gfx_ubo_got|gfx_ubo_exp|"
            rb"gfx_vk_stage|gfx_vk_result) (-?[0-9]{1,10})", line)
        if match:
            print("panvk_check: %s=%d" % (match[1].decode("ascii"), int(match[2])))
    print("panvk_check: exit=%d" % status)

# Record the exact bundled driver/probe fingerprint and configured PANVK_DEBUG tokens.
import hashlib
for _name, _path in (("panvk_driver_sha256", "/opt/studio-droid/scripts/libvulkan_panfrost.so"),
                     ("panvk_probe_sha256", "/opt/studio-droid/scripts/panvk-probe-aarch64")):
    try:
        with open(_path, "rb") as _f:
            _h = hashlib.sha256()
            while True:
                _chunk = _f.read(65536)
                if not _chunk:
                    break
                _h.update(_chunk)
            print("%s: %s" % (_name, _h.hexdigest()[:16]))
    except OSError:
        pass
_dbg = os.environ.get("PANVK_DEBUG", "")
if not _dbg:
    try:
        with open("/opt/studio-droid/scripts/env.sh", "r", encoding="utf-8", errors="ignore") as _f:
            _m = re.search(r"PANVK_DEBUG=([a-z0-9_,]+)", _f.read())
            if _m:
                _dbg = _m.group(1)
    except OSError:
        pass
if re.fullmatch(r"[a-z0-9_,]{1,64}", _dbg):
    print("panvk_debug_flags: %s" % _dbg)

compatibility_check()
if result == "selected":
    expected = "panvk"
    expected_icd = "/opt/studio-droid/scripts/panfrost_icd.aarch64.json"
print("expected_backend: %s" % expected)

configured_icd = expected_icd if expected == "panvk" else os.environ.get("VK_ICD_FILENAMES", "") or expected_icd
if configured_icd and os.path.isfile(configured_icd):
    try:
        j = json.load(open(configured_icd, "r", encoding="utf-8"))
        icd = j.get("ICD", {})
        lib = icd.get("library_path", "")
        api = icd.get("api_version", "?")
        lib_path = lib if os.path.isabs(lib) else os.path.join(os.path.dirname(configured_icd), lib)
        print("configured_icd: file=%s api=%s lib=%s exists=%s"
              % (os.path.basename(configured_icd), api, os.path.basename(lib), os.path.isfile(lib_path)))
    except (OSError, ValueError) as e:
        print("configured_icd: parse_error (%s)" % type(e).__name__)
else:
    print("configured_icd: absent (%s)" % (os.path.basename(configured_icd) if configured_icd else "unset"))

# 5. Library loadability check (libvulkan, lavapipe/turnip, lvpsync, FEX).
libs_to_check = [("libvulkan", "libvulkan.so.1")]
if expected == "panvk":
    libs_to_check.append(("panvk_icd", "/opt/studio-droid/scripts/libvulkan_panfrost.so"))
elif expected == "turnip":
    libs_to_check.append(("turnip_icd", "/opt/turnip/lib/libvulkan_freedreno.so"))
else:
    libs_to_check.append(("lavapipe_icd", "/usr/lib/libvulkan_lvp.so"))
    libs_to_check.append(("lvpsync_layer", "/opt/studio-droid/scripts/lvpsync-%s.so" % arch))
if os.environ.get("SD_ENGINE") == "fex":
    libs_to_check.append(("fex_arm64ec", "/opt/studio-droid/fex/libarm64ecfex.so"))

for label, target in libs_to_check:
    if os.path.isabs(target) and not os.path.isfile(target):
        print("lib_load_%s: absent" % label)
        continue
    try:
        ctypes.CDLL(target)
        print("lib_load_%s: ok" % label)
    except OSError as e:
        msg = str(e).splitlines()[0][:120]
        print("lib_load_%s: failed (%s)" % (label, msg))

# 6. lvpsync summary & GPU spoof state (avoids mistaking spoofed Intel 0x8086 for real Intel GPU).
print("lvpsync_spoof_gpu: %s" % os.environ.get("SD_LVP_SPOOF_GPU", "0"))
lvp_log = "/tmp/studio-droid-lvpsync.log"
if os.path.isfile(lvp_log):
    try:
        txt = open(lvp_log, "r", encoding="utf-8", errors="replace").read()
        serialized = txt.count("drawing one call at a time on")
        left_alone = txt.count("left alone on")
        first_wait = txt.count("first wait")
        long_wait = txt.count("has waited 10 s behind")
        print("lvpsync_summary: serialized=%d left_alone=%d first_wait=%d long_wait_10s=%d"
              % (serialized, left_alone, first_wait, long_wait))
    except OSError:
        pass

# 7. Wine sync & /dev/shm status.
shm_ok = os.path.isdir("/dev/shm") and os.access("/dev/shm", os.W_OK)
ntsync = "present" if os.path.exists("/dev/ntsync") else "absent"
winesync_cache = ""
try:
    lines = open("/root/.cache/studio-droid-winesync", "r", encoding="utf-8").read().splitlines()
    if len(lines) >= 2:
        winesync_cache = lines[1].strip()
except OSError:
    pass
print("wine_sync: ntsync=%s dev_shm_writable=%s cached=%s" % (ntsync, shm_ok, winesync_cache or "none"))

# 8. FEX components check.
fex_files = [
    "/opt/studio-droid/fex/libarm64ecfex.so",
    "/opt/soda/lib/wine/aarch64-windows/libarm64ecfex.dll",
    "/opt/soda/lib/wine/aarch64-windows/libwow64fex.dll",
]
present_fex = [os.path.basename(f) for f in fex_files if os.path.isfile(f)]
print("fex_components: %s" % (" ".join(present_fex) if present_fex else "none"))
PY
    if command -v xbps-query >/dev/null 2>&1; then
        for pkg in mesa-vulkan-lavapipe vulkan-loader; do
            ver=$(xbps-query -p pkgver "$pkg" 2>/dev/null || echo "not-installed")
            echo "pkg_$pkg: $ver"
        done
    fi
}

collect_x11_rootfs() {
    if [ -S /tmp/.X11-unix/X0 ]; then
        echo "x11_socket: present"
    else
        echo "x11_socket: absent"
        return
    fi
    if command -v xdpyinfo >/dev/null 2>&1; then
        local info
        info=$(timeout 3 xdpyinfo -display :0 2>/dev/null) || info=""
        if [ -n "$info" ]; then
            echo "x11_reachable: yes"
            printf '%s\n' "$info" | grep -E 'dimensions:|resolution:|depth of root window:' | sed 's/^[[:space:]]*/  /' || true
            local exts=""
            for e in MIT-SHM Present DRI3 RANDR RENDER XFIXES; do
                if printf '%s\n' "$info" | grep -qx "[[:space:]]*$e"; then
                    exts="$exts $e"
                fi
            done
            echo "x11_extensions:${exts:- none}"
        else
            echo "x11_reachable: no (timeout or refused)"
        fi
    fi
}

collect_performance_adb() {
    echo "gfxinfo (recent frames):"
    adb shell dumpsys gfxinfo player.studiodroid 2>/dev/null | tr -d '\r' | \
        grep -E 'Total frames rendered:|Janky frames:|50th percentile:|90th percentile:|95th percentile:|99th percentile:|Number Missed Vsync:|Number High input latency:' | \
        sed 's/^[[:space:]]*/  /' || true
    echo "system memory:"
    adb shell grep -E "'^(MemTotal|MemAvailable|SwapTotal|SwapFree):'" /proc/meminfo 2>/dev/null | tr -d '\r' | sed 's/^/  /' || true
    echo "app meminfo (player.studiodroid):"
    adb shell dumpsys meminfo player.studiodroid 2>/dev/null | tr -d '\r' | \
        grep -E 'Native Heap|Dalvik Heap|Graphics|EGL mtrack|GL mtrack|TOTAL PSS|TOTAL SWAP PSS|TOTAL:' | head -n 15 | sed 's/^[[:space:]]*/  /' || true
    echo "thermal & power:"
    adb shell "dumpsys thermalservice 2>/dev/null | grep -E 'Thermal Status:|Current temperatures' | head -n 3; printf 'low_power=%s\n' \"\$(settings get global low_power 2>/dev/null)\"" 2>/dev/null | tr -d '\r' | sed 's/^/  /' || true
}

# The display server already logs these five-second windows. Restrict the
# output to frame counts, including when adb has access to other apps' logs.
renderer_windows() {
    awk '$2 ~ /^[0-9]+$/ && $5 == "LorieNative:" && $6 ~ /^[0-9]+$/ &&
         $7 == "frames" && $8 == "in" && $9 == "5.0" && $10 == "seconds" &&
         $12 ~ /^[0-9]+[.][0-9]+$/ && $1 ~ /^[0-9]+[.][0-9]+$/ {
             printf "%.0f renderer frames=%s fps=%s window=5s\n", $1 * 1000, $6, $12
         }' | tail -n 36
}

run_in_rootfs() {
    # Source env.sh if not already sourced so SD_* and Vulkan vars are populated.
    if [ -z "${WINEPREFIX:-}" ] && [ -f /opt/studio-droid/scripts/env.sh ]; then
        set +u
        # shellcheck disable=SC1091
        . /opt/studio-droid/scripts/env.sh >/dev/null 2>&1 || true
        set -u
    fi

    if [ "$PERF_ONLY" = 1 ]; then
        local gpu_label="lavapipe"
        [ -e /dev/kgsl-3d0 ] && gpu_label="turnip"
        grep -qx selected /root/.studio-droid-panvk-last 2>/dev/null && gpu_label="panvk"
        emit_perf() {
            echo "Void Studio Performance Snapshot (rootfs)"
            echo "Generated: $(date -u '+%Y-%m-%d %H:%M:%S UTC' 2>/dev/null || date 2>/dev/null || echo unknown)"
            echo "runtime: engine=${SD_ENGINE:-unknown} arch=${SD_ARCH:-unknown} gpu=$gpu_label display=${SD_DISPLAY_W:-?}x${SD_DISPLAY_H:-?} tablet=${SD_TABLET:-0} low_memory=${SD_LOW_MEMORY:-0}"
            section "PERFORMANCE (FPS & MEMORY)"
            collect_performance_rootfs
        }
        if [ -n "$OUT" ]; then
            emit_perf 2>/dev/null | save_report || fail
            export_dir=/tmp/void-studio-export
            [ ! -L "$export_dir" ] && mkdir -p "$export_dir" || fail
            tmp_export=$(mktemp "$export_dir/void-studio-perf-$stamp-XXXXXXXX.txt") || fail
            if ! cp -- "$OUT" "$tmp_export" || [ ! -f "$tmp_export" ] || [ ! -s "$tmp_export" ] ||
                    [ ! -r "$tmp_export" ] || [ -L "$tmp_export" ]; then
                rm -f -- "$tmp_export"
                fail
            fi
            cat -- "$OUT" || fail
            echo "[void-studio] export: $tmp_export"
        else
            emit_perf 2>/dev/null | redact_stream || fail
        fi
        return
    fi

    [ -n "$OUT" ] || OUT="/root/void-studio-debug-${stamp}.txt"

    {
        echo "Void Studio Debug & Performance Report (rootfs)"
        echo "Generated: $(date -u '+%Y-%m-%d %H:%M:%S UTC' 2>/dev/null || date 2>/dev/null || echo unknown)"

        section "SYSTEM & HARDWARE"
        echo "kernel: $(uname -rm 2>/dev/null || echo unknown)"
        echo "page_size_bytes: $(python3 -I -c 'import os; print(os.sysconf("SC_PAGE_SIZE"))' 2>/dev/null || echo unknown)"
        echo "cpus: $(nproc 2>/dev/null || grep -c '^processor' /proc/cpuinfo 2>/dev/null || echo unknown)"
        [ -r /sys/devices/system/cpu/online ] && echo "cpu_online: $(cat /sys/devices/system/cpu/online 2>/dev/null)"
        echo "cpu_affinity_count: $(python3 -I -c 'import os; print(len(os.sched_getaffinity(0)))' 2>/dev/null || echo unknown)"
        if [ -r /proc/cpuinfo ]; then
            if grep -qE '^Features[[:space:]]*:.*\batomics\b' /proc/cpuinfo 2>/dev/null; then
                echo "lse_atomics: yes"
            else
                echo "lse_atomics: no"
            fi
            grep -E '^(Hardware|model name|CPU implementer|CPU architecture|CPU part|Features)' /proc/cpuinfo 2>/dev/null | sort -u | head -n 20
        fi
        if [ -d /sys/devices/system/cpu/cpu0/cpufreq ]; then
            echo "cpufreq:"
            for c in /sys/devices/system/cpu/cpu[0-9]*/cpufreq; do
                [ -d "$c" ] || continue
                cpu=$(basename "$(dirname "$c")")
                gov=$(cat "$c/scaling_governor" 2>/dev/null || echo "?")
                cur=$(cat "$c/scaling_cur_freq" 2>/dev/null || echo "?")
                max=$(cat "$c/scaling_max_freq" 2>/dev/null || echo "?")
                echo "  $cpu: gov=$gov cur=${cur}kHz max=${max}kHz"
            done
        fi

        section "MEMORY & STORAGE"
        grep -E '^(MemTotal|MemFree|MemAvailable|Buffers|Cached|SwapTotal|SwapFree):' /proc/meminfo 2>/dev/null || true
        df -h /root /tmp 2>/dev/null || true

        section "PERFORMANCE (FPS & MEMORY)"
        collect_performance_rootfs

        section "VOID STUDIO ENVIRONMENT"
        for v in SD_ARCH SD_ENGINE SD_LOW_MEMORY SD_DPI SD_DISPLAY_W SD_DISPLAY_H SD_DENSITY SD_TABLET \
                 SD_KERNEL SD_OFFLINE SD_RES_SCALE SD_EDIT_QUALITY SD_LVP_LAYER SD_LVP_SYNC SD_LVP_SPOOF_GPU \
                 SD_OPT_DXVK_SLABS SD_OPT_SMALL_SHADER_CACHE SD_TEARFREE \
                 LP_NUM_THREADS GALLIVM_PERF LP_PERF \
                 MESA_DISK_CACHE_SINGLE_FILE MESA_SHADER_CACHE_MAX_SIZE MESA_VK_WSI_PRESENT_MODE MESA_VK_WSI_DEBUG \
                 MALLOC_ARENA_MAX VK_ICD_FILENAMES VK_INSTANCE_LAYERS VK_ADD_LAYER_PATH DXVK_CONFIG \
                 WINEESYNC WINEFSYNC WINENTSYNC FEX_HOSTFEATURES FEX_DISKCACHE FEX_TSOENABLED \
                 FEX_VECTORTSOENABLED FEX_MEMCPYSETTSOENABLED BOX64_LD_LIBRARY_PATH BOX64_RCFILE; do
            eval "val=\${$v-<unset>}"
            echo "$v=$val"
        done

        section "RUNTIME MARKERS & OVERRIDES"
        for f in /opt/studio-droid/.rootfs /opt/studio-droid/.engine /opt/studio-droid/.extra-version \
                 /opt/studio-droid/.ready; do
            if [ -f "$f" ]; then
                echo "--- $f ---"
                cat "$f" 2>/dev/null
                echo ""
            else
                echo "$f: absent"
            fi
        done
        for f in /root/.studio-droid-{frame-cap,compiler-threads,malloc-arena,tearfree,winesync,draw-on-demand,post-swap-clear,idle-backoff,frame-relock,proot-fast}; do
            [ -f "$f" ] && [ ! -L "$f" ] || continue
            value=$(head -n 1 "$f" 2>/dev/null)
            if [[ $value =~ ^(-?[0-9]{1,4}|none|fsync|ntsync)$ ]]; then
                echo "override ${f##*/}=$value"
            fi
        done

        section "GPU, VULKAN & TRANSLATOR"
        collect_gpu_and_platform_rootfs
        command -v box64 >/dev/null 2>&1 && echo "box64: $(box64 -v 2>&1 | head -n 1)"
        if [ -n "${WINE:-}" ]; then
            echo "wine: $($WINE --version 2>&1 | head -n 1)"
        fi
        echo "soda dirs: $(ls /opt/soda/lib/wine 2>/dev/null | tr '\n' ' ')"

        section "X11 DISPLAY & RENDERING"
        collect_x11_rootfs

        section "WINE PREFIX & STUDIO INSTALL"
        prefix="${WINEPREFIX:-/root/prefix}"
        if [ -f "$prefix/system.reg" ]; then
            echo "system.reg lines: $(wc -l < "$prefix/system.reg" 2>/dev/null || echo '?')"
            if grep -Fq '[Software\\Microsoft\\Cryptography\\Defaults\\Provider Types\\Type 001]' "$prefix/system.reg" 2>/dev/null; then
                echo "crypto_providers: ok"
            else
                echo "crypto_providers: MISSING"
            fi
        else
            echo "system.reg: absent"
        fi
        echo "prefix_pending: $([ -f "$prefix/.studio-droid-prefix-pending" ] && echo yes || echo no)"
        if [ -f "$prefix/drive_c/windows/system32/kernel32.dll" ] && command -v python3 >/dev/null 2>&1; then
            k32=$(python3 -c 'import struct,sys; d=open(sys.argv[1],"rb").read(1024); pe=struct.unpack_from("<I",d,60)[0]; print(hex(struct.unpack_from("<H",d,pe+4)[0]))' "$prefix/drive_c/windows/system32/kernel32.dll" 2>/dev/null || echo unreadable)
            echo "kernel32.dll machine: $k32"
        fi
        echo "webview2: $(ls "$prefix/drive_c/webview2" 2>/dev/null | tr '\n' ' ')"
        echo "studio versions: $(ls -td "$prefix"/drive_c/users/user/AppData/Local/Roblox/Versions/version-* 2>/dev/null | xargs -r -n1 basename | tr '\n' ' ')"

        section "LVPSYNC LOG"
        if [ -f /tmp/studio-droid-lvpsync.log ]; then
            tail -n 40 /tmp/studio-droid-lvpsync.log 2>/dev/null
        else
            echo "(no /tmp/studio-droid-lvpsync.log)"
        fi

        section "ANDROID PROCESS EXITS (Unix milliseconds)"
        # Written by the app: numbers and fixed words only.
        grep -E '^(app_started|exit) [0-9]{13}( reason=[A-Z_]{1,32} status=-?[0-9]{1,6} importance=[0-9]{1,4} pss_mb=[0-9]{1,6} rss_mb=[0-9]{1,6})?$' \
            /tmp/studio-droid-app-exits 2>/dev/null | head -n 9 || true

        section "AI ASSISTANT PROBLEMS (Unix milliseconds)"
        tail -c 6000 /root/.cache/void-studio/assistants.log 2>/dev/null || true

        section "PLAY / STOP TIMELINE (Unix milliseconds)"
        # Keep the most recent events from each side even when the helper log is noisy.
        {
            # Android restricts this to the app's own UID. Empty windows may be absent.
            if [ -x /system/bin/logcat ]; then
                timeout 3 env -i /system/bin/logcat -d -v epoch -s LorieNative:I | renderer_windows
            fi
            for trace in /tmp/void-play.previous /tmp/void-play.log; do
                [ -f "$trace" ] && tail -n 80 "$trace" | grep -E '^[0-9]{13} android '
            done
            for trace in /tmp/void-play-bridge.log.previous /tmp/void-play-bridge.log; do
                [ -f "$trace" ] && tail -n 100 "$trace" | grep -E '^[0-9]{13} bridge '
            done
        } 2>/dev/null | sort -sn | tail -n 180
        section "LATEST VIEWPORT (last published, may be stale)"
        awk 'NR == 1 && $1 == "mobile" && $2 ~ /^[0-9]+$/ && $3 ~ /^[0-9]+$/ {
            print "mobile_target: " $2 "x" $3
        }' /tmp/studio-droid-mode
        grep -E '^(screen|crop|behind|ui|play|testing|loading|script|reopening) ([0-9 -]+( dialog)?|off|dialog)$' /tmp/studio-droid-crop || true

        section "WINDOW HELPER LOG (fill.py)"
        if [ -f /tmp/studio-droid-fill.log ]; then
            tail -n 50 /tmp/studio-droid-fill.log 2>/dev/null
        else
            echo "(no /tmp/studio-droid-fill.log)"
        fi

        section "STUDIO GRAPHICS / HANG / TOUCH LOG EXCERPT"
        python3 -I - "$prefix" <<'PY'
import os
import re
import stat
import sys

logs_dir = os.path.join(sys.argv[1], "drive_c/users/user/AppData/Local/Roblox/logs")
last_path = "/root/.studio-droid-panvk-last"
session_path = "/root/.studio-droid-panvk-session"
start_path = "/root/.studio-droid-panvk-start"
MAX_SCAN = 262144
MAX_COUNTER = 999999

def regular_stat(path):
    try:
        st = os.lstat(path)
    except OSError:
        return None
    if not stat.S_ISREG(st.st_mode):
        return None
    return st

def read_small(path, limit):
    st = regular_stat(path)
    if st is None:
        return None, None
    flags = os.O_RDONLY | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(path, flags)
    except OSError:
        return None, None
    try:
        with os.fdopen(fd, "rb") as f:
            if not stat.S_ISREG(os.fstat(f.fileno()).st_mode):
                return None, None
            return f.read(limit), st
    except OSError:
        return None, None

def read_tail(path, limit):
    st = regular_stat(path)
    if st is None:
        return None, None
    flags = os.O_RDONLY | getattr(os, "O_CLOEXEC", 0) | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(path, flags)
    except OSError:
        return None, None
    try:
        with os.fdopen(fd, "rb") as f:
            fst = os.fstat(f.fileno())
            if not stat.S_ISREG(fst.st_mode):
                return None, None
            size = fst.st_size
            start = max(0, size - limit)
            if start:
                f.seek(start)
            return f.read(limit), size
    except OSError:
        return None, None

def list_studio_logs():
    logs = []
    try:
        with os.scandir(logs_dir) as it:
            for entry in it:
                name = entry.name
                if not (name.endswith("_last.log") and "_Studio_" in name):
                    continue
                try:
                    st = entry.stat(follow_symlinks=False)
                except OSError:
                    continue
                if not stat.S_ISREG(st.st_mode):
                    continue
                logs.append((entry.path, st.st_mtime_ns))
    except OSError:
        return []
    return logs

last_data, last_st = read_small(last_path, 32)
result = last_data.decode("ascii", "ignore").strip() if last_data is not None else "unknown"
if result not in ("selected", "disabled", "unsupported", "recovery", "signin-software") and not (
        result.startswith("failed-") and result[7:].isascii() and result[7:].isdigit() and len(result) <= 10):
    result = "unknown"

source = "unavailable"
reason = "no-log"
selected = None
logs = list_studio_logs()

if result == "recovery":
    # A recovery launch hides the failed hardware Studio's log behind the
    # newer software-session log. Select only one log inside the bounded
    # interval between hardware launch and recovery start; otherwise fail
    # closed and emit no fields from either session.
    reason = "missing-anchor"
    session_data, session_st = read_small(session_path, 64)
    session = session_data.strip() if session_data is not None else None
    session_valid = bool(session and re.fullmatch(
        rb"preparing|running|clean|requested-stop|normal-shutdown|exit-[0-9]{1,3}", session))
    is_exit = bool(session and (
        session in (b"clean", b"normal-shutdown", b"requested-stop") or
        re.fullmatch(rb"exit-[0-9]{1,3}", session)))
    is_running = session == b"running"
    if last_st is None:
        reason = "missing-anchor"
    elif session_st is None or not session_valid:
        reason = "invalid-anchor"
    elif session_st.st_mtime_ns > last_st.st_mtime_ns:
        reason = "stale"
    elif session == b"preparing":
        reason = "no-launch"
    else:
        recovery_ns = last_st.st_mtime_ns
        session_ns = session_st.st_mtime_ns
        start_st = regular_stat(start_path)
        lower = None
        if start_st is not None:
            start_ns = start_st.st_mtime_ns
            if start_ns > recovery_ns or (is_exit and start_ns > session_ns):
                reason = "stale"
            else:
                lower = max(start_ns, session_ns) if is_running else start_ns
        elif os.path.lexists(start_path):
            reason = "invalid-anchor"
        elif is_running:
            # No durable start marker: a running session file was written
            # just before Wine, so its mtime is the launch floor.
            lower = session_ns
        else:
            # With an exit record the session mtime is the exit, not launch.
            # Without a launch marker there is no safe lower bound.
            reason = "missing-anchor"

        if lower is not None:
            candidates = []
            for path, mtime_ns in logs:
                if mtime_ns < lower or mtime_ns >= recovery_ns:
                    continue
                if is_exit and mtime_ns > session_ns:
                    continue
                candidates.append((path, mtime_ns))
            if len(candidates) == 1:
                selected = candidates[0][0]
                source = "previous-hardware"
                reason = "selected"
            elif len(candidates) > 1:
                reason = "ambiguous"
            elif logs:
                reason = "stale"
            else:
                reason = "no-log"
else:
    if logs:
        selected = max(logs, key=lambda item: (item[1], item[0]))[0]
        source = "current"
        reason = "selected"

if source == "unavailable":
    print("studio_log_source: unavailable")
    print("studio_log_reason: %s" % reason)
    raise SystemExit(0)

data, file_size = read_tail(selected, MAX_SCAN)
if data is None:
    print("studio_log_source: unavailable")
    print("studio_log_reason: unreadable")
    raise SystemExit(0)

lines = data.splitlines()
print("studio_log_source: %s" % source)
print("studio_log_reason: selected")
print("studio_log_bytes: %d" % min(file_size, 999999999))
print("studio_log_scan_bytes: %d" % len(data))

def bounded_count(pattern, flags=0):
    rx = re.compile(pattern, flags)
    return min(sum(1 for line in lines if rx.search(line)), MAX_COUNTER)

hang_detected = bounded_count(rb"\[FLog::StudioHangMonitor\]\s+Hang Detected")
hang_progress = bounded_count(rb"\[FLog::StudioHangMonitor\]\s+Hang In Progress")
hang_cleared = bounded_count(rb"\[FLog::StudioHangMonitor\]\s+Hang (?:Ended|Resolved|Recovered|Cleared)")
normal_exit = bounded_count(rb"About to normally exit the main event loop\.")
warning_lines = bounded_count(rb"(?i)\bWarning\b")
error_term = re.compile(
    rb"(?i)\b(?:error|failed|failure|invalid|unsupported|device[_ ]lost|"
    rb"out of (?:host |device )?memory|crash(?:ed)?|fatal)\b")
graphics_terms = (b"flog::graphics", b"creategraphicsengine", b"vulkan", b"swapchain", b"direct3d")
graphics_errors = min(sum(1 for line in lines
                          if any(term in line.lower() for term in graphics_terms) and error_term.search(line)),
                      MAX_COUNTER)
vulkan_errors = min(sum(1 for line in lines
                        if b"vulkan" in line.lower() and error_term.search(line)), MAX_COUNTER)
swapchain_errors = min(sum(1 for line in lines
                           if b"swapchain" in line.lower() and error_term.search(line)), MAX_COUNTER)
crash_markers = bounded_count(
    rb"Unhandled exception|Access violation|STATUS_ACCESS_VIOLATION|"
    rb"Fatal error|Crash detected", re.IGNORECASE)
minimum_requirements = bounded_count(
    rb"(?i)minimum requirements|does not meet the minimum|incompatible gpu|unsupported gpu")
script_errors = bounded_count(rb"(?i)is not a valid member|Stack Begin|Script Error")
touch_lines = bounded_count(rb"StudioDroidTouch")

graphics_mode = None
render_target = None
target_resizes = 0
for line in lines:
    line = line.rstrip(b"\r")
    match = re.fullmatch(
        rb".*\[FLog::CreateGraphicsEngine\] Using graphics mode [0-9]+-(Vulkan|Direct3D11|OpenGL)\s*",
        line)
    if match:
        graphics_mode = match.group(1).decode("ascii")
        render_target = None
    match = re.fullmatch(
        rb".*\[FLog::Graphics\] SceneManager: resizing main targets to ([0-9]{1,5})x([0-9]{1,5})\s*",
        line)
    if match:
        width = int(match.group(1))
        height = int(match.group(2))
        if 0 < width <= 65535 and 0 < height <= 65535:
            render_target = "%dx%d" % (width, height)
            target_resizes = min(target_resizes + 1, MAX_COUNTER)

# Only parsed counters and known enum values leave the device; raw Studio log
# text (including FLog payloads that can contain private data) is never printed.
# Add future SEH/WSI fields here as bounded numeric or fixed-enum allowlists.
print("studio_hangs: detected=%d in_progress=%d" % (hang_detected, hang_progress))
print("studio_hang_cleared: %d" % hang_cleared)
print("studio_normal_exit: %s" % ("yes" if normal_exit else "no"))
if graphics_mode is not None:
    print("studio_graphics: %s" % graphics_mode)
if render_target is not None:
    print("studio_render_target: %s" % render_target)
print("studio_target_resizes: %d" % target_resizes)
print("studio_graphics_errors: %d" % graphics_errors)
print("studio_vulkan_errors: %d" % vulkan_errors)
print("studio_swapchain_errors: %d" % swapchain_errors)
# Which error, without the log's own words: Vulkan's names, or its codes.
VK_RESULTS = {
    -1: "OUT_OF_HOST_MEMORY", -2: "OUT_OF_DEVICE_MEMORY", -3: "INITIALIZATION_FAILED",
    -4: "DEVICE_LOST", -5: "MEMORY_MAP_FAILED", -7: "EXTENSION_NOT_PRESENT",
    -8: "FEATURE_NOT_PRESENT", -11: "FORMAT_NOT_SUPPORTED", -13: "UNKNOWN",
    -1000000000: "SURFACE_LOST_KHR", -1000000001: "NATIVE_WINDOW_IN_USE_KHR",
    -1000001004: "OUT_OF_DATE_KHR", 1000001003: "SUBOPTIMAL_KHR", 2: "TIMEOUT", 1: "NOT_READY"}
names = {("VK_" if code > 0 else "VK_ERROR_") + name: name for code, name in VK_RESULTS.items()}
kinds = {}
for line in lines:
    if b"swapchain" not in line.lower() or not error_term.search(line):
        continue
    found = [names[word] for word in re.findall(r"VK_[A-Z_]+", line.decode("ascii", "ignore")) if word in names]
    found = found or [VK_RESULTS[int(code)] for code in re.findall(rb"(?<![\w.-])-?[0-9]{1,10}(?![\w.])", line)
                      if int(code) in VK_RESULTS and (int(code) < 0 or int(code) > 1000)]
    kind = found[0] if found else "unrecognized"
    kinds[kind] = min(kinds.get(kind, 0) + 1, MAX_COUNTER)
for kind in sorted(kinds):
    print("studio_swapchain_error: %s=%d" % (kind, kinds[kind]))
print("studio_crash_markers: %d" % crash_markers)
print("studio_minimum_requirements: %d" % minimum_requirements)
print("studio_script_errors: %d" % script_errors)
print("studio_touch_log_lines: %d" % touch_lines)
print("studio_warning_lines: %d" % warning_lines)
PY
        echo ""
        echo "=== INPUT & CAMERA DIAGNOSTICS ==="
        python3 - <<'PY' 2>/dev/null || true
import json, os, stat, time

def read_json_regular(path, limit=65536):
    try:
        st = os.lstat(path)
        if not stat.S_ISREG(st.st_mode) or st.st_size <= 0 or st.st_size > limit:
            return None, None
        with open(path, "rb") as f:
            data = json.loads(f.read(limit).decode("utf-8"))
        return (data if isinstance(data, dict) else None), st.st_mtime
    except Exception:
        return None, None

inp, inp_mtime = read_json_regular("/tmp/studio-droid-input")
if inp is not None:
    mode = inp.get("mode") if inp.get("mode") in ("edit", "play") else "unknown"
    view = inp.get("view") if inp.get("view") in ("Client", "Server") else "unknown"
    blocks = len(inp["blocks"]) if isinstance(inp.get("blocks"), list) else 0
    grips = len(inp["grips"]) if isinstance(inp.get("grips"), list) else 0
    age = max(0, min(999999, int(time.time() - inp_mtime))) if inp_mtime else 0
    print("input_profile: mode=%s view=%s ready=%d camera=%d menu=%d terrain=%d blocks=%d grips=%d age_s=%d" % (
        mode, view,
        1 if inp.get("ready") is True else 0,
        1 if inp.get("camera") is True else 0,
        1 if inp.get("menu") is True else 0,
        1 if inp.get("terrain") is True else 0,
        min(blocks, 9999), min(grips, 9999), age))

diag, diag_mtime = read_json_regular("/tmp/studio-droid-control-diag.json")
if diag is not None:
    BRIDGE_KEYS = (
        "submit_ok", "submit_409", "look_in", "move_in", "editor_out",
        "editor_look_out", "expiries", "redraws", "ws_open", "ws_close",
        "ws_send_fail", "layout_pub")
    PLUGIN_KEYS = (
        "dev_switches", "dev_restores", "cam_jumps", "cam_sky_jumps",
        "cam_swaps", "cam_last_jump_pitch", "cam_last_jump_cfg",
        "look_applied", "stick_applied", "ws_msgs", "http_polls",
        "redraws", "hb_ticks")
    b = diag.get("bridge") if isinstance(diag.get("bridge"), dict) else {}
    p = diag.get("plugin") if isinstance(diag.get("plugin"), dict) else {}
    b_parts = ["%s=%d" % (k, max(-1000, min(999999999, int(b[k]))))
               for k in BRIDGE_KEYS if isinstance(b.get(k), int) and not isinstance(b.get(k), bool)]
    p_parts = ["%s=%d" % (k, max(-1000, min(999999999, int(p[k]))))
               for k in PLUGIN_KEYS if isinstance(p.get(k), int) and not isinstance(p.get(k), bool)]
    age = max(0, min(999999, int(time.time() - diag_mtime))) if diag_mtime else 0
    if b_parts:
        print("input_bridge: %s age_s=%d" % (" ".join(b_parts), age))
    if p_parts:
        print("input_plugin: %s" % " ".join(p_parts))
PY
    } 2>/dev/null | save_report || fail

    export_dir=/tmp/void-studio-export
    [ ! -L "$export_dir" ] && mkdir -p "$export_dir" || fail
    tmp_export=$(mktemp "$export_dir/void-studio-debug-$stamp-XXXXXXXX.txt") || fail
    if ! cp -- "$OUT" "$tmp_export" || [ ! -f "$tmp_export" ] || [ ! -s "$tmp_export" ] ||
            [ ! -r "$tmp_export" ] || [ -L "$tmp_export" ]; then
        rm -f -- "$tmp_export"
        fail
    fi
    echo "[void-studio] Debug report saved. Review it before sharing."
    echo "[void-studio] export: $tmp_export"
    if [ "$PRINT" = 1 ]; then cat -- "$OUT" || fail; fi
}

run_via_adb() {
    if ! command -v adb >/dev/null 2>&1; then
        echo "Error: run this inside Void Studio's built-in Terminal, or install 'adb' on your computer." >&2
        exit 1
    fi
    if ! adb get-state >/dev/null 2>&1; then
        echo "Error: no Android device/emulator connected via adb (check 'adb devices')." >&2
        exit 1
    fi
    if [ "$PERF_ONLY" = 1 ]; then
        emit_adb_perf() {
            echo "Void Studio Performance Snapshot (adb)"
            echo "Generated: $(date -u '+%Y-%m-%d %H:%M:%S UTC' 2>/dev/null || date)"
            echo "device: $(adb shell getprop ro.product.manufacturer 2>/dev/null | tr -d '\r') $(adb shell getprop ro.product.model 2>/dev/null | tr -d '\r') (Android $(adb shell getprop ro.build.version.release 2>/dev/null | tr -d '\r'), soc=$(adb shell getprop ro.soc.model 2>/dev/null | tr -d '\r'))"
            section "PERFORMANCE (FPS & MEMORY)"
            collect_performance_adb
        }
        if [ -n "$OUT" ]; then
            emit_adb_perf 2>/dev/null | save_report || fail
            cat -- "$OUT" || fail
        else
            emit_adb_perf 2>/dev/null | redact_stream || fail
        fi
        return
    fi

    [ -n "$OUT" ] || OUT="./void-studio-debug-${stamp}.txt"

    {
        echo "Void Studio Debug & Performance Report (adb)"
        echo "Generated: $(date -u '+%Y-%m-%d %H:%M:%S UTC' 2>/dev/null || date)"

        section "DEVICE"
        adb shell 'for p in ro.product.manufacturer ro.product.model ro.build.version.release ro.build.version.sdk \
            ro.vendor.build.version.sdk ro.product.first_api_level ro.hardware ro.hardware.chipname \
            ro.board.platform ro.soc.manufacturer ro.soc.model ro.vendor.mediatek.platform ro.mediatek.platform \
            ro.hardware.egl ro.hardware.vulkan ro.gfx.driver.0 ro.gfx.driver.1 ro.opengles.version \
            ro.product.cpu.abilist ro.product.cpu.abilist64 ro.product.cpu.abilist32 ro.config.low_ram; do
            v=$(getprop "$p" 2>/dev/null)
            [ -n "$v" ] && printf "%s=%s\n" "$p" "$v"
        done
        printf "kernel=%s\n" "$(uname -rm 2>/dev/null)"
        printf "page_size_bytes=%s\n" "$(getconf PAGESIZE 2>/dev/null || echo unknown)"
        printf "selinux=%s\n" "$(getenforce 2>/dev/null || echo unknown)"
        wm size 2>/dev/null
        wm density 2>/dev/null' 2>/dev/null | tr -d '\r'

        section "ANDROID GPU & VULKAN"
        echo "surfaceflinger_gles:"
        adb shell dumpsys SurfaceFlinger 2>/dev/null | tr -d '\r' | grep -m 3 '^GLES:' | sed 's/^/  /' || true
        echo "vulkan_features:"
        adb shell pm list features 2>/dev/null | tr -d '\r' | grep -E 'vulkan|opengles' | sort | sed 's/^/  /' || true
        adb shell cmd gpu vkjson 2>/dev/null | python3 -I -c '
import json, sys
try:
    d = json.loads(sys.stdin.read())
except Exception:
    sys.exit(0)
devs = d.get("devices") if isinstance(d, dict) else None
if not isinstance(devs, list):
    sys.exit(0)
print("native_vulkan_devices:")
for dev in devs[:4]:
    p = dev.get("properties", {}) if isinstance(dev, dict) else {}
    api = p.get("apiVersion", 0)
    api_s = "%d.%d.%d" % ((api >> 22) & 0x7f, (api >> 12) & 0x3ff, api & 0xfff) if isinstance(api, int) else str(api)
    print("  name=%s type=%s vendor=0x%x device=0x%x api=%s driver=%s" % (
        str(p.get("deviceName", "?"))[:80], p.get("deviceType", "?"),
        int(p.get("vendorID", 0) or 0), int(p.get("deviceID", 0) or 0),
        api_s, p.get("driverVersion", "?")))
' 2>/dev/null || true

        section "APP PACKAGE"
        adb shell dumpsys package player.studiodroid 2>/dev/null | grep -E 'versionCode|versionName' | head -n 5

        section "MEMORY & STORAGE"
        adb shell grep -E "'^(MemTotal|MemAvailable|SwapTotal|SwapFree):'" /proc/meminfo 2>/dev/null | tr -d '\r'
        adb shell df -h /data 2>/dev/null | tr -d '\r'
        adb shell dumpsys meminfo player.studiodroid 2>/dev/null | head -n 35 | tr -d '\r'

        section "PERFORMANCE (FPS & MEMORY)"
        collect_performance_adb

        section "XLORIE / RENDERER PROBE"
        adb logcat -d -v time -s gles-renderer:V Xlorie:V LorieNative:W 2>/dev/null | tr -d '\r' | \
            grep -E 'Xlorie: probing|Initialized EGL|AHardwareBuffer|legacy drawing|relock|offloaded|GPU fence|broken pixels|not coherent' | tail -n 30 || true

        section "RENDERER (Unix milliseconds)"
        adb logcat -d -v epoch -s LorieNative:I 2>/dev/null | renderer_windows

        section "PLAY / STOP (Android overlay)"
        adb logcat -d -v time -s StudioDroid:I 2>/dev/null | grep -F 'PlayTrace ' | tail -n 80 || true

        section "LOGCAT (VOID STUDIO / DISPLAY / CRASHES)"
        adb logcat -d -v time -t 250 -s StudioDroid:V gles-renderer:V Xlorie:V LorieNative:W AndroidRuntime:E libc:F 2>/dev/null | tr -d '\r'
    } 2>/dev/null | save_report || fail

    echo "[void-studio] ADB debug report saved. Review it before sharing."
    echo "[void-studio] For full Wine/Vulkan/Studio logs too, run ./debug-void-studio.sh inside Void Studio's built-in Terminal."
    if [ "$PRINT" = 1 ]; then cat -- "$OUT" || fail; fi
}

command -v python3 >/dev/null 2>&1 || fail
if [ -d /opt/studio-droid/scripts ]; then
    run_in_rootfs
else
    run_via_adb
fi
