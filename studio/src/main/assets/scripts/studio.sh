# Roblox Studio inside the app's PRoot rootfs.
#   studio.sh install     download Roblox's official installer and run it (bring your own installer)
#   studio.sh run [ARG]   start the newest installed Studio (optionally on a file or roblox-studio: link)
#   studio.sh audio       Studio's sound as raw 48 kHz stereo s16le on stdout, which the app plays
# Both keep running until every Wine process of the prefix has exited: PRoot ends the whole session
# when this script ends, and the installer exits right after it has launched Studio.
# Its notes (FEX host features) on stderr: stdout is the PCM in "audio" (one 73-byte line put every sample off by
# a byte: loud crunchy noise), and the log gets both either way.
[ "${1:-}" = run ] && SD_STUDIO_RUN=1
. /opt/studio-droid/scripts/env.sh >&2

INSTALLER_URL=https://setup.rbxcdn.com/RobloxStudioInstaller.exe

# Web links Studio opens go to Android's browser (see xdg-open); keep it current after app updates.
install -m 755 /opt/studio-droid/scripts/xdg-open /usr/local/bin/xdg-open 2>/dev/null

# Studio's UI scale follows Windows' DPI: the app passes SD_DPI (see Runtime.studioDpi), the same DPI
# the X server reports; if the two differ Wine scales every window by their ratio.
# Applied before Studio starts; Wine reads it when the session starts.
set_dpi() {
    local dpi=${SD_DPI:-96}
    # Mobile mode: no Windows double-clicks. Two quick taps on the touch layout reached Studio as a press,
    # then a double-click message, which Roblox's input never reports as a press (only its release), so a
    # second tap within half a second was lost. The touch plugin detects its own double taps.
    local dblclick=500
    # Mobile mode: one line per wheel notch (Windows' default is 3). A finger dragging sends a notch per line
    # of travel, so scripts, Explorer and Properties follow the finger line by line instead of jumping.
    local wheel=3
    case "$(cat /tmp/studio-droid-mode 2>/dev/null || true)" in mobile\ *) dblclick=1 wheel=1 ;; esac
    local stamp="$WINEPREFIX/.studio-droid-dpi"
    # Studio's own theme follows the app's (Places > Theme; "auto": the phone's dark mode as recorded last). Studio
    # reads it when it starts (a plugin can't change it: the setting is read-only to plugins).
    local studio_theme=Dark
    [ "$(cut -d' ' -f1 /tmp/studio-droid-theme 2>/dev/null || true)" = light ] && studio_theme=Light
    local stamp_value="$dpi-perf1-dbl$dblclick-wheel$wheel-$studio_theme"   # bump to re-apply the Wine performance keys once
    # The registry write is a full Wine process. Keep it only for a new DPI or a new prefix.
    if [ "${1:-}" != force ] && [ -f "$stamp" ] && [ "$(cat "$stamp")" = "$stamp_value" ] \
            && [ -f /tmp/studio-droid-dpi.reg ]; then
        if [ -f "$WINEPREFIX/user.reg" ] && ! grep -q '^"CurrentTheme"="'"$studio_theme"'"$' "$WINEPREFIX/user.reg"; then
            python3 /opt/studio-droid/scripts/places.py settheme "$studio_theme" >/dev/null 2>&1 || true
        fi
        return
    fi
    printf 'REGEDIT4\n\n[HKEY_CURRENT_USER\\Control Panel\\Desktop]\n"LogPixels"=dword:%08x\n\n[HKEY_LOCAL_MACHINE\\System\\CurrentControlSet\\Hardware Profiles\\Current\\Software\\Fonts]\n"LogPixels"=dword:%08x\n' "$dpi" "$dpi" > /tmp/studio-droid-dpi.reg
    # Soda enables Proton's mode emulation by default. On a resizable Android display it
    # retains stale virtual dimensions and overflows Wine's fractional DPI calculation.
    # In this Wine tree EmulateModelist is inverted: Y selects the actual X mode list.
    cat >> /tmp/studio-droid-dpi.reg <<'REG'

[HKEY_CURRENT_USER\Software\Wine\X11 Driver]
"EmulateModeset"="N"
"EmulateModelist"="Y"
"Decorated"="N"

[HKEY_LOCAL_MACHINE\System\CurrentControlSet\Services\winebus]
"Start"=dword:00000004

[HKEY_LOCAL_MACHINE\System\CurrentControlSet\Services\winehid]
"Start"=dword:00000004

[HKEY_LOCAL_MACHINE\System\CurrentControlSet\Services\wineusb]
"Start"=dword:00000004

[HKEY_LOCAL_MACHINE\System\CurrentControlSet\Services\winebth]
"Start"=dword:00000004
REG
    printf '\n[HKEY_CURRENT_USER\\Control Panel\\Mouse]\n"DoubleClickSpeed"="%s"\n' "$dblclick" >> /tmp/studio-droid-dpi.reg
    printf '\n[HKEY_CURRENT_USER\\Control Panel\\Desktop]\n"WheelScrollLines"="%s"\n' "$wheel" >> /tmp/studio-droid-dpi.reg
    printf '\n[HKEY_CURRENT_USER\\Software\\Roblox\\RobloxStudio\\Themes]\n"CurrentTheme"="%s"\n' "$studio_theme" >> /tmp/studio-droid-dpi.reg
    $WINE regedit /S /tmp/studio-droid-dpi.reg
    printf '%s' "$stamp_value" > "$stamp"
    say "UI scale: $dpi DPI"
}

