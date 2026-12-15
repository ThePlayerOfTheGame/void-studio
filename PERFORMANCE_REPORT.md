# Void Studio performance report — POCO F1 (v0.0.8 build 61)

Working log of the performance session: measurements, retained and rejected experiments, validation,
and remaining bottlenecks. Everything was measured on the connected POCO F1 unless noted otherwise.
The app version was not bumped and no release was pushed; the test APK is the same release build
(`studio/build/outputs/apk/release/studio-droid-release.apk`).

## Device and build under test

| Item | Value |
|---|---|
| Device | POCO F1 (`beryllium`), Snapdragon 845, Adreno 630, 6 GB RAM (5.5 GB visible), Android 11 |
| Kernel | 4.9.290-Etude-Op.11-No.5 (no `futex_waitv`, no `/dev/ntsync`; Wine server-side sync) |
| Display | 1080 x 2246, 60 Hz (16.667 ms vsync) |
| Baseline app | Void Studio 0.0.8, versionCode 61, mobile mode, `SD_LOW_MEMORY=1`, `SD_CLOUD_PLUGINS=1` |
| Startup prefs | `resolutionScale=40`; user Fast Flags `{"DFIntDebugDynamicRenderKiloPixels":200,"FIntDebugForceMSAASamples":1}` |
| Test scenes | Fresh copies of the stock local Baseplate (`Baseplate1.rbxl` -> `BenchN.rbxl`), no Output docked (3D view 1080x1610 on screen unless noted) |

Hardware/profiling constraints:

- The app's top-app cpuset is CPUs `0-3,6-7` (4 little Cortex-A55 + only 2 of the 4 Kryo 385 Gold big cores;
  cpu4/5 are not available to normal app threads). Big cores run at 2.55 GHz and little cores at 1.77 GHz.
- `RLIMIT_NICE` of the app process is 40; Wine already gives Studio's `Main` thread nice -2.
- GPU (Adreno 630 via Turnip) sits at 257 MHz minimum at 10% render scale (~20% busy), 38% busy at 40%,
  and 60-71% busy at 342 MHz at 100%. CPU/FEX/Wine sync dominates at low resolution; scene rendering/GPU
  becomes co-limiting at 100%. GPU thermal was 48-59 C and battery 42-44 C during tests.

## Measurement methodology

Tools used (`/tmp/opencode`, not in git):

- `touchdrag` (aarch64 static binary): injects a real 60 Hz single-finger drag through the POCO touchscreen evdev
  node (`/dev/input/event2`), exercising the same Android touch -> StudioInput/StudioControls path as a user.
- `xdrag.py` (run inside PRoot as the app uid): XTest fake mouse drag directly inside Studio's 3D view, used
  only to isolate the Lorie presentation path. It moves the X pointer, which also counts as cursor damage in
  Lorie, so its displayed FPS can be higher than the new content rate; it is not used as a content-FPS claim.
- `dev_bench.sh` + `bench_harness.py`: one on-device script records before/after per-thread `/proc` CPU time,
  `/proc` memory, GPU frequency/busy/temperature, battery temperature, and polls `dumpsys SurfaceFlinger
  --latency` for the `SurfaceView - player.studiodroid/com.termux.x11.MainActivity#0` layer every 1.2 s
  (the ring buffer holds 127 frames = ~2.1 s at 60 fps). Frame timestamps are de-duplicated and sliced with
  pre/post samples. Displayed FPS and frame-time percentiles come from the layer's vsync-quantized
  presentation timestamps (column 1). Lorie's own `frames in 5.0 seconds` logcat lines are reported separately
  and never treated as displayed FPS.
- `focus_cpu.py` / per-thread `/proc` sampling on-device during active touch for quick thread breakdowns.
- Each Studio session is restarted with `studio_ctl.py`: force-stop, set `resolutionScale` in `runtime.xml`,
  set `SD_RES_SCALE`, restore/override `.studio-droid-fflags.json`, launch `RuntimeService ACTION_OPEN` for a
  fresh place, start `MainActivity`, wait until `/tmp/studio-droid-crop` has a stable non-dialog `crop X Y W H`
  with `page place ui 1 caption BenchN.rbxl` and no `loading 1`.
- Actual rendered dimensions are checked against `/tmp/studio-droid-crop` and Studio's log line
  `SceneManager: resizing main targets to WxH` (10% -> crop `423 50 108 161` and main targets `108x161`;
  40% -> `313 50 432 644`; 100% -> `14 50 1072 1598` on the 1080x1610 view).

