"""The AI assistants' installer script, run against stand-ins for Void's and npm's commands."""
import hashlib
import http.server
import importlib.util
import io
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import tarfile
import tempfile
import threading
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / 'studio/src/main/assets/scripts/assistants.sh'
CATALOG = ROOT / 'studio/src/main/java/player/studiodroid/settings/AiAssistantCatalog.java'
OVERLAY = ROOT / 'studio/src/main/java/player/studiodroid/overlay/MobileOverlay.java'


class InstallScript(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.dir = Path(self.tmp.name)
        self.bin = self.dir / 'bin'
        self.bin.mkdir()
        # The same script, on this folder instead of the rootfs.
        text = SCRIPT.read_text()
        path = 'PATH="/root/.npm-global/bin:/usr/local/bin:/usr/bin:/bin"'
        self.assertIn(path, text)
        text = text.replace(path, 'PATH=@BIN@')
        for real, here in (('/root', 'root'), ('/tmp/', 'tmp/'), ('/var/cache/xbps', 'cache')):
            text = re.sub(r'(?<![\w.$}@/])' + re.escape(real), f'@DIR@/{here}', text)
        text = text.replace('@DIR@', str(self.dir))
        # Only the stand-ins and these: never this computer's own npm.
        for name in ('awk', 'bash', 'cat', 'chmod', 'cut', 'find', 'grep', 'gzip', 'install', 'ln', 'mkdir', 'mv',
                     'env', 'python3', 'rm', 'sed', 'sh', 'sha512sum', 'sort', 'tar', 'tee'):
            (self.bin / name).symlink_to(shutil.which(name))
        text = text.replace('@BIN@', f'"{self.bin}"')
        self.script = self.dir / 'assistants.sh'
        self.script.write_text(text)
        (self.dir / 'root').mkdir()
        (self.dir / 'tmp').mkdir()
        self.tool('df', 'echo h; echo "fs 1 1 5000 1% /"')
        self.tool('node', 'echo v24.0.0')
        self.tool('npm', f'[ "$1" = --version ] && echo 11.0.0 || echo "npm $*" >> {self.dir}/calls')
        self.tool('xbps-query', 'echo libuv-1.0_1; echo zlib-1.3_1')
        self.tool('xbps-pkgdb', '[ "$1" != libuv ]')
        self.tool('xbps-install', f'echo "xbps $*" >> {self.dir}/calls; printf "#!/bin/sh\\necho v24.0.0\\n" > {self.bin}/node')
        self.tool('agent', 'echo 1.2.3')

    def tool(self, name, body):
        f = self.bin / name
        f.write_text('#!/bin/sh\n' + body + '\n' if body else '')
        f.chmod(0o755)

    def run_install(self):
        r = subprocess.run(['bash', str(self.script), 'install', '500', 'agent', 'pkg'], capture_output=True, text=True,
                           env={**os.environ, 'SD_ARCH': 'aarch64'}, timeout=20)
        calls = self.dir / 'calls'
        return r, calls.read_text() if calls.exists() else ''

    def test_healthy_node_is_left_alone(self):
        r, calls = self.run_install()
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertNotIn('xbps', calls)
        self.assertIn('npm install -g --no-progress pkg', calls)

    def test_empty_node_and_damaged_libraries_are_unpacked_again(self):
        self.tool('node', '')
        r, calls = self.run_install()
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        self.assertIn('xbps -Syf nodejs libuv\n', calls)

    def test_too_little_storage_stops_before_downloading(self):
        self.tool('df', 'echo h; echo "fs 1 1 120 1% /"')
        r, calls = self.run_install()
        self.assertEqual(r.returncode, 1)
        self.assertIn('@fail Not enough storage. It needs 500 MB and 120 MB is free.', r.stdout)
        self.assertEqual(calls, '')

    def test_full_disk_fails_although_npm_exits_0(self):
        self.tool('npm', f'[ "$1" = --version ] && echo 11.0.0 && exit; echo "npm $1" >> {self.dir}/calls;'
                         ' echo "npm warn tar TAR_ENTRY_ERROR ENOSPC: no space left"')
        r, calls = self.run_install()
        self.assertEqual(r.returncode, 1)
        self.assertIn('@fail The phone ran out of storage', r.stdout)
        self.assertIn('npm uninstall', calls)

    def test_an_assistant_that_does_not_start_is_not_left_installed(self):
        self.tool('agent', 'exit 1')
        r, calls = self.run_install()
        self.assertEqual(r.returncode, 1)
        self.assertIn("doesn't start on this device: exit 1\n", r.stdout)
        self.assertIn('npm uninstall -g pkg', calls)

    def test_why_an_assistant_does_not_start_is_said(self):
        self.tool('sleep', '')
        self.tool('agent', 'echo "file:///x.js:9"; echo "Error: Missing optional dependency 1.2"; echo "    at x"; exit 1')
        self.assertIn("@fail It was downloaded but doesn't start on this device: Error: Missing optional dependency 1.2\n", self.run_install()[0].stdout)
        self.tool('agent', f'echo x >> {self.dir}/tries; kill -9 $$')
        self.assertIn('@fail Android stopped it, most likely to free memory.', self.run_install()[0].stdout)
        self.assertEqual((self.dir / 'tries').read_text(), 'x\n' * 3)
        # Ended once, then fine.
        self.tool('agent', f'[ -e {self.dir}/again ] && echo 1.2.3 && exit; : > {self.dir}/again; kill -9 $$')
        self.assertEqual(self.run_install()[0].returncode, 0)


    def test_clean_removes_only_leftovers(self):
        modules = self.dir / 'root/.npm-global/lib/node_modules'
        for d in ('.opencode-ai-x1', 'opencode-ai', '@openai/.codex-y2', '@openai/codex', 'pkg'):
            (modules / d).mkdir(parents=True)
        subprocess.run(['bash', str(self.script), 'clean', 'agent', 'opencode-ai'], timeout=20)
        subprocess.run(['bash', str(self.script), 'clean', 'never-linked', 'pkg'], timeout=20)
        self.assertEqual(sorted(str(p.relative_to(modules)) for p in modules.rglob('*')),
                         ['@openai', '@openai/codex', 'opencode-ai'])


    def script_run(self, *args, said=None):
        return subprocess.run(['bash', str(self.script), *args], capture_output=True, text=True, timeout=20, input=said,
                              env={**os.environ, 'SD_ARCH': 'aarch64', 'SD_TZ': 'Europe/Rome'})

    def test_codex_gets_its_chat_adapter_without_a_second_codex(self):
        self.tool('codex', 'echo 1.2.3')
        bin_dir = self.dir / 'root/.npm-global/bin'
        self.tool('npm', f'[ "$1" = --version ] && echo 11.0.0 && exit; echo "npm $*" >> {self.dir}/calls;'
                         f' [ "$2" != --prefix ] || : > "$3/installed"')
        r = self.script_run('install', '500', 'codex', '@openai/codex')
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        calls = (self.dir / 'calls').read_text()
        chat = self.dir / 'root/.npm-global/chat/codex-acp'
        # (npm ignores --omit=optional together with -g: another 400 MB)
        self.assertIn(f'npm install --prefix {chat} --no-progress --omit=optional @agentclientprotocol/codex-acp', calls)
        self.assertTrue((chat / 'installed').exists() and (bin_dir / 'codex-acp').is_symlink())
        self.script_run('remove', 'codex', '@openai/codex')
        self.assertIn('npm uninstall -g @openai/codex\n', (self.dir / 'calls').read_text())
        self.assertFalse(chat.exists() or (bin_dir / 'codex-acp').is_symlink())

    def test_a_failed_install_leaves_no_adapter_but_a_failed_update_keeps_the_old_version(self):
        self.tool('npm', f'[ "$1" = --version ] && echo 11.0.0 && exit; echo "npm $*" >> {self.dir}/calls; [ "$1" != install ]')
        self.assertEqual(self.script_run('install', '500', 'pi', 'pi-package').returncode, 1)
        self.assertIn('npm uninstall -g pi-package\n', (self.dir / 'calls').read_text())
        (self.dir / 'calls').unlink()
        self.tool('pi', 'echo 1.2.3')
        self.assertEqual(self.script_run('install', '500', 'pi', 'pi-package').returncode, 1)
        self.assertNotIn('uninstall', (self.dir / 'calls').read_text())

    def agy(self, good_sum):
        program = b'#!/bin/sh\necho 1.6.4\n'
        archive = io.BytesIO()
        with tarfile.open(fileobj=archive, mode='w:gz') as t:
            entry = tarfile.TarInfo('antigravity')
            entry.size = len(program)
            t.addfile(entry, io.BytesIO(program))
        (self.dir / 'archive').write_bytes(archive.getvalue())
        digest = hashlib.sha512(archive.getvalue()).hexdigest() if good_sum else '0' * 128
        (self.dir / 'manifest').write_text('{\n  "version": "1.6.4",\n  "url": "https://x/agy.tar.gz",\n  "sha512": "%s"\n}\n' % digest)
        self.tool('curl', f'case "$*" in *linux_arm64.json) cat {self.dir}/manifest ;; *" -o "*) cat {self.dir}/archive > "$5" ;;'
                          ' *) exit 1 ;; esac')
        # (the script's PATH starts with this folder on a phone)
        (self.bin / 'agy').symlink_to(self.dir / 'root/.npm-global/bin/agy')
        return self.script_run('install', '500', 'agy')

    def test_antigravity_is_installed_from_googles_build(self):
        r = self.agy(True)
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        bin_dir = self.dir / 'root/.npm-global/bin'
        self.assertEqual([p.name for p in bin_dir.iterdir()], ['agy'])
        self.assertFalse((self.dir / 'calls').exists())   # no Node.js, no npm
        self.assertEqual(self.script_run('remove', 'agy').returncode, 0)
        self.assertEqual(list(bin_dir.iterdir()), [])

    def test_antigravity_with_a_wrong_checksum_is_not_installed(self):
        r = self.agy(False)
        self.assertEqual(r.returncode, 1)
        self.assertIn('@fail', r.stdout)
        self.assertEqual(list((self.dir / 'root/.npm-global/bin').iterdir()), [])

    def test_claudes_chat_is_the_installed_claude_code_with_its_own_sign_in_or_an_api_key(self):
        (self.dir / 'root/.npm-global/bin').mkdir(parents=True)
        for f in (self.bin / 'claude-agent-acp', self.dir / 'root/.npm-global/bin/claude-agent-acp'):
            f.write_text('#!/bin/sh\necho "$CLAUDE_CODE_EXECUTABLE|$ANTHROPIC_API_KEY|$CLAUDE_CONFIG_DIR|$*"\n')
            f.chmod(0o755)
        claude = f'{self.dir}/root/.npm-global/bin/claude'
        self.assertEqual(self.script_run('chat', 'claude').stdout, f'{claude}|||\n')
        key = self.dir / 'root/.config/void-studio/claude-key'
        key.parent.mkdir(parents=True)
        key.write_text('k')
        self.assertEqual(self.script_run('chat', 'claude').stdout, f'{claude}|k|{self.dir}/root/.claude-chat|\n')

    def test_signing_in_is_the_assistants_own_command(self):
        for name in ('claude', 'codex'):
            self.tool(name, 'echo "$0 $*"')
        self.assertEqual(self.script_run('login', 'claude').stdout, f'{self.bin}/claude auth login\n')
        self.assertEqual(self.script_run('login', 'codex').stdout, f'{self.bin}/codex login\n')

    def test_the_others_sign_in_and_chat_with_their_own_commands(self):
        for name in ('copilot', 'grok', 'kimi', 'qwen', 'opencode'):
            self.tool(name, 'echo "$0 $*|$BROWSER|$TZ"')
        end = '|/usr/local/bin/xdg-open|Europe/Rome'
        for name, login, chat in (('copilot', 'login', '--acp'), ('grok', 'login', 'agent stdio'), ('kimi', 'login', 'acp'),
                                  ('qwen', '', '--acp'), ('opencode', '', 'acp')):
            for how, args in (('login', login), ('chat', chat)):
                self.assertEqual(self.script_run(how, name).stdout, f'{self.bin}/{name} {args}{end}\n')

    def test_opencode_1_tells_the_app_what_it_waits_for(self):
        self.tool('opencode', 'read rest; echo "$*|$OPENCODE_SERVER_PASSWORD|$rest"')
        package = self.dir / 'root/.npm-global/lib/node_modules/opencode-ai/package.json'
        package.parent.mkdir(parents=True)
        for version, args in (('1.19.6', 'acp --hostname 127.0.0.1 --port 1234'), ('2.6.7', 'acp')):   # (2 has no --port)
            package.write_text(f'{{\n  "name": "opencode-ai",\n  "version": "{version}"\n}}')
            self.assertEqual(self.script_run('chat', 'opencode', '1234', said='secret\n{}\n').stdout, f'{args}|secret|{{}}\n')

    def test_only_opencode_gets_the_local_models(self):
        for name in ('opencode', 'qwen'):
            self.tool(name, 'echo "$OPENCODE_CONFIG"')
        self.assertEqual(self.script_run('chat', 'opencode').stdout, '\n')
        f = self.dir / 'root/.config/void-studio/local-models.json'
        f.parent.mkdir(parents=True)
        f.write_text('{}')
        self.assertEqual(self.script_run('chat', 'opencode').stdout, f'{f}\n')
        self.assertEqual(self.script_run('run', 'opencode').stdout, f'{f}\n')
        self.assertEqual(self.script_run('chat', 'qwen').stdout, '\n')

    def test_kimi_gets_a_newer_node_and_the_others_keep_theirs(self):
        self.tool('kimi', 'echo 1.2.3')
        self.run_install()
        self.assertNotIn('xbps', (self.dir / 'calls').read_text())
        self.tool('xbps-query', '')
        self.assertEqual(self.script_run('install', '500', 'kimi', 'kimi-package').returncode, 0)
        self.assertIn('xbps -Syf nodejs\n', (self.dir / 'calls').read_text())
        (self.dir / 'calls').unlink()
        self.tool('node', 'echo v24.22.1')
        self.script_run('install', '500', 'kimi', 'kimi-package')
        self.assertNotIn('xbps', (self.dir / 'calls').read_text())

    HERMES = """#!/bin/bash
echo "$*|$npm_config_prefix" > @/installer
mkdir -p @/root/.hermes/hermes-agent/.hermes/bin @/root/.hermes/cache/uv/x @/root/.hermes/tools
cat > @/root/.hermes/hermes-agent/.hermes/bin/hermes <<'EOF'
#!/bin/sh
echo "hermes $*" >> @/calls
case "$1" in
    --version) echo Hermes Agent v1.1.1 ;;
    status) echo "Providers: $(cat @/providers)" ;;
    acp) echo chatting ;;
esac
EOF
chmod 755 @/root/.hermes/hermes-agent/.hermes/bin/hermes
"""

    def hermes(self, installer=None):
        (self.dir / 'hermes.sh').write_text((installer or self.HERMES).replace('@', str(self.dir)))
        (self.dir / 'providers').write_text('none connected')
        self.tool('git', 'echo git 2')
        self.tool('curl', f'cat {self.dir}/hermes.sh > "$5"')
        # (the script's PATH starts with this folder on a phone)
        (self.bin / 'hermes').symlink_to(self.dir / 'root/.npm-global/bin/hermes')
        return self.script_run('install', '500', 'hermes')

    def test_hermes_comes_from_its_own_installer_and_leaves_other_sign_ins_alone(self):
        r = self.hermes()
        self.assertEqual(r.returncode, 0, r.stdout + r.stderr)
        said = (self.dir / 'installer').read_text()
        self.assertIn('--non-interactive', said)
        self.assertTrue(said.endswith('|\n'), said)   # (npm's folders for the others are not its)
        self.assertIn('hermes config set auth.adopt_external_logins false\n', (self.dir / 'calls').read_text())
        self.assertFalse((self.dir / 'root/.hermes/cache/uv').exists())
        settings = self.dir / 'root/.hermes/config.yaml'
        settings.write_text('model:\n  provider: "auto"\n')
        self.assertEqual(self.script_run('remove', 'hermes').returncode, 0)
        self.assertEqual([p.name for p in (self.dir / 'root/.hermes').iterdir()], ['config.yaml'])
        self.assertEqual(list((self.dir / 'root/.npm-global/bin').iterdir()), [])

    def test_hermes_survives_the_end_of_its_download_cache(self):
        # PRoot's hard links are links into the cache: what still shares a file with it has to be a copy first.
        link = 'echo x > @/root/.hermes/cache/uv/x/f; ln @/root/.hermes/cache/uv/x/f @/root/.hermes/tools/f\n'
        self.assertEqual(self.hermes(self.HERMES + link + 'ln @/root/.hermes/cache/uv/x/f @/root/kept\n').returncode, 0)
        f = self.dir / 'root/.hermes/tools/f'
        self.assertEqual((f.read_text(), f.stat().st_nlink), ('x\n', 1))
        self.assertFalse((self.dir / 'root/.hermes/cache/uv').exists())

    def test_a_failed_hermes_install_says_so(self):
        r = self.hermes('exit 1')
        self.assertEqual(r.returncode, 1)
        self.assertIn("@fail The download didn't finish", r.stdout)
        self.assertEqual(list((self.dir / 'root/.npm-global/bin').iterdir()), [])

    def test_hermes_asks_for_a_provider_before_a_chat(self):
        self.hermes()
        settings = self.dir / 'root/.hermes/config.yaml'
        settings.write_text('model:\n  default: "x"\n  provider: "auto"\n')
        r = self.script_run('chat', 'hermes')
        self.assertEqual((r.stdout, '@setup' in r.stderr), ('', True))
        (self.dir / 'providers').write_text('Nous Portal')
        self.assertEqual(self.script_run('chat', 'hermes').stdout, 'chatting\n')
        (self.dir / 'providers').write_text('none connected')   # (a model on the device has no account)
        settings.write_text('model:\n  provider: "lmstudio"\n')
        self.assertEqual(self.script_run('chat', 'hermes').stdout, 'chatting\n')
        self.script_run('login', 'hermes')
        self.assertTrue((self.dir / 'calls').read_text().endswith('hermes model\n'))

    def test_antigravity_keeps_its_other_mcp_servers(self):
        self.tool('agy', 'echo started $*')
        config = self.dir / 'root/.gemini/config/mcp_config.json'
        config.parent.mkdir(parents=True)
        config.write_text('{"mcpServers": {"mine": {"command": "x"}}}')
        r = self.script_run('chat', 'agy')
        self.assertEqual(r.stdout, 'started acp\n', r.stderr)
        self.assertEqual(sorted(json.loads(config.read_text())['mcpServers']), ['mine', 'roblox-studio'])


class StudioTools(unittest.TestCase):
    """studio-mcp.py: Studio's tools for the assistants."""

    def setUp(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location('studio_mcp', SCRIPT.with_name('studio-mcp.py'))
        self.addCleanup(setattr, sys, 'dont_write_bytecode', sys.dont_write_bytecode)
        sys.dont_write_bytecode = True
        self.module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.module)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.cache = Path(tmp.name) / 'sub/tools.json'
        self.sent, self.starts, self.running, self.asked, self.linked_after = [], [], True, 0, 1
        test = self

        class Studio:
            def __init__(self, timeout):
                import threading
                self.lock, self.studio_id, self.up, self.proc = threading.RLock(), None, False, None

            def alive(self): return self.up
            def close(self): self.up = False; self.studio_id = None
            def _start(self): self.up = True; test.starts.append(1)

            @staticmethod
            def _text(result): return result['content'][0]['text']

            def _request(self, method, params=None):
                test.sent.append((method, params))
                if method == 'tools/list':
                    return {'tools': [{'name': 'execute_luau', 'inputSchema': {'properties': {'studio_id': {}, 'code': {}},
                                                                               'required': ['studio_id', 'code']}},
                                      {'name': 'list_roblox_studios', 'inputSchema': {'properties': {}}}]}
                if params['name'] == 'list_roblox_studios':
                    test.asked += 1
                    ids = [{'id': 'S1'}] if test.asked >= test.linked_after else []
                    return {'content': [{'type': 'text', 'text': json.dumps({'studios': ids})}]}
                return {'content': [{'type': 'text', 'text': 'ok'}]}

        def find(prefix):
            if not test.running:
                raise self.module.StudioError('Studio is not running')
            return 1, {'SD_ENGINE': 'fex'}, Path('/x/version-1/StudioMCP.exe')

        self.addCleanup(os.environ.pop, 'SD_ENGINE', None)
        self.new = lambda: self.module.Server(out=io.StringIO(), factory=Studio, find=find, cache=self.cache)

    def test_the_proxy_only_starts_for_a_tool_call_once_the_list_is_known(self):
        names = [t['name'] for t in self.new().handle({'method': 'tools/list'})['tools']]
        self.assertEqual(names, ['execute_luau', 'list_roblox_studios', 'get_user_view', 'import_script'])   # (the last two are ours)
        self.assertEqual(len(self.starts), 1)
        server = self.new()
        self.assertEqual(server.handle({'method': 'tools/list'})['tools'][0]['inputSchema']['required'], ['code'])
        self.assertEqual(len(server.handle({'method': 'tools/list'})['tools']), 4)
        self.assertEqual(len(self.starts), 1)
        server.handle({'method': 'tools/call', 'params': {'name': 'execute_luau', 'arguments': {'code': 'x'}}})
        self.assertEqual(len(self.starts), 2)
        self.assertEqual(self.sent[-1][1]['arguments'], {'code': 'x', 'studio_id': 'S1'})
        server.handle({'method': 'tools/call', 'params': {'name': 'list_roblox_studios'}})
        self.assertEqual(self.sent[-1][1]['arguments'], {})

    def test_right_after_starting_it_waits_for_studio_instead_of_listing_none(self):
        self.linked_after = 3
        server = self.new()
        call = {'method': 'tools/call', 'params': {'name': 'list_roblox_studios'}}
        self.assertIn('S1', server.handle(call)['content'][0]['text'])
        self.assertEqual(self.asked, 3)
        self.asked, self.linked_after, self.module.CONNECT = 0, 1000, 0.1
        result = server.handle(call)
        self.assertTrue(result['isError'])
        self.assertIn('has not connected yet', result['content'][0]['text'])
        self.assertEqual(len(self.starts), 1)   # (left running)

    def test_a_made_up_studio_id_is_replaced(self):
        self.new().handle({'method': 'tools/call', 'params': {'name': 'execute_luau', 'arguments': {'studio_id': 'x'}}})
        self.assertEqual(self.sent[-1][1]['arguments'], {'studio_id': 'S1'})

    def test_without_studio_a_tool_says_so_and_the_next_call_works(self):
        self.running = False
        server = self.new()
        call = {'method': 'tools/call', 'params': {'name': 'execute_luau', 'arguments': {}}}
        result = server.handle(call)
        self.assertTrue(result['isError'])
        self.assertIn('open a place in Void Studio', result['content'][0]['text'])
        self.running = True
        self.assertNotIn('isError', server.handle(call))

    def importer(self):
        """A server whose Studio has SCRIPTS (by parent and name) and answers import_script's two steps."""
        import re
        server, self.scripts, self.meanwhile, self.cut = self.new(), {}, lambda: None, None
        ask = server.studio._request
        sums = self.module.sums

        def request(method, params=None):
            code = (params or {}).get('arguments', {}).get('code', '')
            if method != 'tools/call' or 'local path, name' not in code:
                return ask(method, params)
            self.sent.append((method, params))
            head = re.search(r'local path, name, class = "([^"]*)", "([^"]*)", "[^"]*"', code)
            key = head.groups()
            have = self.scripts.get(key)
            was = 'none' if have is None else sums(have)
            read = re.search(r'local from, most = (\d+), (\d+)\n', code)
            if read:
                at, n = map(int, read.groups())
                part = ''.join(chr(b) if 32 <= b < 127 and chr(b) not in '%|' else '%%%02X' % b for b in (have or b'')[at - 1:at - 1 + n])
                part = re.sub('%.?$', '', part[:n]) if len(part) > n else part
                text = 'OLD %s|%s|%s.%s|END' % (was, part, *key)
                text = text[:self.cut]
                self.meanwhile()
            else:
                old, source = re.search(r'local old, source = "([^"]*)", "((?:[^"\\]|\\.)*)"', code, re.S).groups()
                if old != was:
                    text = 'FAILED: the script was changed just now'
                else:
                    self.scripts[key] = re.sub(r'\\(\d{3}|.)', lambda m: {'n': '\n'}.get(m[1], chr(int(m[1])) if m[1].isdigit() else m[1]), source).encode()
                    text = 'Created it' if have is None else 'Updated it'
            return {'content': [{'type': 'text', 'text': text}]}

        server.studio._request = request

        def call(**arguments):
            result = server.handle({'method': 'tools/call', 'params': {'name': 'import_script', 'arguments': arguments}})
            return result['content'][0]['text'], result.get('isError', False)
        return server, call

    def test_replaced_code_is_saved_first_and_can_be_put_back(self):
        work = self.module.WORK = self.cache.parent.parent / 'work'
        work.mkdir()
        server, call = self.importer()
        key = ('ServerScriptService', 'Main')
        new = dict(file='Main.lua', parent=key[0])
        (work / 'Main.lua').write_text('print("new")')
        for old in ('print("old")\n', 'é 日本 🎮 %d %% | END|END\n\t"\\', '\n\n  x  \n', 'y' * 199_999, '%|é' * 120_000):
            self.scripts[key] = old.encode()
            text, failed = call(**new)
            self.assertFalse(failed, text)
            self.assertEqual(self.scripts[key], b'print("new")')
            saved = text.split('with file "')[1].split('"')[0]
            self.assertEqual((work / saved).read_bytes(), old.encode())
            self.assertFalse(call(file=saved, parent=key[0], name='Main')[1])   # as the answer says
            self.assertEqual(self.scripts[key], old.encode())
        files = list((work / 'replaced-scripts').iterdir())
        self.assertEqual(len(files), 10)   # (in the same second too; what was put back over is saved as well)

    def test_nothing_is_saved_when_nothing_is_lost(self):
        work = self.module.WORK = self.cache.parent.parent / 'work'
        work.mkdir()
        server, call = self.importer()
        (work / 'Main.lua').write_text('x')
        for old in (None, b'', b' \n'):
            self.scripts = {} if old is None else {('Workspace', 'Main'): old}
            self.assertNotIn('saved', call(file='Main.lua', parent='Workspace', class_name='Script')[0])
        self.sent.clear()
        text, failed = call(file='Main.lua', parent='Workspace')
        self.assertIn('already has exactly this code', text)
        self.assertFalse(failed)
        self.assertFalse([p for _, p in self.sent if 'local old, source' in str(p)])
        self.assertFalse((work / 'replaced-scripts').exists())

    def test_every_assistant_is_told_where_replaced_code_is(self):
        # (Codex reads a tool's description only once it picks the tool, so the general instructions have to say it.)
        self.assertIn(str(self.module.WORK / self.module.REPLACED), self.module.INSTRUCTIONS)

    def test_code_that_cannot_be_saved_is_not_replaced(self):
        work = self.module.WORK = self.cache.parent.parent / 'work'
        work.mkdir()
        server, call = self.importer()
        key, old = ('Workspace', 'Main'), b'old' * 30_000
        (work / 'Main.lua').write_text('new')
        new = dict(file='Main.lua', parent='Workspace')

        def refused(why):
            self.scripts[key] = old
            text, failed = call(**new)
            self.assertTrue(failed)
            self.assertIn(why, text)
            self.assertIn(self.scripts[key], (old, b'typed'))

        for self.cut in (0, 3, 30, 1000, -1):   # an answer that isn't all there
            refused('could not be read')
        self.cut = None
        self.meanwhile = lambda: self.scripts.update({key: b'typed'})   # by the user, between the steps
        refused('changed just now')
        self.meanwhile = lambda: self.scripts.pop(key, None)
        self.scripts[key] = old[:100]
        self.assertTrue(call(**new)[1])
        self.assertNotIn(key, self.scripts)
        self.meanwhile = lambda: None
        self.scripts[key] = b'x' * 1_000_001
        self.assertIn('too long to be put back', call(**new)[0])
        self.assertEqual(len(self.scripts[key]), 1_000_001)
        from unittest.mock import patch
        before = set((work / 'replaced-scripts').glob('*'))
        with patch.object(self.module.os, 'fsync', side_effect=OSError(28, 'No space left on device')):
            refused('No space left on device')
        self.assertEqual(set((work / 'replaced-scripts').glob('*')), before)   # no half file
        for f in before:
            f.unlink()
        (work / 'replaced-scripts').rmdir()
        (work / 'replaced-scripts').write_text('a file, not a folder')
        refused('could not be saved first')

    def test_saved_code_has_safe_names_and_the_oldest_goes(self):
        work = self.module.WORK = self.cache.parent.parent / 'work'
        keep = self.module.keep_replaced
        for name in ('../../etc/passwd', 'a/b\\c:*?"<>|\n', '. . .', '脚本' * 100, 'x' * 500):
            path = (work / keep(name, b'x')).resolve()
            self.assertEqual(path.parent, (work / 'replaced-scripts').resolve())
            self.assertLess(len(path.name.encode()), 255)
        self.module.KEEP_REPLACED = 3
        for i in range(5):
            last = keep('same', b'%d' % i)
        left = [f.read_bytes() for f in (work / 'replaced-scripts').iterdir()]
        self.assertEqual(len(left), 3)
        self.assertEqual((work / last).read_bytes(), b'4')

    def test_a_script_file_is_copied_without_going_through_the_assistant(self):
        work = self.module.WORK = self.cache.parent.parent / 'work dir'
        (work / 'attachments').mkdir(parents=True)
        (work / 'attachments/Main Server.txt').write_bytes(b'\xef\xbb\xbfprint("a\\n")\r\n-- \xc3\xa9]]')
        (work / 'Gui.client.luau').write_text('return')
        (self.cache.parent.parent / 'secret.txt').write_text('key')
        (work / 'link.txt').symlink_to(self.cache.parent.parent / 'secret.txt')
        (work / 'model.rbxm').write_bytes(b'\0\1')
        (work / 'long.lua').write_text('x' * 1_000_001)
        server, call = self.importer()
        for name in ('Main Server.txt', 'attachments/Main Server.txt', str(work / 'attachments/Main Server.txt'),
                     'file://' + str(work / 'attachments/Main Server.txt').replace(' ', '%20')):
            self.assertEqual(call(file=name, parent='ServerScriptService', class_name='Script'), ('Created it (2 lines)', False))
            self.scripts.clear()
            sent = self.sent[-1][1]
            self.assertEqual((sent['name'], sent['arguments']['datamodel_type']), ('execute_luau', 'Edit'))
            self.assertIn('= "ServerScriptService", "Main Server", "Script"\n', sent['arguments']['code'])
            self.assertIn('= "none", "print(\\"a\\\\n\\")\\n-- é]]"\n', sent['arguments']['code'])
        call(file='Gui.client.luau', parent='StarterGui')
        self.assertIn('"StarterGui", "Gui", "LocalScript"\n', self.sent[-1][1]['arguments']['code'])
        before = len(self.sent)
        for name, why in (('link.txt', 'Only files in'), ('../secret.txt', 'Only files in'), ('none.lua', 'There is no file'),
                          ('model.rbxm', 'not a text file'), ('long.lua', 'too long')):
            text, failed = call(file=name, parent='Workspace', class_name='Script')
            self.assertTrue(failed)
            self.assertIn(why, text)
        self.assertEqual(len(self.sent), before)
        server.studio._request = lambda method, params=None: {'content': [{'type': 'text', 'text': (
            '[{"id": "S1"}]' if params['name'] == 'list_roblox_studios' else 'FAILED: there is no Nowhere in Game')}]}
        self.assertEqual(call(file='Gui.client.luau', parent='Nowhere'), ('there is no Nowhere in Game', True))

    def test_unknown_methods_are_refused_and_notifications_ignored(self):
        server = self.new()
        server.answer({'id': 7, 'method': 'server/discover'})
        self.assertEqual(json.loads(server.out.getvalue())['error']['code'], -32601)


class Models(unittest.TestCase):
    """AiModels.java: every assistant's way of naming models, made one."""

    PROBE = '''
import java.util.*;
class Probe {
    static String e(String s) { return s; }
    static void list(String... rows) {
        List<String> v = new ArrayList<>(), n = new ArrayList<>(), d = new ArrayList<>();
        for (String r : rows) { String[] p = r.split("[|]", -1); v.add(p[0]); n.add(p[1]); d.add(p.length > 2 ? p[2] : ""); }
        StringBuilder out = new StringBuilder();
        for (player.studiodroid.settings.AiModels.Model m : player.studiodroid.settings.AiModels.of(v, n, d))
            out.append(m.provider + "/" + m.name + (m.isDefault ? "*" : "") + "=" + m.value("High") + m.levels.keySet() + "; ");
        System.out.println(out);
    }
}'''

    def test_names(self):
        home = os.environ.get('JAVA_HOME')
        javac, java = (str(Path(home) / 'bin' / n) if home else shutil.which(n) for n in ('javac', 'java'))
        if not javac or not java:
            self.skipTest('needs a JDK')
        with tempfile.TemporaryDirectory() as tmp:
            probe = Path(tmp) / 'player/studiodroid/settings/Probe.java'
            probe.parent.mkdir(parents=True)
            probe.write_text('package player.studiodroid.settings;' + self.PROBE.replace('player.studiodroid.settings.', '')
                             .replace('static String e(String s) { return s; }', '''public static void main(String[] a) {
        list("default|Default (recommended)|Opus 5.6", "opus|Opus 5.6|long", "haiku|Haiku 5.5|x");
        list("g-high|Gemini (High)", "g-xhigh|Gemini (XHigh)", "g-low|Gemini (Low)", "o|Orchestrator (Neon)");
        list("opencode/big|OpenCode / Big Pickle", "or/deepseek/v4|deepseek/v4", "llama.cpp/B-27B|B-27B", "x/id|id (x)");
        list("a/one|A/Same", "a/two|A/Same");
        System.out.println(AiModels.matches("open deep", "DeepSeek", "OpenCode") + " " + AiModels.matches("gpt", "DeepSeek"));
        System.out.println(AiModels.hears("agy", "gemini-4-neon-high") + " " + AiModels.hears("agy", "claude-opus-5-5-high"));
        String[] t = {"Studio: list roblox studios", "Studio: get best practices", "Studio: inspect instance", "Studio: inspect instance", "ls"};
        String[] k = {"other", "other", "other", "other", "execute"};
        System.out.println(AiSteps.summary(Arrays.asList(t).subList(1, 4), Arrays.asList(k).subList(1, 4)));
        System.out.println(AiSteps.summary(Arrays.asList(t), Arrays.asList(k)));
        System.out.println(AiSteps.summary(Arrays.asList("look it up"), Arrays.asList("")) + " " + AiSteps.summary(Arrays.asList("x", "y"), Arrays.asList("", "")));
        System.out.println(AiSteps.time(200) + " " + AiSteps.time(34000) + " " + AiSteps.time(125000) + " " + AiSteps.time(3720000));
        System.out.println((AiSteps.retry("Limit.", 0) + "|" + AiSteps.retry("Limit.", 9000) + "|" + AiSteps.retry("Limit.", 3600000)).replace("\\n", "/"));
        String[][] both = {{"Limit hit · 2pm", "Limit hit · 2pm"}, {"Limit hit\\n", "Internal error: Limit hit"}, {"I added it.\\n\\nLimit hit", "Limit hit"},
                {"The Limit hit", "Limit hit"}, {"Done.", "Limit hit"}, {"hit", "Limit hit"}, {"", "Limit hit"}, {"Done.", ""}};
        for (String[] b : both) System.out.print("[" + AiSteps.before(b[0], b[1]) + "]");
        System.out.println();
        System.out.println(AiModels.effortName("Thinking: high") + AiModels.effortName("Xhigh"));
        int[][] c = {{131072, 0, 16384}, {200000, 0, 0}, {400000, 272000, 128000}, {20000, 0, 0}};
        for (int[] x : c) System.out.print(AiContext.compactsAt("opencode", 5, x[0], x[1], x[2]) + " ");
        System.out.print(AiContext.compactsAt("claude", 5, 200000, 0, 0) + " " + AiContext.compactsAt("claude", 5, 1000000, 0, 0) + " "
                + AiContext.compactsAt("claude", 500000, 1000000, 0, 0) + " ");
        for (String s : new String[] {"codex", "kimi", "qwen", "grok"}) System.out.print(AiContext.compactsAt(s, 5, 258400, 0, 0) + " ");
        System.out.println();
        System.out.println(AiContext.percent(50, 100, 200) + " " + AiContext.percent(50, 0, 200) + " " + AiContext.percent(300, 100, 200) + " "
                + AiContext.percent(1, 0, 0));
        for (int n : new int[] {950, 7328, 131072, 114688, 200000, 999999, 1000000, 1048576, 1500000}) System.out.print(AiContext.tokens(n) + " ");
        System.out.println();
    }'''))
            subprocess.run([javac, '-d', tmp, str(CATALOG.with_name('AiModels.java')), str(CATALOG.with_name('AiSteps.java')), str(CATALOG.with_name('AiContext.java')), str(probe)], check=True, timeout=60)
            out = subprocess.run([java, '-cp', tmp, 'player.studiodroid.settings.Probe'], check=True, capture_output=True,
                                 text=True, timeout=60).stdout.splitlines()
        self.assertEqual([line.strip() for line in out], [
            '/Opus 5.6*=opus[]; /Haiku 5.5=haiku[];',
            '/Gemini=g-high[Low, High, XHigh]; /Orchestrator (Neon)=o[];',
            'OpenCode/Big Pickle=opencode/big[]; or/deepseek/v4=or/deepseek/v4[]; llama.cpp/B-27B=llama.cpp/B-27B[]; x/id=x/id[];',
            'A/Same=a/one[]; A/Same · two=a/two[];',
            'true false',
            'true false',
            "Read Roblox's guides and inspected 2 instances",
            "Checked Studio, read Roblox's guides and used 3 more tools",
            'Look it up Used 2 tools',
            '1s 34s 2m 5s 1h 2m',
            'Limit./Trying again|Limit./Trying again in 9s|Limit./Trying again in 1h. You can stop and pick another model.',
            '[][][I added it.][The Limit hit][Done.][hit][][Done.]',
            'HighXHigh',
            '114688 168000 252000 0 167000 367000 967000 244800 208400 219640 0',
            '50 25 100 0',
            '950 7K 128K 112K 200K 1M 1M 1M 1.5M'])


class Voice(unittest.TestCase):
    """What is said aloud of an answer, and what is read (AiVoiceText.java)."""
    PROBE = """package player.studiodroid.settings;
public class VoiceProbe {
    static void out(Object o) { System.out.println(o.toString().replace("\\n", "/")); }
    public static void main(String[] a) {
        String s = "<voice-response>On it. I'll add a door.</voice-response>\\nLong details.\\n<voice-response>Done, it opens now</voice-response>";
        out(AiVoiceText.spoken(s, true));
        out(AiVoiceText.shown(s));
        // Arriving a letter at a time: what was said stays the beginning of what comes, and no tag is ever shown.
        java.util.List<String> last = new java.util.ArrayList<>();
        boolean grows = true, clean = true;
        for (int i = 0; i <= s.length(); i++) {
            java.util.List<String> now = AiVoiceText.spoken(s.substring(0, i), false);
            grows &= now.size() >= last.size() && now.subList(0, last.size()).equals(last);
            String shown = AiVoiceText.shown(s.substring(0, i));
            clean &= !shown.contains("<v") && !shown.contains("</") && !shown.contains("voice-");
            last = now;
        }
        out(grows + " " + clean + " " + last);
        out(AiVoiceText.spoken("<voice-response>Cut off here", false) + " " + AiVoiceText.spoken("<voice-response>Cut off here", true));
        out(AiVoiceText.opening("**One.** Two! Three.\\n\\nMore."));
        out(AiVoiceText.shown("a < b and Vector3<T>") + " " + AiVoiceText.tagged("no <b>"));
        out("[" + AiVoiceText.asked("make it red" + AiVoiceText.INSTRUCTIONS) + "]");
        out(AiVoiceText.spoken(AiVoiceText.asked("hi" + AiVoiceText.INSTRUCTIONS), true));
        String v = "move it<studio-view>\\nSelected\\n</studio-view><studio-avatars>\\nCursor\\n</studio-avatars>" + AiVoiceText.INSTRUCTIONS;
        out(AiVoiceText.asked(v) + " " + AiVoiceText.whole(v) + " " + AiVoiceText.whole(v.substring(0, 30)));
        out(AiVoiceText.whole("hi<studio-avatars>\\nCursor") + " " + AiVoiceText.asked("hi<studio-avatars>\\nCursor\\n</studio-avatars>"));
    }
}"""

    @unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'JDK required')
    def test_spoken_and_shown(self):
        with tempfile.TemporaryDirectory() as tmp:
            probe = Path(tmp) / 'VoiceProbe.java'
            probe.write_text(self.PROBE)
            subprocess.run(['javac', '-encoding', 'UTF-8', '-d', tmp, str(CATALOG.with_name('AiVoiceText.java')), str(probe)],
                           check=True, timeout=60)
            out = subprocess.run(['java', '-cp', tmp, 'player.studiodroid.settings.VoiceProbe'], check=True,
                                 capture_output=True, text=True, timeout=60).stdout.splitlines()
        self.assertEqual(out, [
            "[On it., I'll add a door., Done, it opens now]",
            "On it. I'll add a door.//Long details.//Done, it opens now",
            "true true [On it., I'll add a door., Done, it opens now]",
            '[] [Cut off here]',
            '[One., Two!]',
            'a < b and Vector3<T> false',
            '[make it red]',
            '[]',
            'move it true false',
            'false hi'])


