"""A model server of the user's own (llama.cpp, LM Studio, Ollama, vLLM...) for OpenCode.
  local-models.py find   {"url", "key"} on stdin: {"url", "models": [{id, name, context, images, reasoning, loaded, failed}]}
                         or {"error"} on stdout. Only lists: asking for more could make the server load a model.
  local-models.py save   {"url", "key", "models"} on stdin: written as a configuration of its own, which assistants.sh
                         gives OpenCode next to the user's (never touched). No models: removed.
  local-models.py saved  what is saved, as "find" gives it, with "key"
"""
import http.client
import json
import os
import socket
import ssl
import sys
import urllib.error
import urllib.parse
import urllib.request

CONFIG = '/root/.config/void-studio/local-models.json'
PROVIDER = 'local-server'
MAX = 8 << 20
FAILS = (OSError, ValueError, http.client.HTTPException)


class Problem(Exception):
    pass


class NoRedirect(urllib.request.HTTPRedirectHandler):
    # (it would take the key along to wherever that is)
    def redirect_request(self, *args):
        return None


def addresses(text):
    """Where the API may be, for what was typed: "192.168.1.20:8080", ".../v1/", ".../v1/chat/completions"."""
    text = text.strip()
    if '://' not in text:
        text = 'http://' + text
    try:
        u = urllib.parse.urlsplit(text)
        host, _ = u.hostname, u.port
    except ValueError:
        host = None
    if not host or u.scheme not in ('http', 'https') or any(c.isspace() for c in text):
        raise Problem("That isn't an address. It looks like 192.168.1.20:8080.")
    path = u.path.rstrip('/')
    for end in ('/chat/completions', '/completions', '/models'):
        if path.endswith(end):
            path = path[:-len(end)]
    base = f'{u.scheme}://{u.netloc}{path}'
    return [base] if path.endswith('/v1') else [base + '/v1', base]


def get(url, key, timeout=8):
    headers = {'Accept': 'application/json', 'User-Agent': 'void-studio'}
    if key:
        headers['Authorization'] = 'Bearer ' + key
    # (no proxy: it is on the user's own network)
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect)
    with opener.open(urllib.request.Request(url, headers=headers), timeout=timeout) as r:
        return json.loads(r.read(MAX))


def why(e, url):
    at = urllib.parse.urlsplit(url).netloc.rpartition('@')[2]
    if isinstance(e, urllib.error.HTTPError):
        if e.code in (401, 403):
            return 'The server wants an API key, or a different one.'
        if e.code in (301, 302, 303, 307, 308):
            return f"The server sends you on to {e.headers.get('Location', 'another address')}. Enter that address instead."
        if e.code == 404:
            return f'There is a server at {at}, but no list of models. Check the address.'
        return f'The server at {at} answered with error {e.code}.'
    if isinstance(e, (ValueError, http.client.HTTPException)):
        return f"Something answers at {at}, but it isn't a model server."
    reason = getattr(e, 'reason', e)
    if isinstance(reason, socket.gaierror):
        return f'No computer called {urllib.parse.urlsplit(url).hostname} was found.'
    if isinstance(reason, ConnectionRefusedError):
        return f'Nothing is running at {at}. Start the server and let it accept connections from other devices.'
    if isinstance(reason, ssl.SSLError):
        return f"The secure connection to {at} didn't work. Try the address with http:// in front."
    if isinstance(reason, (TimeoutError, OSError)):
        return f"Can't reach {at}. Check that this device is on the same network."
    return f"Can't reach {at}: {reason}"


def number(v):
    try:
        return max(0, int(v))
    except (TypeError, ValueError):
        return 0


def dicts(o, key):
    found = o.get(key) if isinstance(o, dict) else None
    return [m for m in found if isinstance(m, dict)] if isinstance(found, list) else []


def described(m):
    """What a server's own list says about a model. The context it runs with, not the longest it was made for."""
    status = m.get('status') if isinstance(m.get('status'), dict) else {}
    meta = m.get('meta') if isinstance(m.get('meta'), dict) else {}
    args = status.get('args') if isinstance(status.get('args'), list) else []
    size = next((args[i + 1] for i, a in enumerate(args[:-1]) if a in ('--ctx-size', '-c')), 0)
    llama = m.get('owned_by') == 'llamacpp'
    kinds = m.get('architecture') if isinstance(m.get('architecture'), dict) else {}
    takes, gives = kinds.get('input_modalities') or [], kinds.get('output_modalities') or ['text']
    if 'text' not in gives or 'embed' in m['id'].lower():
        return None
    return {'id': m['id'],
            'context': number(meta.get('n_ctx')) or number(size) or number(m.get('max_model_len'))
            or (0 if llama else number(m.get('context_length'))),
            'images': 'image' in takes,
            # (llama.cpp ignores a level its model doesn't have; others refuse the request)
            'reasoning': llama,
            'loaded': status.get('value') == 'loaded' or (llama and not status),
            'failed': bool(status.get('failed'))}