CPU accounting note: the first harness revision divided thread ticks by the requested drag duration (`DUR`),
but the CPU snapshots straddle the ~1.5 s setup plus the (slow, traced) before/after process scans, so a 15 s
run actually accumulates CPU over a ~21-22 s window. That inflated those baseline percentages by ~1.4-1.5x.
The harness now timestamps before/after snapshots and divides by the midpoint window (`cpu_seconds` in the JSON
results). Comparisons in the "final" table use the corrected denominator. The baseline table is kept as recorded
during the session; compare raw CPU numbers only as rough ratios, and rely on SurfaceFlinger FPS/jank for user
experience. A 15 s touch run also includes the first ~2 s of waking Studio from its idle backoff, so the steady
Lorie 5 s windows are quoted alongside the 15 s average.

## Baseline (before any code change)

User-quoted baseline on this device (previous session): 100% resolution 51.7-53.0 FPS, 10% resolution
55.5-55.7 FPS. Those numbers were taken with a docked Output panel (1080x1252 3D view). Our clean-place
baseline uses the full 1080x1610 view, so absolute numbers are a little lower; the resolution-scaling
behaviour is the same.

| Config (clean place, new session) | Requested / actual 3D target | Displayed FPS (SF vitals) | median / p95 / p99 ms | jank | 1% low | Lorie steady | CPU (legacy, see note) |
|---|---|---|---|---|---|---|---|
| 10%, clean Fast Flags, real touch drag 15 s | 10% / 108x161 | **48.60** | 16.7 / 33.4 / 33.4 | 22.5% | 22.0 FPS | 47-51 FPS | 418.6% |
| 40%, clean Fast Flags, real touch drag 15 s | 40% / 432x644 | **51.33** (run 1: 50.26) | 16.7 / 33.4 / 33.4 | 16.3% (run 1: 18.1%) | 26.6 FPS | 51.8-52.0 FPS | 404.5% |
| 100%, clean Fast Flags, real touch drag 15 s | 100% / 1072x1598 | **41.54** | 16.7 / 50.0 / 66.8 | 35.6% | 9.7 FPS | 42.6-46.2 FPS | 392.2% |
| 100%, original user Fast Flags, real touch drag 15 s | 100% / 1072x1598 | **45.22** | 16.7 / 33.4 / 50.1 | 30.4% | 19.9 FPS | 43.8-47.4 FPS | 417.8% |
| 40% + docked Output (earlier session, touch) | 40% / 432x501 | **55.84** | 16.7 / 33.4 / 33.4 | 6.1% | 19.1 FPS | 57 FPS | 390.9% |

Note: 100% clean with no MSAA override lets Studio use its default MSAA, part of why it is slower than the
original-flag run; the 100% vs 10% comparison at the same quality confirms the earlier observation: reducing the
3D scene by 16x in pixel count only changes displayed FPS by a few percent in the baseline.

### Thread-level baseline breakdown (10% clean, real touch drag 15 s)

| Process / thread | Legacy % of one core | Notes |
|---|---|---|
| RobloxStudioBeta.exe total | 282.5 | |
| `Main` | 78.3 | ~14-16 ms CPU per rendered frame |
| RBX Worker A-G | ~120 combined | worker CPU almost unchanged between 10% and 100% render scale |
| `HttpClient` + 4 `HttpClientHandl` | ~42 combined | every Studio HttpService request busy-polls sockets/wineserver under Wine |
| dxvk-submit / cs / queue / swapchain | ~25 combined | |
| wineserver | 26.4 | server-side sync round trips |
| X server (`app_process` Thread-2, Lorie) | 34.5 | software present copy + per-frame AHB unlock/lock |
| PRoot tracer (`libproot.so`) | 31.6 | ptrace/seccomp syscall interception |
| Android app process | 21.8 | RenderThread 9.7, LorieRenderer 6-9, camera/HTTP pools, UI |
| PulseAudio + parec | 11.0 | streaming silence even in edit mode |
| fill.py (Python in PRoot) | 6.9 | HTTP server threads + watchers |

Per-thread samples of `RobloxStudioBeta.exe` with `simpleperf record -p <studio> -f 500` during a 7 s touch drag
(11,134 samples): 70.3% of cycles are in `unknown` executable mappings (FEX-generated ARM64 JIT code translating
Studio x86-64), 13.8% kernel (wakeups, ptrace/seccomp, page faults), 3.9% `libarm64ecfex.dll` JIT front-end,
1.9% `ntdll.dll`, 1.8% `ntdll.so`, 1.7% libc, 1.6% Turnip, 1.3% `win32u.so`. The bottleneck at low resolution
is not pixel shading; it is the FEX-translated per-frame work plus synchronisation/syscall overhead.

### Key diagnosis

- Even at 108x161 actual render target (10%), the baseline rendered only ~47-53 new frames/s. GPU is mostly idle
  (20% busy at 257 MHz). CPU/sync per frame dominates: Main under FEX, RBX workers, Wine server sync, PRoot
  syscall interception, and (found in this session) Studio's HttpService polling/wineserver traffic.
