"""ai-accounts.py: several accounts for each assistant, with made-up sign-ins. A sign-in may never be lost or be there twice."""
import base64
import importlib.util
import json
import os
import re
import shutil
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / 'studio/src/main/assets/scripts/ai-accounts.py'
SETTINGS = ROOT / 'studio/src/main/java/player/studiodroid/settings'


def jwt(**said):
    return 'h.' + base64.urlsafe_b64encode(json.dumps(said).encode()).decode().rstrip('=') + '.s'


def claude(n, token='r'):
    return {'.claude/.credentials.json': {'claudeAiOauth': {'accessToken': 'a', 'refreshToken': f'{token}-claude-{n}', 'accountUuid': f'u{n}',
                                                            'organizationUuid': 'o', 'subscriptionType': 'max', 'refreshTokenExpiresAt': 5}},
            '.claude.json': {'oauthAccount': {'accountUuid': f'u{n}', 'organizationUuid': 'o', 'emailAddress': f'{n}@x.test'}}}


def codex(n, token='r'):
    return {'.codex/auth.json': {'OPENAI_API_KEY': None, 'tokens': {
        'id_token': jwt(email=f'{n}@x.test', **{'https://api.openai.com/auth': {'chatgpt_user_id': f'u{n}', 'chatgpt_plan_type': 'plus'}}),
        'refresh_token': f'{token}-codex-{n}', 'account_id': 'w'}}}


def copilot(n, token='r'):
    return {'.copilot/config.json': {'authTokens': {f'https://github.com:{n}': {'token': f'{token}-copilot-{n}'}},
                                     'loggedInUsers': [{'host': 'https://github.com', 'login': n}],
                                     'lastLoggedInUser': {'host': 'https://github.com', 'login': n}}}


def grok(n, token='r'):
    return {'.grok/auth.json': {'https://auth.x.ai::c': {'key': 'k', 'refresh_token': f'{token}-grok-{n}', 'user_id': n, 'email': f'{n}@x.test'}}}


def agy(n, token='r'):
    return {'.gemini/antigravity-cli/antigravity-oauth-token-unified': {
        'token': {'refresh_token': f'{token}-agy-{n}'}, 'id_token_email': f'{n}@x.test', 'tier_display_name': 'Pro'}}


def kimi(n, token='r'):
    return {'.kimi-code/credentials/kimi-code.json': {'access_token': jwt(user_id=n), 'refresh_token': f'{token}-kimi-{n}'}}


def qwen(n, token='r'):
    return {'.qwen/oauth_creds.json': {'access_token': 'a', 'refresh_token': f'{token}-qwen-{n}'}}


def opencode(n, token='r'):
    return {'.local/share/opencode/auth.json': {'open-router': {'type': 'api', 'key': f'{token}-opencode-{n}'}}}


def pi(n, token='r'):
    return {'.pi/agent/auth.json': {'anthropic': {'type': 'api_key', 'key': f'{token}-pi-{n}'}}}


ALL = {f.__name__: f for f in (claude, codex, copilot, grok, agy, kimi, qwen, opencode, pi)}
# What is in the same files and has nothing to do with the account.
OTHERS = {'.claude/.credentials.json': {'mcpOAuth': {'m': 1}}, '.claude.json': {'projects': {'/ü': 0.1}, 'userID': 'x'},
          '.copilot/config.json': {'firstLaunchAt': 'then'}, '.grok/auth.json': {'xai::api_key': {'key': 'keep'}}}


