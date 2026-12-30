"""Independent Play camera channel, using WebStudio's MCP input method.

Wine hands Studio only ONE finger (the primary contact becomes the mouse; Roblox ignores
WM_POINTER), so every control except one must use its own channel:

- Play (WebStudio's method): the stick holds W/A/S/D and jump holds Space through
  user_keyboard_input; the camera turns and pinch-zooms via execute_luau in the client. The single real touch is left for the game's own GUI buttons.
- Edit: the touch plugin publishes its stick and overlay rectangles (POST /controls/layout)
  and polls GET /controls/editor for move/look/zoom; only taps and overlay touches reach Studio.

A play client cannot make HTTP requests, so in Play the game's control rectangles come back
over the MCP client connection instead.
"""
from collections import deque
import json
import math
import os
from pathlib import Path
import re
import threading
import time

from studiomcp import StudioError, StudioMCP
from nativetouch import NativeTouchBridge

INPUT_STATE = '/tmp/studio-droid-input'
# How long an idle helper thread sleeps between checks. They are woken (notify_all) by every change
# they wait for; this is only a safety net, so a finished play test doesn't wake them 14 times a second.
IDLE_WAIT = 5.0
# The app re-sends a held stick every 0.2 s, so a stick that goes quiet for MOVE_EXPIRY was let go
# (a lost release) and stops. While it is held, the editor poll re-answers every MOVE_REFRESH so the
# plugin can tell a held stick from a stale one.
# A finger's movement older than this (s) is dropped: made while Studio or the whole container stood still, it would
# all be played back at once afterwards, the camera turning by itself.
STALE_INPUT = 1.0
MOVE_EXPIRY = 0.5
MOVE_REFRESH = 0.25

# Each camera call costs ~0.6 s in a play test on a phone, so a call only adds to what a loop in the
# game applies every frame (installed by the first call, kept in _G): the turn is smooth whatever the
# call rate. Client: rotate the game camera about itself (ClassicCamera keeps orbiting from its look).
LOOK = '''local s = _G.__sdLook
if not (s and s.conn and s.conn.Connected) then
 s = { dx = 0, dy = 0, at = 0, gap = 0.3 }
 -- A call's turn plays out until just after the next call is due, at the rate that gets there: the
 -- camera keeps turning between calls instead of lurching and stopping on each one.
 function s.push(dx, dy)
  local now = os.clock()
  if s.at > 0 then s.gap = math.clamp(s.gap * 0.7 + (now - s.at) * 0.3, 0.05, 1) end
  s.at = now
  s.dx += dx; s.dy += dy
 end
 s.conn = game:GetService("RunService").RenderStepped:Connect(function(dt)
  local cam = workspace.CurrentCamera
  if not cam or cam.CameraType == Enum.CameraType.Scriptable then s.dx, s.dy = 0, 0; return end
  if math.abs(s.dx) + math.abs(s.dy) < 0.001 then return end
  local left = math.max(s.at + s.gap * 1.25 - os.clock(), dt)
  local k = math.min(1, dt / left)
  local dx, dy = s.dx * k, s.dy * k
  s.dx -= dx; s.dy -= dy
  local cf = cam.CFrame
  local pitch = math.asin(math.clamp(cf.LookVector.Y, -1, 1))
  local turn = math.clamp(pitch - math.rad(dy * 0.66), math.rad(-80), math.rad(80)) - pitch
  local dir = CFrame.Angles(0, -math.rad(dx), 0) * CFrame.fromAxisAngle(cf.RightVector, turn)
  cam.CFrame = CFrame.lookAt(cf.Position, cf.Position + dir:VectorToWorldSpace(cf.LookVector))
 end)
 _G.__sdLook = s
end
s.push(%(dx)f, %(dy)f)'''

# Once LOOK's loop is in the game, a turn is this one line (much less for Studio to take in per call).
LOOK_PUSH = '''local s = _G.__sdLook
if s and s.conn and s.conn.Connected then s.push(%(dx)f, %(dy)f) return "ok" end
return "missing"'''

# Native PlayerModule input. The play client's plugin cannot see the cloned InputContexts, so the
# app installs this once over MCP in the Client DataModel. Firing the game's own actions keeps its
# DynamicThumbstick/TouchJump textures and animations, the analog MoveAction vector, and the
# CameraRotationAction that ClassicCamera reads. No CFrame is written and nothing is redrawn.
NATIVE_BOOTSTRAP = """if _G.__sdNative then return "ok" end
-- PlayerModule's InputContexts is not always on StarterPlayer/PlayerScripts by the time MCP
-- reaches the play client (it may be reparented or unparented). InputAction instances are still
-- the live ones the game's camera/control modules use, so locate them by class and name.
local function findAction(name)
 for _, d in ipairs(game:GetDescendants()) do
  if d:IsA("InputAction") and d.Name == name then return d end
 end
end
local stickAction = findAction("ThumbstickAction")
local jumpAction = findAction("JumpAction")
local lookAction = findAction("CameraRotationAction")
if not (stickAction and jumpAction and lookAction) then return "missing" end
local function bind(action, name)
 if not action then return nil end
 local b = action:FindFirstChild(name)
 if not b then
  b = Instance.new("InputBinding")
  b.Name, b.Type, b.Parent = name, Enum.InputBindingType.Scriptable, action
 end
 return b
end
local stick = bind(stickAction, "StudioDroidStick")
local jump = bind(jumpAction, "StudioDroidJump")
local look = bind(lookAction, "StudioDroidLook")
look.Vector2Scale = Vector2.new(1, 1)
local RunService = game:GetService("RunService")
local LOOK_X, LOOK_Y = math.rad(1), math.rad(0.66)
local pending, at, gap, firing = Vector2.zero, 0, 0.05, false
local function pushLook(dx, dy)
 local now = os.clock()
 if at > 0 then gap = math.clamp(gap * 0.7 + (now - at) * 0.3, 0.016, 0.5) end
 at = now
 pending += Vector2.new(dx, dy)
end
RunService:BindToRenderStep("StudioDroidCameraInput", Enum.RenderPriority.Camera.Value - 1,
 function(dt)
  local cam = workspace.CurrentCamera
  if not cam or cam.CameraType == Enum.CameraType.Scriptable then
   pending = Vector2.zero
   if firing then look:Fire(Vector2.zero); firing = false end
   return
  end
  if pending.Magnitude < 0.01 then
   if firing then look:Fire(Vector2.zero); firing = false end
   return
  end
  local now = os.clock()
  local left = math.max(at + gap * 1.25 - now, dt)
  local k = math.min(1, dt / left)
  local step = pending * k
  pending -= step
  look:Fire(Vector2.new(step.X * LOOK_X, step.Y * LOOK_Y) / math.max(dt, 0.001))
  firing = true
 end)
_G.__sdNative = function(sx, sy, jumpDown, dx, dy)
 if stick and sx then stick:Fire(Vector2.new(sx, sy)) end
 if jump and jumpDown ~= nil then jump:Fire(jumpDown == true or jumpDown == 1) end
 if dx or dy then pushLook(dx or 0, dy or 0) end
 return "ok"
end
return "ok" """