- Two concrete overheads were removable without touching Studio's renderer or functionality:
  1. `lorieRedraw()` unlocked and relocked the X root AHardwareBuffer every damaged frame; X server Thread-2 used
     32-49% of a core in the baseline and SurfaceFlinger often presented ~48-51 FPS while Lorie drew 59-60/s.
  2. The touch plugin polled the editor camera over localhost HTTP at up to 60 Hz, plus two 5 s HTTP long polls
     (mode and commands). Under Wine/FEX every HttpService request costs several ms of CPU across `HttpClient`,
     its handler threads and wineserver pipe round trips (~40% of a core during a drag).
- XTest direct drag moves the X pointer, and `lorieMoveCursor` marks `cursor.moved`, which makes Lorie redraw and
  swap even if Studio content is late. XTest is therefore useful for isolating presentation but not as a
  content-FPS claim.

## Optimizations implemented

### 1. Lorie: damaged-rect root AHB cache flush instead of per-frame unlock/lock (commit `0d6ee17`)

- **Bottleneck**: `lorieRedraw()` called `LorieBuffer_unlock()` + `LorieBuffer_lock()` on the root
  AHardwareBuffer every damaged frame. On the POCO that costs 0.3-2 ms and stalls on gralloc sync; Thread-2 spent
  32-49% CPU and delayed swap past SurfaceFlinger's latch deadline.
- **Change**: keep the root buffer locked and perform `dc civac` cache maintenance over only the damage rectangles
  (rounded to cache lines), followed by one `dsb sy`, before signalling the renderer. Implemented as
  `LorieBuffer_flushCpuCacheRect()` in `lorie/src/main/cpp/lorie/buffer.c`. The default sync mode is now `2`
  (cache-flush). `LORIE_FRAME_AHB_RELOCK=1` restores unlock/lock, `0` disables sync (experiment only). Non-AHB
  roots, non-aarch64 CPUs (where the helper returns false), and any unsupported buffer fall back to the old
  unlock/lock, so the behavior is safe across Android targets.
- **Measurements**:
  - Isolated presentation (10% clean, XTest direct drag 10 s, 2 runs): displayed FPS **58.45 / 58.95** (from
    47.9-51.1), jank **1.5%** (from 17-25%), X server CPU **8.0%** (from 32-49%).
  - Integrated with the touch path (10% clean, 15 s, before the WebSocket change): displayed FPS **52.00**
    (from 48.60), jank **14.2%** (from 22.5%), 1% low 20.8 FPS; X server Thread-2 dropped from ~34% to ~4-5%.
  - 100%: X server Thread-2 dropped from 48.6% (legacy metric) to 19-22% corrected, though full-resolution
    displayed FPS stayed GPU/scene-bound (see below).
- **Visual validation**: 3 s `screenrecord` at 60 fps during a fast 137°/s touch orbit (174 frames, pulled and
  inspected as a contact sheet); camera orbit, horizon and checkerboard stayed coherent with no horizontal stale
  bands. Camera drag, parts menu and fresh-session layout were checked after a cold start. All 787 unit tests pass.

### 2. Touch plugin: WebSocket push for camera, mode, view and plugin commands (commit `6487712`)

- **Bottleneck**: every Studio `HttpService` request under Wine is expensive. Isolated tests: 3 requests/s total
  still left ~7% HTTP CPU; 65 requests/s cost ~44% of a core. A per-frame `wait=0` poll did not help during a drag
  because input arrives every frame (still one request per frame) and it increased idle wakeups; short-polling
  all endpoints was worse. The editor long poll had the same per-frame request rate while dragging. Mode and
  commands additionally held pending 5 s long polls.
- **Change**: Studio 0.750 exposes `HttpService:CreateWebStreamClient` to plugins. `fill.py` now accepts a
  WebSocket upgrade on `/ws` (RFC 6455 handshake/frames in `WSClient`) and pushes:
  - camera/editor updates from `CONTROLS.editor(0)` as soon as input arrives (woken by `CONTROLS.cv`, with a
    50 ms timeout for stick expiry) — `move`, accumulated `look` deltas, `zoom`, `redraw`;
  - mode/theme/edit-view/addons state whenever it changes (`mode_state_text()`);
  - plugin commands, camera zoom, text size and comment cursor state (`plugin_state_body()`, with immediate wake
    on `wake_plugin()`/`mode_changed()` and a 100 ms fallback check).
  `StudioDroidTouch.luau` opens one `ws://127.0.0.1:8791/ws` stream per edit plugin, merges pushed camera deltas
  into the existing per-frame camera path, applies mode/command pushes in the existing loops, closes the stream
  on unmount, and falls back to the original HTTP long polls while connecting, after errors, or on older Studio.