class Accounts(unittest.TestCase):
    def setUp(self):
        spec = importlib.util.spec_from_file_location('ai_accounts', SCRIPT)
        self.m = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(self.m)
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.home, self.store = Path(tmp.name) / 'root', Path(tmp.name) / 'store'
        self.home.mkdir()
        self.m.HOME, self.m.STORE = str(self.home), str(self.store)

    def sign_in(self, files):
        """As the assistant does it: its values among the others in the file."""
        for name, data in files.items():
            f = self.home / name
            f.parent.mkdir(parents=True, exist_ok=True)
            old = json.loads(f.read_text()) if f.exists() else OTHERS.get(name, {})
            f.write_text(json.dumps({**old, **data}))

    def run_(self, *args):
        return self.m.run(args[0], args[1:])

    def who(self, tool):
        """{email or plan: (id, current, ready)}"""
        return {a['name'] or a['email'] or a['plan'] or a['id']: (a['id'], a['current'], a['ready']) for a in self.run_('list', tool)[tool]['accounts']}

    def everywhere(self):
        return [t for top in (self.home, self.store) for p in top.rglob('*') if p.is_file()
                for t in re.findall(r'\w+-(?:' + '|'.join(ALL) + r')-\w+', p.read_text())]

    def test_every_assistant_goes_back_and_forth_and_no_sign_in_is_there_twice(self):
        for tool, make in ALL.items():
            with self.subTest(tool):
                for p in (self.home, self.store):
                    self.assertFalse([t for t in self.everywhere() if f'-{tool}-' in t], p)
                self.sign_in(make('ann'))
                first = {k: (self.home / k).read_text() for k in make('ann')}
                [(a, *now)] = self.who(tool).values()
                self.assertEqual(now, [True, True])
                self.run_('park', tool)
                self.assertEqual([x[1:] for x in self.who(tool).values()], [(False, True)])
                for name in make('ann'):   # only the sign-in went
                    if name in OTHERS:
                        self.assertEqual(json.loads((self.home / name).read_text()), OTHERS[name])
                    else:
                        self.assertFalse((self.home / name).exists())
                self.sign_in(make('bob'))
                accounts = self.run_('list', tool)[tool]['accounts']
                self.assertEqual([x['current'] for x in accounts], [False, True])
                b = accounts[1]['id']
                # The assistant renews its token while it is used: that one has to be there on the way back.
                self.sign_in(make('bob', 'new'))
                self.run_('switch', tool, a)
                for name, text in first.items():
                    self.assertEqual(json.loads((self.home / name).read_text()), json.loads(text))
                self.run_('switch', tool, b)
                self.assertEqual(sorted(t for t in self.everywhere() if f'-{tool}-' in t and not t.startswith('https')),
                                 sorted([f'r-{tool}-ann', f'new-{tool}-bob']))
                self.assertEqual([x[1:] for x in self.who(tool).values()][-1], (True, True))

    def test_what_is_known_of_them(self):
        self.sign_in({**claude('ann'), **codex('ann'), **copilot('ann')})
        out = self.run_('list', 'claude', 'codex', 'copilot', 'hermes', 'omp')
        self.assertEqual([(out[t]['accounts'][0]['email'], out[t]['accounts'][0]['plan']) for t in ('claude', 'codex', 'copilot')],
                         [('ann@x.test', 'Max'), ('ann@x.test', 'Plus'), ('ann', '')])
        self.assertEqual((out['hermes'], out['omp']), ({'own': True}, {'own': True}))
        self.assertNotIn('r-claude', json.dumps(out))

    def test_signing_in_to_the_same_account_again_renews_it(self):
        self.sign_in(claude('ann'))
        self.who('claude')
        self.run_('park', 'claude')
        self.sign_in(claude('ann', 'new'))
        self.assertEqual([x[1:] for x in self.who('claude').values()], [(True, True)])
        self.assertEqual(self.everywhere(), ['new-claude-ann'])

    def test_another_account_signed_in_to_in_the_terminal_is_a_new_one(self):
        self.sign_in(codex('ann'))
        self.who('codex')
        self.sign_in(codex('bob'))   # (Codex replaced ann's itself)
        who = self.who('codex')
        self.assertEqual((who['ann@x.test'][1:], who['bob@x.test'][1:]), ((False, False), (True, True)))
        with self.assertRaisesRegex(self.m.Problem, 'signed out'):
            self.run_('switch', 'codex', who['ann@x.test'][0])
        self.assertEqual(self.everywhere(), ['r-codex-bob'])

    def test_an_api_key_and_an_account_are_two(self):
        self.sign_in(claude('ann'))
        key = self.home / '.config/void-studio/claude-key'
        key.parent.mkdir(parents=True)
        key.write_text('sk-test-1234')
        who = self.who('claude')
        self.assertEqual({k: v[1:] for k, v in who.items()}, {'API key …1234': (True, True), 'ann@x.test': (False, True)})
        self.assertFalse(self.run_('switch', 'claude', who['ann@x.test'][0])['chats'])
        self.assertFalse(key.exists())
        self.assertFalse(self.run_('switch', 'claude', who['API key …1234'][0])['chats'])
        self.assertEqual(key.read_text(), 'sk-test-1234')
        self.assertEqual(self.everywhere(), ['r-claude-ann'])

    def two(self, make=codex):
        tool = make.__name__
        self.sign_in(make('ann'))
        self.who(tool)
        self.run_('park', tool)
        self.sign_in(make('bob'))
        return [v[0] for v in self.who(tool).values()]

    def test_cut_off_anywhere_in_a_switch(self):
        """The app is ended after each of the changes to a file in turn: the next start ends with one of the two in use
        and both of them there, once."""
        for make in (claude, codex):
            for stop in range(1, 12):
                with self.subTest(make.__name__, stop=stop):
                    self.setUp()
                    a, b = self.two(make)
                    real, left = (self.m.os.replace, self.m.os.unlink), [stop]

                    class Ended(BaseException):
                        pass

                    def counted(f):
                        def do(*args):
                            if f is real[0] or os.path.exists(args[0]):
                                left[0] -= 1
                                if left[0] == 0:
                                    raise Ended
                            return f(*args)
                        return do
                    try:
                        self.m.os.replace, self.m.os.unlink = counted(real[0]), counted(real[1])
                        ended = False
                        try:
                            self.run_('switch', make.__name__, a)
                        except Ended:
                            ended = True
                    finally:
                        self.m.os.replace, self.m.os.unlink = real
                    accounts = self.run_('list', make.__name__)[make.__name__]['accounts']
                    self.assertEqual(sorted(x['current'] for x in accounts), [False, True])
                    self.assertTrue(all(x['ready'] for x in accounts))
                    left_over = [p for p in self.home.rglob('*.void-part')] + [p for p in self.store.rglob('*.void-part')]
                    for p in left_over:
                        p.unlink()
                    self.assertEqual(sorted(self.everywhere()), [f'r-{make.__name__}-ann', f'r-{make.__name__}-bob'])
                    if not ended:
                        break
            else:
                self.fail('never got through')

    def test_a_full_disk_leaves_everything_as_it_is(self):
        a, b = self.two()
        real = self.m.os.fsync

        def full(fd):
            raise OSError(28, 'No space left on device')
        self.m.os.fsync = full
        self.addCleanup(setattr, self.m.os, 'fsync', real)
        with self.assertRaises(OSError):
            self.run_('switch', 'codex', a)
        self.m.os.fsync = real
        self.assertEqual([v[1:] for v in self.who('codex').values()], [(False, True), (True, True)])

    def test_a_broken_file_is_left_alone(self):
        a, b = self.two(claude)
        (self.home / '.claude.json').write_text('{"half')
        with self.assertRaisesRegex(self.m.Problem, 'Nothing was changed'):
            self.run_('switch', 'claude', a)
        self.assertEqual((self.home / '.claude.json').read_text(), '{"half')
        self.assertIn('error', self.run_('list', 'claude')['claude'])

    def test_names_leaving_out_and_removing(self):
        a, b = self.two()
        self.run_('rename', 'codex', a, '  Work \n "é"  ')
        self.run_('skip', 'codex', a, '1')
        got = {x['id']: x for x in self.run_('list', 'codex')['codex']['accounts']}
        self.assertEqual((got[a]['name'], got[a]['skip'], got[b]['skip']), ('Work "é"', True, False))
        self.run_('remove', 'codex', b)   # the one in use
        self.assertFalse((self.home / '.codex/auth.json').exists())
        self.assertEqual([(x['id'], x['current']) for x in self.run_('list', 'codex')['codex']['accounts']], [(a, False)])
        self.run_('remove', 'codex', a)
        self.assertEqual(self.everywhere(), [])
        self.sign_in(codex('ann'))
        self.assertNotIn(next(iter(self.who('codex').values()))[0], (a, b))   # (an ID is never used again: usage is kept by it)

    def test_only_the_app_can_read_them(self):
        self.two(claude)
        for p in self.store.rglob('*'):   # (STORE itself: AiAccounts.java)
            if p.name != 'lock':
                self.assertEqual(stat.S_IMODE(p.stat().st_mode) & 0o077, 0, p)

    def test_copilots_comments_stay(self):
        f = self.home / '.copilot/config.json'
        f.parent.mkdir()
        f.write_text('// Managed by Copilot\n// https://x.test\n' + json.dumps({**copilot('ann')['.copilot/config.json'], 'a': 1}))
        self.who('copilot')
        self.run_('park', 'copilot')
        self.assertEqual(f.read_text(), '// Managed by Copilot\n// https://x.test\n{\n  "a": 1\n}\n')

    def test_opencode_2_keeps_its_own(self):
        f = self.home / '.npm-global/lib/node_modules/opencode-ai/package.json'
        f.parent.mkdir(parents=True)
        f.write_text('{"version": "1.19.6"}')
        self.assertIn('accounts', self.run_('list', 'opencode')['opencode'])
        f.write_text('{"version": "2.1.0"}')
        self.assertEqual(self.run_('list', 'opencode')['opencode'], {'own': True})

    def test_the_app_knows_the_same_assistants(self):
        ids = re.findall(r'new Assistant\("(\w+)"', (SETTINGS / 'AiAssistantCatalog.java').read_text())
        self.assertEqual(set(ids) - set(self.m.TOOLS), {'hermes', 'omp'})