# Studio's flag overrides (ClientSettings/ClientAppSettings.json in the version folder, merged, so
# other overrides survive). Roblox A/B-tests the sign-in screen: installs outside the rollout get a
# WebView2 dialog, which keeps dying here; inside it they get the built-in page with QR quick
# sign-in. Put every install in the rollout. Studio updates into a new folder: done on every start.
set_flags() {
    python3 - "$1/ClientSettings/ClientAppSettings.json" <<'PY'
import glob, json, os, shutil, sys
path = sys.argv[1]
offline_port = os.environ.get('SD_OFFLINE_PROXY_PORT', '').strip()
try:
    flags = json.load(open(path))
except (OSError, ValueError):
    flags = {}
# Your own flags (File > Fast Flags, FastFlagsActivity) are laid over the app's further down. What went in last
# time comes out first, so one removed in the editor doesn't stay behind in Studio's file.
user_file = os.environ.get('SD_USER_FLAGS', '/root/.studio-droid-fflags.json')
applied_file = os.path.join(os.path.dirname(path), '.studio-droid-user-flags.json')
try:
    for name in json.load(open(applied_file)):
        flags.pop(name, None)
except (OSError, ValueError, TypeError):
    pass
flags['FIntStudioLoginPageRolloutPercent4'] = 100
# Under Wine/box64/FEX (especially on low-RAM phones), Studio's startup auth checks can time out
# while main-thread init and DNS/TLS run (defaults in 0.749: 3 s cookie check, 25 s token refresh).
# When AuthenticateOnStartup times out, Studio deletes the user's security cookies and forces a
# fresh login. Both flags are registered as static FInt in RobloxStudioBeta.exe.
flags['FIntStudioLoginAccessTokenRefreshTimeoutMs'] = 180000
flags['FIntStudioValidateCookieOnCachedLoginTimeoutMs'] = 30000
# HttpService's budget (default 500 a minute, shared by every plugin): the touch plugin talks to the app over
# 127.0.0.1 only, and a camera drag in edit mode is a request a frame (/controls/editor). About 20 s into a
# drag the budget was spent: the camera then moved 2-3 times a second, and the app's other channels (mode,
# commands) failed with "Number of requests exceeded limit" until it refilled.
flags['DFIntUserHttpRequestsPerMinuteLimit'] = 20000
# Cloud plugins (cloud_<asset id>): loaded automatically when SD_CLOUD_PLUGINS=1 (the default on
# 6 GB+ devices, or when toggled on in Settings / the Places low-memory popup). When SD_CLOUD_PLUGINS=0,
# every cloud ID in the stash and InstalledPlugins is added to FStringExternalUserPluginLoadDenyList
# to save RAM on constrained devices. Roblox's own 12 default blocked plugins always survive.
version_dir = os.path.dirname(os.path.dirname(path))
roblox_root = os.path.dirname(os.path.dirname(version_dir))
cloud_plugins = os.environ.get('SD_CLOUD_PLUGINS', '1') != '0'
deny = set('''AutomaticRun.rbxm,AvatarImporter.rbxm,CageMeshMigrationTool.rbxm,CollectionDebugger.rbxm,
DeveloperInspector.rbxm,DeveloperStorybook.rbxm,DynamicHeadExportTool.rbxm,Flipbook.rbxm,
InternalAvatarTools.rbxm,NestedPackagePublisher.rbxm,RoduxDevtools.rbxm,SuperTemplate.rbxm,
UserInputPlayback.rbxm'''.replace('\n', '').split(','))
try:
    remote = json.load(open(os.path.join(roblox_root, 'ClientSettings', 'StudioAppSettings.json')))
    deny.update(filter(None, str(remote.get('FStringExternalUserPluginLoadDenyList', '')).split(',')))
except (OSError, ValueError):
    pass
if cloud_plugins:
    deny = {e for e in deny if not (e.startswith('cloud_') and e[6:].isdigit())}
else:
    deny.update(filter(None, flags.get('FStringExternalUserPluginLoadDenyList', '').split(',')))
    cloud_root = os.path.join(version_dir, '.studio-droid-mobile-cloud')
    for root, dirs, _ in os.walk(cloud_root):
        if os.path.basename(root) == 'InstalledPlugins':
            deny.update('cloud_' + d for d in dirs if d.isdigit() and d != '0')
    for pattern in ('*/InstalledPlugins', 'Versions/*/InstalledPlugins', 'Versions/*/*/InstalledPlugins'):
        for folder in glob.glob(os.path.join(roblox_root, pattern)):
            for walk_root, dirs, _ in os.walk(folder):
                rel_depth = os.path.relpath(walk_root, folder)
                depth = 0 if rel_depth == '.' else rel_depth.count(os.sep) + 1
                if depth > 2:
                    dirs[:] = []
                    continue
                for e in dirs:
                    if e.isdigit() and e != '0':
                        deny.add('cloud_' + e)
                    elif e.startswith('cloud_') and e[6:].isdigit() and e[6:] != '0':
                        deny.add(e)
    # Also harvest cloud_<id> names from the newest Studio log so any cloud plugins Studio tried to
    # download on a fresh install are denied on the very next launch even if their folder wasn't kept.
    try:
        logs = sorted(glob.glob(os.path.join(roblox_root, 'logs', '*_Studio_*_last.log')),
                      key=os.path.getmtime, reverse=True)
        if logs:
            import re
            for lp in logs[:5]:
                try:
                    with open(lp, 'r', encoding='utf-8', errors='ignore') as lf:
                        text = lf.read(1048576)
                        for cid in re.findall(r'\bcloud_(\d+)\b|type=Cloud\s+assetId=(\d+)', text):
                            cid = cid[0] or cid[1]
                            if cid and cid != '0':
                                deny.add('cloud_' + cid)
                except OSError:
                    pass
    except OSError:
        pass
flags['FStringExternalUserPluginLoadDenyList'] = ','.join(sorted(deny))
# Phones under 6 GB: Studio refuses to start below MininumRequiredMemoryInMB (Roblox's spelling;
# 2560 MB in 0.745/0.746), showing "This system does not meet the minimum requirements" behind the
# app's loading cover. Studio compares its own reading of total RAM with the flag, and on a 2.7 GB
# Galaxy A20 that came out below 2560. The check is the flag alone (RobloxStudioBeta.exe 0.746,
# 0x143b6d24e), so 0 lets these phones start. Both prefixes: the binary doesn't say which one it is.
if os.environ.get('SD_LOW_MEMORY') == '2':
    flags['FIntMininumRequiredMemoryInMB'] = 0
    flags['DFIntMininumRequiredMemoryInMB'] = 0
    flags['FIntMaxCloudAssetDimension'] = 256
    # Bypass DXVK (D3D11 -> Vulkan translation) and talk straight to Vulkan (llvmpipe/Turnip),
    # force Voxel lighting + lowest FRM quality, disable Future-is-Bright shadows / post-FX / grass /
    # wind / telemetry, and cap render FPS so llvmpipe does not starve Studio's Qt UI / MainThread.
    flags['FFlagDebugGraphicsPreferVulkan'] = True
    flags['FFlagDebugGraphicsDisableDirect3D11'] = True
    flags['DFFlagDebugRenderForceTechnologyVoxel'] = True
    flags['FFlagLightingDefaultTechnologyFuture'] = False
    flags['DFIntDebugFRMQualityLevelOverride'] = 1
    flags['DFIntDebugDynamicRenderKiloPixels'] = 300
    flags['FIntDebugForceMSAASamples'] = 1
    flags['DFFlagTextureQualityOverrideEnabled'] = True
    flags['DFIntTextureQualityOverride'] = 1
    flags['FIntRenderShadowIntensity'] = 0
    flags['FFlagRenderNoLowFrmBloom'] = True
    flags['FFlagDisablePostFx'] = True
    flags['FFlagGlobalWindRendering'] = False
    flags['FIntFRMMinGrassDistance'] = 0
    flags['FIntFRMMaxGrassDistance'] = 0
    flags['FIntRenderGrassDetailStrands'] = 0
    flags['DFIntCSGLevelOfDetailSwitchingDistance'] = 0
    flags['DFIntCSGLevelOfDetailSwitchingDistanceL12'] = 0
    flags['DFIntCSGLevelOfDetailSwitchingDistanceL23'] = 0
    flags['DFIntCSGLevelOfDetailSwitchingDistanceL34'] = 0
    flags['DFIntTaskSchedulerTargetFps'] = 20
    flags['FFlagDebugDisableTelemetryEphemeralCounter'] = True
    flags['FFlagDebugDisableTelemetryEphemeralStat'] = True
    flags['FFlagDebugDisableTelemetryEventIngest'] = True
    flags['FFlagDebugDisableTelemetryPoint'] = True
    flags['FFlagDebugDisableTelemetryV2Counter'] = True
    flags['FFlagDebugDisableTelemetryV2Event'] = True
    flags['FFlagDebugDisableTelemetryV2Stat'] = True
    flags['DFFlagEnableLightstepReporting2'] = False
    flags['DFIntLightstepHTTPReportCollectorEnablePercent2'] = 0
    flags['DFFlagBaseNetworkMetrics'] = False
    flags['FIntStudioResendTelemetryIntervalSeconds'] = 86400
elif os.environ.get('SD_LVP_SYNC') == '1' or os.environ.get('SD_PANVK_ACTIVE') == '1':
    # Keep the lightweight native Vulkan profile on both Lavapipe and G57.
    # Only Lavapipe needs the software renderer cap and the lvpsync layer.
    for _k in (
        'FIntMininumRequiredMemoryInMB', 'DFIntMininumRequiredMemoryInMB',
        'FIntMaxCloudAssetDimension',
        'DFFlagTextureQualityOverrideEnabled', 'DFIntTextureQualityOverride',
        'DFIntCSGLevelOfDetailSwitchingDistance', 'DFIntCSGLevelOfDetailSwitchingDistanceL12',
        'DFIntCSGLevelOfDetailSwitchingDistanceL23', 'DFIntCSGLevelOfDetailSwitchingDistanceL34',
        'FFlagDebugDisableTelemetryEphemeralCounter', 'FFlagDebugDisableTelemetryEphemeralStat',
        'FFlagDebugDisableTelemetryEventIngest', 'FFlagDebugDisableTelemetryPoint',
        'FFlagDebugDisableTelemetryV2Counter', 'FFlagDebugDisableTelemetryV2Event',
        'FFlagDebugDisableTelemetryV2Stat',
        'DFFlagEnableLightstepReporting2', 'DFIntLightstepHTTPReportCollectorEnablePercent2',
        'DFFlagBaseNetworkMetrics', 'FIntStudioResendTelemetryIntervalSeconds',
    ):
        flags.pop(_k, None)
    flags['FFlagDebugGraphicsPreferVulkan'] = True
    flags['FFlagDebugGraphicsDisableDirect3D11'] = True
    flags['DFFlagDebugRenderForceTechnologyVoxel'] = True
    flags['FFlagLightingDefaultTechnologyFuture'] = False
    flags['DFIntDebugFRMQualityLevelOverride'] = 1
    flags['DFIntDebugDynamicRenderKiloPixels'] = 350
    flags['FIntDebugForceMSAASamples'] = 1
    flags['FIntRenderShadowIntensity'] = 0
    flags['FFlagRenderNoLowFrmBloom'] = True
    flags['FFlagDisablePostFx'] = True
    flags['FFlagGlobalWindRendering'] = False
    flags['FIntFRMMinGrassDistance'] = 0
    flags['FIntFRMMaxGrassDistance'] = 0
    flags['FIntRenderGrassDetailStrands'] = 0
    if os.environ.get('SD_PANVK_ACTIVE') == '1':
        flags.pop('DFIntTaskSchedulerTargetFps', None)
    else:
        flags['DFIntTaskSchedulerTargetFps'] = 30
else:
    for _k in (
        'FIntMininumRequiredMemoryInMB', 'DFIntMininumRequiredMemoryInMB',
        'FIntMaxCloudAssetDimension',
        'FFlagDebugGraphicsPreferVulkan', 'FFlagDebugGraphicsDisableDirect3D11',
        'DFFlagDebugRenderForceTechnologyVoxel', 'FFlagLightingDefaultTechnologyFuture',
        'DFIntDebugFRMQualityLevelOverride', 'DFIntDebugDynamicRenderKiloPixels', 'FIntDebugForceMSAASamples',
        'DFFlagTextureQualityOverrideEnabled', 'DFIntTextureQualityOverride',
        'FIntRenderShadowIntensity',
        'FFlagRenderNoLowFrmBloom', 'FFlagDisablePostFx', 'FFlagGlobalWindRendering',
        'FIntFRMMinGrassDistance', 'FIntFRMMaxGrassDistance', 'FIntRenderGrassDetailStrands',
        'DFIntCSGLevelOfDetailSwitchingDistance', 'DFIntCSGLevelOfDetailSwitchingDistanceL12',
        'DFIntCSGLevelOfDetailSwitchingDistanceL23', 'DFIntCSGLevelOfDetailSwitchingDistanceL34',
        'DFIntTaskSchedulerTargetFps',
        'FFlagDebugDisableTelemetryEphemeralCounter', 'FFlagDebugDisableTelemetryEphemeralStat',
        'FFlagDebugDisableTelemetryEventIngest', 'FFlagDebugDisableTelemetryPoint',
        'FFlagDebugDisableTelemetryV2Counter', 'FFlagDebugDisableTelemetryV2Event',
        'FFlagDebugDisableTelemetryV2Stat',
        'DFFlagEnableLightstepReporting2', 'DFIntLightstepHTTPReportCollectorEnablePercent2',
        'DFFlagBaseNetworkMetrics', 'FIntStudioResendTelemetryIntervalSeconds',
    ):
        flags.pop(_k, None)
try:
    _res_scale = int(os.environ.get('SD_RES_SCALE') or '0')
except ValueError:
    _res_scale = 0
_res_kp = None
if 10 <= _res_scale < 100:
    try:
        _dw = int(os.environ.get('SD_DISPLAY_W') or '1080')
        _dh = int(os.environ.get('SD_DISPLAY_H') or '2200')
    except ValueError:
        _dw, _dh = 1080, 2200
    _base_kp = max(600.0, _dw * _dh * 0.65 / 1000.0)
    _res_kp = max(16, int(round(_base_kp * (_res_scale / 100.0) ** 2)))
    flags['DFIntDebugDynamicRenderKiloPixels'] = _res_kp
elif _res_scale == 100:
    flags.pop('DFIntDebugDynamicRenderKiloPixels', None)
# Mobile mode: built-in plugins Studio delivers over the air (OTAPlugins/Deployed) load from the version
# folder instead, where mobile mode has set them aside (trim_mobile_plugins). Studio deploys them again
# on every start, so moving the OTA copies is not enough. The Toolbox docked beside the 3D view, which
# the app never shows, and its Direct3D surface was taken for the 3D view. Studio's log names the flag:
# "collectOTAPlugins: skipping OTA for plugin '...' (listed in FString::DisableOTAForPlugins)".
# DeviceSimulatorToolbar: trimmed from the version folder, but its OTA copy still loaded (the second
# slowest plugin, ~0.4 s). The touch plugin uses StudioDeviceSimulatorService, not this toolbar; Play
# was checked without it.
WEB_WARMUP = ('FFlagWebBrowserEnablePreInitialize3', 'FFlagWebBrowserEnablePreInitialize4', 'FFlagWebBrowserMultiPreload')
try:
    mobile = open('/tmp/studio-droid-mode').read().startswith('mobile')
except OSError:
    mobile = False
if mobile:
    # And every plugin trim_mobile_plugins set aside: its OTA copy would load it again (and it is updated over
    # the air now and then, which brought trimmed ones back). Gen3d is an OTA-delivered React bundle that is not
    # part of the mobile profile; AssetImporter is kept on 4 GB+ devices and auto-disabled via stash on 3 GB ones.
    ota_off = {'Toolbox', 'AssetManager', 'SuperTemplate', 'DeviceSimulatorToolbar', 'Gen3d'}
    stash = os.path.join(version_dir, '.studio-droid-mobile-plugins')
    for root, _, files in os.walk(stash):
        ota_off.update(f[:-5] for f in files if f.endswith('.rbxm') and '/OTA' not in root[len(stash):])
    flags['FStringDisableOTAForPlugins'] = ','.join(sorted(ota_off))
    flags['FIntStudioPluginOTARolloutPercent'] = 0
    flags['FIntStudioPluginOTAAllUserRolloutPercent'] = 0
    flags['FIntStudioPluginOTAInternalUserRolloutPercent'] = 0
    # Studio warms an embedded browser (WebView2) up front and preloads Creator Store pages in it
    # (FStringWebBrowserMultiPreloadPaths "/store/models,/studio"). On the POCO (2026-11-21) that
    # browser started as the place appeared, ran translated beside it for ~90 s and then failed
    # anyway ("CreateCoreWebView2Controller: result=-2147024726", Toolbox "WebBrowserWidget failed
    # to load"). Whether the Toolbox still makes its own web view without the warm-up is to be seen
    # in the next POCO log (StudioEmbeddedBrowserWebView2 lines).
    # The warm-up flags alone did not stop it (11:01 run): the Toolbox's own Creator Store web view started the browser
    # (four translated processes, relaunched once) the moment Auto Recovery was answered, and the view fell to 2-9 fps
    # for 10 s. ToolboxRemoveWebViewIxp + CreatorStoreWVEnableABTest2 put every install on that web view; off, the
    # Toolbox is left to Roblox's experiment.
    for name in WEB_WARMUP + ('FFlagToolboxRemoveWebViewIxp', 'FFlagCreatorStoreWVEnableABTest2'):
        flags[name] = False
    # Still the Toolbox made its Creator Store web view whenever it was open: a WebView2 browser of four translated
    # processes and ~1.1 GB, started as the place appeared, that swapped the POCO F1 at up to 100 MB/s for 20-40 s
    # and then failed every time ("CreateCoreWebView2Controller: result=-2147024726", 2026-11-21). The Toolbox's own
    # debug flag (DefineFastFlag, WebViewDebugFlags) has its WebViewManagerContext report the web view unavailable,
    # and it shows its Luau asset list (ListView), as it did after the failure.
    flags['FFlagDebugWebViewMockUnsupported'] = True
else:
    flags.pop('FStringDisableOTAForPlugins', None)
    flags.pop('FIntStudioPluginOTARolloutPercent', None)
    flags.pop('FIntStudioPluginOTAAllUserRolloutPercent', None)
    flags.pop('FIntStudioPluginOTAInternalUserRolloutPercent', None)
    for name in WEB_WARMUP + ('FFlagToolboxRemoveWebViewIxp', 'FFlagCreatorStoreWVEnableABTest2',
                              'FFlagDebugWebViewMockUnsupported'):
        flags.pop(name, None)
    # Desktop mode's default layout has the Toolbox open, and its web view (above) ended Studio on the 6 GB POCO F1
    # as each place appeared: Studio 2.9 GB + WebView2 1.6 GB filled the swap (2026-12-31). So phones short of memory
    # get the built-in asset list here too; the rest keep Roblox's own Toolbox.
    if os.environ.get('SD_LOW_MEMORY', '0') != '0':
        for name in WEB_WARMUP + ('FFlagToolboxRemoveWebViewIxp', 'FFlagCreatorStoreWVEnableABTest2'):
            flags[name] = False
        flags['FFlagDebugWebViewMockUnsupported'] = True
# Studio's render throttle (RBX::Studio::RenderThrottler) starts when it loses the focus, but only after
# StudioRenderThrottleFocusLossDelaySeconds (120 in 0.746). The app takes the focus away itself after 20 s
# without a touch (studiomenu.dll "idle 1", StudioIdle.java): throttle at once then. On the emulator an idle
# Studio went from ~220% to ~120% CPU. It is a DFInt (registered with the same stub type as
# TaskSchedulerTargetFps in 0.747). Writing the FInt spelling as well made Studio keep 120: with the
# same name under two prefixes the dynamic override was dropped (settings():GetFVariable read 120).
flags.pop('FIntStudioRenderThrottleFocusLossDelaySeconds', None)
flags['DFIntStudioRenderThrottleFocusLossDelaySeconds'] = 1
# Use Foundation's image-based popover shadow. The native UIShadow path in 0.746
# produces wide stepped bands below Assistant's menu at mobile scale.
# This preserves popover shadows without filtering text or changing 3D rendering.
flags['FFlagFoundationPopoverOverlayShadow'] = False
# Background work that costs CPU/RAM but does not help this phone's editing session.
flags['DFFlagDebugEnableRemoteProfiling2'] = False
flags['FIntOpenTelemetrySampleRateHundredthPercent'] = 0
flags['FIntStudioPluginOTATimerIntervalSeconds'] = 3600
flags['FIntStudioCheckTeamServerExistsFrequency'] = 60000
# App-managed flags (assets/fflags.json "app"): required for Studio on a phone, so user overrides never replace
# or remove them during the startup merge.
app_managed = {
    'FIntStudioLoginPageRolloutPercent4',
    'FIntStudioLoginAccessTokenRefreshTimeoutMs',
    'FIntStudioValidateCookieOnCachedLoginTimeoutMs',
    'DFIntUserHttpRequestsPerMinuteLimit',
    'FStringExternalUserPluginLoadDenyList',
    'FStringDisableOTAForPlugins',
    'FIntStudioPluginOTARolloutPercent',
    'FIntStudioPluginOTAAllUserRolloutPercent',
    'FIntStudioPluginOTAInternalUserRolloutPercent',
    'FFlagWebBrowserEnablePreInitialize3',
    'FFlagWebBrowserEnablePreInitialize4',
    'FFlagWebBrowserMultiPreload',
    'FFlagToolboxRemoveWebViewIxp',
    'FFlagCreatorStoreWVEnableABTest2',
    'FFlagDebugWebViewMockUnsupported',
    'DFIntStudioRenderThrottleFocusLossDelaySeconds',
    'FIntStudioRenderThrottleFocusLossDelaySeconds',
    'FFlagFoundationPopoverOverlayShadow',
    'DFFlagDebugEnableRemoteProfiling2',
    'FIntOpenTelemetrySampleRateHundredthPercent',
    'FIntStudioPluginOTATimerIntervalSeconds',
    'FIntStudioCheckTeamServerExistsFrequency',
    'DFStringHttpCurlProxyHostAndPort',
    'DFStringHttpCurlProxyHostAndPortForExternalUrl',
    'DFIntHttp3FtsReqs',
    'DFIntSQLiteCacheAssetDeliveryResponseTTLSeconds',
}
for catalog_path in filter(None, (
    os.environ.get('SD_FFLAGS_CATALOG', '').strip(),
    '/opt/studio-droid/fflags.json',
)):
    try:
        catalog = json.load(open(catalog_path, encoding='utf-8'))
        if isinstance(catalog, dict) and isinstance(catalog.get('app'), list):
            for entry in catalog['app']:
                if isinstance(entry, dict) and isinstance(entry.get('name'), str):
                    app_managed.add(entry['name'])
            break
    except (OSError, ValueError):
        pass
# Your choices win over editable and custom flags (never over app-managed flags); null takes a flag out,
# leaving Studio's own default.
try:
    user = json.load(open(user_file))
    user = user if isinstance(user, dict) else {}
except (OSError, ValueError):
    user = {}
applied_user = []
for name, value in user.items():
    if not isinstance(name, str) or name in app_managed:
        continue
    if value is None:
        flags.pop(name, None)
    elif isinstance(value, (bool, int, str)):
        flags[name] = value
        applied_user.append(name)
# Render resolution (Studio Settings) is the dedicated control: a manual 10-99% choice overrides a
# saved Fast Flag for the 3D pixel budget. Auto / 100% leave an explicit Fast Flag in place.
if _res_kp is not None:
    flags['DFIntDebugDynamicRenderKiloPixels'] = _res_kp
# Offline mode: route Roblox internal HTTP/HTTPS through the local loopback cache proxy (never
# external/plugin URLs like 127.0.0.1:8791) and keep Studio's SQLite asset TTLs valid offline.
# When Studio cannot fetch remote flags offline it reads StudioAppSettings.json instead of
# ClientAppSettings.json, so merge these overrides into a reversible copy of StudioAppSettings.json.
sas = os.path.join(roblox_root, 'ClientSettings', 'StudioAppSettings.json')
sas_orig = sas + '.studio-droid-orig'
if offline_port:
    flags['DFStringHttpCurlProxyHostAndPort'] = '127.0.0.1:' + offline_port
    flags.pop('DFStringHttpCurlProxyHostAndPortForExternalUrl', None)
    flags['DFIntHttp3FtsReqs'] = 0
    flags['DFIntSQLiteCacheAssetDeliveryResponseTTLSeconds'] = 31536000
    if os.path.isfile(sas):
        if not os.path.isfile(sas_orig):
            shutil.copy2(sas, sas_orig)
        try:
            merged = json.load(open(sas_orig))
            if isinstance(merged, dict):
                for k, v in flags.items():
                    merged[k] = str(v) if isinstance(v, (bool, int)) else v
                with open(sas + '.part', 'w') as out:
                    json.dump(merged, out)
                os.replace(sas + '.part', sas)
        except (OSError, ValueError):
            pass
else:
    for k in ('DFStringHttpCurlProxyHostAndPort', 'DFStringHttpCurlProxyHostAndPortForExternalUrl',
              'DFIntHttp3FtsReqs', 'DFIntSQLiteCacheAssetDeliveryResponseTTLSeconds'):
        flags.pop(k, None)
    if os.path.isfile(sas_orig):
        try:
            os.replace(sas_orig, sas)
        except OSError:
            pass
# Write the non-versioned file Studio now prefers (the version-folder one is deprecation-warned)
# as well as the legacy path, so an update cannot drop every override.
for target in dict.fromkeys((path, os.path.join(roblox_root, 'ClientSettings', 'ClientAppSettings.json'))):
    os.makedirs(os.path.dirname(target), exist_ok=True)
    with open(target, 'w') as out:
        json.dump(flags, out, indent=1)
with open(applied_file, 'w') as out:
    json.dump(applied_user, out)
PY
}