- **Measurements (10% clean, real touch drag 15 s, same harness)**:
  | Metric | Baseline | Cache-flush only* | Cache-flush + WebSocket stream |
  |---|---|---|---|
  | Displayed FPS (SF) | 48.60 | 52.00 | **55.34** |
  | median / p95 / p99 ms | 16.7 / 33.4 / 33.4 | 16.7 / 33.4 / 33.4 | 16.7 / 33.4 / 33.4 |
  | Jank | 22.5% | 14.2% | **7.9%** |
  | 1% low | 22.0 FPS | 20.8 FPS | **26.6 FPS** |
  | Lorie steady windows | 47-51 FPS | 51.6-54.2 FPS | **54.6-57.4 FPS** |
  | CPU total (corrected window) | — | 295.6% (21.13 s) | **222.3% (22.03 s)** |
  | `HttpClient` (+ handlers) | ~42 legacy % | ~28 corrected % | **6.7%** (one thread) |
  | X server `Thread-2` | 34.5 legacy % | ~4.5% | **4.0%** |
  \* Cache-flush-only 15 s run included the then-current per-frame `wait=0` editor poll; it is the direct
  before/after control for the WebSocket change.
- Final 10% clean thread breakdown (corrected % of one core over the 22.03 s window, from `result_ws_all_r10_clean.json`):
  Studio total 142.8%; Main 50.2%, RBX Worker A 19.1%, Worker B 14.4%, Worker C 8.9%, Worker D 5.6%,
  `dxvk-submit` 7.8%, `dxvk-cs` 3.9%, `HttpClient` 6.7%. Other processes: PRoot 23.3%, Android app 20.6%
  (RenderThread 7.0%, LorieRenderer 5.1%), wineserver 16.4%, PulseAudio+parec 7.8%, X server 4.9%,
  fill.py 4.4%.
- **Behavior validation** (fresh session on device): 1.2 s touch drag rotated the camera (screenshot
  difference and visual check), a 1 s camera-orbit screen recording looked coherent, `parts` command from the
  command file opened the Parts menu via the stream within 1 s, and no `camera stream` or `mode unavailable`
  warnings were logged. HTTP fallback strings/loops remain covered by static tests; unmount closes the client.

### 3. Explorer: short-poll the multi-select toggle (commit `7361370`)

- `explorer_search.luau` no longer holds a 5 s `/multiselect?wait=5&have=...` long poll; it checks the plain
  `/multiselect` endpoint every 0.5 s while its buttons are mounted. Toggle state changes rarely and the button
  updates optimistically on press, so this avoids another pending HttpService request with no user-visible cost.

## Full-resolution / daily-config results (final APK)

| Config (clean place, real touch 15 s) | Baseline displayed FPS / jank | Final displayed FPS / jank | Final 1% low | Final Lorie steady | Final CPU (corrected window) |
|---|---|---|---|---|---|
| 10% clean | 48.60 / 22.5% | **55.34 / 7.9%** | 26.6 FPS | 54.6-57.4 FPS | 222.3% (22.03 s) |
| 40% clean | 51.33 / 16.3% (run 1 50.26 / 18.1%) | 50.66 / 15.1% | 16.0 FPS | 53.0-53.8 FPS | 296.7% (21.75 s) |
| 100% clean | 41.54 / 35.6% | not rerun | — | — | — |
| 100% original user flags | 45.22 / 30.4% | 43.70 / 33.6% and 44.44 / 29.8% (2 runs) | 16.8 / 14.4 FPS | 52.2-53.4 FPS | 303.5% / 276.5% (21.5 s) |

Interpretation:

- At **10%** the scene is tiny (108x161); CPU/sync overhead was the cap. Removing per-frame AHB relock and
  per-frame HTTP polling raised displayed FPS by ~14% and cut jank from 22.5% to 7.9%; Studio total CPU fell
  substantially and steady Lorie redraws reached 55-57 fps.
- At **40%** (432x644) the final session's steady Lorie windows were 53.0-53.8 FPS vs baseline ~52 FPS, but the
  15 s displayed average was within run-to-run noise (50.66 vs 50.26-51.33) because the warm-up/idle ramp differs
  between sessions; GPU was 35-39% busy at 257 MHz, and per-frame scene work becomes co-limiting. X server CPU
  and HTTP/wineserver CPU are lower, so battery/thermal headroom improves without a large FPS jump.
- At **100%** original user flags the final runs were 43.70 and 44.44 displayed FPS vs baseline 45.22 (within
  noise; jank 29.8-33.6% vs 30.4%). Lorie redraw windows were higher (52-55 vs 44-47) and X server CPU was lower
  (Thread-2 ~19-22% vs ~48.6 legacy), but GPU was 60-71% busy at 342 MHz and full-resolution rendering/present
  timing dominates; there is no measured displayed-FPS gain at 100% in this setup.

