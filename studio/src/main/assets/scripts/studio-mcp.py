"""Roblox Studio's own MCP server for the AI assistants, over stdio (newline-delimited JSON-RPC).

An assistant starts this with its session and asks for the tools at once, which would keep StudioMCP.exe (50-100 MB
under FEX) running for every assistant that is open. So the tool list comes from the last time this Studio version was
asked, and StudioMCP.exe only starts for the first tool call. It ends with Studio, and starts again for the next one.
"""
import json
import os
from pathlib import Path
import sys
import threading
import time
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
    'If the user has Avatars in Studio (agent cursors) enabled, Void Studio shows a CoreGui visual cursor/avatar '
    'following the Workspace objects you inspect or edit; it is an overlay only and never an instance in Workspace.')
NOT_CONNECTED = (
    'Roblox Studio is running but has not connected yet. Wait a few seconds and try again. If it stays like this, ask the '
    'user to open a place, and to check in Roblox\'s Assistant, under Manage MCP Servers, that Studio\'s own MCP server '
    'is on.')
VIEW_URL = 'http://127.0.0.1:8791/userview'   # fill.py
VIEW_TOOL = {
    'name': 'get_user_view',
    'description': 'What the user is looking at in Roblox Studio right now, in one quick call: the selection, the open script '
                   'and cursor, the camera, what is in the middle of the view and around it, and which world direction is '
                   'forward, back, left and right for them. Use it before anything else when they say "this", "it", "here", '
                   '"forward" or "on the left", instead of a screenshot or a search.',
    'inputSchema': {'type': 'object', 'properties': {}},
    'annotations': {'readOnlyHint': True}}
NO_VIEW = 'Studio has no place open, or it is still loading. Try again in a few seconds.'
CONNECT = 30   # seconds: StudioMCP.exe has only just started for the first call, and Studio has to find it
NOT_RUNNING = 'Roblox Studio is not running. Ask the user to open a place in Void Studio, then try again.'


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
            return {'tools': [self.without_id(t) for t in self.tools] + ([VIEW_TOOL] if self.tools else [])}
        if method == 'tools/call' and params.get('name') == VIEW_TOOL['name']:
            return self.user_view()
        if method == 'tools/call':
            try:
                return self.call_tool(params)
            except (OSError, StudioError) as error:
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
