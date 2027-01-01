"""Several accounts for each assistant, one of them in use. Nothing here talks to anyone: it only moves sign-ins between
where the assistant keeps the one it uses and STORE, which the assistants themselves don't get to see.
  ai-accounts.py list TOOL...          {TOOL: {"own"} or {"accounts": [{id, name, email, plan, current, ready, skip, until}]}}
The others are for while the assistant isn't running, and answer with list's {TOOL: ...} too, or {"error"}:
  ai-accounts.py switch TOOL ID        {"chats": false}: this account doesn't have the earlier one's conversations
  ai-accounts.py park TOOL             no account in use, to sign in to another one
  ai-accounts.py remove TOOL ID
  ai-accounts.py rename TOOL ID NAME   ai-accounts.py skip TOOL ID 0|1
A sign-in is moved, never copied: most hold a token that works once and is then replaced, so that a second copy would be
dead after the first use, or sign both out. Everything else (chats, settings, MCP sign-ins) stays and is shared.
"""
import base64
import contextlib
import fcntl
import glob
import hashlib
import json
import os
import re
import sys

HOME = '/root'
STORE = '/mnt/ai-accounts'   # (bound there by the app, only for this script)


class Problem(Exception):
    pass


# ---------------------------------------------------------------- files
def write(path, text):
    """In one step, readable by nothing else."""
    os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
    part = path + '.void-part'
    with contextlib.suppress(FileNotFoundError):
        os.unlink(part)
    with os.fdopen(os.open(part, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'w', encoding='utf-8') as f:
        f.write(text)
        f.flush()
        os.fsync(f.fileno())
    os.replace(part, path)


def remove(path):
    with contextlib.suppress(FileNotFoundError):
        os.unlink(path)


def text_of(path):
    try:
        with open(path, encoding='utf-8') as f:
            return f.read()
    except FileNotFoundError:
        return None


class Whole:
    """Files that are nothing but the sign-in. PATTERN may match several."""
    def __init__(self, pattern):
        self.pattern = pattern

    def read(self):
        found = {}
        for path in sorted(glob.glob(os.path.join(HOME, self.pattern))):
            text = text_of(path)
            if text and text.strip():
                found[os.path.relpath(path, HOME)] = text
        return found or None

    def write(self, value):
        value = value or {}
        for name, text in value.items():
            write(os.path.join(HOME, name), text)
        for path in glob.glob(os.path.join(HOME, self.pattern)):
            if os.path.relpath(path, HOME) not in value:
                remove(path)


class Keys:
    """Some of the values in a JSON file whose others stay as they are. BUT: all except these."""
    def __init__(self, path, keys=(), but=None):
        self.path, self.keys, self.but = path, keys, but

    def _load(self):
        text = text_of(os.path.join(HOME, self.path))
        if text is None or not text.strip():
            return '', {}
        # (Copilot begins its file with lines of comments)
        head = re.match(r'(?:[ \t]*//[^\n]*\n|[ \t]*\n)*', text).group()
        try:
            data = json.loads(text[len(head):])
        except ValueError:
            raise Problem(f'~/{self.path} can\'t be read. Nothing was changed.')
        if not isinstance(data, dict):
            raise Problem(f'~/{self.path} is not what was expected. Nothing was changed.')
        return head, data

    def _ours(self, key):
        return key in self.keys if self.but is None else key not in self.but

    def read(self):
        return {k: v for k, v in self._load()[1].items() if self._ours(k)} or None

    def write(self, value):
        head, data = self._load()
        new = {k: v for k, v in data.items() if not self._ours(k)}
        new.update(value or {})
        if new != data:
            write(os.path.join(HOME, self.path), head + json.dumps(new, indent=2, ensure_ascii=False) + '\n')


# ---------------------------------------------------------------- who it is: (marks, email, plan, until)
def claims(token):
    """What a JWT says, unchecked: it is the user's own file."""
    try:
        part = token.split('.')[1]
        data = json.loads(base64.urlsafe_b64decode(part + '=' * (-len(part) % 4)))
        return data if isinstance(data, dict) else {}
    except (AttributeError, IndexError, ValueError):
        return {}


def mark(secret):
    return 'x:' + hashlib.sha256(str(secret).encode()).hexdigest()[:20]


def only(parts):
    """The first part's only file, as JSON."""
    for text in (parts[0] or {}).values():
        try:
            data = json.loads(text)
            return data if isinstance(data, dict) else {}
        except ValueError:
            return {}
    return {}


def who_key(parts):
    key = next(iter(parts[0].values())).strip()
    return [mark(key)], '', 'API key …' + key[-4:], 0


def who_claude(parts):
    login, account = parts[0]['claudeAiOauth'], (parts[1] or {}).get('oauthAccount') or {}
    user = login.get('accountUuid') or account.get('accountUuid')
    org = login.get('organizationUuid') or account.get('organizationUuid')
    if user != account.get('accountUuid'):   # (from an earlier sign-in)
        account = {}
    plan = str(login.get('subscriptionType') or '').replace('_', ' ').title()
    if plan in ('Team', 'Enterprise') and account.get('organizationName'):
        plan += ' · ' + account['organizationName']
    return [f'{user}/{org}'] if user else [], account.get('emailAddress') or '', plan, login.get('refreshTokenExpiresAt') or 0


def who_codex(parts):
    data = only(parts)
    tokens = data.get('tokens') or {}
    if not tokens:
        key = data.get('OPENAI_API_KEY') or ''
        return [mark(key)] if key else [], '', 'API key …' + key[-4:] if key else '', 0
    said = claims(tokens.get('id_token'))
    auth = said.get('https://api.openai.com/auth') or {}
    user, account = auth.get('chatgpt_user_id') or said.get('sub') or '', tokens.get('account_id') or ''
    return [f'{user}/{account}'] if user or account else [], said.get('email') or '', str(auth.get('chatgpt_plan_type') or '').title(), 0


def who_copilot(parts):
    last = parts[0].get('lastLoggedInUser') or next(iter(parts[0].get('loggedInUsers') or []), {})
    login, host = last.get('login') or '', last.get('host') or ''
    return [f'{host}/{login}'] if login else [], login, '' if 'github.com' in host else host, 0


def who_grok(parts):
    for entry in parts[0].values():
        if not isinstance(entry, dict):
            continue
        said = {**claims(entry.get('id_token')), **claims(entry.get('key')), **entry}
        user = said.get('user_id') or said.get('principal_id') or said.get('sub')
        return [str(user)] if user else [], said.get('email') or '', '', 0
    return [], '', '', 0


def who_agy(parts):
    data = only(parts)
    token = data.get('token') or {}
    email = data.get('id_token_email') or claims(data.get('id_token')).get('email') or ''
    # (Google's refresh tokens stay the same.)
    marks = [email] if email else []
    if token.get('refresh_token'):
        marks.append(mark(token['refresh_token']))
    return marks, email, data.get('tier_display_name') or '', 0


def who_kimi(parts):
    said = claims(only(parts).get('access_token'))
    user = said.get('user_id') or said.get('sub')
    return [str(user)] if user else [], said.get('email') or '', '', 0


def who_nobody(parts):
    return [], '', '', 0


def who_set(parts):
    """A set of providers, which the user adds to: the same one whatever is in it."""
    names = [str(k).replace('-', ' ').title() for k in only(parts)]
    return [], '', ', '.join(names[:3]) + (f' and {len(names) - 3} more' if len(names) > 3 else ''), 0


# What each assistant's sign-in is made of. Several kinds: the first one there is goes before the others (assistants.sh).
TOOLS = {
    'claude': {'key': ([Whole('.config/void-studio/claude-key')], who_key),
               'account': ([Keys('.claude/.credentials.json', ['claudeAiOauth']), Keys('.claude.json', ['oauthAccount'])], who_claude)},
    'codex': {'account': ([Whole('.codex/auth.json')], who_codex)},
    'agy': {'key': ([Whole('.config/void-studio/agy-key')], who_key),
            'account': ([Whole('.gemini/antigravity-cli/antigravity-oauth-token-unified'),
                         Whole('.gemini/antigravity-cli/antigravity-oauth-token')], who_agy)},
    'copilot': {'account': ([Keys('.copilot/config.json', ['authTokens', 'loggedInUsers', 'lastLoggedInUser'])], who_copilot)},
    'grok': {'account': ([Keys('.grok/auth.json', but=['xai::api_key'])], who_grok)},
    'kimi': {'account': ([Whole('.kimi-code/credentials/kimi-code*.json')], who_kimi)},
    'qwen': {'account': ([Whole('.qwen/oauth_creds.json'), Whole('.qwen/subscription_credentials.json')], who_nobody)},
    'opencode': {'account': ([Whole('.local/share/opencode/auth.json')], who_set)},
    'pi': {'account': ([Whole('.pi/agent/auth.json')], who_set)},
}


def signed_in(tool, kind, parts):
    if not any(parts):
        return False
    if tool == 'claude' and kind == 'account':
        return bool((parts[0] or {}).get('claudeAiOauth'))
    if tool == 'copilot':
        return bool((parts[0] or {}).get('authTokens'))
    if tool in ('opencode', 'pi'):
        return bool(only(parts))
    return True


def own(tool):
    """OpenCode 2 keeps its sign-ins, several too, in its database."""
    if tool != 'opencode':
        return tool not in TOOLS
    text = text_of(os.path.join(HOME, '.npm-global/lib/node_modules/opencode-ai/package.json')) or ''
    version = re.search(r'"version"\s*:\s*"(\d+)', text)
    return bool(version) and int(version.group(1)) > 1


# ---------------------------------------------------------------- the accounts of one assistant
class Accounts:
    def __init__(self, tool):
        if own(tool):
            raise Problem('This assistant keeps its accounts itself.')
        self.tool, self.kinds = tool, TOOLS[tool]
        self.dir = os.path.join(STORE, tool)
        text = text_of(os.path.join(self.dir, 'accounts.json'))
        try:
            self.state = json.loads(text) if text else {}
        except ValueError:
            raise Problem('The list of accounts can\'t be read.')
        self.state.setdefault('accounts', [])
        self.live = {}   # ID: kind, for those whose sign-in is where the assistant reads it
        if 'to' in self.state:   # (cut off in the middle of a switch)
            self._finish(again=True)
        self.look()

    def save(self):
        write(os.path.join(self.dir, 'accounts.json'), json.dumps(self.state, indent=1))

    def file(self, i):
        return os.path.join(self.dir, i + '.json')

    def find(self, i):
        for a in self.state['accounts']:
            if a['id'] == i:
                return a
        raise Problem('That account is gone.')

    def read(self, kind):
        parts = [p.read() for p in self.kinds[kind][0]]
        # (the newer of Antigravity's two files may not be there)
        if self.tool == 'agy' and kind == 'account' and not parts[0]:
            return parts, [parts[1]]
        return parts, parts

    def who(self, kind):
        parts, main = self.read(kind)
        return (parts, self.kinds[kind][1](main)) if signed_in(self.tool, kind, parts) else (parts, None)

    def look(self):
        """Who is signed in now, whoever did it: the assistant itself may have, in its terminal."""
        before, self.live = json.dumps(self.state), {}
        for kind in self.kinds:
            who = self.who(kind)[1]
            if not who:
                continue
            marks, email, plan, until = who
            a = self._match(kind, marks)
            if a is None:
                last = self.state['last'] = self.state.get('last', 0) + 1
                a = {'id': str(last), 'kind': kind, 'name': ''}
                self.state['accounts'].append(a)
            a.update(marks=marks or a.get('marks', []), email=email or a.get('email', ''), plan=plan or a.get('plan', ''), until=until)
            self.live[a['id']] = kind
        self.state['current'] = next(iter(self.live), None)
        if json.dumps(self.state) != before:
            self.save()
        for i in self.live:   # (signed in again: that one is newer)
            remove(self.file(i))

    def _match(self, kind, marks):
        same = [a for a in self.state['accounts'] if a['kind'] == kind and a['id'] not in self.live]
        for a in same:
            if set(marks) & set(a.get('marks', [])):
                return a
        # It doesn't say who it is: still the one that was in use.
        for a in same:
            if a['id'] == self.state.get('current') and not (marks and a.get('marks')):
                return a
        return None

    def move(self, to):
        """TO None: nobody."""
        kind = self.find(to)['kind'] if to else None
        if to and to not in self.live and not os.path.exists(self.file(to)):
            raise Problem('This account is signed out. Sign in to it again.')
        for i, k in self.live.items():
            if i != to:
                write(self.file(i), json.dumps({'parts': self.read(k)[0]}))
        was = self.find(self.state['current'])['kind'] if self.state.get('current') else kind
        self.state.update(to=to, stays=to in self.live)
        self.save()
        self._finish()
        self.look()
        return not (self.tool == 'claude' and kind and was != kind)   # (a key has its own folder)

    def _finish(self, again=False):
        """Everything that is replaced here is in STORE by now. Done again from the start if it is cut off."""
        to, stays = self.state['to'], self.state.get('stays')
        a = self.find(to) if to else None
        if a and not stays and os.path.exists(self.file(to)):
            there = self.who(a['kind'])[1] if again else None
            if not (there and set(there[0]) & set(a.get('marks', []))):
                parts = json.loads(text_of(self.file(to)))['parts']
                for part, value in zip(self.kinds[a['kind']][0], parts):
                    part.write(value)
        for kind, (parts, _) in self.kinds.items():
            if not a or kind != a['kind']:
                for part in parts:
                    part.write(None)
        self.state['current'] = to
        del self.state['to']
        self.state.pop('stays', None)
        self.save()
        if to:
            remove(self.file(to))

    def drop(self, i):
        self.find(i)
        if i in self.live:
            for part in self.kinds[self.live[i]][0]:
                part.write(None)
        remove(self.file(i))
        self.state['accounts'] = [a for a in self.state['accounts'] if a['id'] != i]
        if self.state.get('current') == i:
            self.state['current'] = None
        self.save()
        self.look()

    def told(self):
        return {'accounts': [{
            'id': a['id'], 'name': a['name'], 'email': a.get('email', ''), 'plan': a.get('plan', ''), 'skip': bool(a.get('skip')),
            'until': a.get('until', 0), 'current': a['id'] == self.state['current'],
            'ready': a['id'] in self.live or os.path.exists(self.file(a['id']))} for a in self.state['accounts']]}


def run(what, args):
    if what == 'list':
        out = {}
        for tool in args:
            try:
                out[tool] = {'own': True} if own(tool) else Accounts(tool).told()
            except Problem as e:   # (the others can still be shown)
                out[tool] = {'accounts': [], 'error': str(e)}
        return out
    tool, rest = args[0], args[1:]
    a = Accounts(tool)
    more = {}
    if what == 'switch':
        more['chats'] = a.move(rest[0])
    elif what == 'park':
        a.move(None)
    elif what == 'remove':
        a.drop(rest[0])
    elif what == 'rename':
        a.find(rest[0])['name'] = ' '.join(rest[1].split())[:40]
        a.save()
    elif what == 'skip':
        a.find(rest[0])['skip'] = rest[1] == '1'
        a.save()
    else:
        raise Problem('Unknown: ' + what)
    return {tool: a.told(), **more}


def main(args):
    os.makedirs(STORE, mode=0o700, exist_ok=True)
    with open(os.path.join(STORE, 'lock'), 'w') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        try:
            out = run(args[0], args[1:])
        except Problem as e:
            out = {'error': str(e)}
        except OSError as e:
            out = {'error': f'Couldn\'t change the sign-in: {e.strerror}. Is there storage left?'}
    print(json.dumps(out))


if __name__ == '__main__':
    main(sys.argv[1:])
