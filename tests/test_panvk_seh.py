"""Focused tests for opt-in-by-PanVK Wine err+seh diagnostics."""
import json
import os
import stat
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path


SCRIPTS = Path(__file__).resolve().parents[1] / 'studio/src/main/assets/scripts'
SEH_SH = SCRIPTS / 'panvk-seh.sh'
SEH_PY = SCRIPTS / 'panvk-seh.py'
DEFAULT_OUT = '/root/.studio-droid-panvk-seh'
INITIAL = 'schema=1\nexception_seen=0\nexception_count=0\nmodule_count=0\n'
PRELOAD = 'libm.so.6'


FAKE_WINE = r'''#!/usr/bin/env python3
import json, os, subprocess, sys, time

def read_parent_preload():
    try:
        raw = open('/proc/%d/environ' % os.getppid(), 'rb').read()
    except OSError:
        return None
    for item in raw.split(b'\0'):
        if item.startswith(b'LD_PRELOAD='):
            return item[len(b'LD_PRELOAD='):].decode('utf-8', 'replace')
    return ''

args_file = os.environ.get('FAKE_ARGS_FILE')
if args_file:
    with open(args_file, 'w', encoding='utf-8') as f:
        json.dump({'args': sys.argv[1:],
                   'env': dict(os.environ),
                   'parent_ld_preload': read_parent_preload()}, f)

stderr_source = os.environ.get('FAKE_STDERR_SOURCE')
if stderr_source:
    data = open(stderr_source, 'rb').read()
    sys.stderr.buffer.write(data)
    sys.stderr.buffer.flush()

stdout_data = os.environ.get('FAKE_STDOUT', '')
if stdout_data:
    sys.stdout.write(stdout_data)
    sys.stdout.flush()

hold_pidfile = os.environ.get('FAKE_HOLD_STDERR_PID')
if hold_pidfile:
    child = subprocess.Popen(['sleep', '30'])
    with open(hold_pidfile, 'w') as f:
        f.write(str(child.pid))

sleep_for = os.environ.get('FAKE_SLEEP')
if sleep_for:
    time.sleep(float(sleep_for))

sys.exit(int(os.environ.get('FAKE_EXIT', '0')))
'''