## Rejected experiments / notes

| Experiment | Result | Verdict |
|---|---|---|
| `LORIE_POST_SWAP_CLEAR=0` | 10% XTest 10 s: 49.5 / 47.5 FPS, jank 20-26% (baseline 48-51) | No benefit; keep post-swap guard |
| `LORIE_DRAW_ON_DEMAND=1` | 10% XTest 10 s: 47.5 / 46.7 FPS, jank 25-28% | Worse; keep off |
| `LORIE_FRAME_AHB_RELOCK=0` | 10% XTest: 55.4 / 56.1 FPS, jank 6-8% | Faster but can show stale bands; superseded by damaged-rect cache flush |
| Full-root `dc civac` flush (before limiting to damage rects) | 10% XTest: 45.8 / 47.7 FPS, jank 25-28% | Flushed the 27 MB X root every frame (~1.6 ms); fixed by damage rects |
| Per-frame editor poll `wait=0` instead of `wait=0.5` long poll | No active-CPU win (one request/frame while dragging); more idle requests | Replaced by WebSocket push with HTTP long-poll fallback |
| Short-polling all plugin endpoints (mode 1 Hz + plugincmd 4 Hz + editor 60 Hz) | HTTP stack ~44% of a core; even 3 req/s total left ~7% | Per-request Studio HttpService cost dominates; use one WebSocket push stream |
| Wi-Fi off check | Sockets stayed open via Tailscale/VPN; inconclusive | Reverted; Wi-Fi restored |
| Screen-record fast orbit | No stale horizontal bands with cache-flush mode 2 | Cache-flush validated |

## Remaining opportunities

1. **Native Vulkan path (tested, no gain)**: adding `FFlagDebugGraphicsPreferVulkan=true` +
   `FFlagDebugGraphicsDisableDirect3D11=true` switched Studio to its own Vulkan renderer on Turnip/Adreno 630
   (`Using graphics mode 6-Vulkan`, no `dxvk-*` threads, no crashes) and cut total app CPU use by about 9%, but the
   frame rate did not improve. At 40% it tied DXVK (slow swipe 51.9 vs 51.1 FPS, 60 Hz drag 52.1 vs 52.4) and at
   100% it was slower on the slow swipe (37.9 vs 41.9 FPS) with only a marginal drag gain (46.7 vs 45.6). At 100%
   the GPU usually ran at 342 MHz with DXVK and 257 MHz with Vulkan during slow swipes. DXVK remains the default.
2. **FEX tuning (tested, no gain retained)**. Multiblock is active. The block-size, lookup-cache and
   fixed-clock tests below found no reliable FPS gain, and an upstream FEX-2612.1 build did not separate
   from FEX-2610 on the same drag. Time spent running translated Studio code includes the application's
   own work.
3. **Wine and PRoot scheduling**. The POCO uses Wine server synchronization. The experiments below
   measure time spent waiting and waking threads and test a faster CPU set for the PRoot tracer.
4. **WebSocket receive cost**: Studio receives 60 Hz WebSocket messages during a drag; `HttpClient` still
   spends ~6.7% avg (10% during active sampling) receiving them. A lower message rate with interpolation or
   binary/simple payloads could shave a few more percent, balanced against camera latency.
5. **Scene-bound 40-100%**: GPU/raster and Main/worker costs dominate there; profile Workerdraw/render passes
   and test Fast Flags (MSAA, lighting/shadows); the Vulkan backend was tested (item 1) and did not help.
6. **Audio pipeline**: PulseAudio + parec + Studio audio thread ~10-15% CPU for silence; consider idle
   suspend without breaking sound in Play.
7. **Idle behaviour**: Studio renders ~50-60 fps while active but idles slowly (20 s backoff); measure/consider
   safe wake/sleep tuning.
8. **Startup time**: ~72-88 s from launch to stable place on the POCO; FEX disk cache and plugin loading
   dominate; investigate mark timings.
9. **Memory**: Studio ~2.2-2.3 GB PSS + small swap; reduce pressure/swap without disabling features.
10. **Play mode**: `/controls/server?wait=0.5` and `/playcmd?wait=5` still use HTTP long polls; the same
    WebSocket push could cover play-mode server/client control traffic if profiling shows it costs CPU there.

## Commits and tests

- `0d6ee17` Lorie: flush damaged root AHB cache rects instead of per-frame relock
- `6487712` Touch plugin: push camera, mode and commands over a plugin WebSocket
- `7361370` Explorer: short-poll multi-select toggle instead of a HTTP long poll
- Regression tests: `tests/test_lorie_root_sync.py`, `tests/test_touch_stream.py`,
  `tests/test_explorer_toggle_poll.py`