class Refusal(unittest.TestCase):
    @unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'JDK required')
    def test_an_account_github_turns_away_is_told_apart_from_other_errors(self):
        turned_away = ['403 "unauthorized: not authorized to use this Copilot feature\\n"',
                       'You are not authorized to use this Copilot feature, it requires an enterprise or organization policy to be enabled.',
                       'Execution failed: Error: Failed to list models: 403', 'unauthorized: not licensed to use Copilot',
                       'Failed to load models: access denied by Copilot policy.']
        others = ['401 unauthorized', 'fetch failed', 'Failed to list models: 500', '']
        with tempfile.TemporaryDirectory() as tmp:
            probe = Path(tmp) / 'Probe.java'
            probe.write_text('package player.studiodroid.settings; public class Probe { public static void main(String[] a) {'
                             ' for (int i = 1; i < a.length; i++) System.out.print(AiRefusal.is(a[0], a[i]) ? 1 : 0); } }')
            subprocess.run(['javac', '-encoding', 'UTF-8', '-d', tmp, str(CATALOG.with_name('AiRefusal.java')), str(probe)],
                           check=True, timeout=60)

            def ask(assistant):
                return subprocess.run(['java', '-cp', tmp, 'player.studiodroid.settings.Probe', assistant, *turned_away, *others],
                                      capture_output=True, text=True, check=True, timeout=60).stdout
            self.assertEqual(ask('copilot'), '1' * len(turned_away) + '0' * len(others))
            self.assertNotIn('1', ask('codex'))