# Mobile mode draws its own toolbar, explorer and properties panels. Loading every Studio built-in
# plugin anyway costs over a gigabyte on ARM Wine and can exhaust a phone's swap before the place is
# usable. Move secondary plugins aside for the mobile session and keep them there until desktop mode
# restores them. A marker avoids moving every plugin file back and out again on every mobile launch.
restore_mobile_plugins() {
    local dir="$1" stash="$1/.studio-droid-mobile-plugins" cloud="$1/.studio-droid-mobile-cloud"
    rm -f "$dir/.studio-droid-mobile-profile"
    local users="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox"
    if [ -d "$cloud" ]; then
        find "$cloud" -type f 2>/dev/null | while read -r f; do
            local rel="${f#"$cloud"/}"
            local dest="$users/$rel"
            mkdir -p "$(dirname "$dest")"
            [ -e "$f" ] || continue
            mv "$f" "$dest" 2>/dev/null || true
        done
        rm -rf "$cloud"
    fi
    [ -d "$stash" ] || return
    # Older builds accidentally put the standalone Tutorials plugin directly in the stash root.
    if [ -f "$stash/Tutorials.rbxm" ]; then
        local tutorials="$stash/BuiltInStandalonePlugins/Optimized_Embedded_Signature/Tutorials.rbxm"
        local tdir="${tutorials%/*}"
        [ -d "$tdir" ] || mkdir -p "$tdir"
        [ -e "$tutorials" ] && rm -f "$stash/Tutorials.rbxm" || mv "$stash/Tutorials.rbxm" "$tutorials"
    fi
    # Batch top-level plugin moves per folder (one mv instead of ~100 PRoot forks).
    local root f rel dest parent
    for root in BuiltInPlugins/Optimized_Embedded_Signature BuiltInStandalonePlugins/Optimized_Embedded_Signature; do
        [ -d "$stash/$root" ] || continue
        local -a batch=()
        for f in "$stash/$root"/*.rbxm; do
            [ -f "$f" ] || continue
            batch+=("$f")
        done
        if [ "${#batch[@]}" -gt 0 ]; then
            [ -d "$dir/$root" ] || mkdir -p "$dir/$root"
            mv -t "$dir/$root" "${batch[@]}" 2>/dev/null || true
        fi
    done
    find "$stash" -type f 2>/dev/null | while IFS= read -r f; do
        rel="${f#"$stash"/}"
        case "$rel" in
            *InstalledPlugins*) dest="$users/$rel" ;;  # legacy cloud-plugin stash
            OTA/*) dest="$users/OTAPlugins/Deployed/${rel#OTA/}" ;;   # (stashed by one build; see set_flags)
            *) dest="$dir/$rel" ;;
        esac
        parent="${dest%/*}"
        [ -d "$parent" ] || mkdir -p "$parent"
        [ -e "$f" ] || continue
        mv "$f" "$dest" 2>/dev/null || true
    done
    find "$stash" -depth -type d -empty -delete 2>/dev/null || true
}

# Folders Studio installs cloud plugins into: <user id>/InstalledPlugins at the top and inside each
# version folder. Globs rather than find: walking Roblox's ~24,000 files through PRoot took seconds.
# (The stash folders start with a dot, so * never matches them.)
installed_plugin_dirs() {
    local d
    for d in "$1"/*/InstalledPlugins "$1"/Versions/*/InstalledPlugins "$1"/Versions/*/*/InstalledPlugins; do
        [ -d "$d" ] && printf '%s\n' "$d"
    done
}