- Full test suite: `python3 -m unittest discover -s tests` -> **787 tests OK**
- Release APK built with `ANDROID_HOME=/mnt/storage/Android/Sdk ./gradlew :studio:assembleRelease` (version
  unchanged, no release pushed): `studio/build/outputs/apk/release/studio-droid-release.apk`.

## Final device state

Temporary test setup was restored after validation: app force-stopped; `runtime.xml` restored from
`/data/local/tmp/backup/runtime.xml` (`resolutionScale=40`); user Fast Flags restored from the backup; experiment
knob `.studio-droid-frame-relock` removed; `BenchSpin.lua`, `TestWSProbe.lua` and Bench copies/command files
removed; the only device-side files left are the installed test APK (same version/signing, data preserved) and
the backup directory under `/data/local/tmp/backup/`.

## Follow-up on the 40% camera regression

On the POCO F1, the portrait Baseplate viewport stayed at 432 × 644 throughout each sample.
The slow gesture alternated `input swipe 600 1100 770 1100 2350` and its reverse. The second
gesture used a 60 Hz touch injector between x=250 and 800 at y=1000. These gestures differ
in speed and injection method. Compare builds within a gesture. Each sample covers about
18 seconds of SurfaceFlinger presentation timestamps after two seconds of movement.
The percentage counts intervals longer than 25 ms.

| Build | Slow swipe FPS | Slow frames | 60 Hz drag FPS |
|---|---:|---:|---:|
| Published 0.0.8 | 52.7–52.9 | 12.8–12.9% | 53.0 |
| 6017d6e | 44.1–44.2 | 32.8–33.0% | — |
| Stream fixes alone | 43.3–44.1 | 33.2–34.7% | 52.8 |
| Stream fixes and frame-paced camera | 50.5 | 16.5% | 53.8 |

The Android worker could send multiple camera requests between display frames. Accumulating
look and zoom deltas until the next frame reduced Python CPU on the slow swipe from about
29% to 11% of one core. The initial paced build also measured 50.9 FPS before the final
finger-lift fix. Reverting the graphics synchronization path alone (42.9 FPS) or restoring
the old HTTP touch scripts alone (43.1 FPS) did not recover the baseline. Input timing
accounts for much of the gap. The remaining ~2 FPS varied between sessions.

The stream now refreshes a held stick before the plugin timeout and queues repeated commands.
The camera worker allows one request in flight. A normal lift preserves pending motion,
and cancellation clears it. Stick and button updates take their own path.

### Repeat comparison at 40%

Each run used a fresh Baseplate and the same slow swipe. Studio extracted its own scripts.
After launch, the tester checked the installed APK and matched the deployed fill.py,
StudioDroidTouch.luau and explorer_search.luau against that APK.

| Run | Build | Battery temperature | FPS | Intervals over 25 ms |
|---|---|---:|---:|---:|
| A | Published 0.0.8 | 41.0 °C | 52.36 | 12.8% |
| B | Patched | 43.8 °C | 50.55 | 16.5% |
| C | Patched | 41.8 °C | 52.32 | 14.0% |
| D | Published 0.0.8 | 40.8 °C | 52.47 | 13.4% |

Near 41 °C, the patched run fell within 0.15 FPS of both published runs. The warmer
patched run had more long frames. Heat may contribute, but only one patched run was
sampled at each temperature and CPU/GPU temperatures were unavailable for this comparison.
The earlier 41.84 FPS result after manually copying scripts did not repeat.

### Native Vulkan instead of DXVK at 40% and 100%

The next untested lever was Studio's own Vulkan renderer. Studio was already shipping the
two flags on its software-Vulkan and low-memory tiers, so the change was config only:
`FFlagDebugGraphicsPreferVulkan` and `FFlagDebugGraphicsDisableDirect3D11` added to the
user Fast Flags. The original flags file was backed up and restored afterwards.

The switch worked. The Studio log changed from `Using graphics mode 2-Direct3D11` with
`dxvk-submit`, `dxvk-cs` and `dxvk-queue` threads to `Using graphics mode 6-Vulkan` with
`Vulkan Device: Turnip Adreno (TM) 630` and no `dxvk-*` threads, with no device loss or
render errors. Total app CPU use fell from about 3.00–3.10 cores to 2.73–2.83 cores,
a saving of roughly 0.27 core or 9% of the baseline.

| Scale and gesture | DXVK | Native Vulkan | Difference |
|---|---:|---:|---:|
| 40% slow swipe | 51.06 | 51.86 | +0.80 |
| 40% 60 Hz drag | 52.42 | 52.12 | -0.30 |
| 100% slow swipe | 41.91 | 37.89 | -4.02 |
| 100% 60 Hz drag | 45.55 | 46.69 | +1.14 |