# The injected LocalScript runs before the play client's PlayerModule settles. It may have to wait
# for the InputContexts, unlike the app's one-shot fallback.
NATIVE_BRIDGE = NATIVE_BOOTSTRAP.replace(
    """local function findAction(name)
 for _, d in ipairs(game:GetDescendants()) do
  if d:IsA("InputAction") and d.Name == name then return d end
 end
end
local stickAction = findAction("ThumbstickAction")
local jumpAction = findAction("JumpAction")
local lookAction = findAction("CameraRotationAction")
if not (stickAction and jumpAction and lookAction) then return "missing" end""",
    """local starter = game:GetService("StarterPlayer")
local module = starter:WaitForChild("PlayerModule", 30)
local contexts = module and module:WaitForChild("InputContexts", 30)
if not contexts then
 local player = game:GetService("Players").LocalPlayer
 local scripts = player and player:WaitForChild("PlayerScripts", 5)
 module = scripts and scripts:WaitForChild("PlayerModule", 5)
 contexts = module and module:WaitForChild("InputContexts", 5)
end
if not contexts then return "missing" end
local transformer = contexts:FindFirstChild("TransformerContext")
local character = contexts:FindFirstChild("CharacterContext")
local camera = contexts:FindFirstChild("CameraContext")
local stickAction = transformer and transformer:FindFirstChild("ThumbstickAction")
local jumpAction = character and character:FindFirstChild("JumpAction")
local lookAction = camera and camera:FindFirstChild("CameraRotationAction")
if not (stickAction and jumpAction and lookAction) then return "missing" end""")

# Server view: Studio's own fly camera in the server's datamodel (as in Studio's Server view: drag turns,
# the stick flies, pinch dollies). Heartbeat: a server datamodel has no RenderStepped.
SERVER_CAMERA = '''local s = _G.__sdFly
if not (s and s.conn and s.conn.Connected) then
 s = { dx = 0, dy = 0, zoom = 0, mx = 0, my = 0 }
 s.conn = game:GetService("RunService").Heartbeat:Connect(function(dt)
  local cam = workspace.CurrentCamera
  if not cam then return end
  dt = math.min(dt, 0.1)
  local k = math.min(1, dt * 16)
  local dx, dy, z = s.dx * k, s.dy * k, s.zoom * k
  s.dx -= dx; s.dy -= dy; s.zoom -= z
  local cf = cam.CFrame
  if math.abs(dx) + math.abs(dy) > 0.01 then
   local look = cf.LookVector
   local yaw = math.atan2(-look.X, -look.Z) - math.rad(dx * 0.25)
   local pitch = math.clamp(math.asin(look.Y) - math.rad(dy * 0.25), math.rad(-85), math.rad(85))
   cf = CFrame.new(cf.Position) * CFrame.fromOrientation(pitch, yaw, 0)
  end
  local step = cf.RightVector * s.mx * 40 * dt - cf.LookVector * s.my * 40 * dt + cf.LookVector * z * 30
  if step.Magnitude > 0 then cf += step end
  cam.CFrame = cf
  cam.Focus = cf * CFrame.new(0, 0, -20)
 end)
 _G.__sdFly = s
end
s.dx += %(dx)f; s.dy += %(dy)f; s.zoom += %(zoom)f; s.mx = %(mx)f; s.my = %(my)f'''

# Roblox's camera keeps its own zoom distance, so moving cam.CFrame would be undone next frame.
# Pinning the player's zoom limits to the target makes the camera module zoom there itself; the
# game's own limits come back 0.1 s after the last pinch step.
ZOOM = '''local player, cam = game:GetService("Players").LocalPlayer, workspace.CurrentCamera
local z = _G.__sdZoom
if player and not (z and z.conn and z.conn.Connected) then
 -- Like LOOK: a pinch plays out smoothly until just after the next call is due. The camera module
 -- keeps its own zoom, so the distance is pinned (min = max) while zooming, then let go.
 z = { pending = 0, at = 0, gap = 0.3, min = player.CameraMinZoomDistance, max = player.CameraMaxZoomDistance }
 function z.push(amount)
  local now = os.clock()
  if z.at > 0 then z.gap = math.clamp(z.gap * 0.7 + (now - z.at) * 0.3, 0.05, 1) end
  z.at = now
  z.pending += amount
 end
 z.conn = game:GetService("RunService").RenderStepped:Connect(function(dt)
  local c = workspace.CurrentCamera
  if not c then return end
  if math.abs(z.pending) < 0.0005 then
   if z.pinned and os.clock() - z.at > z.gap * 1.25 + 0.15 then
    player.CameraMinZoomDistance, player.CameraMaxZoomDistance = z.min, z.max
    z.pinned = false
   end
   return
  end
  local left = math.max(z.at + z.gap * 1.25 - os.clock(), dt)
  local step = z.pending * math.min(1, dt / left)
  z.pending -= step
  local distance = (c.CFrame.Position - c.Focus.Position).Magnitude
  local target = math.clamp(distance * math.exp(-step), z.min, z.max)
  z.pinned = true
  player.CameraMinZoomDistance, player.CameraMaxZoomDistance = target, target
 end)
 _G.__sdZoom = z
end
if z then z.push(%(zoom)f) end'''