restore_cloud_plugins() {
    local cloud="$1/.studio-droid-mobile-cloud"
    local users="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox"
    local p
    for p in "$users"/*/InstalledPlugins "$users"/Versions/*/InstalledPlugins "$users"/Versions/*/*/InstalledPlugins; do
        [ -f "$p" ] && rm -f "$p" 2>/dev/null || true
    done
    [ -d "$cloud" ] || return 0
    local f rel dest parent
    find "$cloud" -type f 2>/dev/null | while IFS= read -r f; do
        rel="${f#"$cloud"/}"
        dest="$users/$rel"
        parent="${dest%/*}"
        [ -d "$parent" ] || mkdir -p "$parent"
        # Overwrite any 17-byte empty <roblox></roblox> stub planted by stash_cloud_plugins.
        mv -f "$f" "$dest" 2>/dev/null || true
    done
    rm -rf "$cloud"
}

stash_cloud_plugins() {
    local cloud="$1/.studio-droid-mobile-cloud"
    local users="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox"
    local p f rel dest parent
    for p in "$users"/*/InstalledPlugins "$users"/Versions/*/InstalledPlugins "$users"/Versions/*/*/InstalledPlugins; do
        [ -f "$p" ] && rm -f "$p" 2>/dev/null || true
    done
    # Move each real Plugin.rbxm into the stash and leave a 17-byte empty <roblox></roblox> stub
    # in its place. Leaving the file missing makes RunnableCloudPluginsSource re-download it in a
    # loop over HTTP; the empty XML model loads in <1 ms with 0 scripts and 0 memory overhead.
    installed_plugin_dirs "$users" | while IFS= read -r installed; do
        find "$installed" -type f -name '*.rbxm*' -size +32c 2>/dev/null | while IFS= read -r f; do
            rel="${f#"$users"/}"
            dest="$cloud/$rel"
            parent="${dest%/*}"
            [ -d "$parent" ] || mkdir -p "$parent"
            mv -f "$f" "$dest" 2>/dev/null || true
            printf '<roblox></roblox>' > "$f" 2>/dev/null || true
        done
    done
    # Ensure every previously-stashed Plugin.rbxm also has its empty stub in place.
    if [ -d "$cloud" ]; then
        find "$cloud" -type f -name '*.rbxm*' 2>/dev/null | while IFS= read -r f; do
            rel="${f#"$cloud"/}"
            dest="$users/$rel"
            [ -f "$dest" ] && continue
            parent="${dest%/*}"
            [ -d "$parent" ] || mkdir -p "$parent"
            printf '<roblox></roblox>' > "$dest" 2>/dev/null || true
        done
    fi
}

trim_mobile_plugins() {
    local trim_opt="${SD_OPT_TRIM_PLUGINS:-}"
    [ -n "$trim_opt" ] || { [ "${SD_LOW_MEMORY:-0}" = 2 ] && trim_opt=1 || trim_opt=0; }
    local ultra_trim=0 signin=0
    [ "${SD_LOW_MEMORY:-0}" = 2 ] && [ "$trim_opt" = 1 ] && ultra_trim=1
    [ -f /tmp/studio-droid-signin ] && signin=1
    local dir="$1" stash="$1/.studio-droid-mobile-plugins" cloud="$1/.studio-droid-mobile-cloud" \
        marker="$1/.studio-droid-mobile-profile" profile="18-${trim_opt}-${ultra_trim}-${signin}"
    local users="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox"
    # A completed profile is left in place between mobile launches. The profile number changes when
    # the kept set changes, so existing installs trim again.
    local builtins_trimmed=0
    if [ -f "$marker" ] && [ "$(cat "$marker")" = "$profile" ] && [ -d "$stash" ] \
            && [ -n "$(find "$stash" -type f -print -quit 2>/dev/null)" ]; then
        if [ "${SD_CLOUD_PLUGINS:-1}" = 0 ]; then
            stash_cloud_plugins "$dir"
        else
            restore_cloud_plugins "$dir"
        fi
        return 0
    fi
    [ "$builtins_trimmed" = 1 ] || restore_mobile_plugins "$dir"
    [ "$builtins_trimmed" = 1 ] || for root in BuiltInPlugins/Optimized_Embedded_Signature BuiltInStandalonePlugins/Optimized_Embedded_Signature; do
        local src="$dir/$root"
        [ -d "$src" ] || continue
        local -a batch=()
        local f base rel dest parent
        # Recursive: Studio has nested plugin bundles as well as the top-level rbxm files.
        # Avoid basename/dirname/mkdir/mv per file (~400 PRoot forks); batch top-level moves per root.
        while IFS= read -r f; do
            base="${f##*/}"
            case "$base" in
                Dialog.rbxm|CancellableDialog.rbxm|\
                SelectDragger.rbxm|MoveDragger.rbxm|ScaleDragger.rbxm|RotateDragger.rbxm|TransformDragger.rbxm|\
                ExplorerPlugin.rbxm|\
                ViewSelector.rbxm) continue ;;   # (the orientation cube: the ribbon's View Cube button; 56 KB)
                # Standalone React bundles loaded twice (Standalone + Edit) that are unused once signed in
                # (LoginPage) or hidden in mobile mode (SystemMenu). Kept on 4 GB+ devices (and LoginPage
                # during sign-in); trimmed on <= 3 GB memory-saver devices.
                LoginPage.rbxm)
                    [ "$ultra_trim" = 1 ] && [ "$signin" = 0 ] || continue ;;
                SystemMenu.rbxm)
                    [ "$ultra_trim" = 1 ] || continue ;;
                # Heavy React built-in panel plugins: kept on 4 GB+ devices, trimmed on <= 3 GB memory-saver
                # devices where loading them into both Standalone and Edit DataModels added ~250 MB RSS and
                # triggered Android's lmkd during place open.
                Toolbox.rbxm|AssetManager.rbxm|PluginManagement.rbxm|\
                AnimationClipEditor.rbxm|TerrainEditor.rbxm|\
                PublishPlaceAs.rbxm|GameSettings.rbxm|CreatorConfig.rbxm)
                    [ "$ultra_trim" = 1 ] || continue ;;
                # Heavy optional React/Roact built-in plugins: kept by default on 4 GB+ phones, trimmed
                # when SD_OPT_TRIM_PLUGINS=1 (default ON for <= 3 GB, optional in Settings for 4 GB+).
                Assistant.rbxm|PlaceAnnotations.rbxm|LayeredClothingEditor.rbxm|AvatarSettings.rbxm|\
                StudioCameraUI.rbxm|ConvertToPackage.rbxm|PlaceVersionHistory.rbxm|ManageCollaborators.rbxm|\
                ConnectionIndicator.rbxm|AssetExport.rbxm|AssetImporter.rbxm)
                    [ "$trim_opt" = 1 ] || continue ;;
            esac
            if [ "${f%/*}" = "$src" ]; then
                batch+=("$f")
            else
                rel="${f#"$dir"/}"
                dest="$stash/$rel"
                parent="${dest%/*}"
                [ -d "$parent" ] || mkdir -p "$parent"
                mv "$f" "$dest" 2>/dev/null || true
            fi
        done < <(find "$src" -type f -name '*.rbxm')
        if [ "${#batch[@]}" -gt 0 ]; then
            [ -d "$stash/$root" ] || mkdir -p "$stash/$root"
            mv -t "$stash/$root" "${batch[@]}" 2>/dev/null || true
        fi
    done
    # Cloud-installed plugins live in every InstalledPlugins folder, including the copies under
    # Versions/version-*. When SD_CLOUD_PLUGINS=0 (low-RAM default or toggled off), stash them
    # reversibly; when SD_CLOUD_PLUGINS=1, restore any stashed copies so Studio loads them automatically.
    if [ "${SD_CLOUD_PLUGINS:-1}" = 0 ]; then
        stash_cloud_plugins "$dir"
    else
        restore_cloud_plugins "$dir"
    fi
    printf '%s' "$profile" > "$marker"
}