def more(root, key, models):
    """What only LM Studio's and Ollama's own lists say. Missing on other servers."""
    by_id = {m['id']: m for m in models}
    try:
        for x in dicts(get(root + '/api/v0/models', key, 4), 'data'):
            m = by_id.get(x.get('id'))
            if m is None:
                continue
            if x.get('type') == 'embeddings':
                models.remove(m)
            m['images'] = x.get('type') == 'vlm'
            m['loaded'] = x.get('state') == 'loaded'
            m['context'] = number(x.get('loaded_context_length'))
        return
    except FAILS:
        pass
    try:
        for x in dicts(get(root + '/api/ps', key, 4), 'models'):
            m = by_id.get(x.get('name'))
            if m is not None:
                m['loaded'], m['context'] = True, number(x.get('context_length'))
    except FAILS:
        pass


def named(models):
    """Short names: a file's without its folders, unless two are then the same."""
    def short(i):
        s = i.replace('\\', '/').rstrip('/').rpartition('/')[2] or i
        return s[:-5] if s.lower().endswith('.gguf') else s
    all_short = [short(m['id']) for m in models]
    for m, s in zip(models, all_short):
        m['name'] = s if all_short.count(s) == 1 else m['id']


def find(url, key):
    first = None
    for base in addresses(url):
        try:
            raw = dicts(get(base + '/models', key), 'data')
        except FAILS as e:
            first = first or why(e, base)
            # Only a server that is there can have it somewhere else.
            if isinstance(e, ValueError) or isinstance(e, urllib.error.HTTPError) and e.code == 404:
                continue
            break
        models, seen = [], set()
        for m in raw:
            if isinstance(m.get('id'), str) and m['id'] and m['id'] not in seen:
                seen.add(m['id'])
                d = described(m)
                if d:
                    models.append(d)
        if models and not any('status' in m or 'meta' in m or 'max_model_len' in m for m in raw):
            more(base[:-3] if base.endswith('/v1') else base, key, models)
        if not models:
            raise Problem('The server has no models yet. Add one there first.')
        named(models)
        models.sort(key=lambda m: (not m['loaded'], m['failed']))   # (otherwise in the server's order)
        return {'url': base, 'models': models}
    raise Problem(first)


def save(url, key, models):
    if not models:
        if os.path.exists(CONFIG):
            os.remove(CONFIG)
        return
    entries = {}
    for m in models:
        e = entries[m['id']] = {'name': m['name'], 'tool_call': True, 'reasoning': bool(m.get('reasoning'))}
        if m.get('images'):
            e.update(attachment=True, modalities={'input': ['text', 'image'], 'output': ['text']})
        if m.get('context'):
            e['limit'] = {'context': m['context'], 'output': min(m['context'] // 4, 16384)}
    options = {'baseURL': url}
    if key:
        options['apiKey'] = key
    data = {'$schema': 'https://opencode.ai/config.json', 'provider': {PROVIDER: {
        'npm': '@ai-sdk/openai-compatible', 'name': 'Local', 'options': options, 'models': entries}}}
    os.makedirs(os.path.dirname(CONFIG), exist_ok=True)
    part = CONFIG + '.part'
    if os.path.exists(part):
        os.remove(part)
    with os.fdopen(os.open(part, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'w') as f:
        json.dump(data, f, indent=2)
    os.replace(part, CONFIG)


def saved():
    try:
        with open(CONFIG) as f:
            p = json.load(f)['provider'][PROVIDER]
        return {'url': p['options']['baseURL'], 'key': p['options'].get('apiKey', ''), 'models': [
            {'id': i, 'name': m['name'], 'context': m.get('limit', {}).get('context', 0),
             'images': bool(m.get('attachment')), 'reasoning': bool(m.get('reasoning')), 'loaded': False, 'failed': False}
            for i, m in p['models'].items()]}
    except (OSError, ValueError, KeyError, TypeError, AttributeError):
        return {'url': '', 'key': '', 'models': []}


def main():
    try:
        if sys.argv[1] == 'saved':
            out = saved()
        else:
            q = json.load(sys.stdin)
            if sys.argv[1] == 'find':
                out = find(q['url'], q.get('key', ''))
            else:
                save(q['url'], q.get('key', ''), q['models'])
                out = {}
    except Problem as e:
        out = {'error': str(e)}
    except OSError as e:
        out = {'error': f"Couldn't save it: {e.strerror or e}"}
    print(json.dumps(out))


if __name__ == '__main__':
    main()