class PanVkSehTests(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.tmp = Path(self._tmp.name)
        self.fake = self.tmp / 'fake wine.py'
        self.fake.write_text(FAKE_WINE)
        self.fake.chmod(0o755)
        self.out = self.tmp / '.studio-droid-panvk-seh'
        self.out_tmp = self.tmp / 'seh'

    def tearDown(self):
        self._tmp.cleanup()

    def run_wrapper(self, args=(), *, active='1', seh_path=None, preload=None,
                    inline_preload=False, env_extra=None, timeout=10):
        seh_path = self.out_tmp if seh_path is None else seh_path
        env = os.environ.copy()
        for key in ('SD_PANVK_ACTIVE', 'LD_PRELOAD', 'WINEDEBUG',
                    'VOID_PANVK_SEH_PATH', 'VOID_PANVK_SEH_PRELOAD_PRESENT',
                    'VOID_PANVK_SEH_LD_PRELOAD', 'FAKE_ARGS_FILE',
                    'FAKE_STDERR_SOURCE', 'FAKE_STDOUT', 'FAKE_EXIT',
                    'FAKE_HOLD_STDERR_PID', 'FAKE_SLEEP'):
            env.pop(key, None)
        env['VOID_PANVK_SEH_PATH'] = str(seh_path)
        if active is not None:
            env['SD_PANVK_ACTIVE'] = active
        if env_extra:
            env.update(env_extra)
        prefix = ''
        if preload is not None:
            if inline_preload:
                prefix = 'LD_PRELOAD=%s ' % preload
            else:
                env['LD_PRELOAD'] = preload
        script = (
            'set -u\n'
            '. "$1"\n'
            'shift\n'
            '%spanvk_run_wine "$@"\n' % prefix
        )
        proc = subprocess.run(
            ['bash', '-c', script, 'bash', str(SEH_SH), str(self.fake), *args],
            env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            timeout=timeout,
        )
        return proc, seh_path

    def read_snapshot(self, path=None):
        path = self.out_tmp if path is None else path
        return path.read_text(encoding='ascii')

    def test_bash_syntax_and_python_compile(self):
        subprocess.run(['bash', '-n', str(SEH_SH)], check=True)
        compile(SEH_PY.read_text(encoding='utf-8'), str(SEH_PY), 'exec')

    def test_inactive_is_exact_noop(self):
        self.out.write_text('stale=1\n')
        env_extra = {'WINEDEBUG': '-all', 'FAKE_STDOUT': 'out\n', 'FAKE_EXIT': '7'}
        args = ['a b', '"quoted"', '', '$HOME', '*']
        proc, out = self.run_wrapper(
            args, active='0', preload=PRELOAD, env_extra=env_extra,
            seh_path=self.out,
        )
        self.assertEqual(proc.returncode, 7)
        self.assertEqual(proc.stdout, b'out\n')
        self.assertEqual(proc.stderr, b'')
        self.assertEqual(self.read_snapshot(out), 'stale=1\n')
        args_file = self.tmp / 'inactive.json'
        # Re-run with env capture to check direct exec environment and argv.
        proc, _ = self.run_wrapper(
            args, active='0', preload=PRELOAD,
            env_extra=dict(env_extra, FAKE_ARGS_FILE=str(args_file)),
            seh_path=self.out,
        )
        self.assertEqual(proc.returncode, 7)
        info = json.loads(args_file.read_text())
        self.assertEqual(info['args'], args)
        self.assertEqual(info['env'].get('LD_PRELOAD'), PRELOAD)
        self.assertEqual(info['env'].get('WINEDEBUG'), '-all')

    def test_active_preserves_argv_stderr_stdout_exit_and_ld_preload_for_wine_only(self):
        stderr = (
            b'ordinary stderr line\n'
            b'err:seh:NtRaiseException Unhandled exception code c0000005 flags 0 addr 0x0000000000000000\n'
            b'backtrace: 0x0000000000000000: /opt/studio-droid/scripts/libvulkan_panfrost.so + 0x1234\n'
        )
        stderr_file = self.tmp / 'stderr.bin'
        stderr_file.write_bytes(stderr)
        args_file = self.tmp / 'args.json'
        args = ['a b', '"quoted"', '', '$HOME', '*', "line\nbreak", 'tail']
        env_extra = {
            'WINEDEBUG': '-all',
            'FAKE_ARGS_FILE': str(args_file),
            'FAKE_STDERR_SOURCE': str(stderr_file),
            'FAKE_STDOUT': 'stdout preserved\n',
            'FAKE_EXIT': '5',
            'SOME_UNRELATED_ENV': 'keep me',
        }
        proc, out = self.run_wrapper(args, active='1', preload=PRELOAD,
                                     env_extra=env_extra)
        self.assertEqual(proc.returncode, 5)
        self.assertEqual(proc.stdout, b'stdout preserved\n')
        self.assertEqual(proc.stderr, stderr)
        info = json.loads(args_file.read_text())
        self.assertEqual(info['args'], args)
        self.assertEqual(info['env'].get('LD_PRELOAD'), PRELOAD)
        self.assertEqual(info['env'].get('WINEDEBUG'), '-all,err+seh')
        self.assertEqual(info['env'].get('SOME_UNRELATED_ENV'), 'keep me')
        self.assertEqual(info['env'].get('SD_PANVK_ACTIVE'), '1')
        self.assertNotIn('VOID_PANVK_SEH_PRELOAD_PRESENT', info['env'])
        self.assertNotIn('VOID_PANVK_SEH_LD_PRELOAD', info['env'])
        self.assertNotIn('VOID_PANVK_SEH_PATH', info['env'])
        # The Python helper (fake Wine's parent) must not inherit LD_PRELOAD.
        self.assertEqual(info['parent_ld_preload'], '')
        self.assertEqual(
            self.read_snapshot(out),
            'schema=1\n'
            'exception_seen=1\n'
            'exception_count=1\n'
            'exception_code_1=c0000005\n'
            'module_count=1\n'
            'module_id_1=libvulkan_panfrost\n',
        )
        self.assertEqual(stat.S_IMODE(out.stat().st_mode), 0o600)
        self.assertIn(str(out), str(out))

    def test_inline_preload_assignment_is_seen_by_wine_only(self):
        args_file = self.tmp / 'inline.json'
        proc, out = self.run_wrapper(
            ['arg'], active='1', preload=PRELOAD, inline_preload=True,
            env_extra={'FAKE_ARGS_FILE': str(args_file)},
        )
        self.assertEqual(proc.returncode, 0)
        info = json.loads(args_file.read_text())
        self.assertEqual(info['env'].get('LD_PRELOAD'), PRELOAD)
        self.assertEqual(info['parent_ld_preload'], '')
        self.assertEqual(self.read_snapshot(out), INITIAL)

    def test_no_preload_does_not_invent_one(self):
        args_file = self.tmp / 'nopreload.json'
        proc, out = self.run_wrapper(
            ['arg'], active='1', env_extra={'FAKE_ARGS_FILE': str(args_file)},
        )
        self.assertEqual(proc.returncode, 0)
        info = json.loads(args_file.read_text())
        self.assertNotIn('LD_PRELOAD', info['env'])
        self.assertEqual(info['parent_ld_preload'], '')
        self.assertEqual(self.read_snapshot(out), INITIAL)

    def test_reset_at_launch_removes_stale_snapshot(self):
        self.out_tmp.write_text(
            'schema=1\nexception_seen=1\nexception_code_1=deadbeef\n'
        )
        args_file = self.tmp / 'reset.json'
        proc, out = self.run_wrapper(
            ['arg'], active='1',
            env_extra={'FAKE_ARGS_FILE': str(args_file)},
        )
        self.assertEqual(proc.returncode, 0)
        self.assertEqual(self.read_snapshot(out), INITIAL)
        self.assertNotIn('deadbeef', self.read_snapshot(out))

        # The reset happens before the command exits, not only at finalization.
        stale = self.tmp / 'stale'
        stale.write_text('previous-launch\n')
        holder = tempfile.TemporaryDirectory()
        self.addCleanup(holder.cleanup)
        out2 = Path(holder.name) / 'seh'
        out2.write_text('previous-launch\n')
        env = os.environ.copy()
        env.update({
            'VOID_PANVK_SEH_PATH': str(out2),
            'SD_PANVK_ACTIVE': '1',
            'FAKE_SLEEP': '0.6',
        })
        script = 'set -u\n. "$1"\nshift\npanvk_run_wine "$@"\n'
        p = subprocess.Popen(
            ['bash', '-c', script, 'bash', str(SEH_SH), str(self.fake), 'arg'],
            env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
        )
        try:
            deadline = time.monotonic() + 2
            while time.monotonic() < deadline:
                if out2.exists() and out2.read_text() == INITIAL:
                    break
                time.sleep(0.02)
            else:
                self.fail('snapshot was not reset at launch')
            self.assertEqual(p.poll(), None)
        finally:
            p.communicate(timeout=5)

    def test_codes_modules_allowlist_and_bounds(self):
        stderr_file = self.tmp / 'seh.bin'
        stderr = (
            b'err:seh:NtRaiseException Unhandled exception code C0000005 flags 0 addr 0x1111\n'
            b'warn:seh:backtrace: --- Exception 80000003 at 0x2222: /secret/path/libvulkan_panfrost.so + 0x1\n'
            b'warn:seh:backtrace: 0x3333: C:\\\\Users\\\\private\\\\RobloxStudioBeta.exe + 0x44\n'
            b'warn:seh:backtrace: 0x4444: libarm64ecfex.so + 0x55\n'
            b'warn:seh:backtrace: 0x5555: /home/private/unknown.dll + 0x66\n'
            b'warn:seh:backtrace: 0x6666: ntdll.dll + 0x77\n'
            b'warn:seh:backtrace: 0x7777: kernel32.dll + 0x88\n'
            b'err:seh:NtRaiseException Unhandled exception code c0000005 flags 0 addr 0x9999\n'
            b'Unhandled exception code 00000005 flags 0 addr 0xaaaa\n'
            b'Unhandled exception code c000001d flags 0 addr 0xbbbb\n'
            b'Unhandled page fault on read access to 0x0 at address 0x0\n'
            b'irrelevant noise with libvulkan_panfrost.so and c0000005 and private text\n'
        )
        stderr_file.write_bytes(stderr)
        proc, out = self.run_wrapper(
            ['arg'], active='1',
            env_extra={'FAKE_STDERR_SOURCE': str(stderr_file), 'FAKE_EXIT': '5'},
        )
        self.assertEqual(proc.returncode, 5)
        self.assertEqual(proc.stderr, stderr)
        snap = self.read_snapshot(out)
        self.assertEqual(
            snap,
            'schema=1\n'
            'exception_seen=1\n'
            'exception_count=4\n'
            'exception_code_1=c0000005\n'
            'exception_code_2=80000003\n'
            'exception_code_3=00000005\n'
            'exception_code_4=c000001d\n'
            'module_count=4\n'
            'module_id_1=libvulkan_panfrost\n'
            'module_id_2=robloxstudiobeta\n'
            'module_id_3=libarm64ecfex\n'
            'module_id_4=ntdll\n',
        )
        for forbidden in (b'1111', b'2222', b'secret', b'private', b'kernel32',
                          b'unknown', b'irrelevant'):
            self.assertNotIn(forbidden, snap.encode('ascii'))

    def test_classic_unhandled_page_fault_maps_to_access_violation(self):
        stderr_file = self.tmp / 'classic.bin'
        stderr_file.write_bytes(
            b'wine: Unhandled page fault on read access to 000000000000F228 '
            b'at address 00006FFFFE7F3181 (thread 01e4), starting debugger...\n'
        )
        proc, out = self.run_wrapper(
            ['arg'], active='1',
            env_extra={'FAKE_STDERR_SOURCE': str(stderr_file), 'FAKE_EXIT': '5'},
        )
        self.assertEqual(proc.returncode, 5)
        self.assertEqual(
            self.read_snapshot(out),
            'schema=1\n'
            'exception_seen=1\n'
            'exception_count=1\n'
            'exception_code_1=c0000005\n'
            'module_count=0\n',
        )

    def test_long_and_large_stderr_is_forwarded_but_snapshot_is_bounded(self):
        stderr_file = self.tmp / 'large.bin'
        lines = [b'x' * 9000 + b'\n']
        for i in range(50):
            lines.append(
                b'err:seh:NtRaiseException Unhandled exception code %08x flags 0 '
                b'addr 0x%x\n' % (0xC0000000 + i, i)
            )
            lines.append(
                b'backtrace: 0x1234: libvulkan_panfrost.so + 0x1 '
                b'RobloxStudioBeta.exe + 0x2 libarm64ecfex.so libwow64fex.so '
                b'ntdll.dll kernel32.dll\n'
            )
        lines.append(b'z' * 1000000 + b'\n')
        data = b''.join(lines)
        stderr_file.write_bytes(data)
        proc, out = self.run_wrapper(
            ['arg'], active='1',
            env_extra={'FAKE_STDERR_SOURCE': str(stderr_file), 'FAKE_EXIT': '5'},
            timeout=15,
        )
        self.assertEqual(proc.returncode, 5)
        self.assertEqual(proc.stderr, data)
        raw = out.read_bytes()
        self.assertLessEqual(len(raw), 512)
        self.assertEqual(
            raw,
            b'schema=1\n'
            b'exception_seen=1\n'
            b'exception_count=4\n'
            b'exception_code_1=c0000000\n'
            b'exception_code_2=c0000001\n'
            b'exception_code_3=c0000002\n'
            b'exception_code_4=c0000003\n'
            b'module_count=4\n'
            b'module_id_1=libvulkan_panfrost\n'
            b'module_id_2=robloxstudiobeta\n'
            b'module_id_3=libarm64ecfex\n'
            b'module_id_4=libwow64fex\n',
        )

    def test_inherited_helper_stderr_pipe_does_not_block_return(self):
        pidfile = self.tmp / 'helper.pid'
        stderr_file = self.tmp / 'hold.bin'
        stderr_file.write_bytes(
            b'err:seh:NtRaiseException Unhandled exception code c0000005 flags 0 addr 0x1\n'
        )
        start = time.monotonic()
        proc, out = self.run_wrapper(
            ['arg'], active='1',
            env_extra={
                'FAKE_STDERR_SOURCE': str(stderr_file),
                'FAKE_EXIT': '5',
                'FAKE_HOLD_STDERR_PID': str(pidfile),
            },
            timeout=5,
        )
        elapsed = time.monotonic() - start
        self.assertEqual(proc.returncode, 5)
        self.assertLess(elapsed, 2.5)
        self.assertEqual(proc.stderr, stderr_file.read_bytes())
        try:
            pid = int(pidfile.read_text())
            try:
                os.kill(pid, 9)
            except ProcessLookupError:
                pass
        except (OSError, ValueError):
            pass
        self.assertEqual(self.read_snapshot(out).splitlines()[1], 'exception_seen=1')

    def test_no_raw_log_or_temp_files_created_by_wrapper(self):
        work = self.tmp / 'clean'
        work.mkdir()
        out = work / 'seh'
        stderr_file = self.tmp / 'private.bin'
        secret = b'PRIVATE_USER_PATH_/home/alice/secret_0xDEADBEEF\n'
        stderr_file.write_bytes(
            secret + b'err:seh:NtRaiseException Unhandled exception code c0000005 '
            b'flags 0 addr 0xDEADBEEF\n'
            b'backtrace: 0xDEADBEEF: C:\\\\private\\\\RobloxStudioBeta.exe + 0x1\n'
        )
        before = set(p.name for p in work.iterdir())
        env = os.environ.copy()
        env.update({
            'VOID_PANVK_SEH_PATH': str(out),
            'SD_PANVK_ACTIVE': '1',
            'FAKE_STDERR_SOURCE': str(stderr_file),
            'FAKE_EXIT': '5',
            'TMPDIR': str(work),
        })
        script = 'set -u\n. "$1"\nshift\npanvk_run_wine "$@"\n'
        proc = subprocess.run(
            ['bash', '-c', script, 'bash', str(SEH_SH), str(self.fake), 'arg'],
            env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=10,
        )
        self.assertEqual(proc.returncode, 5)
        after = set(p.name for p in work.iterdir())
        self.assertEqual(after - before, {'seh'})
        content = out.read_bytes()
        self.assertNotIn(secret, content)
        self.assertNotIn(b'DEADBEEF', content)
        self.assertNotIn(b'private', content)
        self.assertNotIn(b'alice', content)
        self.assertRegex(content.decode('ascii'),
                         r'\A(?:[a-z0-9_]+=[a-z0-9_]+\n)+\Z')
        self.assertLessEqual(len(content), 512)

    def test_script_references_default_contract_path(self):
        self.assertIn(DEFAULT_OUT, SEH_PY.read_text())
        # The bash function passes the default through VOID_PANVK_SEH_PATH.
        self.assertIn('VOID_PANVK_SEH_PATH', SEH_SH.read_text())
        self.assertIn('panvk_run_wine()', SEH_SH.read_text())


if __name__ == '__main__':
    unittest.main()