LAYOUT = '''local CoreGui, Players = game:GetService("CoreGui"), game:GetService("Players")
local cam = workspace.CurrentCamera
local vs = cam and cam.ViewportSize or Vector2.new(0, 0)
local out = { string.format("%d,%d", vs.X, vs.Y) }
-- The two fixed rectangles are always present (0,0,0,0 = absent) so the app can parse
-- positions without guessing which control came first.
local function put(x, y, w, h) table.insert(out, string.format("%d,%d,%d,%d", x, y, w, h)) end
local function add(x, y, w, h)
 if w >= 8 and h >= 8 then put(x, y, w, h) end
end
local stick, jump, dynamic
local player = Players.LocalPlayer
local playerGui = player and player:FindFirstChild("PlayerGui")
-- Roblox's touch controls (PlayerModule) live in PlayerGui.TouchGui; older builds used CoreGui.
local touch = (playerGui and playerGui:FindFirstChild("TouchGui")) or CoreGui:FindFirstChild("TouchGui")
local frame = touch and touch:FindFirstChild("TouchControlFrame")
-- Leave the game's own textures visible: the app fires the PlayerModule's InputActions, so its
-- DynamicThumbstick and TouchJump draw and animate exactly as they do for a real phone touch.
if frame then
 local s = frame:FindFirstChild("ThumbstickFrame")
 if s and s.Visible then stick = s end
 local d = frame:FindFirstChild("DynamicThumbstickFrame")
 if d and d.Visible then dynamic = d end
 local j = frame:FindFirstChild("JumpButton")
 if j and j.Visible then jump = j end
end
-- No fixed stick: Roblox's dynamic one starts wherever the left half is touched.
if stick then put(stick.AbsolutePosition.X, stick.AbsolutePosition.Y, stick.AbsoluteSize.X, stick.AbsoluteSize.Y)
else put(0, vs.Y * 0.55, vs.X * 0.5, vs.Y * 0.45) end
-- Roblox's jump button is bottom right. Without one found, use TouchJump's own placement and size
-- (70 px on small screens, 120 otherwise) so the app's button sits where the game's would.
if jump then put(jump.AbsolutePosition.X, jump.AbsolutePosition.Y, jump.AbsoluteSize.X, jump.AbsoluteSize.Y)
else
 local small = math.min(vs.X, vs.Y) <= 500
 local size = small and 70 or 120
 put(vs.X - (size * 1.5 - 10), vs.Y - (small and size + 20 or size * 1.75), size, size)
end
-- Where Roblox's dynamic stick rests (its ThumbstickStart ring): the app draws its preview there.
local start = dynamic and dynamic:FindFirstChild("ThumbstickStart")
if start then
 table.insert(out, string.format("rest:%d,%d,%d,%d", start.AbsolutePosition.X + start.AbsoluteSize.X / 2,
  start.AbsolutePosition.Y + start.AbsoluteSize.Y / 2, start.AbsoluteSize.X, start.AbsoluteSize.Y))
end
-- Roblox's own buttons (top bar, chat, backpack) must keep their touches too. Only the top bar's
-- tree: all of CoreGui is thousands of objects, and scanning it each second over MCP held up the
-- camera's calls behind it on a phone ("Studio MCP did not answer in time").
local robloxGui = CoreGui:FindFirstChild("TopBarApp") or CoreGui:FindFirstChild("RobloxGui")
for _, c in robloxGui and robloxGui:GetDescendants() or {} do
 if c:IsA("GuiButton") and c.Visible and c.AbsoluteSize.X >= 8 and c.AbsoluteSize.Y >= 8 then
  add(c.AbsolutePosition.X, c.AbsolutePosition.Y, c.AbsoluteSize.X, c.AbsoluteSize.Y)
 end
end
local touchUi = CoreGui:FindFirstChild("StudioDroidTouch")
if touchUi and touchUi:IsA("ScreenGui") and touchUi.Enabled then
 for _, c in touchUi:GetDescendants() do
  if (c:IsA("GuiButton") or c:IsA("ScrollingFrame")) and c.Name ~= "CameraNavigation"
   and c.AbsoluteSize.X >= 8 and c.AbsoluteSize.Y >= 8 and c.AbsoluteSize.X * c.AbsoluteSize.Y < vs.X * vs.Y * 0.5 then
   local shown, at = true, c
   while at and at ~= touchUi do
    if at:IsA("GuiObject") and not at.Visible then shown = false; break end
    at = at.Parent
   end
   if shown then add(c.AbsolutePosition.X, c.AbsolutePosition.Y, c.AbsoluteSize.X, c.AbsoluteSize.Y) end
  end
 end
end
local gui = playerGui
local count = 0
if gui then
 for _, c in gui:GetDescendants() do
  if count >= 120 then break end
  if c:IsA("GuiButton") and c.Visible then
   add(c.AbsolutePosition.X, c.AbsolutePosition.Y, c.AbsoluteSize.X, c.AbsoluteSize.Y)
   count += 1
  end
 end
end
return table.concat(out, ";")'''


def panel_call(cmd):
    """Luau for the touch plugin in a play test's DM (StudioDroidTouch _G.__sdPlay)."""
    # (view FX FY FW FH: the part of the Server view's surface the app shows, fill.py server_visible; act:NAME, parts
    # and insertobject: the app's Home ribbon, on the side on screen; tapat/addselect: Server viewport selection)
    if not re.fullmatch(r'(showui|hideui|parts|insertobject|tab:[a-z]+|tool:[a-z]+|act:[a-z0-9]+( [a-z]+ [-+a-z]+)?'
                        r'|act:pick [a-z]+( [A-Za-z0-9%]{1,600})?'
                        r'|view( [0-9]+\.[0-9]+){4}|(tapat|addselect)( [0-9]+(\.[0-9]+)?){2}'
                        r'|hdrag( [0-9]+(\.[0-9]+)?){2}( -?[0-9]+(\.[0-9]+)?){2} (begin|move|end))', cmd):
        raise ValueError('invalid panel command')
    return 'return _G.__sdPlay and _G.__sdPlay("%s") or "no plugin"' % cmd


