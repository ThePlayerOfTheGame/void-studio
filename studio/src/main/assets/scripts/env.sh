# Sourced inside the app's PRoot rootfs by every Void Studio script.
# The app passes SD_ARCH (x86_64 or aarch64) and SD_ENGINE (native, box64 or fex).

export HOME=/root USER=user LOGNAME=user LANG=C.UTF-8 TERM=xterm TMPDIR=/tmp
export PATH=/opt/soda/bin:/usr/local/bin:/usr/bin
export DISPLAY=:0
# Wine (winepulse) and the app's audio reader use the PulseAudio server studio.sh starts (studio-droid.pa).
export PULSE_SERVER=unix:/tmp/pulse/native PULSE_RUNTIME_PATH=/tmp/pulse
export PULSE_CLIENTCONFIG=/opt/studio-droid/scripts/pulse-client.conf
# Wine's stream asks for ~10 ms periods, a ~13 ms buffer. Under FEX and PRoot Studio's audio thread misses that
# several times a second (POCO F1 play test, 2026-11-14: ~6 underruns/s), and every miss is a gap in the sound:
# the crackle. libpulse reads PULSE_LATENCY_MSEC for each stream it opens, so winepulse gets a bigger buffer
# (Proton's usual crackle fix). studio.sh audio clears it: parec sets its own latency.
export PULSE_LATENCY_MSEC=60
export WINEPREFIX=/root/prefix WINEARCH=win64 WINEDEBUG=${WINEDEBUG:--all}
# No .NET: Studio imports no mscoree, and wine-mono cost 330 MB of the prefix (plus a slow install
# in wineboot) on every phone. Disabling mscoree is also what stops wineboot from installing it.
export WINEDLLOVERRIDES="mscoree="
# Wine's fast sync: fsync needs futex_waitv (Linux 5.16+), ntsync /dev/ntsync (6.14+); most phone kernels have
# neither, and Wine's server-side sync works everywhere. winesync.py finds out once per kernel (cached; it also
# checks that a futex in /dev/shm crosses PRoot's processes) and the fastest one there is used. SD_WINEFSYNC /
# SD_WINENTSYNC (0/1) or a file /root/.studio-droid-winesync ("none", "fsync" or "ntsync") decide instead.
# Not under box64 (its x86-64 Wine's system calls go through box64's own table). (Soda 11, like Proton 10 and
# later, has no esync any more.)
export WINEESYNC=0 WINEFSYNC=0 WINENTSYNC=0
if [ -n "${SD_WINEFSYNC+x}${SD_WINENTSYNC+x}" ]; then
    export WINEFSYNC=${SD_WINEFSYNC:-0} WINENTSYNC=${SD_WINENTSYNC:-0}
elif [ "${SD_ENGINE:-}" != box64 ]; then
    winesync=
    if [ -f /root/.studio-droid-winesync ]; then
        read -r winesync < /root/.studio-droid-winesync || true
    elif command -v python3 >/dev/null 2>&1; then
        # The app passes the kernel release (SD_KERNEL): Android's SELinux denies apps /proc/sys/kernel/osrelease.
        # (read, not uname/head, without it: env.sh is sourced by every script, and each fork is a PRoot process
        # start.) Key version 2 and the /dev/shm mark: phones that cached "none" before the app bound /dev/shm
        # (fsync's shared memory) ask again.
        osrelease=${SD_KERNEL:-}
        [ -n "$osrelease" ] || { read -r osrelease 2>/dev/null < /proc/sys/kernel/osrelease || osrelease=; }
        shm=
        [ -d /dev/shm ] && shm=shm
        key="2 $osrelease ${SD_ENGINE:-native} $shm"
        cache=/root/.cache/studio-droid-winesync
        { read -r cached_key; read -r winesync; } 2>/dev/null < "$cache" || cached_key=
        if [ "$cached_key" != "$key" ]; then
            winesync=$(timeout 10 python3 /opt/studio-droid/scripts/winesync.py 2>/dev/null) || winesync=
            case "$winesync" in
                none|fsync|ntsync) mkdir -p /root/.cache && printf '%s\n%s\n' "$key" "$winesync" > "$cache" ;;
                *) winesync= ;;   # not cached: asked again next time
            esac
        fi
    fi
    case "$winesync" in
        ntsync) export WINENTSYNC=1 ;;
        fsync) export WINEFSYNC=1 ;;
    esac
