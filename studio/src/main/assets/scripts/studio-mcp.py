"""Roblox Studio's own MCP server for the AI assistants, over stdio (newline-delimited JSON-RPC).

An assistant starts this with its session and asks for the tools at once, which would keep StudioMCP.exe (50-100 MB
under FEX) running for every assistant that is open. So the tool list comes from the last time this Studio version was
asked, and StudioMCP.exe only starts for the first tool call. It ends with Studio, and starts again for the next one.
"""
import json
import os
import re
from pathlib import Path
import sys
import threading
import time
import urllib.parse
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from studiomcp import StudioError, StudioMCP, find_studio

CACHE = Path(os.environ.get('STUDIO_MCP_CACHE', '/root/.cache/void-studio/studio-mcp-tools.json'))
INSTRUCTIONS = (
    'Controls the Roblox Studio that is open next to this chat, in the Void Studio app on an Android device. Use these '
    'tools to read and change the open place: its scripts and instances live in Studio, not in files on disk. '
    'When the user says "this", "the part", "here", "forward", "left" and the like, and their message has no <studio-view> '
    'with it, call get_user_view first: it says what they have selected, what they look at and which way that is. studio_id '
    'can be left out. While a play test runs, the Edit data model cannot be changed. '
    'To put a script file into the place (one the user attached, or one you wrote), use import_script: it copies the file '
    'by itself, whatever its size. Do not use HttpService for it, Studio blocks local addresses. '
    'When the user wants the old code of a script back, look in /root/studio-assistant/replaced-scripts first, also in a new '
    'chat: import_script saves the code it replaces there, in files named by time and script (newest time = last replaced). '
    'Import that file to put it back. Studio\'s Undo does not bring replaced code back. '
    'If the user has Avatars in Studio (agent cursors) enabled, Void Studio shows a CoreGui visual cursor/avatar '
    'following the Workspace objects you inspect or edit; it is an overlay only and never an instance in Workspace.')
NOT_CONNECTED = (
    'Roblox Studio is running but has not connected yet. Wait a few seconds and try again. If it stays like this, ask the '
    'user to open a place, and to check in Roblox\'s Assistant, under Manage MCP Servers, that Studio\'s own MCP server '
    'is on.')
VIEW_URL = 'http://127.0.0.1:8791/userview'   # fill.py
VIEW_TOOL = {
    'name': 'get_user_view',
    'title': 'User View',
    'description': 'What the user is looking at in Roblox Studio right now, in one quick call: the selection, the open script '
                   'and cursor, the camera, what is in the middle of the view and around it, and which world direction is '
                   'forward, back, left and right for them. Use it before anything else when they say "this", "it", "here", '
                   '"forward" or "on the left", instead of a screenshot or a search.',
    'inputSchema': {'type': 'object', 'properties': {}},
    'annotations': {'title': 'User View', 'readOnlyHint': True}}
WORK = Path('/root/studio-assistant')   # where the assistants work (assistants.sh); attachments are in a folder in it
SCRIPTS = ('Script', 'LocalScript', 'ModuleScript')
MAX_SCRIPT = 1_000_000   # bytes. (UpdateSourceAsync takes more than the 200,000 Source can be set to.)
REPLACED = 'replaced-scripts'   # in WORK: the code scripts had before import_script replaced it
KEEP_REPLACED = 300
CHUNK = 60_000   # characters of old code asked for at a time
IMPORT_TOOL = {
    'name': 'import_script',
    'title': 'Import Script',
    'description': 'Copies a script file from this device into the open place, as a Script, LocalScript or ModuleScript. '
                   'Works for files the user attached (also .txt) and files in your working folder. Give the path only: '
                   'there is no need to read the file out or paste its code. A script with that name in that parent gets '
                   'the new code; otherwise it is created. Undo in Studio takes away a new script, but does not bring back '
                   'replaced code. So replaced code is first saved to a file in ' + str(WORK / REPLACED) + ', named by time and '
                   'script, and the answer says which: tell the user, and import that file to put the old code back. Ask before replacing a script the user did not mean to replace.',
    'inputSchema': {
        'type': 'object',
        'properties': {
            'file': {'type': 'string', 'description': 'Path of the file, or only the name of an attached one.'},
            'parent': {'type': 'string', 'description': 'Where it goes, for example "ServerScriptService" or '
                                                        '"StarterPlayer.StarterPlayerScripts". It has to exist.'},
            'class_name': {'type': 'string', 'enum': list(SCRIPTS),
                           'description': 'Needed for a new script, unless the file name ends in .server.luau or .client.luau.'},
            'name': {'type': 'string', 'description': 'The script\'s name. Left out: the file\'s name without its ending.'}},
        'required': ['file', 'parent']},
    'annotations': {'title': 'Import Script'}}