class Avatars(unittest.TestCase):
    """The figures in the 3D view must never get into the place (StudioDroidTouch.luau, fill.py)."""
    SCRIPTS = SCRIPT.parent

    def test_only_gui_and_gone_for_a_play_test(self):
        text = (self.SCRIPTS / 'StudioDroidTouch.luau').read_text()
        code = text[text.index("the AI assistants' avatars"):text.index('mount / unmount')]
        self.assertEqual(set(re.findall(r'make\("(\w+)"', code)), {'Frame', 'UIScale', 'UICorner', 'UIStroke', 'TextLabel', 'ImageLabel'})
        self.assertNotIn('Instance.new', code)
        self.assertNotRegex(code, r'Parent = (workspace|game)|SetWaypoint|TryBeginRecording')
        play = text[text.index('function play(area)'):text.index('ExecutePlayModeAsync')]
        self.assertLess(play.index('testing = true'), play.index('sdAvatars("")'))
        self.assertIn('if text == "play" then clear(); return end', code)
        self.assertIn('if not alive or testing then clear(); return end', code)

    @unittest.skipUnless(shutil.which('luau'), 'needs luau')
    def test_whose_work_it_is(self):
        """Helpers that don't say what they do, each told what the others make too."""
        text = (self.SCRIPTS / 'StudioDroidTouch.luau').read_text()
        code = text[text.index('local DULL = {'):text.index('local scenes, made, props')]
        code += text[text.index('local owners = {}'):text.index('local function visit(b, o)')]
        code = 'local workspace, bots = { Name = "Workspace" }, {}\n' + code + """
local function bot(id, title, job) bots[id] = { id = id, title = letters(title), job = letters(title .. job) } end
local all = " Leave the sign, rocket, launch pad, trees, Happy Home and noobs to the others."
bot("a", "Build the 0.0.10 sign", all) bot("b", "Build the rocket", all) bot("c", "Build launch pad and trees", all)
bot("d", "Rebuild the Happy Home", all) bot("e", "Throw a party for the noobs", all) bot("f", "Decorate", all .. " Add a flag.")
local function made(model) return worker({ Name = "Part", Parent = { Name = model, Parent = workspace } }).id end
for _, m in { "Sign", "Rocket", "LaunchPad", "Trees", "HappyHome", "Noobs", "Flag" } do print(m, made(m)) end
-- Nobody was told of it: it stays with whoever began on it.
local fence = { Name = "Fence", Parent = workspace }
local first = worker({ Name = "Part", Parent = fence })
first.busy = 100
print(worker({ Name = "Part", Parent = fence }) == first)
"""
        with tempfile.NamedTemporaryFile('w', suffix='.luau') as f:
            f.write(code)
            f.flush()
            out = subprocess.run(['luau', f.name], capture_output=True, text=True)
        self.assertEqual(out.stdout.split(), ['Sign', 'a', 'Rocket', 'b', 'LaunchPad', 'c', 'Trees', 'c', 'HappyHome', 'd',
                                              'Noobs', 'e', 'Flag', 'f', 'true'], out.stderr)

    @unittest.skipUnless(shutil.which('luau'), 'needs luau')
    def test_each_goes_to_what_its_own_code_names(self):
        """Several at work at once: not all to the one whose tool began last."""
        text = (self.SCRIPTS / 'StudioDroidTouch.luau').read_text()
        code = text[text.index('local function namer(o)'):text.index('-- Whose change it is otherwise')]
        code = 'local workspace, bots = { Name = "Workspace" }, {}\n' + code + """
local function thing(name, parent) return { Name = name, Parent = parent } end
local hq = thing("HQ", workspace)
local tower, hall, other = thing("Tower", hq), thing("Hall", hq), thing("House", workspace)
local now = os.clock()
bots.a = { id = "a", tool = "1", toolAt = now - 9, names = { [tower] = true } }
bots.b = { id = "b", tool = "2", toolAt = now - 5, names = { [hall] = true } }
bots.c = { id = "c", tool = "3", toolAt = now - 1, names = { [hq] = true } }
local function who(o) local b = namer(o) return b and b.id or "-" end
print(who(thing("Part", tower)), who(tower), who(thing("Part", hall)), who(thing("Part", hq)), who(thing("Part", other)))
bots.b.tool, bots.b.toolAt = nil, now - 1   -- just done: what it set off still moves
print(who(thing("Part", hall)))
bots.b.toolAt = now - 9   -- long done: whoever names what is around it
print(who(thing("Part", hall)))
bots.a.leaving, bots.c.leaving = true, true
print(who(thing("Part", tower)))
"""
        with tempfile.NamedTemporaryFile('w', suffix='.luau') as f:
            f.write(code)
            f.flush()
            out = subprocess.run(['luau', f.name], capture_output=True, text=True)
        self.assertEqual(out.stdout.split(), ['a', 'a', 'b', 'c', '-', 'b', 'c', '-'], out.stderr)

    @unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'JDK required')
    def test_which_calls_start_a_helper_and_when_it_is_done(self):
        with tempfile.TemporaryDirectory() as tmp:
            probe = Path(tmp) / 'Probe.java'
            probe.write_text("""package player.studiodroid.settings;
public class Probe { public static void main(String[] a) {
    // Claude leaves out the kind of helper; others name no tool, only that.
    for (String tool : new String[] {"Agent", "Task", "TaskCreate", "Bash", ""}) System.out.print(AiHelper.starts(tool, false) ? 1 : 0);
    System.out.print(AiHelper.starts("", true) ? 1 : 0);
    System.out.print(" " + AiHelper.lasts("SubagentHandback") + " " + (AiHelper.lasts("Bash") > AiHelper.SAYS) + " " + (AiHelper.lasts("") > AiHelper.SAYS));
} }""")
            subprocess.run(['javac', '-encoding', 'UTF-8', '-d', tmp, str(CATALOG.with_name('AiHelper.java')), str(probe)],
                           check=True, timeout=60)
            out = subprocess.run(['java', '-cp', tmp, 'player.studiodroid.settings.Probe'], check=True,
                                 capture_output=True, text=True, timeout=60).stdout
        self.assertEqual(out, '110001 0 true true')

    @unittest.skipUnless(shutil.which('lua'), 'needs lua')
    def test_they_leave_the_view_with_their_work(self):
        """The camera turns all the way round, at any height of what they are at."""
        text = (self.SCRIPTS / 'StudioDroidTouch.luau').read_text()
        start = text.index('local function edge(x, y, depth')
        code = text[start:text.index('local KEYS = {', start)] + """
for _, height in ipairs({ -12, -5, 3, 9 }) do
    local wasX, wasY, wasOut
    local seen, hidden = 0, 0
    for n = 0, 3600 do
        local a = math.rad(n / 10)
        local x, y, out = edge(30 * math.sin(a), -height, 30 * math.cos(a), 500, 26, -34, -200, -250, 180, 230)
        local inside = x >= -200.01 and x <= 180.01 and y >= -250.01 and y <= 230.01
        assert(inside == not out, "stuck at the edge at " .. n / 10)
        assert(x >= -600.01 and x <= 540.01 and y >= -750.01 and y <= 690.01, "too far")
        if n > 900 and n < 2700 then assert(out, "behind the camera, yet in view") end
        if wasX and not (out and wasOut) then
            assert(math.abs(x - wasX) + math.abs(y - wasY) < 12, "jumps at " .. n / 10)
        end
        if out then hidden = hidden + 1 else seen = seen + 1 end
        if out and n < 1700 then assert(x > 0, "the wrong side") elseif out and n > 1900 and n < 3500 then assert(x < 0, "the wrong side") end
        wasX, wasY, wasOut = x, y, out
    end
    assert(seen > 100 and hidden > 2000)
    local x, y, out = edge(0, -height, 30, 500, 0, 0, -200, -250, 180, 230)
    assert(not out and x == 0 and math.abs(y + height * 500 / 30) < 0.01)
end
"""
        subprocess.run(['lua', '-'], input=code, text=True, check=True)

    @unittest.skipUnless(shutil.which('luau'), 'needs luau')
    def test_moves(self):
        text = (self.SCRIPTS / 'StudioDroidTouch.luau').read_text()
        code = text[text.index('local sin, cos, pi = math.sin'):text.index('-- A dot with a white edge')]
        code = '''local order = {}
local Color3 = { fromRGB = function(...) return { ... } end, new = function(...) return { ... } end }
local Vector2 = { new = function(x, y) return { X = x, Y = y } end }
''' + code + """
-- The scenes: near where they stand, nothing undefined, and nobody jumps.
for kind, f in DUO do
    assert(#OFF[kind] >= 1 and LEN[kind] <= 5, kind)
    for _, alone in { false, true } do
        local was = {}
        for n = 0, LEN[kind] * 60 do
            local a, b, props, c = f(n / 60, alone)
            for who, p in { a, b or a, c } do
                for _, k in { "x", "y", "ex", "ey", "l", "rr", "r" } do
                    local v = p[k] or KEYS[k]
                    assert(v == v and math.abs(v) <= (k == "r" and 360 or 60), kind .. k)
                    if was[who] and (k == "x" or k == "y") then assert(math.abs(v - (was[who][k] or 0)) < 4, kind .. " jumps " .. n) end
                end
                for _, h in p.hands or {} do assert(math.abs(h[1]) < 70 and math.abs(h[2]) < 70, kind) end
                was[who] = p
            end
            for _, d in props do
                assert(math.abs(d[1]) < 85 and math.abs(d[2]) < 80 and d[3] == d[3] and d[4] >= 0 and d[6] and d[7], kind)
            end
        end
    end
end
for n = 0, 300 do
    local at = juggled(n / 60, n % 3 + 1, 3)
    assert(math.abs(at.X) <= 34 and at.Y <= -30 and at.Y >= -85.1)
end
""" + """
local allowed = { x = 14.1, y = 13, r = 360.1, s = 0.2, ex = 1.6, ey = 1.6 }
for name, f in MOVES do
    for n = 0, 800 do
        local p = f(n / 100)
        for k, most in allowed do
            local v = (p[k] or KEYS[k]) - KEYS[k]
            assert(v == v and math.abs(v) <= most, name .. " " .. k .. " " .. v)
        end
        assert((p.l or 1) > 0 and (p.rr or 1) > 0 and (p.l or 1) <= 1.01, name)
    end
end
-- Six at once for ten minutes: never two alike, no jumps, and all of them seen.
for i = 1, 6 do order[i] = { eyes = i ~= 6 or nil, tool = nil, toolAt = 0 } end
local seen = {}
for n = 0, 60 * 600 do
    local now, used = n / 60, {}
    for i, b in order do
        local was = b.pose
        local p = pose(b, i, now)
        seen[b.move] = true
        if i < 6 then
            assert(not used[b.idle], "twice: " .. b.idle)
            used[b.idle] = true
        end
        if was and b.move ~= "wiggle" then
            assert(math.abs(p.x - was.x) < 3 and math.abs(p.y - was.y) < 3, b.move .. " jumps")
            assert(math.abs((p.r - was.r + 180) % 360 - 180) < 20, `{b.move} turns {was.r} {p.r} {now - b.moveAt} {b.from and b.from.r}`)
        end
    end
end
for _, name in { "sway", "look", "dots", "orbit", "eight", "hop", "flip", "wink" } do assert(seen[name], name) end
local b = order[1]
b.tool, b.toolAt = "t", 600
pose(b, 1, 601)
assert(b.move == "typing")
b.waits, b.since = true, 601
pose(b, 1, 602)
assert(b.move == "doze")
pose(b, 1, 610)
assert(b.move == "wiggle")
-- A subagent that doesn't say what it does types while things change.
b = { eyes = true, toolAt = 0, job = "a tower", busy = 700, busyFrom = 699 }
pose(b, 1, 701)
assert(b.move == "typing")
pose(b, 1, 710)
assert(b.move ~= "typing")
print("good")
"""
        with tempfile.NamedTemporaryFile('w', suffix='.luau') as f:
            f.write(code)
            f.flush()
            r = subprocess.run(['luau', f.name], capture_output=True, text=True, timeout=60)
        self.assertEqual(r.stdout.strip(), 'good', r.stdout + r.stderr)

    def test_hidden_while_testing(self):
        code = """
import os, sys, tempfile
sys.path.insert(0, sys.argv[1])
import fill
with tempfile.TemporaryDirectory() as d:
    fill.AVATARS = os.path.join(d, 'studio-droid-avatars')
    print(repr(fill.avatars_text()))
    open(fill.AVATARS, 'w').write('[1]')
    print(fill.avatars_text())
    fill.TESTING = True
    print(fill.avatars_text())
    fill.TESTING = False
    fill.CONTROLS.mode = 'play'
    print(fill.avatars_text())
    fill.CONTROLS.mode = 'edit'
    print(fill.avatars_text())
os._exit(0 if not sys.stdout.flush() else 1)
"""
        r = subprocess.run([sys.executable, '-c', code, str(self.SCRIPTS)], capture_output=True, text=True, timeout=30)
        self.assertEqual(r.stdout.split(), ["''", '[1]', 'play', 'play', '[1]'], r.stderr)


