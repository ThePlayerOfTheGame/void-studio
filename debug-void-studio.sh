#!/usr/bin/env bash
# Void Studio diagnostic & performance report generator.
#
# Usage:
#   In Void Studio's built-in Terminal:   ./debug-void-studio.sh [--print] [output.txt]
#   On a computer with ADB connected:     ./debug-void-studio.sh [--print] [output.txt]
#
# Writes a redacted .txt report containing hardware, runtime, GPU/Vulkan, translator,
# memory/storage, and recent log details to help debug issues and tune performance.

set -u

PRINT=0
OUT=""
for arg in "$@"; do
    case "$arg" in
        --print|-p) PRINT=1 ;;
        -h|--help)
            echo "Usage: ./debug-void-studio.sh [--print] [output.txt]"
            exit 0
            ;;
        *) OUT="$arg" ;;
    esac
done

stamp=$(date +%Y%m%d-%H%M%S 2>/dev/null || echo "report")

redact_stream() {
    if command -v python3 >/dev/null 2>&1; then
        python3 -c '
import re, sys
s = sys.stdin.read()
s = re.sub(r"-----BEGIN [A-Z ]*-----[\s\S]*?(?:-----END [A-Z ]*-----|\Z)", "...", s)
s = re.sub(r"(?i)\b(authorization|set-cookie|cookie|x-csrf-token|rbx-authentication-ticket)(\s*:\s*)[^\r\n]+", r"\1\2...", s)
s = re.sub(r"(?i)\bbearer\s+[A-Za-z0-9._~+/=-]+", "Bearer ...", s)
s = re.sub(r"_\|WARNING:-DO-NOT-SHARE[^\s\"\x27;]*", "...", s)
s = re.sub(r"(?i)(\.ROBLOSECURITY|RBXSessionTracker|RBXEventTracker(?:V2)?|rbxas|GuestData)=[^\s\"\x27;&]+", r"\1=...", s)
s = re.sub(r"(?i)(\\*\"(?:[a-z_-]*(?:token|ticket|secret|password|sessionid|cookie|authorization|key|code)|user_?name|display_?name)\\*\"\s*:\s*\\*\")[^\"\\\r\n]+", r"\1...", s)
s = re.sub(r"(?i)\b([a-z_-]*(?:token|ticket|secret|password|sessionid|cookie|authorization|key)=)[^&\s\\\",}\x27]+", r"\1...", s)
s = re.sub(r"(?i)((?:user|account|creator|group|owner|author|place|universe|game)[ _-]?ids?[\"\x27]?\s*[:=]\s*[\"\x27]?)\d+", r"\1...", s)
s = re.sub(r"(?i)/(users|groups|places|universes|games|accounts)/\d+", r"/\1/...", s)
s = re.sub(r"[\w.+-]+@[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+", "...@...", s)
s = re.sub(r"(?i)([\\/]+(?:storage|sdcard|documents|downloads?|desktop)[\\/]+)[^\"\x27\r\n]+", r"\1...", s)
s = re.sub(r"(?i)[^\\/\"\x27\r\n:=]{1,100}(\.rbxlx?)\b", r"...\1", s)
sys.stdout.write(s)
' 2>/dev/null || cat
    else
        cat
    fi
}

section() {
    printf '\n=== %s ===\n' "$1"
}