def numbers(value, count, bound):
    if not isinstance(value, list) or len(value) != count:
        raise ValueError('invalid input vector')
    result = [float(v) for v in value]
    if not all(math.isfinite(v) and abs(v) <= bound for v in result):
        raise ValueError('input out of range')
    return result


def movement_keys(move, jump):
    """WebStudio's eight-way stick, for the fallback where the app sends keys instead."""
    x, y = move
    keys = {'Space'} if jump else set()
    if math.hypot(x, y) > 0.1:   # the app already applies PlayerModule's dead zone
        angle = math.degrees(math.atan2(-y, x))
        if 22.5 < angle < 157.5:
            keys.add('W')
        if -157.5 < angle < -22.5:
            keys.add('S')
        if abs(angle) > 112.5:
            keys.add('A')
        if abs(angle) < 67.5:
            keys.add('D')
    return keys


def parse_layout(text):
    """'W,H;x,y,w,h;x,y,w,h;...' from LAYOUT into screen, stick, jump and blocks; a 'rest:cx,cy,w,h'
    part (the dynamic stick's resting ring) is set aside: parse_rest."""
    parts = [p for p in str(text).strip().split(';') if p and not p.startswith('rest:')]
    if not parts:
        raise ValueError('empty layout')
    values = [[float(n) for n in part.split(',')] for part in parts]
    if len(values[0]) != 2 or len(values) < 3:
        raise ValueError('invalid layout')
    screen = values[0]
    if min(screen) <= 0:
        raise ValueError('invalid screen')
    rects = values[1:]
    if any(len(r) != 4 for r in rects):
        raise ValueError('invalid rectangle')
    return screen, rects[0], rects[1], rects[2:]


def parse_rest(text):
    """The dynamic stick's resting ring from LAYOUT, [cx, cy, w, h], or None."""
    for part in str(text).strip().split(';'):
        if part.startswith('rest:'):
            values = [float(n) for n in part[5:].split(',')]
            if len(values) == 4 and all(math.isfinite(v) for v in values):
                return values
    return None