class Limits(unittest.TestCase):
    """AiLimits.java: what is a limit, and which account goes on."""
    PROBE = """package player.studiodroid.settings;
import java.util.*;
public class Probe {
    static class A implements AiLimits.Account {
        String id; double used; boolean ok;
        A(String id, double used, boolean ok) { this.id = id; this.used = used; this.ok = ok; }
        public String id() { return id; }
        public boolean usable() { return ok; }
        public double used(long now) { return used; }
    }
    static String best(String current, double most, A... all) {
        A a = AiLimits.best(Arrays.asList(all), current, 0, most);
        return a == null ? "-" : a.id;
    }
    public static void main(String[] args) {
        for (String s : args) System.out.print(AiLimits.is(0, s) ? 1 : 0);
        System.out.println(" " + AiLimits.is(-32003, "x") + AiLimits.is(0, null));
        A a = new A("a", 100, true), b = new A("b", 80, true), c = new A("c", 20, true), out = new A("d", 0, false);
        System.out.println(best("a", 100, a, b, c, out) + best("c", 100, a, b, c, out) + best("b", 100, a, b, out) + best("a", 75, a, b)
                + best("", 100, a) + best("", 100));
        TimeZone z = TimeZone.getTimeZone("America/Chicago");
        long now = 1798828200000L, h = 3600000;   // Friday, 12:30 PM
        for (long at : new long[] {now - 1, 0, now + h * 3 / 2, now + 30 * h, now + 20 * 24 * h})
            System.out.print("[" + AiLimits.when(at, now, false, z, Locale.US) + "]");
        System.out.println(AiLimits.when(now + 30 * h, now, true, z, Locale.US));
        for (String s : args) System.out.print(AiLimits.answer(s) ? 1 : 0);
        System.out.println();
        for (String s : args) System.out.println(String.join("|", AiLimits.notice(s, "America/Chicago")));
    }
}"""

    @unittest.skipUnless(shutil.which('javac') and shutil.which('java'), 'JDK required')
    def test_limits(self):
        limits = ["You've hit your weekly limit \u00b7 resets 2pm (America/Chicago) \u00b7 out of usage credits", "You've hit your usage limit. Upgrade to Plus", 'Claude usage limit reached',
                  'Rate limit exceeded', 'You have exceeded your monthly quota', 'RESOURCE_EXHAUSTED', 'insufficient_quota']
        others = ['Prompt is too long: the context limit is 200000 tokens', 'fetch failed', '', '401 unauthorized',
                  'The model hit its output token maximum', 'Unlimited']
        with tempfile.TemporaryDirectory() as tmp:
            probe = Path(tmp) / 'Probe.java'
            probe.write_text(self.PROBE)
            subprocess.run(['javac', '-encoding', 'UTF-8', '-d', tmp, str(SETTINGS / 'AiLimits.java'), str(probe)], check=True, timeout=60)
            out = subprocess.run(['java', '-cp', tmp, 'player.studiodroid.settings.Probe', *limits, *others], check=True,
                                 capture_output=True, text=True, timeout=60).stdout.replace('\u202f', ' ').splitlines()
        self.assertEqual(out[3], '1110100' + '0' * len(others))
        self.assertEqual(out[4:9], ['Weekly limit reached|Resets 2pm \u00b7 out of usage credits', 'Usage limit reached|Upgrade to Plus',
                                    'Usage limit reached|', 'Limit reached|Rate limit exceeded', 'Monthly quota reached|'])
        self.assertEqual(out[:3], ['1' * len(limits) + '0' * len(others) + ' truefalse', 'cb----',
                               '[][][2:00 PM][Sat 6:30 PM][Jan 21]Sat 18:30'])