Each row averages two runs taken at matched starting temperature, alternating the backend
order. Slow-swipe samples vary by 1-2 FPS between runs, so the 40% rows and the 100% drag
row are ties. The 100% slow-swipe loss repeated in both pairs (-4.39 and -3.64 FPS) and is
larger than that spread. At 100% the DXVK runs mostly held a 342 MHz GPU clock while the
Vulkan runs stayed at 257 MHz, which fits the loss, but the clock was sampled rather than
forced. The backend was not adopted, so the app keeps DXVK.

### FEX block size and lookup caches on the POCO F1

The original FEX disk cache header and the file open in Studio both recorded
`Multiblock=true` and `MaxInst=5000`. Soda's packaged Config.json lists 500.
Setting `FEX_MAXINST=500` created a separate cache with 500 in its header.
The tests preserved TSO, host feature detection, DXVK and user Fast Flags.

Nine fresh Baseplate launches used the patched APK. Each measurement used 18 seconds
of SurfaceFlinger presentation times after warmup. At 40%, the first 60 Hz drag
screen measured 50.57 FPS on default settings, 50.34 with explicit 5000, 51.95 with
500, 51.44 with L2 enabled and 50.28 with a fixed L1. Enabling L2 added 29.8 MiB
of resident lookup memory. Fixed L1 used 32.4 MiB compared with 4.1 MiB by default.

The remaining four launches compared warm caches. Each cell lists the default
first and 500 second. Slow frames took over 25 ms.

| Scale and gesture | FPS | Slow frames | 1% low FPS | Mean battery °C |
|---|---:|---:|---:|---:|
| 40% drag | 50.63 / 51.13 | 15.4% / 13.7% | 15.39 / 15.39 | 42.2 / 41.1 |
| 40% slow swipe | 50.01 / 51.56 | 17.4% / 13.9% | 18.57 / 17.37 | 42.4 / 41.3 |
| 100% drag | 44.90 / 43.81 | 29.2% / 30.8% | 15.96 / 13.30 | 43.4 / 44.3 |
| 100% slow swipe | 44.65 / 43.79 | 30.3% / 32.7% | 17.10 / 16.51 | 43.9 / 44.7 |

At 40% (432 × 644), 500 ran first. At 100% (1072 × 1598), the default ran first.
The cooler run won every pair. One pair per gesture and scale cannot separate
temperature, run order and block size. The initial drop in JIT memory with 500
also disappeared on repeat. No FEX changes were retained.

### Wine and PRoot scheduling on the POCO F1

The kernel probe selected server synchronization. The Studio process had WINEESYNC,
WINEFSYNC and WINENTSYNC all set to 0. A nine-second simpleperf profile during a 60 Hz
Baseplate camera drag sampled only the main PRoot tracer and wineserver. Of 2,176 samples
weighted by cycles, kernel symbols accounted for 74% of the two processes' combined work.
The largest entries were try_to_wake_up (14.3%), __wake_up_sync_key (11.7%) and
wait_consider_task (11.1%). These percentages do not describe total app CPU usage.

The first 40% session allowed CPUs 0–3 and 6–7. The table averages 18-second SurfaceFlinger
windows using the same 60 Hz drag. The order was default, Wine, PRoot, both, both on little
cores, default, then the reverse sequence. The separate audio tracer stayed unchanged.

| CPU placement | Runs | FPS | Intervals over 25 ms | PRoot CPU (% of one core) |
|---|---:|---:|---:|---:|
| Default | 3 | 51.59 | 14.0% | 25.6 |
| wineserver on fast cores | 2 | 52.73 | 12.6% | 22.2 |
| PRoot on fast cores | 2 | 53.21 | 10.6% | 15.5 |
| Both on fast cores | 2 | 51.67 | 14.3% | 14.8 |
| Both on little cores | 2 | 51.70 | 13.9% | 26.3 |

With only the tracer on fast cores, its mean time waiting in the run queue fell from
2.47 to 1.57 seconds per ~21-second gesture (Linux schedstat). A separate priority check
at nice −4 on both, wineserver alone or PRoot alone gave 51.39, 51.81 and 51.72 FPS
respectively, versus 50.95 in the trailing default sample. Priority remains unchanged.

In the repeat sessions Android allowed CPUs 0–7. The experimental setting used 4–7 for
the tracer. Each row averages three 18-second samples per setting within the same session,
using the same camera drag. The 100% session ran first, starting at the default. The 40%
session started with the experimental setting. The first column of each pair is the default.

| Scale | FPS | Intervals over 25 ms | 1% low FPS | Battery °C |
|---|---:|---:|---:|---:|
| 40% | 52.90 / 52.18 | 11.9% / 13.8% | 20.01 / 21.57 | 45.7 / 45.7 |
| 100% | 48.28 / 49.25 | 22.6% / 20.1% | 19.71 / 19.95 | 45.2 / 45.3 |