class UserView(unittest.TestCase):
    """What the user looks at goes with their message, and never shows in the chat."""
    CODE = '''
import json, sys
import fill
view = fill.USER_VIEW
assert view.text() == ''   # no Studio
class Plugin:
    def send_json(self, m):
        assert m['t'] == 'view'
        view.answered(b'view 0 an old one')
        view.answered(('view %d Selected: nothing' % m['id']).encode())
        return True
fill.WS_CLIENT[0] = Plugin()
text = view.text()
assert text.startswith('<studio-view>\\nSelected: nothing\\n') and text.endswith('</studio-view>'), text
assert '"this"' in text and 'play test' not in text
fill.TESTING = True
assert 'A play test is running' in view.text()
class Silent:
    def send_json(self, m): return True
fill.WS_CLIENT[0] = Silent()
assert view.ask(0.05) == ''
print('good')
'''

    def test_asked_and_answered(self):
        r = subprocess.run([sys.executable, '-B', '-c', self.CODE], cwd=SCRIPT.parent, capture_output=True, text=True)
        self.assertEqual(r.stdout.strip(), 'good', r.stderr)

    def test_the_tool_without_a_place(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location('studio_mcp_view', SCRIPT.with_name('studio-mcp.py'))
        module = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(module)
        module.VIEW_URL = 'http://127.0.0.1:9/none'
        answer = module.Server(out=io.StringIO()).handle({'method': 'tools/call', 'params': {'name': 'get_user_view'}})
        self.assertTrue(answer['isError'])


class AssistantsPlayTest(unittest.TestCase):
    def test_its_end_is_noticed(self):
        # Only the plugin's own tests say "playend"; the others end with the test server's socket.
        text = (ROOT / 'studio/src/main/assets/scripts/fill.py').read_text()
        socket_end = text[text.index("play_only = 'play=1'"):text.index('SERVER_CMDS = []')]
        self.assertLess(socket_end.index('read_loop'), socket_end.index("append(b'playclosed')"))
        self.assertIn("what == b'playend' or what == b'playclosed' and TESTING and not OWN_TEST[0]", text)

    def test_its_start_is_noticed_before_the_character(self):
        plugin = (ROOT / 'studio/src/main/assets/scripts/StudioDroidTouch.luau').read_text()
        self.assertLess(plugin.index('serverSignal("playopened")'), plugin.index('serverSignal("play")'))
        text = (ROOT / 'studio/src/main/assets/scripts/fill.py').read_text()
        opened = text[text.index("elif what == b'playopened':"):]
        self.assertIn('if not TESTING and not PLAY:', opened[:200])
        self.assertNotIn('OWN_TEST[0] = True', opened[:opened.index("b'playreturned'")])   # (its end is "playclosed")


class PluginSyntax(unittest.TestCase):
    """One typing slip and Studio never loads the plugin: the app then waits behind its cover."""
    def test_no_doubled_quotes(self):
        for f in (ROOT / 'studio/src/main/assets/scripts').glob('*.luau'):
            for n, line in enumerate(f.read_text().splitlines(), 1):
                self.assertNotIn('\"\"\"\"', line, f'{f.name}:{n}')

    @unittest.skipUnless(shutil.which('luau-compile'), 'needs luau-compile')
    def test_compiles(self):
        for f in (ROOT / 'studio/src/main/assets/scripts').glob('*.luau'):
            r = subprocess.run(['luau-compile', '--null', str(f)], capture_output=True, text=True)
            self.assertEqual(r.returncode, 0, r.stdout + r.stderr)


class LocalModels(unittest.TestCase):
    """local-models.py, against stand-ins for the servers people run."""
    def setUp(self):
        spec = importlib.util.spec_from_file_location('local_models', SCRIPT.with_name('local-models.py'))
        self.m = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.m)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.m.CONFIG = str(Path(tmp.name) / 'a/local-models.json')
        self.pages, self.seen = {}, []
        test = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                test.seen.append((self.path, self.headers.get('Authorization')))
                page = test.pages.get(self.path, 404)
                code = page if isinstance(page, int) else 200
                self.send_response(code)
                if code == 302:
                    self.send_header('Location', 'https://elsewhere.example/v1')
                self.end_headers()
                if code == 200:
                    self.wfile.write(page if isinstance(page, bytes) else json.dumps(page).encode())

            def log_message(self, *args):
                pass

        server = http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler)
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, args=(0.05,), daemon=True).start()
        self.at = f'127.0.0.1:{server.server_port}'

    def problem(self, url):
        with self.assertRaises(self.m.Problem) as e:
            self.m.find(url, '')
        return str(e.exception)

    def test_llama_cpp_gives_the_context_it_runs_with_and_what_is_loaded(self):
        def model(i, status, **more):
            return {'id': i, 'owned_by': 'llamacpp', 'status': status, 'context_length': 1048576, **more}
        self.pages['/v1/models'] = {'data': [
            model('broken', {'value': 'unloaded', 'args': ['--ctx-size', '65536'], 'failed': True}),
            model('idle', {'value': 'unloaded', 'args': ['-c', '8192']}),
            model('unknown', {'value': 'unloaded', 'args': []}),
            model('some-embedding', {'value': 'unloaded', 'args': []}),
            model('live', {'value': 'loaded'}, meta={'n_ctx': 131072, 'n_ctx_train': 1048576},
                  architecture={'input_modalities': ['text', 'image'], 'output_modalities': ['text']})]}
        r = self.m.find(self.at, '')
        self.assertEqual(r['url'], f'http://{self.at}/v1')
        self.assertEqual([(m['id'], m['context'], m['images'], m['loaded'], m['failed']) for m in r['models']], [
            ('live', 131072, True, True, False), ('idle', 8192, False, False, False),
            ('unknown', 0, False, False, False), ('broken', 65536, False, False, True)])
        self.assertEqual([p for p, _ in self.seen], ['/v1/models'])   # nothing that could load one

    def test_lm_studio_ollama_and_vllm(self):
        self.pages['/v1/models'] = {'data': [{'id': 'qwen/a'}, {'id': 'b'}, {'id': 'c'}]}
        self.pages['/api/v0/models'] = {'data': [
            {'id': 'qwen/a', 'type': 'vlm', 'state': 'loaded', 'loaded_context_length': 50000, 'max_context_length': 99999},
            {'id': 'b', 'type': 'llm', 'state': 'not-loaded', 'max_context_length': 99999}, {'id': 'c', 'type': 'embeddings'}]}
        got = [(m['id'], m['name'], m['context'], m['images'], m['loaded']) for m in self.m.find(self.at, '')['models']]
        self.assertEqual(got, [('qwen/a', 'a', 50000, True, True), ('b', 'b', 0, False, False)])
        del self.pages['/api/v0/models']
        self.pages['/api/ps'] = {'models': [{'name': 'b', 'context_length': 4096}]}
        got = [(m['id'], m['context'], m['loaded']) for m in self.m.find(self.at, '')['models']]
        self.assertEqual(got, [('b', 4096, True), ('qwen/a', 0, False), ('c', 0, False)])
        self.pages['/v1/models'] = {'data': [{'id': '/m/x.gguf', 'max_model_len': 32768}, {'id': '/n/x.gguf'}]}
        got = [(m['name'], m['context']) for m in self.m.find(self.at, '')['models']]
        self.assertEqual(got, [('/m/x.gguf', 32768), ('/n/x.gguf', 0)])   # same file name: whole

    def test_the_address_as_people_type_it(self):
        self.pages['/v1/models'] = {'data': [{'id': 'a'}]}
        for typed in ('', '/', '/v1', '/v1/', '/v1/models', '/v1/chat/completions'):
            self.assertEqual(self.m.find(f' http://{self.at}{typed} ', 'k')['url'], f'http://{self.at}/v1')
        self.assertEqual(self.seen[0], ('/v1/models', 'Bearer k'))
        self.pages = {'/api/models': {'data': [{'id': 'a'}]}}
        self.assertEqual(self.m.find(f'{self.at}/api', '')['url'], f'http://{self.at}/api')

    def test_what_is_wrong_is_said(self):
        for page, words in ((401, 'API key'), (500, 'error 500'), (302, 'https://elsewhere.example/v1'), (404, 'no list of models'),
                            (b'<html>', "isn't a model server"), ({'data': []}, 'no models yet')):
            self.pages = {'/v1/models': page}
            self.assertIn(words, self.problem(self.at))
        for bad in ('', 'a b', 'ftp://x', 'x:port'):
            self.assertIn("isn't an address", self.problem(bad))
        with socket.socket() as s:
            s.bind(('127.0.0.1', 0))
            self.assertIn('Nothing is running', self.problem('127.0.0.1:%d' % s.getsockname()[1]))

    def test_saved_for_opencode_and_removed(self):
        models = [{'id': 'q/a', 'name': 'a', 'context': 131072, 'images': True, 'reasoning': True},
                  {'id': 'b', 'name': 'b', 'context': 0, 'images': False, 'reasoning': False}]
        self.m.save('http://h/v1', 'secret', models)
        self.assertEqual(os.stat(self.m.CONFIG).st_mode & 0o777, 0o600)
        p = json.loads(Path(self.m.CONFIG).read_text())['provider']['local-server']
        self.assertEqual(p['options'], {'baseURL': 'http://h/v1', 'apiKey': 'secret'})
        self.assertEqual(p['models']['q/a']['limit'], {'context': 131072, 'output': 16384})
        self.assertNotIn('limit', p['models']['b'])
        s = self.m.saved()
        self.assertEqual((s['url'], s['key']), ('http://h/v1', 'secret'))
        self.assertEqual([{k: m[k] for k in models[0]} for m in s['models']], models)
        self.m.save('', '', [])
        self.assertFalse(os.path.exists(self.m.CONFIG))
        self.assertEqual(self.m.saved()['models'], [])


