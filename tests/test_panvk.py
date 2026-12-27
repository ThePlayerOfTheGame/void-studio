"""Exercise launch selection with a disposable GPU node and probe."""
import os
import subprocess
import tempfile
import unittest
from pathlib import Path


SCRIPTS = Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts'


class MaliSelection(unittest.TestCase):
    def test_gpu_shutdown_marker_tracks_only_unexplained_exits(self):
        source = (SCRIPTS / 'studio.sh').read_text()
        begin = source.index('    if [ "${SD_PANVK_ACTIVE:-0}" = 1 ]; then', source.index('touch /tmp/studio-droid-studio-start'))
        end = source.index('\n    if [ -f /tmp/studio-droid-exiting ]; then', begin)
        run = source[begin:end]
        commands = 'case "$1" in\n'
        commands += source[source.index('\nclose)\n'):source.index('\nalign)\n')] + '\nesac'
        for action, expected, recover in [('clean', 'clean', False), ('stop', 'requested-stop', False),
                                          ('close', 'exit-1', True), ('normal', 'normal-shutdown', False),
                                          ('stale', 'exit-1', True), ('failure', 'exit-1', True)]:
            with self.subTest(action=action), tempfile.TemporaryDirectory() as tmp:
                d = Path(tmp)
                logs = d / 'drive_c/users/user/AppData/Local/Roblox/logs'
                logs.mkdir(parents=True)
                log = logs / 'test_Studio_x_last.log'
                line = 'About to normally exit the main event loop.'
                if action == 'stale':
                    log.write_text(line)
                def sandbox(script):
                    return script.replace('/tmp/', tmp + '/').replace('/root/', tmp + '/')
                stub = 'panvk_history_end() { echo "$1" >> "$dir/ends"; }\n'
                (d / 'helper').write_text(stub + sandbox(commands))
                (d / '.studio-droid-panvk-runtime').write_text('stale')
                fake_wine = '''
                fake_wine() {
                    test "$VOID_MALI_DIAG_PATH" = "$dir/.studio-droid-panvk-runtime" || exit 90
                    test ! -e "$VOID_MALI_DIAG_PATH" || exit 91
                    echo stage=6 > "$VOID_MALI_DIAG_PATH"
                    case "$action" in
                        clean) return 0 ;;
                        close|stop) WINE=true WINESERVER=true bash helper "$action" ;;
                        normal) sleep 0.02; echo "$line" > "$log" ;;
                    esac
                    return 1
                }
                '''
                subprocess.run(['bash', '-c', stub + fake_wine + sandbox(run)], check=True, cwd=d, env=dict(
                    WINEPREFIX=tmp, USER='user', WINE='fake_wine', SD_PANVK_ACTIVE='1', dir=tmp,
                    action=action, log=str(log), line=line))
                trace = (d / '.studio-droid-panvk-init').read_text().splitlines()
                self.assertEqual(trace[0], 'wine_launch=1')
                if action != 'stop':
                    self.assertEqual(trace[1], 'wine_exit=0' if action == 'clean' else 'wine_exit=1')
                self.assertEqual((d / '.studio-droid-panvk-session').read_text().strip(), expected)
                self.assertEqual((d / '.studio-droid-panvk-runtime').read_text().strip(), 'stage=6')
                self.assertEqual((d / 'ends').read_text().split()[0], expected)
                self.assertEqual((d / '.studio-droid-panvk-running').exists(), recover)
                self.assertTrue((d / '.studio-droid-panvk-start').is_file())

    def select(self, model='Mali-G57 MC2', result=0, run=1, requested=1, page=4096, crashed=False,
               signin=False, previous=None, hw_fault=0, studio_log=None, stale=False,
               progress=False, mode=None, session='running', expect_serial=None,
               frames=0, strikes=None, expect_strikes=None):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            if previous:
                (d / '.studio-droid-panvk-last').write_text(previous)
                (d / '.studio-droid-panvk-runtime').write_text(f'jm_first_hw_fault={hw_fault}\n')
            if progress:
                with (d / '.studio-droid-panvk-runtime').open('a') as snapshot:
                    snapshot.write('schema=1\njm_submits=259\njm_completes=256\njm_faults=0\njm_frag_ok=53\nlast_err_op=0\n')
                (d / '.studio-droid-panvk-session').write_text(session)
            if mode:
                (d / '.studio-droid-panvk-mode').write_text(mode)
            (d / '.extra-version').write_text('62-1')
            if strikes:
                (d / '.studio-droid-panvk-strikes').write_text(strikes)
            if frames:
                (d / '.studio-droid-panvk-init').write_text(f'x11_present_ok={frames}\n')
            if studio_log:
                logs = d / 'prefix/drive_c/users/user/AppData/Local/Roblox/logs'
                logs.mkdir(parents=True)
                log = logs / 'x_Studio_1_last.log'
                log.write_text(studio_log)
                os.utime(log if stale else d / '.studio-droid-panvk-last', (1, 1))
            if signin:
                (d / 'studio-droid-signin').touch()
            if crashed:
                (d / '.studio-droid-panvk-running').touch()
            if model is not None:
                (d / 'model').write_text(model + '\n')
            (d / 'node').touch()
            (d / 'panfrost_icd.aarch64.json').touch()
            (d / 'lvp_icd.aarch64.json').touch()
            (d / 'panvk-probe-aarch64').write_text(
                'test "${VK_ICD_FILENAMES##*/}" = panfrost_icd.aarch64.json || exit 90\n'
                'test "$VK_DRIVER_FILES" = "$VK_ICD_FILENAMES" || exit 91\n'
                f'touch {tmp}/probed\nexit {result}\n')
            env = (SCRIPTS / 'env.sh').read_text()
            env = env.replace('/tmp/studio-droid-signin', tmp + '/studio-droid-signin')
            env = env.replace('/dev/mali0', tmp + '/node').replace('/sys/kernel/gpu/gpu_model', tmp + '/model')
            env = env.replace('/opt/studio-droid/.extra-version', tmp + '/.extra-version')
            env = env.replace('/opt/studio-droid/scripts', tmp).replace('/usr/share/vulkan/icd.d', tmp)
            env = env.replace('/lib/ld-linux-aarch64.so.1', '/bin/bash').replace('/root/', tmp + '/')
            env = env.replace('getconf PAGESIZE', 'echo ' + str(page))
            env += '\nif [ "$VK_DRIVER_FILES" = "$VK_ICD_FILENAMES" ]; then echo matching_manifest; fi'
            env += '\necho serial=${VOID_MALI_SERIAL:-0}'
            env += '\necho "${VK_ICD_FILENAMES##*/} ${SD_PANVK_ACTIVE:-0} ${SD_LVP_SYNC:-0}"'
            proc = subprocess.run(['bash', '-c', env], env=dict(
                SD_ARCH='aarch64', SD_ENGINE='native', SD_WINEFSYNC='0', VK_DRIVER_FILES='/stale.json',
                SD_STUDIO_RUN=str(run), SD_PANVK_REQUESTED=str(requested)),
                text=True, capture_output=True, check=True)
            self.assertEqual((d / '.studio-droid-panvk-running').exists(), crashed and not run)
            status = d / '.studio-droid-panvk-last'
            selected = status.exists() and status.read_text().strip() == 'selected'
            want_serial = selected if expect_serial is None else expect_serial
            self.assertIn('serial=' + str(int(want_serial)), proc.stdout.splitlines())
            if want_serial:
                self.assertEqual((d / '.studio-droid-panvk-mode').read_text().strip(), 'serial')
            trace = d / '.studio-droid-panvk-init'
            if selected:
                self.assertIn('matching_manifest', proc.stdout.splitlines())
                self.assertEqual(trace.read_text().strip(), 'selected=1')
                self.assertEqual(trace.stat().st_mode & 0o777, 0o600)
            else:
                self.assertEqual(trace.exists(), bool(frames))   # the lost launch's trace is kept
            kept = d / '.studio-droid-panvk-lost'
            stopped = progress and session == 'requested-stop'
            self.assertEqual(kept.exists(), bool(run and (crashed or stopped) and (previous or progress)))
            if kept.exists():
                self.assertEqual('force_closed=1' in kept.read_text(), bool(stopped and not crashed))
            if kept.exists() and progress:
                self.assertIn('jm_submits=259', kept.read_text())
            if expect_strikes:
                self.assertEqual((d / '.studio-droid-panvk-strikes').read_text().strip(), expect_strikes)
            return (proc.stdout.strip().splitlines()[-1], (d / 'probed').exists(),
                    status.read_text().strip() if status.exists() else None)

    def test_launch_history_keeps_five_and_records_how_each_ended(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            (d / '.studio-droid-panvk-runtime').write_text(
                'schema=1\npresents=0\njm_completes=445\njm_faults=1\njm_last_fault=66\n')
            env = (SCRIPTS / 'env.sh').read_text()
            for path in ('/tmp/studio-droid-signin', '/dev/mali0', '/sys/kernel/gpu/gpu_model', '/opt/studio-droid/', '/root/'):
                env = env.replace(path, tmp + '/' if path.endswith('/') else tmp + '/none')
            def launch(end=''):
                subprocess.run(['bash', '-c', env + '\n' + end], check=True, capture_output=True, env=dict(
                    PATH=os.environ['PATH'], SD_ARCH='aarch64', SD_ENGINE='native', SD_WINEFSYNC='0',
                    SD_STUDIO_RUN='1', SD_PANVK_REQUESTED='0'))
                return [line.split(' ', 1)[1] for line in (d / '.studio-droid-panvk-history').read_text().splitlines()]
            (d / '.studio-droid-panvk-history').write_text('1798078060 selected serial running 0 0 0 0\n')
            self.assertEqual(launch('panvk_history_end requested-stop; panvk_history_end exit-1'),
                             ['selected serial lost 0 445 1 66', 'disabled software requested-stop 0 0 0 0'])
            for _ in range(5):
                lines = launch()
            self.assertEqual(lines, ['disabled software lost 0 0 0 0'] * 4 + ['disabled software running 0 0 0 0'])

    def test_mali_login_uses_software_without_disabling_editor_acceleration(self):
        self.assertEqual(self.select(signin=True), ('lvp_icd.aarch64.json 0 1', False, 'signin-software'))
        self.assertEqual(self.select(signin=True, crashed=True), ('lvp_icd.aarch64.json 0 1', False, 'recovery'))
        self.assertEqual(self.select(signin=True, requested=0), ('lvp_icd.aarch64.json 0 1', False, 'disabled'))
        self.assertEqual(self.select(), ('panfrost_icd.aarch64.json 1 0', True, 'selected'))

    def test_verified_device_disables_lavapipe_layer(self):
        for model in ('Mali-G52 MC2', 'Mali-G52 r1 MC2', 'Mali-G52', 'Mali-G57 MC2',
                      'Mali-G68 MC4', 'Mali-G68', 'Mali-G76 MC4', 'Mali-G76', None):
            with self.subTest(model=model):
                self.assertEqual(self.select(model=model), ('panfrost_icd.aarch64.json 1 0', True, 'selected'))

    def test_hidden_model_still_requires_a_supported_vulkan_device(self):
        self.assertEqual(self.select(model=None, result=12), ('lvp_icd.aarch64.json 0 1', True, 'failed-12'))

    def test_rejects_wrong_page_size_and_other_models(self):
        for model, page in [('Mali-G76 MC4', 16384), ('Mali-G52 MC2', 16384),
                            ('Mali-G68 MC4', 16384), ('Mali-G680', 4096),
                            ('Mali-G760', 4096), ('Mali-G520 MC2', 4096), ('Mali-G31', 4096)]:
            self.assertEqual(self.select(model=model, page=page), ('lvp_icd.aarch64.json 0 1', False, 'unsupported'))

    def test_probe_failure_restores_software_profile(self):
        for code in (11, 124, 139):
            self.assertEqual(self.select(result=code), ('lvp_icd.aarch64.json 0 1', True, f'failed-{code}'))

    def test_only_eligible_studio_launch_probes(self):
        for kwargs, status in [({'requested': 0}, 'disabled'), ({'run': 0}, None),
                               ({'page': 16384}, 'unsupported'), ({'model': 'Mali-G570'}, 'unsupported')]:
            self.assertEqual(self.select(**kwargs), ('lvp_icd.aarch64.json 0 1', False, status))

    def test_recovery_is_consumed_only_by_studio(self):
        self.assertEqual(self.select(crashed=True, run=0), ('lvp_icd.aarch64.json 0 1', False, None))
        self.assertEqual(self.select(crashed=True), ('lvp_icd.aarch64.json 0 1', False, 'recovery'))

    def test_gpu_fault_after_force_close_recovers_once(self):
        self.assertEqual(self.select(previous='selected', hw_fault=66),
                         ('lvp_icd.aarch64.json 0 1', False, 'recovery'))
        for status, code in [('recovery', 66), ('selected', 0), ('signin-software', 66)]:
            self.assertEqual(self.select(previous=status, hw_fault=code),
                             ('panfrost_icd.aarch64.json 1 0', True, 'selected'))

    def test_hang_after_gpu_progress_recovers_once(self):
        hang = '[FLog::StudioHangMonitor] Hang Detected\r\n'
        self.assertEqual(self.select(previous='selected', studio_log=hang),
                         ('lvp_icd.aarch64.json 0 1', False, 'recovery'))
        for status, log, stale in [('recovery', hang, False), ('selected', hang, True),
                                   ('selected', hang + 'About to normally exit the main event loop.', False),
                                   ('selected', 'unrelated Hang Detected', False)]:
            self.assertEqual(self.select(previous=status, studio_log=log, stale=stale),
                             ('panfrost_icd.aarch64.json 1 0', True, 'selected'))

    def test_retry_after_interrupted_rendering(self):
        gpu = ('panfrost_icd.aarch64.json 1 0', True, 'selected')
        software = ('lvp_icd.aarch64.json 0 1', False, 'recovery')
        args = dict(previous='selected', progress=True, crashed=True, mode='normal')
        self.assertEqual(self.select(**args, expect_serial=True), gpu)
        self.assertEqual(self.select(previous='recovery', progress=True, expect_serial=True), gpu)
        self.assertEqual(self.select(**{**args, 'mode': 'serial'}), software)
        self.assertEqual(self.select(**args, hw_fault=66), software)
        self.assertEqual(self.select(**args, session='exit-1'), software)
        self.assertEqual(self.select(**args, result=11), ('lvp_icd.aarch64.json 0 1', True, 'failed-11'))
        self.assertEqual(self.select(**args, signin=True), ('lvp_icd.aarch64.json 0 1', False, 'signin-software'))
        self.assertEqual(self.select(**args, requested=0), ('lvp_icd.aarch64.json 0 1', False, 'disabled'))

    def test_one_lost_session_with_frames_keeps_hardware(self):
        gpu = ('panfrost_icd.aarch64.json 1 0', True, 'selected')
        software = ('lvp_icd.aarch64.json 0 1', False, 'recovery')
        lost = dict(previous='selected', progress=True, crashed=True, mode='serial', frames=1024)
        self.assertEqual(self.select(**lost, expect_serial=True, expect_strikes='0 1 62-1'), gpu)
        self.assertEqual(self.select(**lost, strikes='0 1 62-1', expect_strikes='0 0 62-1'), software)
        # An app update starts fresh in serial mode; unreadable records reset strikes.
        self.assertEqual(self.select(**lost, strikes='0 1 61-9', expect_serial=True,
                                     expect_strikes='0 0 62-1'), gpu)
        # An app update after an explicit GPU fault still honors one software recovery launch.
        self.assertEqual(self.select(**lost, hw_fault=66, strikes='0 1 61-9',
                                     expect_strikes='0 0 62-1'), software)
        # Same-build normal-mode GPU fault or early loss recovers once and records a normal strike.
        self.assertEqual(self.select(previous='selected', progress=True, hw_fault=66, mode='normal',
                                     strikes='0 0 62-1', expect_strikes='1 0 62-1'), software)
        self.assertEqual(self.select(previous='selected', progress=False, crashed=True, mode='normal',
                                     strikes='0 0 62-1', expect_strikes='1 0 62-1'), software)
        for strikes in ('x y 62-1', '0'):
            self.assertEqual(self.select(**lost, strikes=strikes, expect_serial=True), gpu)
        self.assertEqual(self.select(**{**lost, 'frames': 128}), software)
        self.assertEqual(self.select(**lost, hw_fault=66), software)
        self.assertEqual(self.select(**lost, session='exit-5'), software)

    def test_clean_serial_session_stays_serial(self):
        gpu = ('panfrost_icd.aarch64.json 1 0', True, 'selected')
        done = dict(previous='selected', progress=True, mode='serial')
        for session in ('clean', 'normal-shutdown'):
            self.assertEqual(self.select(**done, session=session, strikes='1 1 62-1',
                                         expect_serial=True, expect_strikes='1 0 62-1'), gpu)
        self.assertEqual(self.select(**done, session='clean', strikes='2 0 62-1', expect_serial=True), gpu)
        self.assertEqual(self.select(**done, session='requested-stop', expect_serial=True), gpu)
        self.assertEqual(self.select(previous='selected', progress=True, mode='serial', session='exit-1',
                                     expect_serial=True), gpu)
        # Explicit normal mode clears its record on clean exit and demotes to serial on loss.
        self.assertEqual(self.select(**{**done, 'mode': 'normal'}, session='clean', strikes='1 0 62-1',
                                     expect_serial=False, expect_strikes='0 0 62-1'), gpu)
        self.assertEqual(self.select(previous='selected', progress=True, crashed=True, mode='normal',
                                     strikes='1 0 62-1', expect_serial=True, expect_strikes='2 0 62-1'), gpu)
        # Signing in does not forget the mode.
        self.assertEqual(self.select(previous='signin-software', mode='serial', expect_serial=True), gpu)
        self.assertEqual(self.select(previous='selected', progress=True, crashed=True, mode='normal', signin=True),
                         ('lvp_icd.aarch64.json 0 1', False, 'signin-software'))

    def test_auto_selection_and_saved_override(self):
        source = (SCRIPTS.parents[1] / 'java/player/studiodroid/runtime/Runtime.java').read_text()
        methods = source[source.index('static boolean mediaTek('):source.index('public static void setPanVkEnabled')]
        with tempfile.TemporaryDirectory() as tmp:
            check = Path(tmp) / 'Check.java'
            check.write_text('''
class Check {
    static boolean node = true;
    static boolean hasMaliNode() { return node; }
    static class Build {
        static class VERSION { static int SDK_INT = 36; }
        static String SOC_MANUFACTURER = "MediaTek", SOC_MODEL = "unknown", HARDWARE = "unknown";
    }
    static class Context {
        static int MODE_PRIVATE = 0;
        Boolean saved;
        Context getSharedPreferences(String name, int mode) { return this; }
        boolean getBoolean(String key, boolean fallback) { return saved == null ? fallback : saved; }
    }
''' + methods + '''
    public static void main(String[] args) {
        Context c = new Context();
        assert panVkEnabled(c);
        c.saved = false;
        assert !panVkEnabled(c);
        c.saved = null;
        Build.SOC_MANUFACTURER = "Samsung";
        assert !panVkEnabled(c);
        Build.SOC_MODEL = "MT6789V";
        assert panVkEnabled(c);
        Build.VERSION.SDK_INT = 30;
        assert !panVkEnabled(c);
        Build.HARDWARE = "mt6789";
        assert panVkEnabled(c);
        Build.HARDWARE = "mt6785";
        assert panVkEnabled(c);
        Build.HARDWARE = "mt6769";
        assert panVkEnabled(c);
        Build.HARDWARE = "mt6877";
        assert panVkEnabled(c);
        node = false;
        assert !panVkEnabled(c);
    }
}
''')
            subprocess.run(['java', '-ea', str(check)], check=True)