The initial gain at 40% reversed on repeat. The 100% difference is small compared with the
spread within each group. Lower tracer CPU time on fast cores does not establish a battery
saving. Keep normal scheduling by default.

For a local experiment, run `echo 1 > /root/.studio-droid-proot-fast` in the built-in
Terminal and restart Studio. Remove it with `rm -f /root/.studio-droid-proot-fast` and
restart to revert. At launch the window helper checks its own tracer's name and UID.
It requires at least two permitted cores with maximum frequencies at least 25% above
the slowest permitted core. Unsupported or inaccessible CPU information leaves scheduling
unchanged. Look for `PRoot tracer CPUs` in the window helper log to verify activation.

### Fixed-clock FEX follow-up and upstream FEX-2612.1

The earlier FEX tuning runs used one fresh session per setting and let the CPU governor vary
between starts. A follow-up locked the little cluster to 1.5168 GHz and the big cluster to
2.0928 GHz (`userspace`; `schedutil` restored after each run), kept the GPU at its 257 MHz
40% clock, and measured two 18 s real 60 Hz touch-drag windows per session after a 12 s
warm-up. The viewport was 432 × 644 and battery temperatures were 40.7–41.8 °C. The order was
FEX-2610 default, L2 enabled, L2 enabled, FEX-2610 default.

| FEX configuration | Sessions / windows | FPS mean (range) | Jank | Studio CPU (% of one core) |
|---|---:|---:|---:|---:|
| FEX-2610 default | 2 / 4 | 51.25 (50.89–51.49) | 14.1% | 213.7% |
| FEX-2610 `FEX_DISABLEL2CACHE=0` | 2 / 4 | 51.73 (51.07–52.45) | 13.4% | 215.7% |
| FEX-2612.1 default | 2 / 4 | 51.38 (50.74–51.86) | 14.0% | 212.2% |

Enabling L2 added 30–32 MB of resident lookup memory but did not lower CPU use. Its 0.48 FPS
mean difference is smaller than the 1.38 FPS spread within the L2 group, and the two L2
sessions disagreed (one near 51.2 FPS, the other near 52.3 FPS). Other single fixed-clock screens also stayed
inside the default range: `FEX_MAXINST=5000` measured 52.02 FPS and 211.4% Studio CPU,
`FEX_PROFILESTATS=0` measured 51.50 FPS and 213.1%, and
`FEX_DYNAMICL1CACHEINCREASECOUNTHEURISTIC=10` with `...DECREASECOUNTHEURISTIC=0` measured
52.02 FPS and 216.8%. The dynamic-L1 heuristic never grew the 8K-entry minimum (L1 mapping
RSS stayed at about 4.4 MB across the process). These are single 18 s windows and are not
claims of a win.

The same follow-up built upstream **FEX-2612.1** from tag `FEX-2612.1` using the documented
llvm-mingw 20261006 toolchain (clang 23.1.3, Release, `ENABLE_LTO=False`, generic/no CPU
tuning), matching `.github/workflows/wine_build`. `Source/Windows/UnixLib` was cross-compiled
for AArch64 with Arm GNU Toolchain 13.3.1. Upstream 2611/2612 include several code-generation
changes over the bundled FEX-2610: a syscall-return L1 fast path, inline 128-bit division,
SHA1/SHA256 peepholes, SHUFPS lowering, `preserve_all` enabled on MinGW, a Wine CPU-count
fix and the cache-maintenance-op correction. The new ARM64EC/WOW64 DLLs and UnixLib `.so`
files were installed temporarily across all ten on-device FEX copies, with the original
files and the 547 MB FEX-2610 disk cache backed up first. FEX-2612.1 bumped the disk-cache
format from 30 to 52, so it started from a fresh cache (314 MB after three launches).

FEX-2612.1 loaded cleanly (no crashpad/logcat fatal events, same 432 × 644 viewport, same
FEX environment). A cold-cache launch took 114.7 s; two warm launches took 94.7 s and
104.8 s, comparable to FEX-2610's 97.7–104.8 s warm launches with the same locked clocks.
The steady 40% touch-drag result is the table above: +0.13 FPS mean and −0.7% Studio CPU
relative to FEX-2610, well within session spread. The new `FEXMem_ThreadState` mapping was
smaller (~0.5 MB versus ~0.8 MB), but `FEXMemJIT` RSS was unchanged (~195 MB). None of the
workloads exercised here (Baseplate camera drag) showed a measurable FPS gain, and upgrading
would force a disk-cache rebuild, so FEX-2610 remains bundled.

All ten FEX binaries, the original 547 MB disk cache, `env.sh` and `runtime.xml` were restored
and hash-verified after the follow-up; temporary places and device harness files were removed.
Raw sessions, logs and the built artifacts are in `/tmp/opencode/fex-followup/` (evidence
under `evidence/`, artifacts under `fex2612/`).