# Desktop mode with Memory saver (SD_LOW_MEMORY=2) or "Trim optional built-in plugins" on: only the plugins it needs
# (mobile mode trims further, see above). Every built-in plugin carries its own copy of Roblox's React
# and UI packages; with all ~110 loaded, Studio ran a 6 GB phone out of memory (native-edit branch,
# 2026-11-01). The rest wait in their own stash in the version folder and come back when both are off.
# Play loads them again for its client and server: on the POCO F1 it took 3.4 GB so, 3.9 with all (2026-12-31).
# Off by default, as Find All, the Debugger, Material Manager and the tag editor are among them; the app turns it on for
# a desktop start when memory is short (Runtime.checkDesktopMemory).
LEAN_KEEP='Ribbon StartPage ExplorerPlugin PropertiesPlugin Footer SystemMenu LoginPage Dialog
CancellableDialog ModerationDialog Notifications ConnectionIndicator DeviceSimulatorToolbar
HotModuleReplacement TransformDragger SelectDragger MoveDragger ScaleDragger RotateDragger
StudioCameraUI ViewSelector DeviceEmulator Toolbox TerrainEditor Assistant PluginManagement AssetManager
PlaceAnnotations AnimationClipEditor LayeredClothingEditor PlaceVersionHistory PublishPlaceAs ConvertToPackage ManageCollaborators
GameSettings AvatarSettings CreatorConfig AssetExport'
lean_restore() {
    local dir="$1" stash="$1/.studio-droid-lean-plugins"
    local ota="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/OTAPlugins/Deployed"
    [ -d "$stash" ] || return 0
    find "$stash" -type f -name '*.rbxm' | while IFS= read -r f; do
        local rel="${f#"$stash"/}" dest parent
        case "$rel" in OTA/*) dest="$ota/${rel#OTA/}" ;; *) dest="$dir/$rel" ;; esac
        parent="${dest%/*}"
        [ -d "$parent" ] || mkdir -p "$parent"
        mv "$f" "$dest" 2>/dev/null || true
    done
    find "$stash" -depth -type d -empty -delete 2>/dev/null || true
    # Mobile mode's own trim has to look at them again.
    rm -f "$dir/.studio-droid-mobile-profile"
}
lean_plugins() {
    local dir="$1" stash="$1/.studio-droid-lean-plugins"
    local ota="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/OTAPlugins/Deployed"
    if [ "${SD_LOW_MEMORY:-0}" != 2 ] && [ "${SD_OPT_TRIM_PLUGINS:-0}" != 1 ]; then
        lean_restore "$dir"
        return 0
    fi
    # No done-marker: a mobile -> desktop switch restores what mobile mode set aside, and those must
    # be set aside again. With nothing left to move this is only two directory listings.
    local moved=0 root f name
    # Expansions, not a basename and an echo subshell per plugin (~220 forks through PRoot on every launch
    # even with nothing to move).
    local keep=" ${LEAN_KEEP//$'\n'/ } "
    for root in BuiltInPlugins/Optimized_Embedded_Signature BuiltInStandalonePlugins/Optimized_Embedded_Signature; do
        # Set aside before it joined the kept ones (PluginManagement, for Plugins > Manage Plugins): back.
        local -a back=() out=()
        for f in "$stash/$root"/*.rbxm; do
            [ -e "$f" ] || continue
            name=${f##*/}; name=${name%.rbxm}
            case "$keep" in *" $name "*) back+=("$f") ;; esac
        done
        if [ "${#back[@]}" -gt 0 ]; then
            [ -d "$dir/$root" ] || mkdir -p "$dir/$root"
            mv -t "$dir/$root" "${back[@]}" 2>/dev/null || true
        fi
        for f in "$dir/$root"/*.rbxm; do
            [ -e "$f" ] || continue
            name=${f##*/}; name=${name%.rbxm}
            case "$keep" in *" $name "*) continue ;; esac
            out+=("$f")
        done
        if [ "${#out[@]}" -gt 0 ]; then
            [ -d "$stash/$root" ] || mkdir -p "$stash/$root"
            mv -t "$stash/$root" "${out[@]}" 2>/dev/null && moved=$((moved + ${#out[@]}))
        fi
    done
    # Studio also installs over-the-air updates of built-in plugins (AssetManager_24921.rbxm ...)
    # under Roblox/OTAPlugins/Deployed and loads them from there.
    for root in BuiltInPlugins BuiltInStandalonePlugins; do
        local -a ota_out=()
        for f in "$ota/$root"/*.rbxm; do
            [ -e "$f" ] || continue
            name=${f##*/}; name=${name%.rbxm}; name=${name%_*}
            case "$keep" in *" $name "*) continue ;; esac
            ota_out+=("$f")
        done
        if [ "${#ota_out[@]}" -gt 0 ]; then
            [ -d "$stash/OTA/$root" ] || mkdir -p "$stash/OTA/$root"
            mv -t "$stash/OTA/$root" "${ota_out[@]}" 2>/dev/null && moved=$((moved + ${#ota_out[@]}))
        fi
    done
    [ "$moved" = 0 ] || say "less memory: $moved built-in plugins set aside"
}

# The touch layout plugin (scripts/StudioDroidTouch.luau): written into the prefix's Plugins folder on
# every start with the installed Studio's Foundation tokens (read by WebStudio's studiotheme.py) and this
# screen's scale (Android dp per Studio GUI unit). The local mode helper tells it when to show;
# Studio's Plugins tab > Touch UI turns it on or off otherwise.
install_touch() {
    local dir="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/Plugins"
    local src=/opt/studio-droid/scripts/StudioDroidTouch.luau
    local stamp="$dir/StudioDroidTouch.stamp"
    local base="$dir/StudioDroidTouch.base" basestamp="$dir/StudioDroidTouch.base-stamp"
    local scale quality=${SD_EDIT_QUALITY:-10}
    local sdir="${1:-}"
    [ -n "$sdir" ] || sdir=$(studio_dir)
    case "$quality" in ''|*[!0-9]*) quality=10 ;; esac
    [ -d "$dir" ] || mkdir -p "$dir"
    # The desktop-only build (native-edit) installs its own play plugin; with the touch layout it would
    # add a second set of camera controls and force Studio's device emulation. It is not this build's.
    [ ! -e "$dir/StudioDroidPlay.lua" ] || rm -f "$dir/StudioDroidPlay.lua"
    local classic=nil
    [ -d "$sdir/content/studio_droid_classic" ] && classic=true
    # Theme + class index do not depend on the phone's current view size. Cache that output so a
    # rotation only re-runs the cheap sed, not two Python starts and the 424 KB XML parse.
    local sname="${sdir%/}"; sname="${sname##*/}"
    local basekey="$sname|$classic|${SD_DPI:-96}|${SD_DENSITY:-160}|$(wc -c < "$src" 2>/dev/null || echo 0)"
    local have_base=
    [ -f "$basestamp" ] && IFS= read -r have_base < "$basestamp" || true
    if [ ! -f "$base" ] || [ "$have_base" != "$basekey" ]; then
        { (cd /opt/webstudio 2>/dev/null && WEBSTUDIO_PLATFORM=android WEBSTUDIO_PREFIX="$WINEPREFIX" \
            python3 studiotheme.py --plugin "$src" app) || cat "$src"; } \
            | python3 /opt/studio-droid/scripts/classindex.py "$sdir/ReflectionMetadata.xml" \
            > "$base.part" && mv "$base.part" "$base" || { rm -f "$base.part"; return; }
        printf '%s' "$basekey" > "$basestamp"
        # The File menu's rows from the plugin before this one (an app update): the app showed its old names until
        # the new plugin had loaded and posted its own. Without the file it opens the plugin's own menu.
        rm -f /tmp/studio-droid-filemenu.json
    fi
    # The app's light/dark theme (StudioTheme) to start in; the plugin follows changes itself.
    local theme=
    [ -f /tmp/studio-droid-theme ] && read -r theme _ < /tmp/studio-droid-theme || true
    [ "$theme" = light ] || theme=dark
    local lowmem=${SD_LOW_MEMORY:-0}
    case "$lowmem" in ''|*[!0-9]*) lowmem=0 ;; esac
    local sd_tablet=false
    [ "${SD_TABLET:-0}" = 1 ] && sd_tablet=true
    local key="$basekey|${SD_DISPLAY_W:-0}x${SD_DISPLAY_H:-0}|$theme|q$quality|lm$lowmem|t$sd_tablet"
    local have_stamp=
    [ -f "$stamp" ] && IFS= read -r have_stamp < "$stamp" || true
    if [ -f "$dir/StudioDroidTouch.lua" ] && [ "$have_stamp" = "$key" ]; then
        return
    fi
    # (Only now: a Python start through FEX/PRoot just for this division, on every launch, was most of the
    # cached path's cost.)
    scale=$(python3 -c "print(round(${SD_DENSITY:-160} / 160 / (${SD_DPI:-96} / 96), 3))")
    sed -e "s/--\[\[SD_CLASSIC\]\] nil/$classic/" -e "s/--\[\[SD_EDIT_QUALITY\]\] nil/$quality/" -e "s/--\[\[SD_LOW_MEMORY\]\] nil/$lowmem/" -e "s/--\[\[SD_UISCALE\]\] nil/$scale/" -e "s/--\[\[SD_DPI\]\] nil/${SD_DPI:-96}/" \
        -e "s/--\[\[SD_DISPLAY\]\] nil/{ ${SD_DISPLAY_W:-0}, ${SD_DISPLAY_H:-0} }/" -e "s/--\[\[SD_TABLET\]\] nil/$sd_tablet/" -e "s/--\[\[SD_THEME\]\] nil/\"$theme\"/" "$base" > "$dir/StudioDroidTouch.lua.part" \
        && mv "$dir/StudioDroidTouch.lua.part" "$dir/StudioDroidTouch.lua"
    printf '%s' "$key" > "$stamp"
}

# Loads disabled add-on names from /root/.studio-droid-addons.json once per launch
# (avoiding repeated Python/PRoot startups across install_animators/install_sbs/install_addons).
_DISABLED_ADDONS_LOADED=0
_DISABLED_ADDONS=""
load_disabled_addons() {
    [ "$_DISABLED_ADDONS_LOADED" = 1 ] && return 0
    _DISABLED_ADDONS_LOADED=1
    local cfg=/root/.studio-droid-addons.json
    [ -f "$cfg" ] || return 0
    _DISABLED_ADDONS=$(python3 - "$cfg" <<'PY' 2>/dev/null
import json, sys
try:
    data = json.load(open(sys.argv[1], encoding="utf-8"))
except Exception:
    sys.exit(0)
for item in (data.get("disabled") or []):
    if isinstance(item, str) and item.strip():
        print(item.strip())
PY
)
}

# Returns 0 if the addon plugin filename (e.g. StudioDroidAnimators.lua) is disabled.
addon_is_disabled() {
    load_disabled_addons
    [ -n "$_DISABLED_ADDONS" ] || return 1
    local target="$1" stem="${1%.lua}"
    case "
$_DISABLED_ADDONS
" in
        *"
$target
"*|*"
$stem
"*) return 0 ;;
    esac
    return 1
}

# Moon Animator 2 / Eclipse Animator laid out for the phone in mobile mode (StudioDroidAnimators.luau: their window
# over the top fifth of the view, touch buttons beside it). It does nothing until one of them is open.
install_animators() {
    local dir="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/Plugins"
    local src=/opt/studio-droid/scripts/StudioDroidAnimators.luau
    [ -f "$src" ] || return 0
    [ -d "$dir" ] || mkdir -p "$dir"
    if addon_is_disabled "StudioDroidAnimators.lua"; then
        rm -f "$dir/StudioDroidAnimators.lua"
        return 0
    fi
    cmp -s "$src" "$dir/StudioDroidAnimators.lua" 2>/dev/null || cp -f "$src" "$dir/StudioDroidAnimators.lua"
}

# Studio Build Suite (SBS) laid out for the phone in mobile mode (StudioDroidSBS.luau: scaled toolbar,
# anchored below the tab strip, with collapse/expand and scroll controls). Does nothing until SBS is open.
install_sbs() {
    local dir="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/Plugins"
    local src=/opt/studio-droid/scripts/StudioDroidSBS.luau
    [ -f "$src" ] || return 0
    [ -d "$dir" ] || mkdir -p "$dir"
    if addon_is_disabled "StudioDroidSBS.lua"; then
        rm -f "$dir/StudioDroidSBS.lua"
        return 0
    fi
    cmp -s "$src" "$dir/StudioDroidSBS.lua" 2>/dev/null || cp -f "$src" "$dir/StudioDroidSBS.lua"
}

# Modular mobile plugin add-ons (built-in StudioDroid*.luau such as StudioDroidRojo.luau, plus any
# community .lua/.luau add-ons placed in Roblox/Void/Addons/ or /root/.studio-droid-addons/).
# See docs/ADDONS.md for the _G.VoidStudioAddons v1 API.
install_addons() {
    local dir="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/Plugins"
    local community="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/Void/Addons"
    local src name dest
    [ -d "$dir" ] || mkdir -p "$dir"
    for src in /opt/studio-droid/scripts/StudioDroid*.luau; do
        [ -f "$src" ] || continue
        name="${src##*/}"
        case "$name" in
            StudioDroidTouch.luau|StudioDroidAnimators.luau|StudioDroidSBS.luau) continue ;;
            # The desktop-only build's play plugin (install_touch removes it from Plugins), left in the scripts
            # folder by that build installed over this one: copied back as an add-on, it forced Studio's device
            # emulation over the touch layout's ("no device is active", Pixel emulator, 2026-12-08).
            StudioDroidPlay.luau) rm -f "$src" "$dir/StudioDroidPlay.lua"; continue ;;
        esac
        dest="$dir/${name%.luau}.lua"
        if addon_is_disabled "${name%.luau}.lua"; then
            rm -f "$dest"
            continue
        fi
        cmp -s "$src" "$dest" 2>/dev/null || cp -f "$src" "$dest"
    done
    for src in "$community"/*.luau "$community"/*.lua /root/.studio-droid-addons/*.luau /root/.studio-droid-addons/*.lua; do
        [ -f "$src" ] || continue
        name="${src##*/}"
        name="${name%.luau}"; name="${name%.lua}"
        dest="$dir/$name.lua"
        if addon_is_disabled "$name.lua"; then
            rm -f "$dest"
            continue
        fi
        cmp -s "$src" "$dest" 2>/dev/null || cp -f "$src" "$dest"
    done
}