fi
# Proton-based Soda names windows steam_app_<id> when this is set (and warns without it).
export SteamGameId=robloxstudio
# Studio's sign-in page is WebView2 (Edge). Its GPU process dies on software or translated
# Direct3D here ("WebView2 process ended unexpectedly"), so let it draw on the CPU. Its GPU, audio and storage
# services run inside the browser process instead of one more translated process each (on every phone; under
# 6 GB more, below).
export WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS="${WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS---in-process-gpu --disable-gpu --disable-gpu-compositing --disable-features=AudioServiceOutOfProcess,StorageServiceOutOfProcess}"
# Wine's touch-keyboard helper tabtip.exe held 85-140 MB for nothing: the phone's own keyboard is used.
# winemenubuilder.exe spawns background menu/icon sync processes unnecessary on Android.
# winedbg.exe is disabled so a crash does not spawn a hanging debugger process under FEX/PRoot.
# spoolsv.exe (print spooler) is unused on Android.
WINEDLLOVERRIDES="$WINEDLLOVERRIDES;tabtip.exe=d;winemenubuilder.exe=d;winedbg.exe=d;spoolsv.exe=d"
# Where setup put Microsoft's Fixed Version WebView2 (on ARM, where its usual 32-bit installer
# cannot run): WebView2's loader uses this folder instead of an installed runtime.
for d in "$WINEPREFIX"/drive_c/webview2/*/msedgewebview2.exe; do
    [ -f "$d" ] && export WEBVIEW2_BROWSER_EXECUTABLE_FOLDER="C:\\webview2\\$(basename "$(dirname "$d")")"
done

# Low-memory phones: bound GPU allocations and glibc arenas instead of letting DXVK and Wine
# reserve for the desktop-sized surfaces they were configured with.
# DXVK_CONFIG entries are separated by ";" (a "," made the whole value one unknown option).
# Fast camera turns tore. The cause is the GPU driver, not the present mode as such: Turnip on kgsl
# has no implicit sync, and Mesa's X11 presentation only waits for a frame's rendering fence before
# handing it to the X server in MAILBOX mode (x11_needs_wait_for_fences in wsi_common_x11.c). In
# FIFO and IMMEDIATE the X server copies the frame while the GPU may still be drawing it.
# syncInterval=0 with tearFree makes DXVK choose MAILBOX, so every frame is finished before it shows.
# maxFrameLatency=1: one queued frame instead of DXVK's default three, so the slow emulated CPU
# never gets ahead of the GPU with frames (and their memory) waiting, and input lags less.
# trackPipelineLifetime + enableMemoryDefrag reclaim unused Vulkan pipelines and compact memory slabs across
# long sessions (place switches and Play/Stop cycles). DXVK logs disabled by default to avoid PRoot write overhead.
DXVK_CONFIG="dxvk.tearFree=True;dxgi.syncInterval=0;dxgi.maxFrameLatency=1;dxvk.trackPipelineLifetime=True;dxvk.enableMemoryDefrag=True"
export DXVK_LOG_LEVEL=${DXVK_LOG_LEVEL:-none} DXVK_LOG_PATH=${DXVK_LOG_PATH:-none}
export MESA_SHADER_CACHE_MAX_SIZE=${MESA_SHADER_CACHE_MAX_SIZE:-128M}
# Cap glibc malloc arenas on normal (8 GB+) devices to avoid 8*nproc (64+) fragmented heap arenas
# across multithreaded Wine/DXVK/Mesa processes without hurting allocator throughput.
export MALLOC_ARENA_MAX=${MALLOC_ARENA_MAX:-4}
# Turnip (kgsl) drives the GPU; else Mesa's lavapipe draws on the CPU (see the Vulkan section below).
turnip=0
[ -f /opt/turnip/share/vulkan/icd.d/freedreno_icd.aarch64.json ] && [ -e /dev/kgsl-3d0 ] && turnip=1
dxgi_max_dev=
dxgi_max_shr=
dxvk_max_chunk=
dxgi_max_fps=
if [ "${SD_LOW_MEMORY:-0}" = 1 ]; then
    export MALLOC_ARENA_MAX=2
    # Two shader compiler threads on a real GPU (Turnip compiles fast, and one made new materials hitch longer);
    # one with lavapipe, whose compiled code stays in the heap.
    threads=1
    [ "$turnip" = 1 ] && threads=2
    DXVK_CONFIG="$DXVK_CONFIG;dxvk.numCompilerThreads=$threads"
    dxgi_max_dev=1024
    dxgi_max_shr=512
    # 64 MB blocks were left part empty. POCO F1 in desktop mode: Studio's GPU memory 754 -> 648 MB editing a
    # Baseplate, 823 -> 707 in Play (2026-12-31).
    dxvk_max_chunk=16
    export WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS="--in-process-gpu --disable-gpu --disable-gpu-compositing --renderer-process-limit=1 --enable-features=NetworkServiceInProcess,NetworkServiceInProcess2 --disable-features=AudioServiceOutOfProcess,StorageServiceOutOfProcess --js-flags=--max-old-space-size=128"
elif [ "${SD_LOW_MEMORY:-0}" = 2 ]; then
    # Under 6 GB (less than the POCO F1). A 3 GB Galaxy A20 filled its RAM and all 2 GB of swap at
    # the sign-in screen and Android killed Studio, so everything that can give memory back does:
    # - Studio sizes its textures to the video memory it is told about. With lavapipe (no usable
    #   GPU driver) "video memory" is the phone's RAM, so report little of it.
    # - Fewer software-rendering threads, each with its own tile buffers.
    # - A plainer edit view (studiosettings.py; 10 elsewhere).
    # - Smaller DXVK Vulkan slabs (dxvk.maxChunkSize=16) prevent 128 MB over-allocation per memory type
    #   (emulator 2.2 GB test: /memfd:allocation 280 -> 227 MB, -53 MB).
    # - WebView2 (Studio's embedded browser) also runs its network work inside the browser process,
    #   with one renderer (its GPU, audio and storage services are in-process on every phone, above).
    export MALLOC_ARENA_MAX=1 LP_NUM_THREADS=${LP_NUM_THREADS:-1} SD_EDIT_QUALITY=${SD_EDIT_QUALITY:-1}
    # Larger PulseAudio buffer on low-RAM devices cuts winepulse/pulseaudio wakeups by 2.5x and prevents
    # null-sink asyncq overruns while Studio is CPU-bound under box64 + PRoot.
    export PULSE_LATENCY_MSEC=150
    # (Tried on the A20 and dropped, no measurable saving at the sign-in page: 4 CPUs through
    # WINE_CPU_TOPOLOGY + BOX64_MAXCPU, BOX64_DYNAREC_PURGE. Studio still
    # reached 2.1 GB: ~900 MB native heap under box64, ~600 MB Studio's own heap, ~320 MB
    # translated code, 240 MB copies of its unaligned PE sections.)
    # (Tried on the emulator 2026-11-12, all within ~20 MB of noise: Fast Flags LuauGcGoal 110,
    # DebugTextureManagerSkipMips 1, RenderAllocateShadowMapResourcesOnDemand, DebugForceMSAASamples 1;
    # MALLOC_MMAP_THRESHOLD_/MALLOC_TRIM_THRESHOLD_ 64K + MALLOC_TOP_PAD_ 0.)
    # No graphics pipeline libraries: with them DXVK compiles every shader once as a library and again
    # as the linked pipeline, and lavapipe keeps the compiled code of both in its (glibc) heap.
    # Emulator, lavapipe, test place open, 2026-11-12: Studio 1,854 -> 1,587 MB in edit mode (that
    # heap 415 -> 95 MB), Play ~2,160 -> ~2,125 MB. Pipelines are then built when first drawn, which
    # can hitch once per new material. Untested on Turnip.
    DXVK_CONFIG="$DXVK_CONFIG;dxvk.numCompilerThreads=1;dxvk.enableGraphicsPipelineLibrary=False"
    dxgi_max_dev=256
    dxgi_max_shr=256
    export WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS="--in-process-gpu --disable-gpu --disable-gpu-compositing --renderer-process-limit=1 --enable-features=NetworkServiceInProcess,NetworkServiceInProcess2 --disable-features=AudioServiceOutOfProcess,StorageServiceOutOfProcess --js-flags=--max-old-space-size=128"
fi
# Individual optional memory optimizations (default ON for <= 3 GB, toggleable in Settings for 4 GB+):
if [ "${SD_OPT_DXVK_SLABS:-0}" = 1 ]; then
    dxvk_max_chunk=16
    dxgi_max_dev=192
    dxgi_max_shr=192
fi
if [ "${SD_OPT_SMALL_SHADER_CACHE:-0}" = 1 ]; then
    export MESA_SHADER_CACHE_MAX_SIZE=64M
fi
# Sign-in on very-low-RAM phones (< 4 GB): the static 2D login card needs no 3D texture budget or
# 4 llvmpipe rasterizer threads; capping them keeps peak RSS below Android's lmkd threshold.
if [ "${SD_LOW_MEMORY:-0}" = 2 ] && [ -f /tmp/studio-droid-signin ]; then
    export LP_NUM_THREADS=1
    dxgi_max_dev=128
    dxgi_max_shr=128
    dxgi_max_fps=15
fi
[ -n "$dxvk_max_chunk" ] && DXVK_CONFIG="$DXVK_CONFIG;dxvk.maxChunkSize=$dxvk_max_chunk"
[ -n "$dxgi_max_dev" ] && DXVK_CONFIG="$DXVK_CONFIG;dxgi.maxDeviceMemory=$dxgi_max_dev"
[ -n "$dxgi_max_shr" ] && DXVK_CONFIG="$DXVK_CONFIG;dxgi.maxSharedMemory=$dxgi_max_shr"
[ -n "$dxgi_max_fps" ] && DXVK_CONFIG="$DXVK_CONFIG;dxgi.maxFrameRate=$dxgi_max_fps"
# lavapipe on any phone (Mali, PowerVR, or x86_64): no graphics pipeline libraries (its heap keeps every
# shader's compiled code twice), cap software rasterizer threads to bound per-thread LLVM JIT & tile buffers,
# enable fast llvmpipe texture filtering + single-file Mesa shader cache (avoids thousands of PRoot syscalls),
# and spoof CPU Vulkan device as integrated GPU so Studio's native Vulkan renderer works without DXVK.
# SD_LVP_SYNC=1 tells lvpsync / studiomenu.dll to serialize lavapipe's non-thread-safe queue/query-pool calls.
# Only the main launcher may probe the GPU or update the last launch record.
panvk_progress() {
    awk -F= '
        $1=="schema" && $2=="1" { valid=1 }
        $1=="jm_frag_ok" && $2 ~ /^[1-9][0-9]*$/ { rendered=1 }
        $1=="jm_faults" && $2=="0" { healthy=1 }
        $1=="last_err_op" && $2=="0" { clean=1 }
        $1 ~ /(_fails|_fault|_eof)$/ && $2!=0 { failed=1 }
        END { exit !(valid && rendered && healthy && clean && !failed) }
    ' "$snapshot" 2>/dev/null
}
panvk_previous_hang() {
    local logdir="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/logs" latest
    latest=$(ls -t "$logdir"/*_Studio_*_last.log 2>/dev/null | head -n 1)
    [ -n "$latest" ] && [ "$latest" -nt /root/.studio-droid-panvk-last ] || return 1
    # Only count an unresolved hang in this launch, never an older log.
    tail -c 262144 "$latest" | awk '
        /\[FLog::StudioHangMonitor\][[:space:]]+Hang (Detected|In Progress)/ { stuck=1 }
        /\[FLog::StudioHangMonitor\][[:space:]]+Hang (Ended|Resolved|Recovered|Cleared)/ ||
        /About to normally exit the main event loop\./ { stuck=0 }
        END { exit !stuck }'
}
# Unexplained ends since the last clean one, as "NORMAL SERIAL BUILD". Android
# may kill the app at any time, so one lost session says little about the GPU.
# An app update starts the count again: its driver may behave differently.
panvk_read_strikes() {
    local build=
    panvk_build=$(head -c 64 /opt/studio-droid/.extra-version 2>/dev/null | tr -cd '0-9a-zA-Z._-')
    panvk_build=${panvk_build:-unknown}
    normal_strikes=0 serial_strikes=0 panvk_new_build=0
    read -r normal_strikes serial_strikes build 2>/dev/null < /root/.studio-droid-panvk-strikes || true
    if [ "$build" != "$panvk_build" ] || ! [[ "$normal_strikes$serial_strikes" =~ ^[0-9]{2}$ ]]; then
        [ -z "$build" ] || [ "$build" = "$panvk_build" ] || panvk_new_build=1
        normal_strikes=0 serial_strikes=0
    fi
}
# The last five launches for the debug report, one line each:
# START_SECONDS RENDERER MODE END FRAMES JOBS FAULTS FAULT_NUMBER
# Fills in how the newest one ended, unless that is already known.
panvk_history_end() {
    local file=/root/.studio-droid-panvk-history start gpu mode end rest counters='0 0 0 0'
    [ -f "$file" ] || return 0
    read -r start gpu mode end rest < <(tail -n 1 "$file") || true
    [ "$end" = running ] || return 0
    if [ "$gpu" = selected ] && [ -f /root/.studio-droid-panvk-runtime ]; then
        counters=$(awk -F= '$2 ~ /^[0-9]+$/ { v[$1]=$2 }
            END {
                fault = v["jm_first_hw_fault"] ? v["jm_first_hw_fault"] : v["jm_last_fault"]
                printf "%d %d %d %d", v["presents"], v["jm_completes"], v["jm_faults"], fault
            }' /root/.studio-droid-panvk-runtime 2>/dev/null) || counters='0 0 0 0'
    fi
    { sed '$d' "$file"; echo "$start $gpu $mode $1 $counters"; } > "$file.new" &&
        mv -f "$file.new" "$file" || true
}
panvk=0
if [ "${SD_STUDIO_RUN:-0}" = 1 ] && [ "$turnip" = 0 ] && [ "${SD_ARCH:-}" = aarch64 ]; then
    gpu_status=disabled
    panvk_mode=serial
    previous=/root/.studio-droid-panvk-last
    snapshot=/root/.studio-droid-panvk-runtime
    mode_file=/root/.studio-droid-panvk-mode
    interrupted=0
    # Before the next launch replaces the counters.
    panvk_history_end lost
    if [ -f /root/.studio-droid-panvk-running ]; then
        rm -f /root/.studio-droid-panvk-running
        interrupted=1
    fi
    # The next hardware launch replaces this snapshot. Keep a lost session's
    # one for the debug report: it dates the last frame.
    # A force-closed one too: it may have been stuck or drawing nothing.
    if [ -f "$snapshot" ]; then
        if [ "$interrupted" = 1 ]; then
            cp -f "$snapshot" /root/.studio-droid-panvk-lost 2>/dev/null || true
        elif grep -qx requested-stop /root/.studio-droid-panvk-session 2>/dev/null; then
            { cat "$snapshot"; printf 'force_closed=1\n'; } > /root/.studio-droid-panvk-lost 2>/dev/null || true
        fi
    fi
    # A lost launcher can leave a running marker even after valid GPU work.
    # Retry with one job in flight, and once more if that session had shown
    # frames. Never retry a reported GPU fault, incomplete diagnostics or a
    # recorded failure exit. A clean serial session returns to normal speed,
    # unless normal mode has already been lost twice.
    if [ "${SD_PANVK_REQUESTED:-0}" = 1 ]; then
        panvk_read_strikes
        session=$(head -c 32 /root/.studio-droid-panvk-session 2>/dev/null || true)
        if [ "$panvk_new_build" = 1 ]; then
            # An app update starts fresh in serial mode; do not penalize the new
            # build for a previous build's PACKAGE_UPDATED kill. Still honor one
            # software recovery launch if the previous run hit a GPU fault.
            panvk_mode=serial
            if grep -qx selected "$previous" 2>/dev/null &&
               grep -Eq '^(jm_first_hw_fault|jm_faults|jm_event_eof|jm_submit_fails)=[1-9][0-9]*$|^last_err_op=1[67]$' "$snapshot" 2>/dev/null; then
                gpu_status=recovery
            fi
        else
            # Default to serial mode (proven on Mali-G57 without unbounded in-flight
            # job queuing). Keep recovery/strike handling for faults and repeated losses.
            grep -qx normal "$mode_file" 2>/dev/null && panvk_mode=normal
            if grep -qx selected "$previous" 2>/dev/null; then
                if grep -Eq '^(jm_first_hw_fault|jm_faults|jm_event_eof|jm_submit_fails)=[1-9][0-9]*$|^last_err_op=1[67]$' "$snapshot" 2>/dev/null; then
                    gpu_status=recovery
                elif [ "$interrupted" = 1 ] || panvk_previous_hang; then
                    gpu_status=recovery
                    if [[ "$session" != exit-* ]] && panvk_progress; then
                        if [ "$panvk_mode" = normal ]; then
                            gpu_status=disabled
                            panvk_mode=serial
                            [ "$normal_strikes" -ge 9 ] || normal_strikes=$((normal_strikes + 1))
                        elif [ "$serial_strikes" = 0 ] &&
                             grep -Eqx 'x11_present_ok=(256|512|1024|2048)' /root/.studio-droid-panvk-init 2>/dev/null; then
                            gpu_status=disabled
                            serial_strikes=1
                        fi
                    fi
                elif [ "$session" = clean ] || [ "$session" = normal-shutdown ]; then
                    serial_strikes=0
                    if [ "$panvk_mode" = normal ]; then
                        normal_strikes=0
                    fi
                fi
            elif [ "$interrupted" = 1 ]; then
                gpu_status=recovery
            elif grep -qx recovery "$previous" 2>/dev/null && panvk_progress; then
                # Upgrade from a build which already consumed the recovery launch.
                panvk_mode=serial
            fi
        fi
        # The software launch ends the run of losses. If same-build normal mode
        # caused recovery (fault or early loss), the next hardware launch uses serial.
        if [ "$gpu_status" = recovery ]; then
            serial_strikes=0
            if [ "$panvk_new_build" = 0 ] && [ "$panvk_mode" = normal ] &&
               grep -qx selected "$previous" 2>/dev/null; then
                panvk_mode=serial
                [ "$normal_strikes" -ge 9 ] || normal_strikes=$((normal_strikes + 1))
            fi
        fi
        # Save the mode now: the probe below may fail, or be killed.
        printf '%s\n' "$panvk_mode" > "$mode_file" || true
        printf '%s %s %s\n' "$normal_strikes" "$serial_strikes" "$panvk_build" \
            > /root/.studio-droid-panvk-strikes || true
    fi
    if [ "$gpu_status" = recovery ]; then
        : # Skip probing for this one software session.
    elif [ "${SD_PANVK_REQUESTED:-0}" = 1 ] && [ -f /tmp/studio-droid-signin ]; then
        # Studio composites the WebView2 card even when Edge uses CPU rendering.
        # Use lavapipe for this temporary process. The editor probes Mali afresh.
        gpu_status=signin-software
        printf '%s\n' "$panvk_mode" > "$mode_file" || true
    elif [ "${SD_PANVK_REQUESTED:-0}" = 1 ]; then
        gpu_status=unsupported
        scripts_dir=/opt/studio-droid/scripts
        panvk_icd=$scripts_dir/panfrost_icd.aarch64.json
        model=
        if [ -r /sys/kernel/gpu/gpu_model ]; then
            read -r model < /sys/kernel/gpu/gpu_model || true
        fi
        # Some kernels hide the model or use a vendor-specific format. Skip known
        # mismatches, but let the isolated Vulkan probe verify the actual GPU ID.
        if [[ "$model" =~ ^Mali-G([0-9]+)([[:space:]]|$) ]] &&
           [[ ! "${BASH_REMATCH[1]}" =~ ^(52|57|68|76)$ ]]; then
            gpu_status=unsupported
        elif [ -r /dev/mali0 ] && [ -w /dev/mali0 ] &&
           [ "$(getconf PAGESIZE)" = 4096 ] && [ -f "$panvk_icd" ]; then
            # /dev/mali0 is a kbase node. Don't run the DRM backend probes on it.
            if VK_DRIVER_FILES="$panvk_icd" VK_ICD_FILENAMES="$panvk_icd" PANVK_DEBUG=wsi_no_afbc,noafbc SD_PANVK_PROBE=1 \
                PAN_KMOD_RESTRICT_TO_BACKENDS=void_kbase \
                timeout -k 1 8 /lib/ld-linux-aarch64.so.1 "$scripts_dir/panvk-probe-aarch64" \
                3> /root/.studio-droid-panvk-probe; then
                panvk=1
                gpu_status=selected
                # Start a new trace only after the isolated probe succeeds.
                # Recovery and debug exports must leave the failed launch intact.
                init_trace=/root/.studio-droid-panvk-init
                rm -f "$init_trace" /root/.studio-droid-panvk-runtime \
                    /root/.studio-droid-panvk-start /root/.studio-droid-panvk-seh
                (umask 077; set -C; printf 'selected=1\n' > "$init_trace") || true
                printf 'preparing\n' > /root/.studio-droid-panvk-session || true
                printf '%s\n' "$panvk_mode" > "$mode_file" || true
                if [ "$panvk_mode" = serial ]; then
                    export VOID_MALI_SERIAL=1
                fi
            else
                gpu_status=failed-$?
            fi
        fi
        echo "PanVK startup check: $gpu_status" >&2
    fi
    printf '%s\n' "$gpu_status" > /root/.studio-droid-panvk-last || true
    [ "$gpu_status" = selected ] || panvk_mode=software
    history=/root/.studio-droid-panvk-history
    { tail -n 4 "$history" 2>/dev/null
      echo "$(date +%s) $gpu_status $panvk_mode running 0 0 0 0"; } > "$history.new" &&
        mv -f "$history.new" "$history" || true
fi
if [ "$turnip" = 0 ] && [ "$panvk" = 0 ]; then
    export LP_NUM_THREADS=${LP_NUM_THREADS:-4} SD_LVP_SYNC=${SD_LVP_SYNC:-1}
    export SD_LVP_SPOOF_GPU=${SD_LVP_SPOOF_GPU:-1}
    export SD_EDIT_QUALITY=${SD_EDIT_QUALITY:-3}
    export GALLIVM_PERF="${GALLIVM_PERF:-brilinear,rho_approx,no_quad_lod}"
    export LP_PERF="${LP_PERF:-no_mip_linear}"
    export MESA_DISK_CACHE_SINGLE_FILE="${MESA_DISK_CACHE_SINGLE_FILE:-1}"
    case "$DXVK_CONFIG" in
        *enableGraphicsPipelineLibrary*) ;;
        *) DXVK_CONFIG="$DXVK_CONFIG;dxvk.enableGraphicsPipelineLibrary=False" ;;
    esac
fi
# Benchmark hooks, all opt-in files so the shipped defaults stay conservative.
[ -f /root/.studio-droid-frame-cap ] && DXVK_CONFIG="$DXVK_CONFIG;dxgi.maxFrameRate=$(cat /root/.studio-droid-frame-cap)"
[ -f /root/.studio-droid-compiler-threads ] && DXVK_CONFIG="$DXVK_CONFIG;dxvk.numCompilerThreads=$(cat /root/.studio-droid-compiler-threads)"
[ -f /root/.studio-droid-malloc-arena ] && export MALLOC_ARENA_MAX=$(cat /root/.studio-droid-malloc-arena)
[ -f /root/.studio-droid-topology ] && export WINE_CPU_TOPOLOGY=$(cat /root/.studio-droid-topology)
export DXVK_CONFIG
# DXVK 2.3.1 builds the state-cache filename from DXVK_STATE_CACHE_PATH alone. Unset, it resolves
# against Wine's current directory and is never found again, so every launch recompiles every
# pipeline under FEX. Z: is Wine's mapping of the rootfs root; the directory must exist first.
export DXVK_STATE_CACHE_PATH='Z:\root\.cache\dxvk'
mkdir -p /root/.cache/dxvk 2>/dev/null || true
# Mesa's software present path (MESA_VK_WSI_DEBUG=sw) was tried against tearing in fast camera turns:
# Studio crashed right after creating its swap chains (2026-10-25). Off; SD_TEARFREE=1 or a file
# /root/.studio-droid-tearfree holding 1 turns it back on for experiments.
[ -f /root/.studio-droid-tearfree ] && SD_TEARFREE=$(cat /root/.studio-droid-tearfree)
[ "${SD_TEARFREE:-0}" = 1 ] && export MESA_VK_WSI_DEBUG=sw

case "$SD_ENGINE" in
    box64)
        # x86_64 Wine run by box64; x86_64 libraries box64 cannot wrap come from a foreign-arch sysroot.
        export BOX64_LD_LIBRARY_PATH=/opt/x86_64/usr/lib:/opt/soda/lib/wine/x86_64-unix
        export BOX64_PATH=/opt/soda/bin BOX64_NOBANNER=1 BOX64_LOG=${BOX64_LOG:-0}
        if [ -f /opt/studio-droid/scripts/box64-daemons.rc ]; then
            export BOX64_RCFILE="${BOX64_RCFILE:-/opt/studio-droid/scripts/box64-daemons.rc}"
        fi
        # Under 4 GB (SD_LOW_MEMORY=2), shrink box64's dynarec JIT cache without sacrificing speed:
        # - BIGBLOCK=1 + FORWARD=64 avoids cross-boundary code bloat while keeping fast loops
        # - STRONGMEM=0, WEAKBARRIER=2, SAFEFLAGS=1, FASTNAN=1, FASTROUND=1, X87DOUBLE=0 emit
        #   fewer ARM64 instructions per x86 op (both smaller rwxp code and faster execution)
        # - PURGE=1 + PURGE_AGE=10 evicts cold startup/init blocks while keeping hot code resident
        if [ "${SD_LOW_MEMORY:-0}" = 2 ]; then
            export BOX64_DYNAREC_BIGBLOCK=${BOX64_DYNAREC_BIGBLOCK:-1}
            export BOX64_DYNAREC_FORWARD=${BOX64_DYNAREC_FORWARD:-64}
            export BOX64_DYNAREC_CALLRET=${BOX64_DYNAREC_CALLRET:-1}
            export BOX64_DYNAREC_STRONGMEM=${BOX64_DYNAREC_STRONGMEM:-0}
            export BOX64_DYNAREC_WEAKBARRIER=${BOX64_DYNAREC_WEAKBARRIER:-2}
            export BOX64_DYNAREC_SAFEFLAGS=${BOX64_DYNAREC_SAFEFLAGS:-1}
            export BOX64_DYNAREC_FASTNAN=${BOX64_DYNAREC_FASTNAN:-1}
            export BOX64_DYNAREC_FASTROUND=${BOX64_DYNAREC_FASTROUND:-1}
            export BOX64_DYNAREC_X87DOUBLE=${BOX64_DYNAREC_X87DOUBLE:-0}
            export BOX64_DYNAREC_PURGE=${BOX64_DYNAREC_PURGE:-1}
            export BOX64_DYNAREC_PURGE_AGE=${BOX64_DYNAREC_PURGE_AGE:-10}
            export BOX64_DYNACACHE=${BOX64_DYNACACHE:-0}
            export BOX64_AVX=${BOX64_AVX:-0}
            export BOX64_DYNAREC_ALIGNED_ATOMICS=${BOX64_DYNAREC_ALIGNED_ATOMICS:-1}
        fi
        WINE="box64 /opt/soda/bin/wine"
        WINESERVER="box64 /opt/soda/bin/wineserver"
        ;;
    *)
        WINE="/opt/soda/bin/wine"
        WINESERVER="/opt/soda/bin/wineserver"
        ;;
esac

if [ "$SD_ENGINE" = fex ]; then
    # FEX (loaded by Wine as libarm64ecfex.dll / libwow64fex.dll) reads FEX_<OPTION> from the
    # environment. These two are what Valve's Steam builds of FEX default to (Source/Steam/
    # ConfigTemplate.json in FEX):
    # - DiskCache keeps translated code on disk (%LOCALAPPDATA%\fex-emu\DiskCache in the prefix,
    #   capped at 1 GB by FEX), so later launches skip most of the JIT work that dominates
    #   Studio's start-up on a phone.
    # - X87ReducedPrecision runs x87 maths in 64-bit floats instead of a slow 80-bit soft path.
    # TSO stays on for ordinary loads and stores: Studio is heavily multithreaded, and FEX warns that turning
    # TSO off breaks such programs. Vector loads/stores and memcpy/memset get no TSO barriers (FEX's Steam
    # defaults: data passed between threads goes through ordinary stores and atomics); SD_FEX_VECTORTSO=1 /
    # SD_FEX_MEMCPYTSO=1 put them back. SD_FEX_DISKCACHE=0 turns the cache off for comparisons; stale entries
    # (code of a Studio build since replaced) are pruned from it.
    export FEX_DISKCACHE=${SD_FEX_DISKCACHE:-1} FEX_X87REDUCEDPRECISION=1 FEX_DISKCACHEPRUNESTALEENTRIES=1
    export FEX_SILENTLOG=${SD_FEX_SILENTLOG:-1} FEX_MONOHACKS=0
    export FEX_TSOENABLED=1 FEX_VECTORTSOENABLED=${SD_FEX_VECTORTSO:-0} FEX_MEMCPYSETTSOENABLED=${SD_FEX_MEMCPYTSO:-0}
    [ -f /root/.studio-droid-fex-cache-mem ] && export FEX_DISKCACHEMEMORYSIZE=$(cat /root/.studio-droid-fex-cache-mem)
    # On kernels before 4.11 Wine can't read the CPU's ID registers, so FEX takes the phone for a
    # bare ARMv8.0 CPU (no LSE atomics, no LRCPC, no crypto) and emulates every x86 lock with slow
    # fallbacks. cpufeatures.py finds what the cores really run (once per CPU and kernel; cached)
    # and FEX is told to use exactly that. SD_FEX_HOSTFEATURES overrides it ("" = FEX's own guess).
    if [ -z "${SD_FEX_HOSTFEATURES+x}" ]; then
        # Bump probe_version whenever cpufeatures.py changes. Without it the cache key stays
        # identical and an empty result from an older/broken probe is trusted forever.
        probe_version=3
        key="$probe_version $(uname -r) $(grep -E '^(CPU part|Features)' /proc/cpuinfo 2>/dev/null | sort -u | tr -s ' \n' ' ')"
        cache=/root/.cache/studio-droid-hostfeatures
        if [ "$(head -1 "$cache" 2>/dev/null)" != "$key" ]; then
            mkdir -p /root/.cache
            # Setup sources this script with set -e before Python is installed.
            if result=$(python3 /opt/studio-droid/scripts/cpufeatures.py 2>/dev/null) && [ -n "$result" ]; then
                printf '%s\n%s\n' "$key" "$result" > "$cache"
            else
                # Never cache an empty/failed probe: retry on the next launch instead of
                # disabling LSE/LRCPC/crypto until the CPU or kernel string changes.
                rm -f "$cache"
                echo "[studio-droid] host feature probe returned '${result}'; FEX will use its defaults"
            fi
        fi
        SD_FEX_HOSTFEATURES=$(sed -n 2p "$cache" 2>/dev/null) || SD_FEX_HOSTFEATURES=
    fi
    if [ -n "$SD_FEX_HOSTFEATURES" ]; then
        export FEX_HOSTFEATURES="$SD_FEX_HOSTFEATURES"
        echo "[studio-droid] FEX host features: $FEX_HOSTFEATURES"
    fi
fi

# Draw-on-demand is opt-in: allowing a frame between Choreographer ticks beat against the 60 Hz
# panel and cost presented frames on this MAILBOX/Adreno path. Set SD_DRAW_ON_DEMAND=1 (or write 1
# to /root/.studio-droid-draw-on-demand) to experiment.
export LORIE_DRAW_ON_DEMAND=${SD_DRAW_ON_DEMAND:-0}
[ -f /root/.studio-droid-draw-on-demand ] && export LORIE_DRAW_ON_DEMAND=$(cat /root/.studio-droid-draw-on-demand)
# The post-swap 1x1 clear/fence and the per-frame AHB relock are correctness/ready-buffer guards;
# keep them on unless an experiment writes 0/1 to the matching file.
export LORIE_POST_SWAP_CLEAR=${SD_POST_SWAP_CLEAR:-1}
[ -f /root/.studio-droid-post-swap-clear ] && export LORIE_POST_SWAP_CLEAR=$(cat /root/.studio-droid-post-swap-clear)
[ -f /root/.studio-droid-frame-relock ] && export LORIE_FRAME_AHB_RELOCK=$(cat /root/.studio-droid-frame-relock)

# Turnip's starting flags for a Studio launch: the experiment file's, else sysmem (see below).
reset_tudebug() {
    if [ -f /root/.studio-droid-tudebug ]; then cat /root/.studio-droid-tudebug > /tmp/studio-droid-tudebug
    else echo sysmem > /tmp/studio-droid-tudebug; fi
}

# Vulkan: Turnip (kgsl) on Adreno phones; the rootfs' own Mesa drivers elsewhere.
if [ "$turnip" = 1 ]; then
    export VK_ICD_FILENAMES=/opt/turnip/share/vulkan/icd.d/freedreno_icd.aarch64.json
    # sysmem: draw straight to memory instead of in GMEM tiles. With tiles, fast camera turns showed
    # rectangles from the previous frame (the X server read the frame before every tile had been
    # written back, even after its fence). Costs about 20% of the frame rate on an Adreno 630
    # (2026-10-25: 7 instead of 9 frames/s while turning). /root/.studio-droid-tudebug overrides
    # the starting flags for experiments (an empty file = tiles again).
    # The flags go through TU_DEBUG_FILE, which Turnip watches: writing other flags into
    # /tmp/studio-droid-tudebug switches a running Studio (sysmem, flushall, ...), no restart.
    # Only a Studio launch resets it (studio.sh run), so a helper script can't undo a live experiment.
    unset TU_DEBUG
    export TU_DEBUG_FILE=/tmp/studio-droid-tudebug
    [ -f "$TU_DEBUG_FILE" ] || reset_tudebug
    # MAILBOX for every swap chain, whatever the app asks for (the DXVK_CONFIG note above: only in MAILBOX
    # does Mesa wait for a frame's rendering before the X server copies it). DXVK already asks for it, but
    # with Memory Saver (SD_LOW_MEMORY=2) Studio draws with its own Vulkan renderer, which DXVK_CONFIG never
    # reaches: the X server then copied swap chain images the GPU was still drawing, and camera turns showed
    # whole frames from three presents back, the picture jumping back and forth (POCO F1, 2026-12-11: about
    # one frame in five while turning; with this, none, at the same frame rate).
    export MESA_VK_WSI_PRESENT_MODE=${MESA_VK_WSI_PRESENT_MODE:-mailbox}
elif [ "$panvk" = 1 ]; then
    export PAN_KMOD_RESTRICT_TO_BACKENDS=void_kbase
    # The modern loader gives VK_DRIVER_FILES precedence over VK_ICD_FILENAMES.
    # The real Wine launch and the isolated probe must select the same file.
    export VK_DRIVER_FILES="$panvk_icd" VK_ICD_FILENAMES="$panvk_icd" SD_PANVK_ACTIVE=1 PANVK_DEBUG=wsi_no_afbc,noafbc
    export MESA_VK_WSI_PRESENT_MODE=mailbox SD_EDIT_QUALITY=${SD_EDIT_QUALITY:-3}
else
    # No Adreno/kgsl (Mali, PowerVR, or an x86_64 device): Turnip cannot drive the GPU. Use Mesa's
    # software Vulkan, which setup installs for these devices, so DXVK can start at all.
    # This architecture's manifest: x86_64 installs also carry lvp_icd.i686.json (multilib), and
    # the glob's first match, the 32-bit one, left Studio without VK_KHR_surface (it crashed at start).
    # Under box64 Wine still loads the native (aarch64) Vulkan stack, so SD_ARCH is right there too.
    icd=/usr/share/vulkan/icd.d/lvp_icd.${SD_ARCH:-$(uname -m)}.json
    [ -f "$icd" ] && export VK_ICD_FILENAMES="$icd"
    # One call at a time into lavapipe (tools/vklayer/lvpsync.c): studiomenu.dll's lock cannot hook on FEX phones.
    # SD_LVP_LAYER=0 leaves it out. The manifest is written only when it changes (a new build, a moved rootfs).
    layer=/opt/studio-droid/scripts/lvpsync-${SD_ARCH:-$(uname -m)}.so
    if [ "${SD_LVP_LAYER:-1}" != 0 ] && [ -f "$layer" ]; then
        layers=/tmp/studio-droid-vklayer
        manifest='{"file_format_version":"1.2.0","layer":{"name":"VK_LAYER_VOIDSTUDIO_lvpsync","type":"GLOBAL",'
        manifest+='"api_version":"1.4.0","implementation_version":"1","description":"lavapipe calls one at a time",'
        manifest+='"library_path":"'$layer'"}}'
        written=
        [ -f $layers/lvpsync.json ] && read -r written < $layers/lvpsync.json || true
        if [ "$written" != "$manifest" ]; then   # moved into place: another script's Wine may be reading it
            mkdir -p $layers && printf '%s\n' "$manifest" > $layers/new.$$ && mv -f $layers/new.$$ $layers/lvpsync.json || true
        fi
        case ":${VK_INSTANCE_LAYERS:-}:" in
            *:VK_LAYER_VOIDSTUDIO_lvpsync:*) ;;
            *) export VK_INSTANCE_LAYERS=VK_LAYER_VOIDSTUDIO_lvpsync${VK_INSTANCE_LAYERS:+:$VK_INSTANCE_LAYERS}
               export VK_ADD_LAYER_PATH=$layers${VK_ADD_LAYER_PATH:+:$VK_ADD_LAYER_PATH} ;;
        esac
    fi
fi

# The window helper (tools/studiowin). On ARM the ARM64 build runs natively in Soda's ARM64EC Wine
# (not under box64, whose Wine is x86-64);
# the x86-64 one went through FEX and held ~60 MB for the whole session.
STUDIOWIN=/opt/studio-droid/scripts/studiowin.exe
if [ "$SD_ARCH" = aarch64 ] && [ "$SD_ENGINE" != box64 ] && [ -f /opt/studio-droid/scripts/studiowin-arm64.exe ]; then
    STUDIOWIN=/opt/studio-droid/scripts/studiowin-arm64.exe
fi
export STUDIOWIN
# Reads and answers Studio's dialogs for the app's native sheet (tools/studiowin/studiodialog.c).
STUDIODIALOG=${STUDIOWIN%studiowin*}studiodialog${STUDIOWIN##*studiowin}
export STUDIODIALOG WINE

# Newest installed Studio (updates land in a new Versions/version-<hash> folder). Not one still pending: a downloaded
# update studioupdate.py hasn't checked yet (multi-touch wired into it) is never started.
studio_dir() {
    ls -td "$WINEPREFIX"/drive_c/users/$USER/AppData/Local/Roblox/Versions/version-*/ 2>/dev/null |
        while read -r d; do
            [ -f "$d/RobloxStudioBeta.exe" ] && [ ! -e "$d/.studio-droid-pending" ] && { echo "$d"; break; }
        done
}

say() { echo "[studio-droid] $*"; }