# Finds the script (or that there is none yet) for both steps below. OLD is how it was found: 'none', or its length and sums.
FIND_LUAU = '''
local path, name, class = %s, %s, %s
local parts = string.split((string.gsub(path, "/", ".")), ".")
if parts[1] == "game" then table.remove(parts, 1) end
local parent, i = game, 1
while i <= #parts do
	local found
	for last = #parts, i, -1 do -- (a name can have dots in it)
		local key = table.concat(parts, ".", i, last)
		found = parent:FindFirstChild(key)
		if not found and parent == game then
			local ok, service = pcall(game.GetService, game, key)
			found = ok and service or nil
		end
		if found then i = last + 1 break end
	end
	if not found then return "FAILED: there is no " .. parts[i] .. " in " .. parent:GetFullName() end
	parent = found
end
if parent == game then return "FAILED: a script needs a parent inside the game, such as ServerScriptService" end
local target
for _, child in parent:GetChildren() do
	if child.Name == name and child:IsA("LuaSourceContainer") then
		if target then return "FAILED: there is more than one script called " .. name .. " in " .. parent:GetFullName() end
		target = child
	end
end
if target and class ~= "" and target.ClassName ~= class then
	return "FAILED: " .. target:GetFullName() .. " exists already and is a " .. target.ClassName .. ", not a " .. class
end
if not target and class == "" then return "FAILED: class_name is needed for a new script" end
local editor = game:GetService("ScriptEditorService")
local function sums(text)
	local a, b = 7, 7
	for i = 1, #text do
		local byte = string.byte(text, i)
		a, b = (a * 65599 + byte) %% 2147483647, (b * 31337 + byte) %% 2147483647
	end
	return string.format("%%d %%d %%d", #text, a, b)
end
-- (what the editor shows, which can be newer than Source)
local before = target and editor:GetEditorSource(target)
local was = before and sums(before) or "none"
'''
# The old code from a byte on, in characters no step on the way changes, and no more of them than Studio answers with.
READ_LUAU = '''
local from, most = %d, %d
local part = string.gsub(string.sub(before or "", from, from + most - 1), "[^\\32-\\36\\38-\\123\\125\\126]", function(c)
	return string.format("%%%%%%02X", string.byte(c))
end)
if #part > most then part = string.gsub(string.sub(part, 1, most), "%%%%%%x?$", "") end -- (no half character at the end)
return "OLD " .. was .. "|" .. part .. "|" .. (target or parent):GetFullName() .. "|END"
'''
WRITE_LUAU = '''
local old, source = %s, %s
if was ~= old then return "FAILED: the script was changed just now, nothing was replaced. Try again" end
local made = not target
if made then
	target = Instance.new(class)
	target.Name = name
	target.Parent = parent
end
local ok, problem = pcall(function()
	editor:UpdateSourceAsync(target, function() return source end)
end)
local same = ok and editor:GetEditorSource(target) == source
if not same then
	if made then
		target:Destroy()
	elseif editor:GetEditorSource(target) ~= before then
		pcall(function() editor:UpdateSourceAsync(target, function() return before end) end)
	end
	return "FAILED: Studio did not take the code" .. (ok and "" or ": " .. tostring(problem))
end
return (made and "Created " or "Updated ") .. target.ClassName .. " " .. target:GetFullName()
'''
NO_VIEW = 'Studio has no place open, or it is still loading. Try again in a few seconds.'
CONNECT = 30   # seconds: StudioMCP.exe has only just started for the first call, and Studio has to find it
NOT_RUNNING = 'Roblox Studio is not running. Ask the user to open a place in Void Studio, then try again.'


def luau_string(text):
    """TEXT as a Luau string. (Long brackets would drop a first line break and need a level the text doesn't have.)"""
    out = text.replace('\\', '\\\\').replace('"', '\\"').replace('\n', '\\n')
    return '"%s"' % ''.join('\\%03d' % ord(c) if c < ' ' or c == '\x7f' else c for c in out)