class Wiring(unittest.TestCase):
    def test_the_sign_ins_are_outside_of_what_the_assistants_see(self):
        accounts = (SETTINGS / 'AiAccounts.java').read_text()
        self.assertIn('store.getPath() + ":/mnt/ai-accounts"', accounts)
        self.assertIn('new File(ctx.getFilesDir(), "ai-accounts")', accounts)
        runtime = (ROOT / 'studio/src/main/java/player/studiodroid/runtime/Runtime.java').read_text()
        self.assertNotIn('ai-accounts', runtime)   # (the assistants are started with that alone)
        self.assertIn("STORE = '/mnt/ai-accounts'", SCRIPT.read_text())

    def test_an_account_whose_sign_in_was_refused_is_not_gone_on_with(self):
        accounts, chat = (SETTINGS / 'AiAccounts.java').read_text(), (SETTINGS / 'AiChat.java').read_text()
        self.assertIn('return ready && !skip && !signInAgain(', accounts)
        self.assertIn('return !ready || lost || until > 0 && until <= now;', accounts)
        # Each time the assistant asks for a sign-in, and not for a missing key (SETUP).
        self.assertEqual(chat.count('AiAccounts.lost(app, assistant);'), chat.count('set(State.SIGN_IN);') - 1)
        self.assertIn('AiAccounts.signedIn(app, assistant);', chat)

    def test_nothing_of_it_goes_online(self):
        self.assertNotRegex(SCRIPT.read_text(), r'urllib|http\.client|socket|requests')


if __name__ == '__main__':
    unittest.main()