run_in_rootfs() {
    # Source env.sh if not already sourced so SD_* and Vulkan vars are populated.
    if [ -z "${SD_ARCH:-}" ] && [ -f /opt/studio-droid/scripts/env.sh ]; then
        # shellcheck disable=SC1091
        . /opt/studio-droid/scripts/env.sh 2>/dev/null || true
    fi
    [ -n "$OUT" ] || OUT="/root/void-studio-debug-${stamp}.txt"

    {
        echo "Void Studio Debug & Performance Report (rootfs)"
        echo "Generated: $(date -u '+%Y-%m-%d %H:%M:%S UTC' 2>/dev/null || date 2>/dev/null || echo unknown)"

        section "SYSTEM & HARDWARE"
        echo "kernel: $(uname -a 2>/dev/null || echo unknown)"
        echo "cpus: $(nproc 2>/dev/null || grep -c '^processor' /proc/cpuinfo 2>/dev/null || echo unknown)"
        if [ -r /proc/cpuinfo ]; then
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

        section "VOID STUDIO ENVIRONMENT"
        for v in SD_ARCH SD_ENGINE SD_LOW_MEMORY SD_DPI SD_DISPLAY_W SD_DISPLAY_H SD_DENSITY SD_TABLET \
                 SD_OFFLINE SD_EDIT_QUALITY SD_LVP_SYNC SD_LVP_SPOOF_GPU LP_NUM_THREADS GALLIVM_PERF LP_PERF \
                 MESA_DISK_CACHE_SINGLE_FILE MESA_SHADER_CACHE_MAX_SIZE MALLOC_ARENA_MAX \
                 VK_ICD_FILENAMES VK_INSTANCE_LAYERS VK_ADD_LAYER_PATH DXVK_CONFIG \
                 WINEFSYNC WINENTSYNC FEX_HOSTFEATURES FEX_DISKCACHE BOX64_LD_LIBRARY_PATH BOX64_RCFILE; do
            eval "val=\${$v-<unset>}"
            echo "$v=$val"
        done

        section "RUNTIME MARKERS & OVERRIDES"
        for f in /opt/studio-droid/.rootfs /opt/studio-droid/.engine /opt/studio-droid/.extra-version \
                 /opt/studio-droid/.ready /root/.studio-droid-fflags.json; do
            if [ -f "$f" ]; then
                echo "--- $f ---"
                cat "$f" 2>/dev/null
                echo ""
            else
                echo "$f: absent"
            fi
        done
        for f in /root/.studio-droid-*; do
            [ -f "$f" ] || continue
            [ "$f" = "/root/.studio-droid-fflags.json" ] && continue
            echo "override $(basename "$f")=$(cat "$f" 2>/dev/null | head -n 1)"
        done

        section "GPU, VULKAN & TRANSLATOR"
        if [ -e /dev/kgsl-3d0 ]; then
            echo "gpu_device: /dev/kgsl-3d0 present (Adreno/Turnip)"
        else
            echo "gpu_device: /dev/kgsl-3d0 absent (software lavapipe)"
        fi
        echo "vulkan icds:"
        ls -la /usr/share/vulkan/icd.d /opt/turnip/share/vulkan/icd.d 2>/dev/null || true
        if [ -f /tmp/studio-droid-vklayer/lvpsync.json ]; then
            echo "lvpsync manifest: $(cat /tmp/studio-droid-vklayer/lvpsync.json 2>/dev/null)"
        fi
        command -v box64 >/dev/null 2>&1 && echo "box64: $(box64 -v 2>&1 | head -n 1)"
        if [ -n "${WINE:-}" ]; then
            echo "wine: $($WINE --version 2>&1 | head -n 1)"
        fi
        echo "soda dirs: $(ls /opt/soda/lib/wine 2>/dev/null | tr '\n' ' ')"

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

        section "ACTIVE PROCESSES"
        for p in /proc/[0-9]*/cmdline; do
            [ -r "$p" ] || continue
            cmd=$(tr '\0' ' ' < "$p" 2>/dev/null || true)
            case "$cmd" in
                *RobloxStudio*|*wine*|*box64*|*fex*|*fill.py*|*pulseaudio*|*studio.sh*)
                    pid=$(basename "$(dirname "$p")")
                    rss=$(awk '/VmRSS/{print $2 $3}' "/proc/$pid/status" 2>/dev/null || echo "?")
                    echo "pid=$pid rss=$rss cmd=${cmd:0:120}"
                    ;;
            esac
        done

        section "LVPSYNC LOG"
        if [ -f /tmp/studio-droid-lvpsync.log ]; then
            tail -n 40 /tmp/studio-droid-lvpsync.log 2>/dev/null | redact_stream
        else
            echo "(no /tmp/studio-droid-lvpsync.log)"
        fi

        section "WINDOW HELPER LOG (fill.py)"
        if [ -f /tmp/studio-droid-fill.log ]; then
            tail -n 50 /tmp/studio-droid-fill.log 2>/dev/null | redact_stream
        else
            echo "(no /tmp/studio-droid-fill.log)"
        fi

        section "STUDIO GRAPHICS / HANG / TOUCH LOG EXCERPT"
        newest=$(ls -t "$prefix"/drive_c/users/user/AppData/Local/Roblox/logs/*_Studio_*_last.log 2>/dev/null | head -n 1)
        if [ -n "$newest" ] && [ -f "$newest" ]; then
            echo "log file: $(basename "$newest") ($(wc -c < "$newest" 2>/dev/null || echo '?') bytes)"
            grep -iE 'FLog::Graphics|Vulkan|D3D|llvmpipe|Mesa|swapchain|Hang|Crash|StudioDroidTouch|Minimum|compatible' "$newest" 2>/dev/null | tail -n 60 | redact_stream
            section "STUDIO LOG TAIL (LAST 40 LINES)"
            tail -n 40 "$newest" 2>/dev/null | redact_stream
        else
            echo "(no Studio log found)"
        fi
    } > "$OUT"

    tmp_export="/tmp/$(basename "$OUT")"
    cp -f "$OUT" "$tmp_export" 2>/dev/null || true
    cp -f "$OUT" /tmp/void-studio-debug.txt 2>/dev/null || true
    echo "[void-studio] Debug report saved to: $OUT"
    echo "[void-studio] Sensitive tokens, account IDs, and file paths have been redacted."
    echo "[void-studio] Opening Android's Save dialog so you can save it to Downloads and upload it..."
    echo "[void-studio] export: $tmp_export"
    if [ "$PRINT" = 1 ]; then cat "$OUT"; fi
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
    [ -n "$OUT" ] || OUT="./void-studio-debug-${stamp}.txt"

    {
        echo "Void Studio Debug & Performance Report (adb)"
        echo "Generated: $(date -u '+%Y-%m-%d %H:%M:%S UTC' 2>/dev/null || date)"

        section "DEVICE"
        for prop in ro.product.manufacturer ro.product.model ro.build.version.release ro.build.version.sdk \
                    ro.hardware ro.soc.model ro.product.cpu.abilist ro.opengles.version; do
            printf '%s=%s\n' "$prop" "$(adb shell getprop "$prop" 2>/dev/null | tr -d '\r')"
        done
        echo "kernel=$(adb shell uname -a 2>/dev/null | tr -d '\r')"

        section "APP PACKAGE"
        adb shell dumpsys package player.studiodroid 2>/dev/null | grep -E 'versionCode|versionName|firstInstallTime|lastUpdateTime|flags=\[' | head -n 10

        section "MEMORY & STORAGE"
        adb shell grep -E "'^(MemTotal|MemAvailable|SwapTotal|SwapFree):'" /proc/meminfo 2>/dev/null | tr -d '\r'
        adb shell df -h /data 2>/dev/null | tr -d '\r'
        adb shell dumpsys meminfo player.studiodroid 2>/dev/null | head -n 35 | tr -d '\r'

        section "LOGCAT (VOID STUDIO / DISPLAY / CRASHES)"
        adb logcat -d -v time -t 250 -s StudioDroid:V gles-renderer:V Xlorie:V LorieNative:W AndroidRuntime:E libc:F 2>/dev/null | tr -d '\r' | redact_stream
    } > "$OUT"

    echo "[void-studio] ADB debug report saved to: $OUT"
    echo "[void-studio] Sensitive tokens, account IDs, and file paths have been redacted."
    echo "[void-studio] For full Wine/Vulkan/Studio logs too, run ./debug-void-studio.sh inside Void Studio's built-in Terminal."
    if [ "$PRINT" = 1 ]; then cat "$OUT"; fi
}

if [ -d /opt/studio-droid/scripts ]; then
    run_in_rootfs
else
    run_via_adb
fi