def script_file(name):
    """The file an assistant means: a path, a file:// address, or an attachment's name. Only from its own folder: this
    must not be a way round the permission it needs to read anything else."""
    if name.startswith('file://'):
        name = urllib.parse.unquote(name[len('file://'):])
    work = WORK.resolve()
    for path in (WORK / name, WORK / 'attachments' / name):
        path = path.resolve()
        if path.is_file():
            if work not in path.parents:
                raise ValueError('Only files in %s can be imported. Copy it there first.' % WORK)
            return path
    raise ValueError('There is no file %s in %s or its attachments folder.' % (name, WORK))


def script_source(path):
    if path.stat().st_size > 2 * MAX_SCRIPT + 4:   # (UTF-16 is twice as long)
        raise ValueError('%s is too long for a script: at most %d KB.' % (path.name, MAX_SCRIPT // 1000))
    data = path.read_bytes()
    try:
        text = data.decode('utf-16' if data[:2] in (b'\xff\xfe', b'\xfe\xff') else 'utf-8-sig')
    except UnicodeDecodeError:
        text = '\0'
    if '\0' in text:
        raise ValueError('%s is not a text file.' % path.name)
    text = text.replace('\r\n', '\n').replace('\r', '\n')
    if len(text.encode()) > MAX_SCRIPT:
        raise ValueError('%s is too long for a script: at most %d KB.' % (path.name, MAX_SCRIPT // 1000))
    return text


def sums(data):
    """As in FIND_LUAU."""
    a = b = 7
    for byte in data:
        a, b = (a * 65599 + byte) % 2147483647, (b * 31337 + byte) % 2147483647
    return '%d %d %d' % (len(data), a, b)


def keep_replaced(full_name, data):
    """Saves a script's code before it is replaced. Returns the file, as import_script takes it."""
    folder = WORK / REPLACED
    folder.mkdir(parents=True, exist_ok=True)
    safe = re.sub(r'[^\w. -]', '_', full_name)[-60:].strip(' .') or 'script'
    stem = '%s %s' % (time.strftime('%Y-%m-%d %H.%M.%S'), safe)
    for n in range(1, 1000):
        path = folder / ('%s%s.luau' % (stem, '' if n == 1 else ' (%d)' % n))
        try:
            file = open(path, 'xb')
            break
        except FileExistsError:
            continue
    else:
        raise OSError('too many files called ' + stem)
    try:
        with file:
            file.write(data)
            file.flush()
            os.fsync(file.fileno())
        if path.read_bytes() != data:
            raise OSError('it was not written completely')
    except OSError:
        path.unlink(missing_ok=True)
        raise
    for old in sorted(folder.glob('*.luau'), key=lambda f: f.stat().st_mtime_ns)[:-KEEP_REPLACED]:
        if old != path:
            old.unlink(missing_ok=True)
    return '%s/%s' % (REPLACED, path.name)


class Server:
    def __init__(self, out=None, factory=StudioMCP, find=find_studio, cache=CACHE):
        self.out = out or sys.stdout
        self.write_lock = threading.Lock()
        self.studio = factory(timeout=180)   # (generating a model or a play test takes a while)
        self.find = find
        self.cache = cache
        self.tools = None

    def send(self, message):
        with self.write_lock:
            self.out.write(json.dumps(dict(message, jsonrpc='2.0')) + '\n')
            self.out.flush()

    def version(self):
        """The running Studio's version folder."""
        return self.find(os.environ.get('WINEPREFIX', '/root/prefix'))[2].parent.name

    def connect(self):
        if not self.studio.alive():
            self.studio.close()
            # Codex starts its servers without the app's variables; Studio itself has them.
            engine = self.find(os.environ.get('WINEPREFIX', '/root/prefix'))[1].get('SD_ENGINE')
            if engine:
                os.environ['SD_ENGINE'] = engine
            self.studio._start()

    def cached(self, version=None):
        try:
            data = json.loads(self.cache.read_text())
            if data['tools'] and version in (None, data['version']):
                return data['tools']
        except (OSError, ValueError, KeyError, TypeError):
            pass
        return None

    def list_tools(self):
        try:
            version = self.version()
        except StudioError:
            # Without Studio: what it had last time, so the assistant can still use them once a place is open.
            return self.cached() or []
        tools = self.cached(version)
        if tools is None:
            with self.studio.lock:
                self.connect()
                tools = self.studio._request('tools/list').get('tools', [])
            if tools:
                self.cache.parent.mkdir(parents=True, exist_ok=True)
                part = self.cache.with_suffix('.%d' % os.getpid())
                part.write_text(json.dumps({'version': version, 'tools': tools}))
                part.replace(self.cache)
        return tools

    def list_tools_quietly(self):
        try:
            self.tools = self.list_tools()
        except (OSError, StudioError):
            self.studio.close()
        return self.tools

    @staticmethod
    def without_id(tool):
        """studio_id is filled in here (there is one Studio): not required, or some assistants refuse the call."""
        schema = tool.get('inputSchema', {})
        if 'studio_id' not in schema.get('required', []):
            return tool
        return dict(tool, inputSchema=dict(schema, required=[k for k in schema['required'] if k != 'studio_id']))

    def studios(self):
        """The answer that lists the open Studio, and its IDs. Empty at first, which an assistant takes for "there is
        none" and gives up. Asked before every tool: another place can have another ID."""
        deadline = time.monotonic() + CONNECT
        while True:
            result = self.studio._request('tools/call', {'name': 'list_roblox_studios', 'arguments': {}})
            try:
                found = json.loads(self.studio._text(result))
                found = [s['id'] for s in (found.get('studios', []) if isinstance(found, dict) else found)]
            except (ValueError, KeyError, TypeError):
                found = []
            if found or time.monotonic() >= deadline:
                return result, found
            time.sleep(0.3)

    def call_tool(self, params):
        name, arguments = params.get('name'), dict(params.get('arguments') or {})
        if self.tools is None:
            self.tools = self.list_tools()
        schema = next((t.get('inputSchema', {}) for t in self.tools if t.get('name') == name), {})
        with self.studio.lock:
            try:
                self.connect()
                result, ids = self.studios()
                if not ids:   # (left running: it goes on connecting)
                    return {'content': [{'type': 'text', 'text': NOT_CONNECTED}], 'isError': True}
                if name == 'list_roblox_studios':
                    return result
                if 'studio_id' in schema.get('properties', {}) and arguments.get('studio_id') not in ids:
                    arguments['studio_id'] = ids[0]
                return self.studio._request('tools/call', {'name': name, 'arguments': arguments})
            except (OSError, StudioError):
                # Left in an unknown state (e.g. an answer that came too late): a new one for the next call.
                self.studio.close()
                raise

    def import_script(self, arguments):
        file, parent = (str(arguments.get(k) or '').strip() for k in ('file', 'parent'))
        if not file or not parent:
            raise ValueError('file and parent are needed.')
        path = script_file(file)
        source = script_source(path)
        name, kind = path.name, arguments.get('class_name') or ''
        for end in ('.luau', '.lua', '.txt'):
            if name.lower().endswith(end):
                name = name[:-len(end)]
                break
        for end, means in (('.server', 'Script'), ('.client', 'LocalScript')):
            if name.lower().endswith(end):
                name, kind = name[:-len(end)], kind or means
        if kind and kind not in SCRIPTS:
            raise ValueError('class_name is one of ' + ', '.join(SCRIPTS))
        name = str(arguments.get('name') or name)
        find = FIND_LUAU % tuple(luau_string(t) for t in (parent, name, kind))
        with self.studio.lock:   # (nothing else of this assistant in between)
            was, old, full_name = self.old_code(find)
            if old == source.encode():
                return self.said('%s already has exactly this code. Nothing was changed.' % full_name)
            saved = ''
            if old and len(old) > MAX_SCRIPT:
                raise ValueError('The code %s has now is too long to be put back later, so it was not replaced.' % full_name)
            if old and old.strip():
                try:
                    saved = keep_replaced(full_name, old)
                except OSError as error:
                    raise ValueError('The code %s has now could not be saved first (%s), so it was not replaced.' % (
                        full_name, error.strerror or error))
            text = self.edit_luau(find + WRITE_LUAU % (luau_string(was), luau_string(source)))
        text = '%s (%d lines)' % (text.strip(), source.count('\n') + 1)
        if saved:
            text += ('. The code it had before is saved in %s/%s. To put it back, call import_script with file "%s", '
                     'parent "%s" and name "%s".' % (WORK, saved, saved, parent, name))
        return self.said(text)

    @staticmethod
    def said(text):
        return {'content': [{'type': 'text', 'text': text}]}

    def edit_luau(self, code):
        result = self.call_tool({'name': 'execute_luau', 'arguments': {'datamodel_type': 'Edit', 'code': code}})
        text = ''.join(c.get('text', '') for c in result.get('content', []))
        if text.startswith('FAILED: '):
            raise ValueError(text[8:])
        if result.get('isError'):
            raise ValueError(text or 'Studio could not do this.')
        return text

    def old_code(self, find):
        """How the script was found, its code (None: there is no such script yet) and its full name."""
        data, first = b'', None
        while True:
            text = self.edit_luau(find + READ_LUAU % (len(data) + 1, CHUNK))
            found = re.fullmatch(r'OLD (none|\d+ \d+ \d+)\|([^|]*)\|(.*)\|END', text.strip(), re.S)
            if not found:
                raise ValueError('The code the script has now could not be read, so nothing was replaced. Studio said: ' + text[:200])
            was, part, full_name = found.groups()
            if was == 'none':
                return was, None, full_name
            part = urllib.parse.unquote_to_bytes(part)
            data += part
            if (first or was) != was or not part and len(data) < int(was.split()[0]):
                raise ValueError('The script was changed just now, nothing was replaced. Try again.')
            first = was
            if len(data) >= int(was.split()[0]):
                if sums(data) != was:
                    raise ValueError('The code the script has now could not be read completely, so nothing was replaced.')
                return was, data, full_name

    @staticmethod
    def user_view():
        try:
            with urllib.request.urlopen(VIEW_URL, timeout=3) as answer:
                text = answer.read().decode('utf-8', 'replace')
        except OSError:
            text = ''
        return {'content': [{'type': 'text', 'text': text or NO_VIEW}], 'isError': not text}

    def handle(self, message):
        method, params = message.get('method'), message.get('params') or {}
        if method == 'initialize':
            return {'protocolVersion': params.get('protocolVersion', '2025-06-18'), 'capabilities': {'tools': {'listChanged': True}},
                    'serverInfo': {'name': 'roblox-studio', 'version': '1'}, 'instructions': INSTRUCTIONS}
        if method == 'ping':
            return {}
        if method == 'tools/list':
            self.tools = self.list_tools()
            return {'tools': [self.without_id(t) for t in self.tools] + ([VIEW_TOOL, IMPORT_TOOL] if self.tools else [])}
        if method == 'tools/call' and params.get('name') == VIEW_TOOL['name']:
            return self.user_view()
        if method == 'tools/call':
            try:
                if params.get('name') == IMPORT_TOOL['name']:
                    return self.import_script(params.get('arguments') or {})
                return self.call_tool(params)
            except (OSError, ValueError, StudioError) as error:
                text = NOT_RUNNING if 'not running' in str(error) else str(error)
                return {'content': [{'type': 'text', 'text': text}], 'isError': True}
        raise LookupError(method)

    def answer(self, message):
        try:
            self.send({'id': message['id'], 'result': self.handle(message)})
        except LookupError:
            self.send({'id': message['id'], 'error': {'code': -32601, 'message': 'Method not found'}})
        except Exception as error:
            self.send({'id': message['id'], 'error': {'code': -32603, 'message': str(error)}})

    def watch(self):
        """StudioMCP.exe left running would keep Wine's session open after Studio has closed."""
        while True:
            time.sleep(2)
            if self.tools == [] and self.list_tools_quietly():   # asked before Studio was ever open
                self.send({'method': 'notifications/tools/list_changed'})
            if self.studio.proc and not self.studio.alive() and self.studio.lock.acquire(blocking=False):
                try:
                    self.studio.close()
                finally:
                    self.studio.lock.release()

    def run(self, lines):
        threading.Thread(target=self.watch, daemon=True).start()
        for line in lines:
            try:
                message = json.loads(line)
            except ValueError:
                continue
            if isinstance(message, dict) and 'id' in message and 'method' in message:
                # (its own thread: a ping has to be answered while a tool runs)
                threading.Thread(target=self.answer, args=(message,), daemon=True).start()
        self.studio.close()


if __name__ == '__main__':
    Server().run(sys.stdin)