# Classic (2019-2021) Studio icons for the app's bars and the touch plugin, recovered by content
# from the installed RobloxStudioBeta.exe (classic_icons.py; nothing of Roblox's ships with the app).
# /root/classic-icons is read by the app; the copy in Studio's content folder is the plugin's
# rbxasset://studio_droid_classic/... Redone when Studio updates.
install_classic() {
    local studio="${1:-}" out=/root/classic-icons key have=
    [ -n "$studio" ] || studio=$(studio_dir)
    local sname="${studio%/}"; sname="${sname##*/}"
    key="$sname|$(wc -c < /opt/studio-droid/scripts/classic_icons.json)|$(wc -c < /opt/studio-droid/scripts/classgrid.py)"
    [ -f "$out/.stamp" ] && IFS= read -r have < "$out/.stamp" || true
    if [ "$have" = "$key" ] && [ -d "$studio/content/studio_droid_classic" ]; then
        return
    fi
    rm -rf "$out.part" && mkdir -p "$out.part" \
        && python3 /opt/studio-droid/scripts/classic_icons.py "$studio/RobloxStudioBeta.exe" "$out.part" \
        && rm -rf "$out" && mv "$out.part" "$out" || { rm -rf "$out.part"; return 0; }
    # Roblox shrinks images over 1024 px, so the plugin gets ClassImages.PNG as a grid.
    python3 /opt/studio-droid/scripts/classgrid.py "$studio/content/textures/ClassImages.PNG" "$out/ClassGrid.png" || true
    python3 /opt/studio-droid/scripts/classgrid.py --wheel "$out/ColorWheel.png" || true
    rm -rf "$studio/content/studio_droid_classic"
    cp -r "$out" "$studio/content/studio_droid_classic"
    printf '%s' "$key" > "$out/.stamp"
}

# The assistants' logos, which the app draws there (AiAvatars.java): rbxasset://studio_droid_ai/... for the touch plugin.
link_ai_icons() {
    local at
    at="$(studio_dir)/content/studio_droid_ai"
    mkdir -p /tmp/studio_droid_ai
    [ -L "$at" ] || ln -sfn /tmp/studio_droid_ai "$at" || true
}

# A Studio session can outlive the app process that started it: Android's low-memory killer ends the
# app but not always every PRoot child. Such a session has no display left and only competes for
# memory (two RobloxStudioBeta at ~2 GB each thrash the phone), so end it before starting.
cleanup_studio() {
    local found=0
    # One pkill, not a tr | grep pair per process (up to ~1,400 execs through PRoot). The brackets keep the
    # pattern from matching a command line that only quotes it.
    pkill -9 -f '[R]obloxStudioBeta|[R]obloxCrashHandler|[m]sedgewebview2' 2>/dev/null && found=1
    if [ "$found" = 1 ]; then
        $WINESERVER -k 2>/dev/null
        sleep 1
    fi
}

# Desktop mode: keep Studio's main window filling the screen (see fill.py).
start_fill() {
    link_ai_icons
    rm -f /tmp/studio-droid-crop   # mobile mode's crop is worked out again for this Studio
    # Helpers are latency-tolerant; putting them behind Studio/FEX keeps frame-time outliers down.
    local helper=(python3)
    if command -v ionice >/dev/null 2>&1; then helper=(ionice -c3 "${helper[@]}"); fi
    if command -v nice >/dev/null 2>&1; then helper=(nice -n 10 "${helper[@]}"); fi
    # fill.py also runs hide-stray-windows.py's visibility watcher in a daemon thread (one python3
    # process instead of two) using the Wine command passed on its command line.
    pgrep -f '[f]ill.py' >/dev/null || "${helper[@]}" -u /opt/studio-droid/scripts/fill.py $WINE >/tmp/studio-droid-fill.log 2>&1 &
}

# Studio's sound: a PulseAudio server with one null sink (its clock paces Wine's playback, so audio never
# stalls when nothing reads it). The app records the sink's monitor (studio.sh audio) into Android's
# AudioTrack. No shared memory: memfd/shm segments do not cross PRoot's process boundaries reliably.
launch_audio_bg() {
    [ "${SD_LOW_MEMORY:-0}" = 2 ] && [ -f /tmp/studio-droid-signin ] && return 0
    command -v pulseaudio >/dev/null 2>&1 || return 0
    [ -S /tmp/pulse/native ] && pactl info >/dev/null 2>&1 && return 0
    [ -d /tmp/pulse ] || mkdir -p /tmp/pulse
    chmod 700 /tmp/pulse 2>/dev/null || true
    setsid pulseaudio -n -F /opt/studio-droid/scripts/studio-droid.pa --daemonize=no --exit-idle-time=-1 \
        --use-pid-file=no --disable-shm=yes --system=no --high-priority=no --realtime=no \
        >/tmp/studio-droid-pulse.log 2>&1 &
}

start_audio() {
    [ "${SD_LOW_MEMORY:-0}" = 2 ] && [ -f /tmp/studio-droid-signin ] && return 0
    command -v pulseaudio >/dev/null 2>&1 || return 0
    [ -S /tmp/pulse/native ] && pactl info >/dev/null 2>&1 && return 0
    pgrep -x pulseaudio >/dev/null 2>&1 || launch_audio_bg
    for _ in $(seq 1 50); do
        [ -S /tmp/pulse/native ] && pactl info >/dev/null 2>&1 && return 0
        sleep 0.1
    done
    say "PulseAudio did not start (see /tmp/studio-droid-pulse.log)"
}

# Studio doesn't add places it is handed on the command line to its own recent list (its registry
# list stays empty on the phone), so the app keeps one per account: newest first, at most 40 experiences.
remember_recent() {
    local u id f
    u=$(printf '%s' "$1" | sed -n 's/.*universeId:\([0-9][0-9]*\).*/\1/p')
    [ -n "$u" ] || return 0
    id=$(PYTHONPATH=/opt/studio-droid/scripts python3 -c 'import places; print(places.active_user(places.registry()) or "")')
    [ -n "$id" ] || return 0
    f=/root/.studio-droid-recent.$id
    { echo "$u"; grep -vx "$u" "$f" 2>/dev/null; } | head -40 > "$f.part" && mv -f "$f.part" "$f"
}

# Version folders other than the one Studio starts: superseded by an update (kept until now, as a Studio may have
# been running from them) or left half-done. Not while an update is running (it holds the lock).
prune_versions() {
    local keep versions="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/Versions"
    keep=$(studio_dir)
    [ -n "$keep" ] || return 0
    (
        exec 8>/tmp/studio-droid-update.lock
        flock -n 8 || exit 0
        local gone=() n=0
        for d in "$versions"/version-*/ "$versions"/.partial-*/; do
            [ -d "$d" ] && [ "${d%/}" != "${keep%/}" ] || continue
            say "removing Roblox Studio ${d%/}: ${keep%/} replaced it"
            # Renamed now (instant), deleted behind Studio's start: rm -rf of a 1 GB build through PRoot took 6.4 s
            # on the POCO F1. Renamed to .partial-*, so a delete cut short is finished on a later start.
            n=$((n + 1))
            case "${d%/}" in
            "$versions"/.partial-gone-*) gone+=("${d%/}") ;;
            *) mv "${d%/}" "$versions/.partial-gone-$$-$n" && gone+=("$versions/.partial-gone-$$-$n") ;;
            esac
        done
        [ ${#gone[@]} -gt 0 ] && nice -n 10 rm -rf "${gone[@]}" 8>&- &
    )
}

case "$1" in
update-check|update)
    # The home screen's Roblox Studio update (studioupdate.py): "check" says what is offered, "update" downloads it
    # and builds it (wires multi-touch into it) before it may start. $2: the app's version, which a failed build is
    # remembered for. One update at a time.
    roblox="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox"
    if [ "$1" = update ]; then
        exec 8>/tmp/studio-droid-update.lock
        flock -n 8 || { echo 'RESULT {"state": "busy"}'; exit 0; }
        exec python3 /opt/studio-droid/scripts/studioupdate.py update "$roblox" "${2:-0}"
    fi
    exec python3 /opt/studio-droid/scripts/studioupdate.py check "$roblox" "${2:-0}"
    ;;
install)
    # Roblox's installer refuses the ARM64EC Wine ("no longer supports Windows 32-bit devices"): it
    # sees an ARM64 machine. studioinstall.py installs Studio's packages from Roblox's servers itself
    # (as Vinegar does), then Studio starts for the sign-in, as it did after the installer.
    mkdir -p /opt/downloads
    python3 /opt/studio-droid/scripts/studioinstall.py "$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox" || exit 1
    set_dpi force
    exec bash "$0" run
    ;;