class Controls:
    def __init__(self, path=INPUT_STATE, factory=StudioMCP, threads=True):
        self.path = Path(path)
        self.factory = factory
        self.threads = threads
        self.cv = threading.Condition(threading.RLock())
        self.mode = 'edit'
        self.probe_after = self.client_layout_at = 0.0
        self.layout = {}
        self.server_layout = {}
        self.session = 'edit-0'
        self.move = [0.0, 0.0]
        self.move_at = 0.0
        self.look_at = 0.0          # the last camera turn from the app (the layout probe waits for it)
        self.move_seq = self.move_sent = 0   # move changes, and the last one the editor poll answered
        self.server_move_sent = 0
        self.server_redraw_sent = 0
        self.server_polled = 0.0    # when the Server plugin last polled /controls/server over HTTP
        self.jump = False
        # The stick finger's viewport position, not the normalized vector: the game's own
        # ThumbstickAction takes a position and its DynamicThumbstick does the dead zone, the
        # analog vector and the native knob/dots.
        self.stick = [0.0, 0.0]
        self.stick_active = False
        self.stick_seq = 0
        self.sent_stick_seq = -1
        self.sent_jump = None
        self.native_ready = False
        self.native_stop = False
        self.native_attempted = False
        self.native_retry_at = 0.0
        self.dx = self.dy = self.zoom = 0.0
        self.last_input = 0.0
        self.wanted = set()
        self.key_queue = deque()
        self.keys_ready = self.camera_ready = False
        self.started = False
        self._studio = None
        self._studio_lock = threading.Lock()
        self.last_report = None
        self.error = ''
        self._plays = 0
        self.view = 'Client'        # the side of a play test on screen (Client/Server tab)
        self.panel_queue = deque()  # (session, command) for the plugin in that side's DM
        self.paused = False
        self.touch = NativeTouchBridge(state_dir=self.path.parent, on_change=self._touch_changed)
        self._diag_path = self.path.parent / 'studio-droid-control-diag.json'
        self._diag_at = 0.0
        self._diag = {
            'submit_ok': 0, 'submit_409': 0, 'look_in': 0, 'move_in': 0,
            'editor_out': 0, 'editor_look_out': 0, 'expiries': 0, 'redraws': 0,
            'ws_open': 0, 'ws_close': 0, 'ws_send_fail': 0, 'layout_pub': 0,
        }
        self._plugin_diag = {}

    _PLUGIN_DIAG_KEYS = (
        'dev_switches', 'dev_restores', 'cam_jumps', 'cam_sky_jumps',
        'cam_swaps', 'cam_last_jump_pitch', 'cam_last_jump_cfg',
        'look_applied', 'stick_applied', 'ws_msgs', 'http_polls',
        'redraws', 'hb_ticks',
    )

    def _write_diag_locked(self, force=False):
        now = time.monotonic()
        if not force and now - self._diag_at < 1.0:
            return
        self._diag_at = now
        payload = {'bridge': dict(self._diag), 'plugin': dict(self._plugin_diag), 'ts': int(time.time())}
        try:
            self._diag_path.parent.mkdir(parents=True, exist_ok=True)
            part = self._diag_path.with_suffix('.part')
            part.write_text(json.dumps(payload))
            os.replace(part, self._diag_path)
        except OSError:
            pass

    def note_ws_event(self, kind):
        key = {'open': 'ws_open', 'close': 'ws_close', 'send_fail': 'ws_send_fail'}.get(kind)
        if not key:
            return
        with self.cv:
            self._diag[key] += 1
            self._write_diag_locked(force=(kind != 'open'))

    def note_plugin_diag(self, body):
        if not isinstance(body, dict):
            return
        clean = {}
        for k in self._PLUGIN_DIAG_KEYS:
            v = body.get(k)
            if isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v):
                clean[k] = max(-1000, min(999999999, int(v)))
        if not clean:
            return
        with self.cv:
            self._plugin_diag.update(clean)
            self._write_diag_locked(force=True)

    def _touch_changed(self):
        with self.cv:
            self._report()

    def _configure_touch(self):
        if self.threads:
            self.touch.configure(self.session, self.mode == 'play' and self.view == 'Client' and not self.paused)

    def set_paused(self, paused):
        with self.cv:
            self.paused = bool(paused)
            self._configure_touch()
            self._report()

    def connection(self):
        """One Studio MCP proxy for every channel. Four proxies meant four FEX/Rust
        processes and the Assistant plugin answered only one of them; input and layout then
        timed out while the others were starting."""
        with self._studio_lock:
            if self._studio is None:
                self._studio = self.factory()
                self._studio.timeout = max(20, self._studio.timeout)
            return self._studio

    def panel(self, cmd):
        """The app's tabs/tools/Tools button during a play test, for the side on screen."""
        call = panel_call(cmd)
        with self.cv:
            if self.mode != 'play':
                return False
            if len(self.panel_queue) >= 16:
                self.panel_queue.popleft()
            self.panel_queue.append((self.session, self.view, call))
            self.cv.notify_all()
            return True

    def set_view(self, view):
        with self.cv:
            self.view = 'Server' if view == 'server' else 'Client'
            self._configure_touch()
            # Let go of held keys when the character is no longer the one being moved.
            # A turn or pinch still queued belongs to the side that was on screen.
            self.dx = self.dy = self.zoom = 0.0
            self.move = [0.0, 0.0]
            self.move_seq += 1
            if self.view == 'Server':
                self.jump = False
                self.native_stop = True
                if self.wanted:
                    self.wanted = set()
                    self.key_queue.append((self.session, set()))
            self._report()
            self.cv.notify_all()

    def _panels(self):
        connection = self.connection()
        while True:
            with self.cv:
                item = self.panel_queue.popleft() if self.panel_queue else None
                session = self.session
                if item is None:
                    self.cv.wait(IDLE_WAIT)   # panel() notifies
                    continue
            if item[0] != session:
                continue
            try:
                print('[studio-droid] panel %s: %s' % (item[1], connection.luau(item[2], item[1])), flush=True)
            except StudioError as error:
                print('[studio-droid] panel %s failed: %s' % (item[1], error), flush=True)

    def _reset(self):
        self.move, self.jump = [0.0, 0.0], False
        self.stick, self.stick_active = [0.0, 0.0], False
        self.stick_seq += 1
        self.sent_stick_seq, self.sent_jump = -1, None
        self.native_ready = False
        self.native_stop = False
        self.native_attempted = False
        self.native_retry_at = 0.0
        self.move_seq += 1
        self.dx = self.dy = self.zoom = 0.0
        self.wanted = set()
        self.key_queue.clear()
        self.key_queue.append((self.session, set()))

    def mode_changed(self, playing, client_ready=True):
        mode = 'play' if playing else 'edit'
        with self.cv:
            if self.mode == mode:
                if client_ready and self.probe_after:
                    self.probe_after = 0.0
                    self.cv.notify_all()
                self._configure_touch()
                return
            self.mode, self.layout, self.server_layout = mode, {}, {}
            # The Client plugin pushes its layout over the bridge. Avoid launching
            # StudioMCP against a client still loading. Bound the wait if the
            # character-ready signal never arrives.
            self.probe_after = time.monotonic() + 8 if playing and not client_ready else 0.0
            self.client_layout_at = 0.0
            self.server_polled = 0.0
            self.session = '%s-%d-%d' % (mode, time.time(), self._plays)
            if playing:
                self._plays += 1
            self.keys_ready = self.camera_ready = False
            self.view = 'Client'
            self.paused = False
            self.panel_queue.clear()
            self._reset()
            self._configure_touch()
            self._report()
            # Once: the threads park between play sessions and pick up the next one by themselves.
            # Starting them per session left every earlier set running too, each with its own
            # StudioMCP.exe (50-100 MB under FEX) and all popping the same key queue.
            if playing and self.threads and not self.started:
                self.started = True
                threads = [(self._probe, 'studio layout'), (self._server_camera, 'studio server camera')]
                if not getattr(self, '_panels_started', False):
                    self._panels_started = True
                    threads.append((self._panels, 'studio panels'))
                for target, name in threads:
                    threading.Thread(target=target, daemon=True, name=name).start()
            self.cv.notify_all()

    def publish(self, body, *, probe_started=None):
        is_server = body.get('mode') == 'server'
        if is_server:
            if self.mode != 'play':
                return
        elif body.get('mode') != self.mode:
            return
        if body.get('session') and body['session'] != self.session:
            return   # An old MCP probe must not publish into the next play client's coordinate space.
        screen = numbers(body.get('screen'), 2, 16384)
        if min(screen) <= 0 or not self.session:
            raise ValueError('invalid layout')
        layout = {'screen': screen, 'camera': body.get('camera') is True,
                  'scale': max(0.01, min(20.0, float(body.get('scale', 1)))),
                  'stick': numbers(body.get('stick', [0, 0, 0, 0]), 4, 32768),
                  'jump': numbers(body.get('jump', [0, 0, 0, 0]), 4, 32768),
                  'blocks': [numbers(r, 4, 32768) for r in (body.get('blocks') or [])[:128]],
                  # 3D handles (Studio's transform handles and other plugins'): a finger starting on one is the mouse.
                  'grips': [numbers(r, 4, 32768) for r in (body.get('grips') or [])[:96]]}
        if is_server:
            layout['server'] = True
        if self.mode == 'play' and isinstance(body.get('tool'), str) and re.fullmatch(r'[a-z]{0,16}', body['tool']):
            layout['tool'] = body['tool']   # active transform tool in Play (for hdrag / tool routing)
        if body.get('menu') is True:
            layout['menu'] = True
        if body.get('sel') is True:
            layout['sel'] = True
        if body.get('terrain') is True:
            layout['terrain'] = True   # a Terrain Editor brush is active: one finger draws, two turn the camera
        if body.get('rest'):
            layout['rest'] = numbers(body['rest'], 4, 32768)
        if not math.isfinite(layout['scale']):
            raise ValueError('invalid layout scale')
        with self.cv:
            if probe_started is not None and (self.session != body.get('session') or
                                              self.client_layout_at > probe_started):
                return  # A newer plugin layout includes menus and tool grips the probe lacks.
            if is_server:
                self.server_layout = layout
            else:
                if self.mode == 'play' and probe_started is None and layout['camera']:
                    self.client_layout_at = time.monotonic()
                self.layout = layout
            self._diag['layout_pub'] += 1
            self._report()
            self._write_diag_locked()
            self.cv.notify_all()

    def _active_layout(self):
        if self.mode == 'play' and self.view == 'Server' and self.server_layout:
            return self.server_layout
        return self.layout

    def ready(self):
        # Play input is the raw touch stream now; the layout probe is the only MCP work it needs.
        # Gating on the old key/camera channels made a single MCP timeout disable all touch.
        return bool(self.session and self._active_layout().get('camera'))

    def _report(self):
        report = json.dumps(dict(self._active_layout(), mode=self.mode, view=self.view, session=self.session,
                                 ready=self.ready(), error=self.error, nativeTouch=self.touch.profile()))
        if report == self.last_report:
            return
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            part = self.path.with_suffix('.part')
            part.write_text(report)
            os.replace(part, self.path)
            self.last_report = report
        except OSError as error:
            print('[studio-droid] input profile: ' + str(error), flush=True)

    def submit(self, body):
        # Validate before the readiness gate: malformed input is a client bug and
        # should never be silently dropped or reach Studio.
        move = numbers(body['move'], 2, 1.01) if 'move' in body else None
        look = numbers(body['look'], 2, 2000) if 'look' in body else None
        zoom = float(body['zoom']) if 'zoom' in body else None
        if zoom is not None and (not math.isfinite(zoom) or abs(zoom) > 4):
            raise ValueError('invalid zoom')
        stick = None
        if 'stick' in body:
            value = body['stick']
            if not isinstance(value, list) or len(value) != 3 or not isinstance(value[2], bool):
                raise ValueError('invalid stick')
            stick = (numbers(value[:2], 2, 32768), value[2])
        at = body.get('at')
        if isinstance(at, (int, float)) and time.time() - at / 1000 > STALE_INPUT:
            look = zoom = None
        with self.cv:
            if body.get('session') != self.session or not self.ready():
                self._diag['submit_409'] += 1
                self._write_diag_locked()
                return False
            self._diag['submit_ok'] += 1
            self.last_input = time.monotonic()
            if move is not None:
                if move != self.move:
                    self.move_seq += 1
                    self._diag['move_in'] += 1
                self.move, self.move_at = move, self.last_input
                self.jump = body.get('jump') is True and self.mode == 'play'
                # The native PlayerModule actions are the primary path; keys remain a fallback for
                # a play client whose InputContexts are unavailable.
                want = movement_keys(self.move, self.jump) if (self.mode == 'play' and self.view == 'Client'
                                                               and not self.native_ready) else set()
                if want != self.wanted:
                    if len(self.key_queue) >= 64:
                        self.key_queue.clear()
                        self.key_queue.append((self.session, set()))
                    self.key_queue.append((self.session, want))
                    self.wanted = want
            if stick is not None:
                (sx, sy), active = stick
                if sx != self.stick[0] or sy != self.stick[1] or active != self.stick_active:
                    self.stick_seq += 1
                self.stick, self.stick_active = [sx, sy], active
            if look is not None:
                self.look_at = time.monotonic()
                self.dx += look[0]
                self.dy += look[1]
                if look[0] or look[1]:
                    self._diag['look_in'] += 1
            if zoom is not None:
                self.zoom = max(-4.0, min(4.0, self.zoom + zoom))
            self._write_diag_locked()
            self.cv.notify_all()
            return True

    def _expire(self):
        now = time.monotonic()
        if self.stick_active and now - self.move_at > MOVE_EXPIRY:
            self.stick_active = False
            self.stick_seq += 1
        if any(self.move) and now - self.move_at > MOVE_EXPIRY:
            self._diag['expiries'] += 1
            self._write_diag_locked(force=True)
            self.move = [0.0, 0.0]
            self.move_seq += 1
            want = movement_keys(self.move, self.jump) if (self.wanted and not self.native_ready) else set()
            if want != self.wanted:
                self.wanted = want
                self.key_queue.append((self.session, want))
        if self.last_input and now - self.last_input > 1:
            if any(self.move) or self.dx or self.dy or self.zoom:
                self._diag['expiries'] += 1
            if any(self.move):
                self.move_seq += 1
            self.move, self.jump = [0.0, 0.0], False
            self.stick, self.stick_active = [0.0, 0.0], False
            self.stick_seq += 1
            self.dx = self.dy = self.zoom = 0.0
            if self.wanted:
                self.wanted = set()
                self.key_queue.append((self.session, set()))

    def redraw(self):
        """The 3D view drawn again soon (the touch plugin nudges the camera): a plugin panel dragged over it
        left it black where it had been, with no compositor to keep what was under the panel."""
        with self.cv:
            self.redraw_seq = getattr(self, 'redraw_seq', 0) + 1
            self._diag['redraws'] += 1
            self._write_diag_locked()
            self.cv.notify_all()

    def editor(self, wait=0.0):
        """The edit-mode stick/look/zoom since the last call. With wait, block up to that many
        seconds until there is some (a long poll: no requests while nothing moves). A stick change
        (the release above all) is answered at once; a held, unchanged stick every MOVE_REFRESH."""
        with self.cv:
            now = time.monotonic()
            deadline, refresh = now + wait, now + min(wait, MOVE_REFRESH)
            while True:
                self._expire()
                now = time.monotonic()
                held = any(self.move)
                redraw = getattr(self, 'redraw_seq', 0) != getattr(self, 'redraw_sent', 0)
                pending = (self.dx or self.dy or self.zoom or self.move_seq != self.move_sent
                           or (held and now >= refresh) or redraw)
                left = deadline - now
                if pending or left <= 0 or self.mode != 'edit':
                    break
                if held:   # wake for the refresh, or when the stick goes quiet and expires
                    left = min(left, refresh - now, self.move_at + MOVE_EXPIRY - now + 0.01)
                self.cv.wait(max(0.001, left))
            self.move_sent = self.move_seq
            self.redraw_sent = getattr(self, 'redraw_seq', 0)
            if self.mode != 'edit':
                return {'move': [0, 0], 'look': [0, 0], 'zoom': 0}
            result = {'move': self.move, 'look': [self.dx, self.dy], 'zoom': self.zoom}
            if redraw:
                result['redraw'] = True
            if self.dx or self.dy:
                self._diag['editor_look_out'] += 1
            if self.dx or self.dy or self.zoom or redraw or any(self.move):
                self._diag['editor_out'] += 1
                self._write_diag_locked()
            self.dx = self.dy = self.zoom = 0.0
            return result

    def server(self, wait=0.0):
        """The play-test Server view's stick/look/zoom since the last call (long poll over HTTP, no MCP needed)."""
        with self.cv:
            now = time.monotonic()
            self.server_polled = now
            deadline, refresh = now + wait, now + min(wait, MOVE_REFRESH)
            while True:
                self._expire()
                now = time.monotonic()
                self.server_polled = now
                active = self.mode == 'play' and self.view == 'Server'
                held = active and any(self.move)
                redraw = active and getattr(self, 'redraw_seq', 0) != self.server_redraw_sent
                pending = active and (self.dx or self.dy or self.zoom or self.move_seq != self.server_move_sent
                                      or (held and now >= refresh) or redraw)
                left = deadline - now
                if pending or left <= 0 or not active:
                    break
                if held:
                    left = min(left, refresh - now, self.move_at + MOVE_EXPIRY - now + 0.01)
                self.cv.wait(max(0.001, left))
            self.server_move_sent = self.move_seq
            self.server_redraw_sent = getattr(self, 'redraw_seq', 0)
            if self.mode != 'play' or self.view != 'Server':
                return {'move': [0, 0], 'look': [0, 0], 'zoom': 0}
            result = {'move': list(self.move), 'look': [self.dx, self.dy], 'zoom': self.zoom}
            if redraw:
                result['redraw'] = True
            if self.dx or self.dy:
                self._diag['editor_look_out'] += 1
            if self.dx or self.dy or self.zoom or redraw or any(self.move):
                self._diag['editor_out'] += 1
                self._write_diag_locked()
            self.dx = self.dy = self.zoom = 0.0
            return result

    def _probe(self):
        connection, probes = self.connection(), 0
        while True:
            with self.cv:
                if self.mode != 'play' or not self.session:
                    self.cv.wait(IDLE_WAIT)
                    continue
                session = self.session
                # A fresh push already has the controls. Leave a periodic
                # fallback for games where the plugin stops publishing.
                deadline = max(self.probe_after, self.client_layout_at + 30 if self.client_layout_at else 0)
                delay = deadline - time.monotonic()
                if delay > 0:
                    self.cv.wait(delay)
                    continue
            try:
                started = time.monotonic()
                text = connection.luau(LAYOUT)
                screen, stick, jump, blocks = parse_layout(text)
                rest = parse_rest(text)
                probes += 1
                took = time.monotonic() - started
                if took > 0.5:
                    print('[studio-droid] controls: layout probe %.2fs' % took, flush=True)
                self.publish(dict({'mode': 'play', 'session': session, 'screen': screen, 'scale': 1,
                                   'camera': True, 'stick': stick, 'jump': jump, 'blocks': blocks},
                                  **({'rest': rest} if rest else {})), probe_started=started)
                with self.cv:
                    self.error = ''
                    self._report()
            except (StudioError, ValueError) as error:
                with self.cv:
                    self.error = str(error)
                    self._report()
                time.sleep(0.5)
            with self.cv:
                # Quick at first (the game's controls appear as it loads), then rarely: every probe
                # is a Luau call that the camera's calls wait behind. A real deadline: every submit(),
                # panel() and publish() notifies this condition, and each wake used to probe again.
                deadline = time.monotonic() + (1.0 if probes < 6 else 10.0)
                while self.mode == 'play' and self.session == session:
                    left = deadline - time.monotonic()
                    if left <= 0:
                        break
                    self.cv.wait(left)
                if not (self.mode == 'play' and self.session == session):
                    probes = 0
                # Not while the camera is turning: its calls would wait behind this one (~1 s).
                while self.mode == 'play' and time.monotonic() - self.look_at < 1.5:
                    self.cv.wait(0.5)

    def _server_camera(self):
        """A play test's Server view: the app's stick, drag and pinch fly Studio's camera in the server's
        datamodel (SERVER_CAMERA). The Client view needs none of this: its fingers are the game's own
        touches. This is the only user of the stick and look channels in Play, so it has its own thread
        instead of the old _camera one, which also drove the client."""
        connection, sent_move, flying = self.connection(), [0.0, 0.0], ''
        while True:
            with self.cv:
                session = self.session
                http_server = time.monotonic() - self.server_polled < 5.0
                active = self.mode == 'play' and bool(session) and self.view == 'Server' and not http_server
                if active:
                    self._expire()   # a lost release must not keep the camera flying
                    dx, dy, zoom, move = self.dx, self.dy, self.zoom, list(self.move)
                    if not (dx or dy or zoom or move != sent_move):
                        self.cv.wait(0.05)
                        continue
                    self.dx = self.dy = self.zoom = 0.0
                    # The layout probe shares this connection: keep it out of the way while flying.
                    self.look_at = time.monotonic()
                else:
                    # Left the Server view with the stick held: stop the camera it was flying.
                    stop = flying == session and self.mode == 'play' and any(sent_move)
                    sent_move = [0.0, 0.0]
                    if not stop:
                        flying = ''
                        self.cv.wait(IDLE_WAIT)   # set_view() and a play test starting notify
                        continue
                    dx = dy = zoom = 0.0
                    move = [0.0, 0.0]
            try:
                connection.luau(SERVER_CAMERA % {'dx': max(-2000, min(2000, dx)), 'dy': max(-2000, min(2000, dy)),
                                                 'zoom': max(-4.0, min(4.0, zoom)), 'mx': move[0], 'my': move[1]},
                                'Server')
                sent_move, flying = move, session
            except StudioError as error:
                print('[studio-droid] controls: server camera failed: %s' % error, flush=True)
                flying = ''
                time.sleep(0.25)

    def _keys(self):
        connection, held = self.connection(), set()
        while True:
            with self.cv:
                self._expire()
                active, session = self.mode == 'play' and bool(self.session), self.session
                item = self.key_queue.popleft() if self.key_queue else None
                native = self.native_ready
                if not active:
                    self.keys_ready = False
                elif native:
                    self.key_queue.clear()
            if not active:
                held = set()
                with self.cv:
                    self.cv.wait(0.2)
                continue
            try:
                if not self.keys_ready:
                    connection.call('get_studio_state')
                    with self.cv:
                        self.keys_ready = self.mode == 'play' and self.session == session
                        self.error = ''
                        self._report()
                if native:
                    if held:   # native input took over: release the fallback keys
                        connection.call('user_keyboard_input', {'datamodel_type': 'Client',
                            'actions': [{'action': 'keyUp', 'key_code': k} for k in sorted(held)]})
                        held = set()
                elif item and item[0] == session:
                    want = item[1]
                    actions = [{'action': 'keyUp', 'key_code': k} for k in sorted(held - want)]
                    actions += [{'action': 'keyDown', 'key_code': k} for k in sorted(want - held)]
                    if actions:
                        connection.call('user_keyboard_input', {'datamodel_type': 'Client', 'actions': actions})
                    held = want
            except StudioError as error:
                print('[studio-droid] controls: keys failed: %s' % error, flush=True)
                with self.cv:
                    self.keys_ready, self.error = False, str(error)
                    self._report()
                time.sleep(0.25)
            with self.cv:
                if not self.key_queue:
                    self.cv.wait(0.1)

    def _camera(self):
        connection, server_move = self.connection(), [0.0, 0.0]
        sent_stick_seq, sent_jump, stopped = -1, None, False
        while True:
            with self.cv:
                active, session = self.mode == 'play' and bool(self.session), self.session
                dx, dy, zoom, view = self.dx, self.dy, self.zoom, self.view
                move = list(self.move)
                stick, stick_active = list(self.stick), self.stick_active
                stick_seq, jump, stop = self.stick_seq, self.jump, self.native_stop
                if active:
                    self.dx = self.dy = self.zoom = 0.0
                if not active:
                    self.camera_ready = False
            if not active:
                sent_stick_seq, sent_jump, stopped = -1, None, False
                with self.cv:
                    self.cv.wait(0.2)
                continue
            try:
                if not self.camera_ready:
                    connection.luau('return "input ready"')
                    with self.cv:
                        self.camera_ready = self.mode == 'play' and self.session == session
                        self.error = ''
                        self._report()
                now = time.monotonic()
                if not self.native_ready and (not self.native_attempted or now >= self.native_retry_at):
                    self.native_attempted = True
                    self.native_retry_at = now + 10.0
                    if connection.luau(NATIVE_BOOTSTRAP).strip() == 'ok':
                        with self.cv:
                            self.native_ready = True
                        print('[studio-droid] native PlayerModule input ready', flush=True)
                    else:
                        print('[studio-droid] native PlayerModule input unavailable; using keys', flush=True)
                started = time.monotonic()
                dx, dy = max(-2000, min(2000, dx)), max(-2000, min(2000, dy))
                if view == 'Server':
                    # The server has no touch PlayerModule. Stop any native client input, then fly
                    # the server's camera with the app's stick.
                    if not stopped:
                        connection.luau('return _G.__sdNative and _G.__sdNative(-1,-1,false,0,0) or "missing"')
                        stopped = True
                    if dx or dy or zoom or move != server_move:
                        connection.luau(SERVER_CAMERA % {'dx': dx, 'dy': dy, 'zoom': max(-4.0, min(4.0, zoom)),
                                                         'mx': move[0], 'my': move[1]}, 'Server')
                        server_move = move
                else:
                    if stop:
                        with self.cv: self.native_stop = False
                        stopped = False
                    changed = dx or dy or zoom or stick_seq != sent_stick_seq or jump != sent_jump
                    if changed:
                        sx, sy = (stick[0], stick[1]) if stick_active else (-1.0, -1.0)
                        code = ('return _G.__sdNative and _G.__sdNative(%.3f,%.3f,%s,%.3f,%.3f) or "missing"'
                                % (sx, sy, 'true' if jump else 'false', dx, dy))
                        if connection.luau(code).strip() == 'ok':
                            with self.cv:
                                self.native_ready = True
                            sent_stick_seq, sent_jump = stick_seq, jump
                        else:
                            with self.cv:
                                self.native_ready = False
                            # A play client without InputContexts (an old plugin): keep the old
                            # camera and the keyboard fallback.
                            if (dx or dy) and connection.luau(LOOK_PUSH % {'dx': dx, 'dy': dy}).strip() != 'ok':
                                connection.luau(LOOK % {'dx': dx, 'dy': dy})
                    if zoom:
                        connection.luau(ZOOM % {'zoom': max(-4.0, min(4.0, zoom))})
                took = time.monotonic() - started
                if took > 0.4:
                    print('[studio-droid] controls: camera call %.2fs (look %.0f,%.0f zoom %.2f)' % (took, dx, dy, zoom), flush=True)
            except StudioError as error:
                print('[studio-droid] controls: camera failed: %s' % error, flush=True)
                with self.cv:
                    self.camera_ready, self.error = False, str(error)
                    self._report()
                time.sleep(0.25)
            with self.cv:
                if not (self.dx or self.dy or self.zoom or self.stick_seq != sent_stick_seq
                        or self.jump != sent_jump or self.native_stop
                        or (self.view == 'Server' and list(self.move) != server_move)):
                    self.cv.wait(0.05)