class Wiring(unittest.TestCase):
    def test_the_app_and_the_script_agree_on_the_local_provider(self):
        script = SCRIPT.with_name('local-models.py').read_text()
        self.assertIn("PROVIDER = 'local-server'", script)
        self.assertIn("CONFIG = '/root/.config/void-studio/local-models.json'", script)
        view = CATALOG.with_name('AiLocalModels.java').read_text()
        self.assertIn('PROVIDER = "local-server/"', view)
        self.assertIn('"root/.config/void-studio/local-models.json"', view)

    def test_package_names(self):
        text = CATALOG.read_text()
        for name in ('@anthropic-ai/claude-code', '@openai/codex', 'opencode-ai', '@oh-my-pi/pi-coding-agent',
                     '@earendil-works/pi-coding-agent', '@github/copilot', '@xai-official/grok',
                     '@moonshot-ai/kimi-code', '@qwen-code/qwen-code'):
            self.assertIn(f'"{name}"', text)

    def test_the_recommended_ones_come_first_and_the_bare_ones_last(self):
        text = CATALOG.read_text()
        self.assertEqual(re.findall(r'new Assistant\("(\w+)"', text), [
            'opencode', 'agy', 'codex', 'claude', 'copilot', 'grok', 'kimi', 'qwen', 'pi', 'omp', 'hermes'])
        self.assertEqual((text.count('.in(Group.RECOMMENDED)'), text.count('.in(Group.MORE_SETUP)')), (4, 3))

    def test_assistants_are_app_drawn_tabs(self):
        text = OVERLAY.read_text()
        native = text[text.index('boolean nativePanel(String tab)'):]
        self.assertIn('AGENTS.equals(tab)', native[:native.index('}')])
        self.assertNotIn('AiAssistantsActivity', text)

    def test_robloxs_assistant_and_the_chat_take_turns_in_one_tab(self):
        text = OVERLAY.read_text()
        self.assertEqual(text.count('v -> onAiButton(activity)'), 2)   # phone and tablet ribbons, no menu
        opens = text[text.index('public void openRoblox()'):text.index('public void focusStudio()')]
        self.assertIn('openPanels.remove(AGENTS)', opens)
        self.assertIn('closePanelTab(activity, "assistant")', opens)



class Pictures(unittest.TestCase):
    SETTINGS = Path(__file__).resolve().parents[1] / 'studio/src/main/java/player/studiodroid/settings'

    def test_they_can_be_pasted_every_way(self):
        field = (self.SETTINGS / 'AiMessageField.java').read_text()
        for way in ('android.R.id.paste ', 'android.R.id.pasteAsPlainText', 'commitContent(', 'contentMimeTypes'):
            self.assertIn(way, field)
        chat = (self.SETTINGS / 'AiChatView.java').read_text()
        self.assertIn('new AiMessageField(', chat)
        self.assertIn('"Paste picture"', chat)

    def test_a_message_waits_for_what_is_still_being_copied(self):
        files = (self.SETTINGS / 'AiFiles.java').read_text()
        self.assertEqual(files.count('coming++;'), 1)
        self.assertEqual(files.count('coming--;'), 2)   # it came, it can't be read
        self.assertIn('return AiFiles.coming == 0 && (', (self.SETTINGS / 'AiChatView.java').read_text())


if __name__ == '__main__':
    unittest.main()