run)
    # Step times from Bash's own clock ($EPOCHREALTIME, Bash 5): a date and an awk per step were two process
    # starts through PRoot each. (date where that is missing.)
    usec() { local t=${EPOCHREALTIME:-$(date +%s.%N)}; local f=${t#*.}000000; USEC=$(( ${t%.*} * 1000000 + 10#${f:0:6} )); }
    usec; run_start=$USEC
    mark() { usec; local d=$(( USEC - run_start )); printf '[studio-droid] +%d.%02d %s\n' $(( d / 1000000 )) $(( d % 1000000 / 10000 )) "$*"; }
    OFFLINE_MODE=0
    if [ "${SD_OFFLINE:-0}" = 1 ] || [ -f /root/.studio-droid-offline ]; then
        OFFLINE_MODE=1
    fi
    # Studio no longer updates itself here: the home screen offers Roblox's new builds, and only one multi-touch
    # can be wired into becomes the one that starts (studioupdate.py; Studio 0.748, updated in the background as
    # every launch did before, left Play single-touch). What an update replaced is removed now, before Studio
    # starts from it, unless an update is running.
    prune_versions
    mark "versions"
    dir=$(studio_dir)
    [ -n "$dir" ] || { say "Roblox Studio is not installed yet"; exit 1; }
    cleanup_studio
    mark "cleanup"
    # Start PulseAudio in the background now so it finishes initializing while the pre-launch steps run.
    launch_audio_bg
    # Studio keeps every sound it downloads in Temp/Roblox/sounds and never trims it (8 GB on a phone
    # after a few sessions). Drop what has not been used for a day; Studio downloads again what it needs.
    # Keep cached sounds untouched in offline mode so places still have audio without internet.
    if [ "$OFFLINE_MODE" != 1 ]; then
        nice -n 10 find "$WINEPREFIX/drive_c/users/$USER/AppData/Local/Temp/Roblox/sounds" -type f -mmin +1440 \
            -delete >/dev/null 2>&1 &
    fi
    # Stale per-process Qt icon PNGs (cache keys reset every Studio launch), old Crashpad dumps, and leftover exports.
    rm -rf /tmp/studio-droid-icons /tmp/model-*.zip 2>/dev/null || true
    nice -n 10 find "$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/logs/Crashpad" -type f -mtime +3 \
        -delete >/dev/null 2>&1 &
    # Studio's exe and its large DLLs (Qt, the FBX SDK...: PE32+ files of 2 MB or more), rewritten once per
    # version so Wine maps their code from the file instead of copying it into memory only swap can take
    # (perealign.py; the exe alone, POCO F1: ~250 MB less). A PE with data past its sections is left alone. A
    # stamp in the version folder keeps the next starts from running Python for nothing.
    # /root/.studio-droid-no-realign turns it off; what was rewritten stays until the next Studio update.
    realign_stamp="$dir/.studio-droid-realigned"
    if [ ! -f /root/.studio-droid-no-realign ] && [ -f "$dir/RobloxStudioBeta.exe" ] \
            && [ "$(cat "$realign_stamp" 2>/dev/null)" != 2 ]; then
        realign_ok=1
        realigned=$(python3 /opt/studio-droid/scripts/perealign.py --in-place --min-size 2097152 \
                        "$dir/RobloxStudioBeta.exe" "$dir"/*.dll 2>&1) || realign_ok=0
        while read -r what path; do
            case "$what" in
                realigned) echo "[studio-droid] ${path##*/} rewritten so Wine maps it from the file" ;;
                failed) echo "[studio-droid] ${path%%:*} left as it is (perealign failed)" ;;
            esac
        done <<< "$realigned"
        [ "$realign_ok" = 1 ] && printf 2 > "$realign_stamp"
    fi
    # WebView2's msedge.dll (~350 MB, the sign-in page's browser), once per runtime folder, in the background:
    # a WebView2 that starts meanwhile maps the old file, which the rewrite replaces, not changes.
    if [ ! -f /root/.studio-droid-no-realign ]; then
        for edge in "$WINEPREFIX"/drive_c/webview2/*/msedge.dll; do
            [ -f "$edge" ] && [ ! -f "${edge%/*}/.studio-droid-realigned" ] || continue
            ( nice -n 10 python3 /opt/studio-droid/scripts/perealign.py --in-place --min-size 2097152 "$edge" \
                  | grep -q '^failed' || printf 2 > "${edge%/*}/.studio-droid-realigned" ) >/dev/null 2>&1 &
        done
    fi
    mark "realign"
    # Void's Explorer plugin is edited (the native Multi-Select button on Explorer's search row) and
    # carries no Roblox signature, so the built-in plugin loader's signature check is rewritten out once
    # per Studio version, and the modified plugin put back into the built-in slot (pluginpatch.py): an
    # update installs a pristine exe and plugin, which would drop the button. The check is found by role,
    # the way studiomultitouch.dll finds its engine routines; an exe whose check is not found is left
    # stock (Explorer still loads), and the stock plugin is restored beside it. A stamp in the version
    # folder keeps the next starts from scanning 225 MB of code. Runs before the cache key below, which
    # includes the exe's size and time.
    # /root/.studio-droid-no-pluginpatch turns it off; what was patched stays until the next update.
    if [ ! -f /root/.studio-droid-no-pluginpatch ]; then
        pp_stat() { [ -f "$1" ] && stat -c '%s:%Y' "$1" 2>/dev/null || echo '-'; }
        pp_roblox="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox"
        python3 /opt/studio-droid/scripts/explorer_model.py "$dir" || true
        pp_key="1 $(pp_stat "$dir/RobloxStudioBeta.exe") $(pp_stat "$pp_roblox/Void/ExplorerPlugin.rbxm") $(pp_stat "$dir/BuiltInStandalonePlugins/Optimized_Embedded_Signature/ExplorerPlugin.rbxm")"
        if [ "$(cat "$dir/.studio-droid-pluginpatch.fast" 2>/dev/null)" != "$pp_key" ]; then
            pluginpatch_out=$(python3 /opt/studio-droid/scripts/pluginpatch.py install "$dir" 2>&1) || true
            while read -r line; do
                [ -n "$line" ] && echo "[studio-droid] $line"
            done <<< "$pluginpatch_out"
        fi
    fi
    mark "plugin patch"
    # FEX's translated-code cache (env.sh, FEX_DISKCACHE) is one file for every Studio version, capped
    # at 1 GB, and FEX adds nothing once it is full. On a POCO F1 it filled on 2026-11-07 with code of
    # the builds before; every Studio update since was translated from scratch on each start, and the
    # 1.1 GB stayed on the phone's storage. Started again when Studio changes (a new version, or its exe
    # rewritten: a stamp beside the cache holds the version and the exe's size and time).
    # Not when it is full: a full cache of the build that runs is the best one there is. Wiping it at 1 GB
    # (as before 2026-11-21) threw it away about every third launch of the same build (one session adds
    # ~430 MB), and that launch translated everything again while the place opened: the POCO stuttered
    # through the whole start (log: "FEX code cache was full").
    fexcache="$WINEPREFIX/drive_c/users/$USER/AppData/Local/fex-emu/DiskCache"
    if [ -d "$fexcache" ]; then
        fexstamp="${fexcache%/*}/.studio-droid-diskcache-studio"
        fexkey="$(basename "$dir") $(stat -c '%s %Y' "$dir/RobloxStudioBeta.exe" 2>/dev/null)"
        fexwas=$(cat "$fexstamp" 2>/dev/null)
        if [ -n "$fexwas" ] && [ "$fexwas" != "$fexkey" ]; then
            rm -rf "$fexcache"
            echo "[studio-droid] FEX code cache was for another Studio build: started again"
        fi
        printf '%s' "$fexkey" > "$fexstamp"
    fi
    mark "cache"
    # Only one Studio startup may touch the reversible plugin stash at a time. Cleanup runs before the
    # lock so a requested place can terminate a stale warm Studio that is still holding the lock.
    # Close fd 9 right after so background helpers and Wine never inherit the lock across restarts.
    exec 9>/tmp/studio-droid-studio.lock
    flock -w 15 9 || true
    case "$(cat /tmp/studio-droid-mode 2>/dev/null || true)" in
        # (What desktop mode set aside goes back first: mobile mode has its own list, and blocks their OTA copies.)
        mobile\ *) lean_restore "$dir"; trim_mobile_plugins "$dir" ;;
        *) restore_mobile_plugins "$dir"; lean_plugins "$dir" ;;
    esac
    exec 9>&-
    mark "plugins"
    remember_recent "$2"
    arg=$2
    if [ "$OFFLINE_MODE" = 1 ]; then
        case "$arg" in roblox-studio:*) arg= ;; esac
    fi
    # Resolve a local .rbxl/.rbxlx path so online launches can warm the offline asset cache in the background.
    local_place_unix=
    case "$arg" in
        *.rbxl|*.rbxlx|*.RBXL|*.RBXLX)
            case "$arg" in
                /*) local_place_unix=$arg ;;
                [Cc]:/*|[Cc]:\\*) local_place_unix="$WINEPREFIX/drive_c/$(printf '%s' "${arg#?:}" | tr '\\' '/' | sed 's|^/||')" ;;
            esac
            ;;
    esac
    case "$arg" in /*) arg="Z:$(printf '%s' "$arg" | tr '/' '\\')" ;; esac
    OFFLINE_PROXY_PID=
    OFFLINE_PROXY_PORT=
    stop_offline_proxy() {
        if [ -n "${OFFLINE_PROXY_PID:-}" ]; then
            kill "$OFFLINE_PROXY_PID" 2>/dev/null || true
            OFFLINE_PROXY_PID=
        fi
        rm -f /tmp/studio-droid-offline-proxy.port
    }
    offline_dirty="$WINEPREFIX/.studio-droid-offline-dirty"
    if [ "$OFFLINE_MODE" = 1 ]; then
        rm -f /tmp/studio-droid-offline-proxy.port /tmp/studio-droid-offline-proxy.log
        python3 /opt/studio-droid/scripts/offline.py prepare-studio "$dir" >/tmp/studio-droid-offline-prep.log 2>&1 || true
        : > "$offline_dirty" 2>/dev/null || true
        python3 -u /opt/studio-droid/scripts/offline.py proxy \
            --port-file /tmp/studio-droid-offline-proxy.port \
            --log /tmp/studio-droid-offline-proxy.log \
            >/tmp/studio-droid-offline-proxy.err 2>&1 &
        OFFLINE_PROXY_PID=$!
        trap stop_offline_proxy EXIT
    else
        if [ -f "$offline_dirty" ] || grep -q 'STUDIO-DROID OFFLINE CA' "$dir/ssl/cacert.pem" 2>/dev/null; then
            python3 /opt/studio-droid/scripts/offline.py cleanup-studio "$dir" >/dev/null 2>&1 || true
            rm -f "$offline_dirty"
        fi
        if [ -n "$local_place_unix" ] && [ -f "$local_place_unix" ]; then
            (
                exec 7>/tmp/studio-droid-offline-cache.lock
                flock -n 7 || exit 0
                nice -n 15 python3 /opt/studio-droid/scripts/offline.py cache "$local_place_unix"
            ) >/dev/null 2>&1 &
        fi
    fi
    # MCP backs independent Play controls, as in WebStudio. Its integration lives
    # in Assistant.rbxm, which the mobile profile must keep as well as this setting.
    # Runs while offline.py proxy is binding its port in offline mode so both overlap.
    python3 /opt/studio-droid/scripts/studiosettings.py "$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox"
    if [ "$OFFLINE_MODE" = 1 ]; then
        for _ in $(seq 1 50); do
            if [ -s /tmp/studio-droid-offline-proxy.port ]; then
                OFFLINE_PROXY_PORT=$(tr -dc '0-9' < /tmp/studio-droid-offline-proxy.port)
                [ -n "$OFFLINE_PROXY_PORT" ] && break
            fi
            sleep 0.1
        done
        say "offline mode: local cache proxy on 127.0.0.1:${OFFLINE_PROXY_PORT:-none}"
    fi
    mark "mcp settings"
    # box64 0.4.4's JIT mistranslates something below Studio's image base (Wine's x86_64 unix
    # libraries live there): Studio's heap gets corrupted and it dies in Qt5Core within 15 s.
    # Interpreting that range lets Studio start; only for Studio, everything else stays fast.
    [ "$SD_ENGINE" = box64 ] && export BOX64_NODYNAREC=${BOX64_NODYNAREC-0x0-0x140000000}
    # Each mode's own panel layout: mobile mode floats Studio's panels off screen, and desktop mode must not open so.
    # (Before set_dpi, which may start the Wine server that then owns user.reg.)
    case "$(cat /tmp/studio-droid-mode 2>/dev/null || true)" in
        mobile\ *)
            [ "$(cat "$WINEPREFIX/.studio-droid-layout" 2>/dev/null)" = mobile ] \
                || python3 /opt/studio-droid/scripts/studiolayout.py mobile || true ;;
        *) python3 /opt/studio-droid/scripts/studiolayout.py desktop || true ;;
    esac
    mark "layout"
    set_dpi
    mark "dpi"
    SD_OFFLINE_PROXY_PORT="$OFFLINE_PROXY_PORT" set_flags "$dir"
    mark "flags"
    # Studio starts RobloxCrashHandler.exe beside itself only to upload crash reports to Roblox. Under
    # FEX it holds ~100 MB of a phone's RAM for the whole session. Studio refuses to start without the
    # file (exit 5), but runs on when the handler is stopped once it is up (tested 2026-10-25).
    [ -f "$dir/RobloxCrashHandler.exe.studio-droid-off" ] && [ ! -f "$dir/RobloxCrashHandler.exe" ] \
        && mv -f "$dir/RobloxCrashHandler.exe.studio-droid-off" "$dir/RobloxCrashHandler.exe"
    # Only after Studio is well past its start-up handshake with the handler.
    # Keep the handler alive for the whole selected PanVK session: the fixed
    # timer can otherwise race its initialization on slow FEX start-up.
    if [ "${SD_PANVK_ACTIVE:-0}" != 1 ]; then
        ( sleep 30
          for i in $(seq 1 24); do
              if pkill -f '[R]obloxCrashHandler.exe'; then break; fi
              sleep 5
          done ) >/dev/null 2>&1 &
    fi
    install_classic "$dir"
    mark "classic icons"
    install_touch "$dir"
    install_animators
    install_sbs
    install_addons
    mark "touch plugin"
    start_fill
    mark "fill watchers"
    start_audio
    mark "audio"
    [ -n "${TU_DEBUG_FILE:-}" ] && reset_tudebug
    say "starting $(basename "$dir")"
    touch /tmp/studio-droid-studio-start   # fill.py: Studio logs from before this are the previous session's
    # Studio never prunes its logs folder (180 files / 84 MB after a few weeks); fill.py lists it to find the
    # newest log, a stat per file through PRoot. Logs older than a week are not needed by anything. (In the
    # background: Studio starts now.)
    nice -n 10 find "$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/logs" -maxdepth 1 -type f -name '*.log' \
        -mtime +7 -delete >/dev/null 2>&1 &
    rm -f /tmp/studio-droid-exit /tmp/studio-droid-exiting /tmp/studio-droid-command /tmp/studio-droid-lvpsync.log
    if [ "${SD_PANVK_ACTIVE:-0}" = 1 ]; then
        # Only Studio gets this path. The startup probe must never overwrite
        # the last session's GPU counters during software recovery.
        export VOID_MALI_INIT_PATH=/root/.studio-droid-panvk-init
        export VOID_MALI_DIAG_PATH=/root/.studio-droid-panvk-runtime
        rm -f "$VOID_MALI_DIAG_PATH"
        printf 'running\n' > /root/.studio-droid-panvk-session
        # Keep the start boundary after the running marker is cleared on stop.
        touch /root/.studio-droid-panvk-start /root/.studio-droid-panvk-running
        printf 'wine_launch=1\n' >> "$VOID_MALI_INIT_PATH" || true
    fi
    # Bind PanVK early only in the ARM64EC Wine command. Leave helpers,
    # sign-in, software recovery and the separate probe on their usual paths.
    wine_wrapper=()
    if [ "${SD_PANVK_ACTIVE:-0}" = 1 ] && [ -r /opt/studio-droid/scripts/panvk-seh.sh ]; then
        . /opt/studio-droid/scripts/panvk-seh.sh && wine_wrapper=(panvk_run_wine)
    fi
    panvk_boot=/opt/studio-droid/scripts/wine-panvk-aarch64.so
    if [ "${SD_PANVK_ACTIVE:-0}" = 1 ] && [ "${SD_ENGINE:-}" = fex ] &&
       [ -r "$panvk_boot" ] && [ -z "${LD_PRELOAD:-}" ]; then
        printf 'early_bind=1\n' >> "$VOID_MALI_INIT_PATH" || true
        cd "$dir" && LD_PRELOAD="$panvk_boot" "${wine_wrapper[@]}" $WINE RobloxStudioBeta.exe ${arg:+"$arg"}
    else
        cd "$dir" && "${wine_wrapper[@]}" $WINE RobloxStudioBeta.exe ${arg:+"$arg"}
    fi
    rc=$?
    if [ "${SD_PANVK_ACTIVE:-0}" = 1 ] && [ -f /root/.studio-droid-panvk-running ]; then
        printf 'wine_exit=%d\n' "$rc" >> "$VOID_MALI_INIT_PATH" || true
        # A nonzero Wine status alone doesn't identify a GPU fault. Keep the
        # original exit status and check for Studio's own normal shutdown line.
        outcome=exit-$rc
        if [ "$rc" = 0 ] || [ -f /tmp/studio-droid-exiting ]; then
            outcome=clean
        else
            logs="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/logs"
            latest=$(ls -t "$logs"/*_Studio_*_last.log 2>/dev/null | head -n 1)
            if [ -n "$latest" ] && [ "$latest" -nt /root/.studio-droid-panvk-running ] &&
               tail -c 262144 "$latest" | grep -Fq 'About to normally exit the main event loop.'; then
                outcome=normal-shutdown
            fi
        fi
        printf '%s\n' "$outcome" > /root/.studio-droid-panvk-session
        case "$outcome" in
            clean|normal-shutdown) rm -f /root/.studio-droid-panvk-running ;;
        esac
        panvk_history_end "$outcome"
    elif [ "$rc" = 0 ] || [ -f /tmp/studio-droid-exiting ]; then
        panvk_history_end clean
    else
        panvk_history_end "exit-$rc"
    fi
    if [ -f /tmp/studio-droid-exiting ]; then
        rm -f /tmp/studio-droid-exiting
        rc=0
        printf '%s\n' "$rc" > /tmp/studio-droid-exit
        say "Studio exited cleanly (ended hung shutdown)"
        stop_offline_proxy
        $WINESERVER -k 2>/dev/null
    else
        printf '%s\n' "$rc" > /tmp/studio-droid-exit
        say "Studio exited ($rc)"
        stop_offline_proxy
        # Studio's helpers (WebView2, StudioMCP) can outlive it and keep the session (and the app's idea that
        # Studio is running) alive forever: end them with it.
        sleep 2
        $WINESERVER -k 2>/dev/null
    fi
    if [ "$OFFLINE_MODE" = 1 ]; then
        # Restore real account credentials, cacert.pem, and StudioAppSettings.json immediately on exit
        # so switching back online never sees temporary offline state.
        sas="$WINEPREFIX/drive_c/users/$USER/AppData/Local/Roblox/ClientSettings/StudioAppSettings.json"
        [ -f "$sas.studio-droid-orig" ] && mv -f "$sas.studio-droid-orig" "$sas" 2>/dev/null || true
        python3 /opt/studio-droid/scripts/offline.py cleanup-studio "$dir" >/dev/null 2>&1 || true
    fi
    # Keep the mobile plugin profile stashed for the next mobile launch; desktop mode restores it.
    case "$(cat /tmp/studio-droid-mode 2>/dev/null || true)" in
        desktop) ( exec 9>/tmp/studio-droid-studio.lock; flock -w 5 9 && restore_mobile_plugins "$dir" ) ;;
    esac
    ;;
link)
    # A roblox-studio: or roblox-studio-auth: link from Android (e.g. the browser after signing in):
    # hand it to Studio the way Windows would, as an argument to RobloxStudioBeta.exe.
    dir=$(studio_dir)
    [ -n "$dir" ] || exit 1
    [ "$SD_ENGINE" = box64 ] && export BOX64_NODYNAREC=${BOX64_NODYNAREC-0x0-0x140000000}
    cd "$dir" && $WINE RobloxStudioBeta.exe "$2"
    exit 0
    ;;
open)
    # Another place while Studio runs (the app's place picker): a roblox-studio: link or a place file,
    # handed to Studio as when it starts.
    dir=$(studio_dir)
    [ -n "$dir" ] || exit 1
    remember_recent "$2"
    arg=$2
    case "$arg" in /*) arg="Z:$(printf '%s' "$arg" | tr '/' '\\')" ;; esac
    [ "$SD_ENGINE" = box64 ] && export BOX64_NODYNAREC=${BOX64_NODYNAREC-0x0-0x140000000}
    cd "$dir" && $WINE RobloxStudioBeta.exe "$arg"
    exit 0
    ;;
audio)
    command -v parec >/dev/null 2>&1 || exit 3
    for _ in $(seq 1 100); do pactl info >/dev/null 2>&1 && break; sleep 0.2; done
    # A short record latency keeps the sound close to the picture; the app drops what piles up. Wine's
    # PULSE_LATENCY_MSEC (env.sh) would override --latency-msec.
    unset PULSE_LATENCY_MSEC
    # On <= 3 GB devices (SD_LOW_MEMORY=2), a larger record period (160 ms vs 40 ms) cuts PulseAudio /
    # parec / PRoot wakeups 4x and avoids null-sink asyncq overruns during software-Vulkan stalls.
    audio_latency=40
    [ "${SD_LOW_MEMORY:-0}" = 2 ] && audio_latency=160
    exec parec --raw --format=s16le --rate=48000 --channels=2 --latency-msec="$audio_latency" -d studio.monitor
    ;;
close)
    # Close Studio like its close button (it asks about unsaved changes first). fill.py mirrors the
    # resulting save prompt, which nothing can read, only while this marker is fresh.
    # Exit code 1 means studiowin found no Studio window (already closed or still starting).
    date +%s > /tmp/studio-droid-closing
    $WINE "$STUDIOWIN" close
    exit $?
    ;;
stop)
    # Studio did not close when asked (its save prompt, which nobody sees from Home, or a hang): the whole Wine
    # session ends. Killing only the app's process for "run" left RobloxStudioBeta.exe running (1+ GB) while the
    # app said Studio was closed (emulator, 2026-11-28).
    # RuntimeService explicitly ends the temporary sign-in session or the
    # user chose Force close. A cancellable "close" request never comes here.
    if [ -f /root/.studio-droid-panvk-running ]; then
        printf 'requested-stop\n' > /root/.studio-droid-panvk-session
        rm -f /root/.studio-droid-panvk-running
    fi
    panvk_history_end requested-stop
    $WINESERVER -k 2>/dev/null
    exit 0
    ;;
align)
    # Mobile mode: put Studio's 3D view under the touch editor's view box.
    # Args: box x y w h and the overlay's size, in Android pixels (scaled here to X pixels).
    exec python3 /opt/studio-droid/scripts/align.py "${@:2}"
    ;;
*)
    echo "usage: studio.sh install | run [file|link] | link URI | close | stop | align X Y W H VIEW_W VIEW_H" >&2
    exit 2
    ;;
esac
$WINESERVER -w 2>/dev/null
say "Wine session ended"
