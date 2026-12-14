--!nocheck
-- Void-Studio: Moon Animator 2 and Eclipse Animator mobile layout and touch controls.
--
-- In the app's mobile mode:
--   - Moon Animator 2 and Eclipse Animator's timeline windows are docked cleanly at the top (~36% default in portrait,
--     freely resizable shorter or taller down to ~16% via the window's bottom edge, leaving the 3D view clear for the rig).
--   - A slim vertical column of 5 square icon-only buttons sits flush on the right edge (leaving ~90% of screen width for
--     the timeline): Play/Pause, Step Forward (+1 / double-click +5 / hold), Step Back (-1 / double-click -5 / hold),
--     Increment snap toggle, and Rotate/Move mode toggle—styled natively to match the active plugin's live theme.
--   - Fixed 112% text/UI scale keeps both animators crisp and legible without extra font-scale buttons.
--   - Eclipse Animator's Home/Setup screen (Primary) is also fitted cleanly inside the phone viewport so its
--     New Animation / Projects / Animations columns never clip off the right edge.
--   - Sub-windows, modals and dropdown menus of both animators are kept on-screen and scaled legibly.
--   - Neither plugin is modified: Moon is driven via _G.MoonGlobal + _G.set_play + CursorInfo; Eclipse via
--     CoreGui.EclipseAnimatorAPI + its live _EclipseAnimator_Axis / _EclipseAnimator_DragGuides state and
--     fill.py /key/ctrl/down|up while an Eclipse gizmo drag is active.
--   - Leaving mobile mode or closing the animator restores every changed window, scale and text size.
if game:GetService("RunService"):IsRunning() then
	return
end

local CoreGui = game:GetService("CoreGui")
local PluginGuiService = game:GetService("PluginGuiService")
local UIS = game:GetService("UserInputService")
local Http = game:GetService("HttpService")
local RunService = game:GetService("RunService")

local plugin = plugin -- may be nil when live-tested via execute_luau

-- Clean up any earlier instance (supports live reload during testing).
if _G.__sdAnimatorsCleanup then
	pcall(_G.__sdAnimatorsCleanup)
end
local staleBar = CoreGui:FindFirstChild("StudioDroidAnimatorBar")
if staleBar then
	staleBar:Destroy()
end

local DEFAULT_SHARE = 0.36    -- default top height fraction (portrait; drag bottom edge shorter or taller)
local MIN_SHARE, MAX_SHARE = 0.14, 0.56
local MIN_DOCK_H = 160        -- lowest safe timeline height so tracks & 5 square buttons remain usable
local LANDSCAPE_MIN_H = 172   -- comfortable default floor in short landscape viewports
local TEXT_FACTOR = 1.12      -- optimal 112% mobile readability scale
local DOUBLE_TAP_WINDOW = 0.36
local BTN_MIN_DP, BTN_MAX_DP = 17, 34

local userShare = DEFAULT_SHARE
if plugin then
	local ok, v = pcall(function() return tonumber(plugin:GetSetting("share2")) end)
	if ok and v then userShare = math.clamp(v, MIN_SHARE, MAX_SHARE) end
end
local alive = true
local fixMoonSelBox -- (Moon's box select under the window's UIScale; below)
local watchMoonTargets -- (below)

local ICONS = {
	play = "rbxasset://studio_svg_textures/Lua/AnimationEditor/Dark/Standard/Preview@2x.png",
	pause = "rbxasset://studio_svg_textures/Shared/Ribbon/Dark/Standard/RibbonPauseSmall@2x.png",
	forward = "rbxasset://studio_svg_textures/Lua/AnimationEditor/Dark/Standard/MoveToTheNext@2x.png",
	back = "rbxasset://studio_svg_textures/Lua/AnimationEditor/Dark/Standard/MoveToThePrevious@2x.png",
	increment = "rbxasset://studio_svg_textures/Lua/MaterialPicker/Dark/Standard/Grid@2x.png",
	move = "rbxasset://studio_svg_textures/Shared/DraggerTools/Dark/Standard/Move@2x.png",
	rotate = "rbxasset://studio_svg_textures/Shared/InsertableObjects/Dark/Standard/Rotate@2x.png",
}

local function contrastInk(c, lightInk, darkInk)
	local lum = 0.299 * c.R + 0.587 * c.G + 0.114 * c.B
	return lum > 0.52 and (darkInk or Color3.fromRGB(18, 22, 28)) or (lightInk or Color3.fromRGB(245, 245, 245))
end

local DEFAULT_THEME = {
	name = "dark", classic = false,
	bg = Color3.fromRGB(22, 23, 27),
	bg2 = Color3.fromRGB(32, 34, 39),
	btn = Color3.fromRGB(54, 57, 66), btnA = 0,
	emph = Color3.fromRGB(51, 95, 255), emphText = Color3.fromRGB(247, 247, 248),
	text = Color3.fromRGB(245, 246, 248), text2 = Color3.fromRGB(213, 215, 221),
	dim = Color3.fromRGB(145, 149, 160),
	stroke = Color3.fromRGB(208, 217, 251), strokeA = 0.86,
	play = Color3.fromRGB(255, 176, 46), playInk = Color3.fromRGB(42, 26, 0),
	success = Color3.fromRGB(57, 197, 130),
}

local function getTheme()
	local m = _G.__sdMobile
	if type(m) == "table" and type(m.theme) == "table" then
		return m.theme
	end
	return DEFAULT_THEME
end

local function notifyTouchLayout()
	if _G.__sdNotifyLayout then
		pcall(_G.__sdNotifyLayout)
	end
end

local function markUiTap()
	_G.__sdUiTappedAt = os.clock()
end

---------------------------------------------------------------------------------------------------------------------
-- Font scaling helper (stores original TextSize weakly; boosts small text legibly without breaking layouts)

local origTextSize = setmetatable({}, { __mode = "k" })
local boostedRoots = setmetatable({}, { __mode = "k" })   -- [root] = { objs = weak, overflow, scale, dirty, conn }

local function restoreFonts(root)
	local rec = boostedRoots[root]
	if not rec then return end
	boostedRoots[root] = nil
	if rec.conn then rec.conn:Disconnect() end
	for obj in rec.objs do
		local orig = origTextSize[obj]
		if orig then
			pcall(function()
				if obj.Parent then obj.TextSize = orig end
			end)
		end
	end
end

local function applyFontScale(root, overflowFactor, scaleNow)
	if not root or not root.Parent then return end
	local rec = boostedRoots[root]
	local overflow = math.clamp(overflowFactor or 1, 0.75, 1.45)
	local s = math.max(0.25, scaleNow or 1)
	if rec and not rec.dirty and math.abs(rec.overflow - overflow) < 0.02
		and math.abs((rec.scale or 1) - s) < 0.02 then
		return
	end
	local objs = rec and rec.objs or setmetatable({}, { __mode = "k" })
	local conn = rec and rec.conn
	if not conn then
		conn = root.DescendantAdded:Connect(function(d)
			local r = boostedRoots[root]
			if r and (d:IsA("TextLabel") or d:IsA("TextButton") or d:IsA("TextBox")) then
				r.dirty = true
			end
		end)
	end
	local kids = root:GetDescendants()
	for _, obj in kids do
		if (obj:IsA("TextLabel") or obj:IsA("TextButton") or obj:IsA("TextBox")) and not obj.TextScaled then
			local orig = origTextSize[obj]
			if orig == nil then
				orig = obj.TextSize
				origTextSize[obj] = orig
			end
			if orig > 0 then
				-- UIScale handles primary proportional scaling of both text and containers. Here we:
				--   1. Lift micro-text (< 12px, e.g. Eclipse's 10px Time/FPS and Moon's 10-11px ticks) to a legible
				--      12px baseline so small numbers remain crisp on a phone.
				--   2. Apply any overflowFactor (when the user pushes A+ past UIScale's width cap, or A- below floor)
				--      directly to TextSize while protecting multi-line labels from vertical collisions.
				local txt = obj.Text or ""
				local lines = 1
				if #txt > 0 and string.find(txt, "\n", 1, true) then
					lines = select(2, string.gsub(txt, "\n", "")) + 1
				end
				local base = orig < 12 and math.min(12, orig + 1.5) or orig
				local eff = overflow
				if lines > 1 then
					eff = math.clamp(overflow, 0.82, 1.15)
				end
				local target = math.floor(base * eff + 0.5)
				local unscaledH = obj.AbsoluteSize.Y / s
				if unscaledH >= 10 then
					local perLine = unscaledH / math.max(1, lines)
					if perLine >= 10 then
						-- Allow slight headroom (+1px) for tight single-line labels whose frame matches orig TextSize.
						local maxFit = lines > 1 and math.floor(perLine - 1) or math.floor(perLine + 1)
						target = math.min(target, math.max(base, maxFit))
					end
				end
				target = math.clamp(target, math.max(8, math.floor(orig * 0.75)), orig + 8)
				if obj.TextSize ~= target then
					pcall(function() obj.TextSize = target end)
				end
				objs[obj] = true
			end
		end
	end
	boostedRoots[root] = { objs = objs, overflow = overflow, scale = s, dirty = false, conn = conn }
end

---------------------------------------------------------------------------------------------------------------------
-- Moon Animator 2 adapter

local Moon = {
	name = "Moon Animator",
	minW = 300,
	minH = 112,
	modeIsRotate = true,
	ownScale = false, -- uses Moon's own UIScale child on w.UI (NEVER adds a duplicate UIScale)
}

function Moon.minSize()
	if Moon.hasFile() then
		return 300, 112
	end
	-- Moon's NoFile picker (Moon 2 Files / New Moon 2 File / Rig Animations) needs ~196px logical height so the
	-- centered rig summary Hint never collides with Group Keyframes / Rig Animation checkboxes.
	return 370, 196
end

function Moon.global()
	local g = _G.MoonGlobal
	return type(g) == "table" and type(g.Windows) == "table" and g or nil
end

function Moon.window()
	local g = Moon.global()
	local w = g and g.Windows.MoonAnimator
	if w and w.Visible and w.UI and w.UI.Parent and w.ScreenGui and w.ScreenGui.Parent then
		return w
	end
	return nil
end

function Moon.find()
	local w = Moon.window()
	return w and w.UI or nil, w and w.ScreenGui or nil
end

function Moon.hasFile()
	local w = Moon.window()
	if not w then return false end
	if w.MouseEnabled == true then return true end
	local ls = w.Contents and w.Contents:FindFirstChild("LayerSystem")
	return ls ~= nil and ls.Visible == true
end

function Moon.owns3DTap()
	local w = Moon.window()
	return w ~= nil and w.Visible == true and w.Focused == true and w.MouseEnabled == true and w.ChildModal == nil
end

-- Moon runs an action only while its window has focus (Input:DoAction).
function Moon.action(name)
	local g, w = Moon.global(), Moon.window()
	if not (g and w and g.Input) then return false end
	if w.ChildModal ~= nil then return false end
	if not w.Focused then
		pcall(w.GetFocus, w)
	end
	local ok = pcall(g.Input.DoAction, g.Input, name)
	return ok
end

function Moon.play() return Moon.action("Play") end
function Moon.step(delta)
	local act = delta < 0 and "PrevFrame" or "NextFrame"
	local n = math.max(1, math.floor(math.abs(delta) + 0.5))
	local ok = false
	for _ = 1, n do
		if Moon.action(act) then ok = true end
	end
	return ok
end
function Moon.back() return Moon.step(-1) end
function Moon.forward() return Moon.step(1) end

function Moon.isPlaying()
	local sp = _G.set_play
	return type(sp) == "table" and sp.Playing == true
end

function Moon.isRotate()
	-- Moon writes "Mode (R): Rotation" or "Mode (R): Position" into CoreGui.MoonAnimatorEffects.CursorInfo.Info.Mode.Label.
	local function readFrom(sg)
		local ci = sg and sg:FindFirstChild("CursorInfo")
		local info = ci and ci:FindFirstChild("Info")
		local mode = info and info:FindFirstChild("Mode")
		local lbl = mode and mode:FindFirstChild("Label")
		if lbl and lbl:IsA("TextLabel") then
			if string.find(lbl.Text, "Position", 1, true) then
				Moon.modeIsRotate = false
				return false
			elseif string.find(lbl.Text, "Rotation", 1, true) then
				Moon.modeIsRotate = true
				return true
			end
		end
		return nil
	end
	local res = readFrom(CoreGui:FindFirstChild("MoonAnimatorEffects"))
	if res ~= nil then return res end
	local m2 = CoreGui:FindFirstChild("MoonAnimator2Gui")
	if m2 then
		for _, ch in m2:GetChildren() do
			if ch:IsA("ScreenGui") then
				res = readFrom(ch)
				if res ~= nil then return res end
			end
		end
	end
	return Moon.modeIsRotate
end

function Moon.mode()
	if Moon.action("ChangePRS") then
		-- Read back live text immediately (Moon updates CursorInfo synchronously inside ChangePRS).
		Moon.isRotate()
	end
end

function Moon.increments()
	local g = Moon.global()
	if not (g and g.Toggles) then return false end
	local ok, value = pcall(g.Toggles.GetToggleValue, "AlwaysUseIncrement")
	return ok and value == true
end

function Moon.toggleIncrements()
	local g = Moon.global()
	if g and g.Toggles then
		pcall(g.Toggles.FlipToggleValue, "AlwaysUseIncrement")
	end
end

-- Live Moon Animator 2 style: reads _G.MoonGlobal.Themer._Theme directly so the right-side dock
-- matches Moon's exact window chrome, sharp rectangular buttons, and any built-in or custom Moon theme.
function Moon.dockStyle()
	local g = Moon.global()
	local th = g and type(g.Themer) == "table" and type(g.Themer._Theme) == "table" and g.Themer._Theme or nil
	local bg = (th and typeof(th.bg) == "Color3") and th.bg or Color3.fromRGB(18, 22, 28)
	local main = (th and typeof(th.main) == "Color3") and th.main or Color3.fromRGB(246, 142, 31)
	local second = (th and typeof(th.second) == "Color3") and th.second or Color3.fromRGB(172, 99, 21)
	local third = (th and typeof(th.third) == "Color3") and th.third or Color3.fromRGB(123, 71, 15)
	local highlight = (th and typeof(th.highlight) == "Color3") and th.highlight or Color3.fromRGB(52, 144, 174)
	local text = (th and typeof(th.text) == "Color3") and th.text or Color3.fromRGB(245, 245, 245)

	return {
		panelBg = bg,
		panelGrad = nil,
		panelBorder = main,
		panelBorderT = 0,
		panelCorner = 2,
		topAccent = main,
		topAccentH = 3,
		btnCorner = 2,
		btnBg = bg:Lerp(second, 0.06),
		btnBorder = second,
		btnBorderT = 0,
		btnText = main,
		dimBg = bg,
		dimBorder = third,
		dimText = third,
		playBg = bg:Lerp(highlight, 0.14),
		playBorder = highlight,
		playText = highlight,
		playingBg = main,
		playingBorder = main,
		playingText = contrastInk(main, text, bg),
		incBg = highlight,
		incBorder = highlight,
		incText = contrastInk(highlight, text, bg),
		pressTint = main,
	}
end

---------------------------------------------------------------------------------------------------------------------
-- Eclipse Animator adapter

local Eclipse = {
	name = "Eclipse Animator",
	minW = 426,
	minH = 122,
	modeIsRotate = false,
	incrementsOn = false,
	ownScale = true, -- uses Eclipse's ScreenGui UIScale so dropdowns & drag maths stay aligned
	playing = false,
	lastStepAt = 0,
	lastTimeText = nil,
	lastTimeTickAt = 0,
	timeTicks = 0,
	timeConn = nil,
	timeLabel = nil,
}

local function isEclipseDockWidget(w)
	if not (w and w:IsA("DockWidgetPluginGui")) then return false end
	local title = tostring(w.Title or "")
	local name = tostring(w.Name or "")
	return string.find(title, "Eclipse Animator", 1, true) ~= nil
		or string.find(title, "Eclipse Editor", 1, true) ~= nil
		or string.find(name, "Eclipse Animator", 1, true) ~= nil
		or string.find(name, "Eclipse Editor", 1, true) ~= nil
end

function Eclipse.gui()
	for _, c in CoreGui:GetChildren() do
		if c:IsA("ScreenGui") and c.Enabled and string.find(c.Name, "Eclipse Editor", 1, true) then
			return c
		end
	end
	local ok, widgets = pcall(function() return PluginGuiService:GetChildren() end)
	if ok then
		for _, w in widgets do
			if isEclipseDockWidget(w) and w.Enabled then
				return w
			end
		end
	end
	return nil
end

function Eclipse.tabs(gui)
	gui = gui or Eclipse.gui()
	if not gui then return nil, nil end
	local floating = gui:FindFirstChild("EclipseFloatingVisibility")
	local root = (floating and floating:FindFirstChild("Frame")) or gui:FindFirstChild("Frame")
	local tabs = (root and root:FindFirstChild("Tabs")) or gui:FindFirstChild("Tabs")
	if not tabs and gui:IsA("DockWidgetPluginGui") then
		tabs = gui:FindFirstChild("Tabs", true)
	end
	return tabs, root
end

function Eclipse.findPrimary()
	local gui = Eclipse.gui()
	if not gui then return nil end
	local tabs = Eclipse.tabs(gui)
	local primary = tabs and tabs:FindFirstChild("Primary")
	if not primary and gui:IsA("DockWidgetPluginGui") then
		primary = gui:FindFirstChild("Primary", true)
	end
	if primary and primary:IsA("GuiObject") and primary.Visible then
		return primary, gui
	end
	return nil
end

function Eclipse.find()
	local gui = Eclipse.gui()
	if not gui then return nil end
	local tabs = Eclipse.tabs(gui)
	local animator = nil
	if tabs then
		-- Eclipse wraps Animator inside Tabs.EclipseTransformVisibility.Animator (or directly under Tabs).
		local host = tabs:FindFirstChild("EclipseTransformVisibility")
		animator = tabs:FindFirstChild("Animator") or (host and host:FindFirstChild("Animator"))
	end
	if not animator and gui:IsA("DockWidgetPluginGui") then
		animator = gui:FindFirstChild("Animator", true)
	end
	if animator and animator:IsA("GuiObject") and animator.Visible then
		return animator, gui
	end
	-- When Eclipse runs inside a DockWidgetPluginGui and is not on its Home/Primary screen,
	-- treat the active timeline widget as live so the right-edge transport/toggle bar stays available.
	if gui:IsA("DockWidgetPluginGui") and not Eclipse.findPrimary() and Eclipse.api() then
		return gui, gui
	end
	return nil
end

function Eclipse.api()
	local folder = CoreGui:FindFirstChild("EclipseAnimatorAPI")
	if not folder then return nil end
	for _, c in folder:GetChildren() do
		if c:IsA("BindableFunction") then return c end
	end
	return nil
end

function Eclipse.invoke(action, req)
	local api = Eclipse.api()
	if not api then return false, nil end
	local ok, result = pcall(api.Invoke, api, action, req or {})
	if ok and type(result) == "table" and result.ok == true then
		return true, result.result
	end
	return false, nil
end

function Eclipse.key(key, modifiers)
	local ok, res = Eclipse.invoke("ForwardInput", { Key = key, Modifiers = modifiers })
	return ok and type(res) == "table" and res.Handled == true
end

function Eclipse.watchTimeLabel(animator)
	local lbl = nil
	pcall(function()
		lbl = animator.Frames.Main.Content.LeftDiv.TopContainer.RightDiv.Time.Time
	end)
	if lbl == Eclipse.timeLabel then return end
	if Eclipse.timeConn then
		Eclipse.timeConn:Disconnect()
		Eclipse.timeConn = nil
	end
	Eclipse.timeLabel = lbl
	Eclipse.playing = false
	Eclipse.timeTicks = 0
	if lbl and lbl:IsA("TextLabel") then
		Eclipse.lastTimeText = lbl.Text
		Eclipse.timeConn = lbl:GetPropertyChangedSignal("Text"):Connect(function()
			local now = os.clock()
			if lbl.Text == Eclipse.lastTimeText then return end
			Eclipse.lastTimeText = lbl.Text
			if now - Eclipse.lastStepAt < 0.16 then
				Eclipse.timeTicks = 0
				Eclipse.playing = false
				return
			end
			if now - Eclipse.lastTimeTickAt < 0.25 then
				Eclipse.timeTicks += 1
				if Eclipse.timeTicks >= 2 then
					Eclipse.playing = true
				end
			else
				Eclipse.timeTicks = 1
			end
			Eclipse.lastTimeTickAt = now
		end)
	end
end

function Eclipse.isPlaying()
	if Eclipse.playing and os.clock() - Eclipse.lastTimeTickAt > 0.35 then
		Eclipse.playing = false
		Eclipse.timeTicks = 0
	end
	return Eclipse.playing
end

function Eclipse.play()
	if Eclipse.key("Space") then
		Eclipse.playing = not Eclipse.playing
		Eclipse.lastTimeTickAt = os.clock()
		Eclipse.timeTicks = Eclipse.playing and 2 or 0
		return true
	end
	return false
end

function Eclipse.step(delta)
	Eclipse.lastStepAt = os.clock()
	Eclipse.playing = false
	local n = math.max(1, math.floor(math.abs(delta) + 0.5))
	local key = delta < 0 and "Left" or "Right"
	if n == 1 then
		if Eclipse.key(key) then
			return true
		end
	end
	-- Multi-frame skip (double-click +/-5) or fallback if Left/Right were rebound: jump atomically via SetCurrentFrame.
	local ok, cur = Eclipse.invoke("GetCurrentFrame", {})
	if ok and type(cur) == "table" and type(cur.Frame) == "number" then
		local target = math.max(0, math.floor(cur.Frame + delta + 0.5))
		if (Eclipse.invoke("SetCurrentFrame", { Frame = target })) then
			return true
		end
	end
	local any = false
	for _ = 1, n do
		if Eclipse.key(key) then any = true end
	end
	return any
end

function Eclipse.back() return Eclipse.step(-1) end
function Eclipse.forward() return Eclipse.step(1) end

function Eclipse.isRotate()
	-- Eclipse tags the live gizmo in workspace.CurrentCamera with Attribute "EclipseAxisMode" ("Position" | "Rotation").
	local cam = workspace.CurrentCamera
	local axis = cam and cam:FindFirstChild("_EclipseAnimator_Axis")
	if axis then
		local mode = axis:GetAttribute("EclipseAxisMode")
		if mode == "Rotation" then
			Eclipse.modeIsRotate = true
			return true
		elseif mode == "Position" then
			Eclipse.modeIsRotate = false
			return false
		end
	end
	return Eclipse.modeIsRotate
end

function Eclipse.mode()
	-- Default binding is T (ToggleGizmoMode). In Legacy/Moon keybind preset, T is unbound and R toggles gizmo mode.
	local before = Eclipse.isRotate()
	local handled = Eclipse.key("T")
	if not handled then
		handled = Eclipse.key("R")
	end
	if handled then
		local after = Eclipse.isRotate()
		if after == before then
			-- No bone selected yet (so no _EclipseAnimator_Axis exists to read back): flip cached expectation.
			Eclipse.modeIsRotate = not before
		end
	end
end

function Eclipse.increments() return Eclipse.incrementsOn end
function Eclipse.toggleIncrements() Eclipse.incrementsOn = not Eclipse.incrementsOn end
function Eclipse.hasFile() return true end

function Eclipse.owns3DTap()
	local anim, gui = Eclipse.find()
	if not (anim and gui) then return false end
	if gui:GetAttribute("EclipseConfirmationOpen") == true then return false end
	local _, root = Eclipse.tabs(gui)
	local comp = root and root:FindFirstChild("Components")
	local alert = comp and comp:FindFirstChild("Alert")
	if alert and alert:IsA("GuiObject") and alert.Visible then return false end
	return true
end

-- Live Eclipse Animator style: samples Eclipse's active Animator ThemeBg/ThemeStrk/ThemeTxt/ThemeImg attributes
-- and UIGradient directly (cached every 0.5s) so our dock matches Eclipse's exact dark-plum chrome, RobotoMono
-- uppercase typography, lavender Ctrl highlights, and any custom theme the user picks in Eclipse Settings.
local eclipseStyleCache = nil
local eclipseStyleAt = 0
local eclipseStyleAnim = nil

function Eclipse.dockStyle()
	local anim = Eclipse.find()
	local now = os.clock()
	if eclipseStyleCache and eclipseStyleAnim == anim and now - eclipseStyleAt < 2.0 then
		return eclipseStyleCache
	end

	local bg = Color3.fromRGB(27, 21, 37)
	local bgGrad = nil
	local pnl = Color3.fromRGB(21, 16, 30)
	local topBtn = Color3.fromRGB(38, 30, 52)
	local ctrl = Color3.fromRGB(181, 164, 206)
	local ctrlIc = Color3.fromRGB(32, 22, 48)
	local ph = Color3.fromRGB(196, 165, 235)
	local strk = Color3.fromRGB(74, 58, 99)
	local txt = Color3.fromRGB(235, 228, 242)
	local topT = Color3.fromRGB(245, 240, 250)

	if anim and anim.Parent then
		local got = {}
		local function pickColor(inst, prop, baseBg)
			local grad = inst:FindFirstChildOfClass("UIGradient")
			local c, g
			if grad and grad.Enabled and #grad.Color.Keypoints >= 1 then
				local kps = grad.Color.Keypoints
				c, g = kps[1].Value:Lerp(kps[#kps].Value, 0.45), grad
			else
				c, g = inst[prop], nil
			end
			if prop == "BackgroundColor3" and baseBg and inst.BackgroundTransparency > 0.05 and inst.BackgroundTransparency < 0.99 then
				local alpha = math.clamp(1 - inst.BackgroundTransparency, 0.12, 1)
				c, g = baseBg:Lerp(c, alpha), nil
			end
			return c, g
		end
		local function isPureWhite(c)
			return c.R > 0.96 and c.G > 0.96 and c.B > 0.96
		end
		-- Pass 1: sample Bg (prefer UIGradient or opaque non-white), Pnl, and Top directly from Eclipse's theme tree.
		if anim:IsA("GuiObject") and anim:GetAttribute("ThemeBg") == "Bg" then
			local c, g = pickColor(anim, "BackgroundColor3", nil)
			if g or not isPureWhite(c) then bg, bgGrad, got.Bg = c, g, true end
		end
		local desc = anim:GetDescendants()
		for _, d in desc do
			if d:IsA("GuiObject") then
				local k = d:GetAttribute("ThemeBg")
				if k == "Bg" and not got.Bg then
					local c, g = pickColor(d, "BackgroundColor3", nil)
					if g or (d.BackgroundTransparency < 0.5 and not isPureWhite(c)) then
						bg, bgGrad, got.Bg = c, g, true
					end
				elseif k == "Pnl" and not got.Pnl and d.BackgroundTransparency < 0.5 then
					local c = pickColor(d, "BackgroundColor3", bg)
					if not isPureWhite(c) then pnl, got.Pnl = c, true end
				elseif k == "Top" and not got.Top and d.BackgroundTransparency < 0.5 then
					local c = pickColor(d, "BackgroundColor3", bg)
					if not isPureWhite(c) and not got.Bg then bg, got.Top = c, true end
				end
			end
		end
		-- Pass 2: sample TopBtn (ignoring pure-white hover plates), Ctrl, Ph, Strk, Txt, TopT, CtrlIc.
		pcall(function()
			local mb = anim.Frames.Main.TopMenuBar.MenuButtons
			for _, ch in mb:GetChildren() do
				if ch:IsA("GuiObject") and ch:GetAttribute("ThemeBg") == "TopBtn" then
					local c = pickColor(ch, "BackgroundColor3", bg)
					if not isPureWhite(c) then topBtn, got.TopBtn = c, true; break end
				end
			end
		end)
		for _, d in desc do
			if d:IsA("GuiObject") then
				local k = d:GetAttribute("ThemeBg")
				if k == "TopBtn" and not got.TopBtn then
					local c = pickColor(d, "BackgroundColor3", bg)
					if not isPureWhite(c) then topBtn, got.TopBtn = c, true end
				elseif k == "Ctrl" and not got.Ctrl and d.BackgroundTransparency < 0.5 then
					local c = pickColor(d, "BackgroundColor3", bg)
					ctrl, got.Ctrl = c, true
				elseif k == "Ph" and not got.Ph and d.BackgroundTransparency < 0.5 then
					local c = pickColor(d, "BackgroundColor3", bg)
					ph, got.Ph = c, true
				end
				local tk = d:GetAttribute("ThemeTxt")
				if tk and not got["T_" .. tk] and (d:IsA("TextLabel") or d:IsA("TextButton")) then
					if tk == "Txt" then txt, got.T_Txt = d.TextColor3, true
					elseif tk == "TopT" then topT, got.T_TopT = d.TextColor3, true end
				end
				local ik = d:GetAttribute("ThemeImg")
				if ik == "CtrlIc" and not got.CtrlIc and (d:IsA("ImageLabel") or d:IsA("ImageButton")) then
					ctrlIc, got.CtrlIc = d.ImageColor3, true
				end
			elseif d:IsA("UIStroke") then
				local sk = d:GetAttribute("ThemeStrk")
				if (sk == "Strk" or sk == "TopStrk") and not got.Strk then
					strk, got.Strk = d.Color, true
				end
			end
		end
		if not got.TopBtn then
			topBtn = pnl:Lerp(strk, 0.28)
		end
	end

	local playBg = topBtn:Lerp(ph, 0.18)
	eclipseStyleAnim = anim
	eclipseStyleAt = now
	eclipseStyleCache = {
		panelBg = bg,
		panelGrad = bgGrad and { Color = bgGrad.Color, Rotation = bgGrad.Rotation } or nil,
		panelBorder = strk,
		panelBorderT = 0.08,
		panelCorner = 4,
		topAccent = nil,
		topAccentH = 0,
		btnCorner = 3,
		btnBg = topBtn,
		btnBorder = strk,
		btnBorderT = 0.12,
		btnText = contrastInk(topBtn, txt, ctrlIc),
		dimBg = pnl,
		dimBorder = strk:Lerp(pnl, 0.45),
		dimText = contrastInk(pnl, txt, ctrlIc):Lerp(pnl, 0.40),
		playBg = playBg,
		playBorder = ph:Lerp(strk, 0.30),
		playText = contrastInk(playBg, topT, ctrlIc),
		playingBg = ph,
		playingBorder = ph,
		playingText = contrastInk(ph, topT, ctrlIc),
		incBg = ctrl,
		incBorder = ctrl,
		incText = contrastInk(ctrl, topT, ctrlIc),
		pressTint = ctrl,
	}
	return eclipseStyleCache
end

---------------------------------------------------------------------------------------------------------------------
-- Right-side touch control dock (dynamically styled to match the active plugin's live theme & typography)

local bar = Instance.new("ScreenGui")
bar.Name = "StudioDroidAnimatorBar"
bar.IgnoreGuiInset = true
bar.ScreenInsets = Enum.ScreenInsets.None
bar.ResetOnSpawn = false
bar.DisplayOrder = 40
bar.ZIndexBehavior = Enum.ZIndexBehavior.Sibling
bar.Enabled = false
bar.Archivable = false
bar.Parent = CoreGui

local panel = Instance.new("Frame")
panel.Name = "Buttons"
panel.BorderSizePixel = 0
panel.Active = true
panel.ClipsDescendants = true
panel.Parent = bar

local panelScale = Instance.new("UIScale")
panelScale.Name = "DockScale"
panelScale.Scale = 1
panelScale.Parent = panel

local panelCorner = Instance.new("UICorner")
panelCorner.CornerRadius = UDim.new(0, 2)
panelCorner.Parent = panel

local panelStroke = Instance.new("UIStroke")
panelStroke.ApplyStrokeMode = Enum.ApplyStrokeMode.Border
panelStroke.Thickness = 1
panelStroke.Parent = panel

local panelGrad = Instance.new("UIGradient")
panelGrad.Enabled = false
panelGrad.Parent = panel

local topAccent = Instance.new("Frame")
topAccent.Name = "TopAccent"
topAccent.BorderSizePixel = 0
topAccent.Position = UDim2.fromOffset(0, 0)
topAccent.Size = UDim2.new(1, 0, 0, 3)
topAccent.ZIndex = 5
topAccent.Visible = false
topAccent.Parent = panel

-- Subtle touch-friendly bottom-edge resize handle so dragging the timeline window shorter (down to ~14%)
-- or taller (up to ~56%) works smoothly on both Moon Animator 2 and Eclipse Animator without hitting
-- Eclipse's hardcoded 182px upvalue or fighting Moon's 4px border handle.
local resizeGrip = Instance.new("TextButton")
resizeGrip.Name = "ResizeGrip"
resizeGrip.Text = ""
resizeGrip.AutoButtonColor = false
resizeGrip.BorderSizePixel = 0
resizeGrip.BackgroundTransparency = 1
resizeGrip.Active = true
resizeGrip.ZIndex = 10
resizeGrip.Visible = false
resizeGrip.Parent = bar

local gripPill = Instance.new("Frame")
gripPill.Name = "Pill"
gripPill.BorderSizePixel = 0
gripPill.AnchorPoint = Vector2.new(0.5, 0)
gripPill.Position = UDim2.new(0.5, 0, 0, 3)
gripPill.Size = UDim2.fromOffset(42, 3)
gripPill.Parent = resizeGrip

local gripCorner = Instance.new("UICorner")
gripCorner.CornerRadius = UDim.new(1, 0)
gripCorner.Parent = gripPill

local active = nil   -- currently active timeline animator (Moon or Eclipse)
local controls = {}
local resizing = false
local resizeStartY = 0
local resizeStartH = 0
local resizeAvailH = 1
local resizeIsTouch = false
local resizeTouchInput = nil
local lastTimelineH = 0
local lastTimelineAvailH = 0
local pendingResizeApply = false

local function makeButton(name, icon)
	local b = Instance.new("TextButton")
	b.Name = name
	b.Text = ""
	b.AutoButtonColor = false
	b.BorderSizePixel = 0
	b.ClipsDescendants = true
	b.Parent = panel

	local c = Instance.new("UICorner")
	c.CornerRadius = UDim.new(0, 3)
	c.Parent = b

	local st = Instance.new("UIStroke")
	st.ApplyStrokeMode = Enum.ApplyStrokeMode.Border
	st.Thickness = 1
	st.Parent = b

	local img = Instance.new("ImageLabel")
	img.Name = "Icon"
	img.BackgroundTransparency = 1
	img.Image = icon
	img.AnchorPoint = Vector2.new(0.5, 0.5)
	img.Position = UDim2.fromScale(0.5, 0.5)
	img.Size = UDim2.fromOffset(18, 18)
	img.ScaleType = Enum.ScaleType.Fit
	img.Parent = b

	local entry = { button = b, corner = c, stroke = st, icon = img, pressed = false }
	controls[name] = entry
	return entry
end

local refresh -- forward

-- Step button helper: single tap steps +/-1, double-click within DOUBLE_TAP_WINDOW skips by a total step of 5
-- (+/-1 on tap 1 + +/-4 on tap 2), and holding steps continuously frame-by-frame.
local function bindStep(entry, dir)
	local holding = false
	local token = 0
	local lastTapAt = 0
	local function stop()
		holding = false
		token += 1
		entry.pressed = false
		refresh()
	end
	entry.button.MouseButton1Down:Connect(function()
		markUiTap()
		entry.pressed = true
		holding = true
		token += 1
		local mine = token
		local now = os.clock()
		if now - lastTapAt <= DOUBLE_TAP_WINDOW then
			lastTapAt = 0
			if active then active.step(dir * 4) end
		else
			lastTapAt = now
			if active then active.step(dir) end
		end
		refresh()
		task.spawn(function()
			task.wait(0.32)
			while alive and holding and token == mine do
				markUiTap()
				lastTapAt = 0
				if active then active.step(dir) end
				refresh()
				task.wait(0.075)
			end
		end)
	end)
	entry.button.MouseButton1Up:Connect(stop)
	entry.button.MouseLeave:Connect(stop)
end

local function bindTap(entry, fn)
	entry.button.MouseButton1Down:Connect(function()
		markUiTap()
		entry.pressed = true
		refresh()
	end)
	local function up()
		if entry.pressed then
			entry.pressed = false
			refresh()
		end
	end
	entry.button.MouseButton1Up:Connect(up)
	entry.button.MouseLeave:Connect(up)
	entry.button.Activated:Connect(function()
		markUiTap()
		fn()
		refresh()
	end)
end

-- Exactly 5 square icon-only controls stacked vertically on the right edge.
local playBtn = makeButton("Play", ICONS.play)
local fwdBtn = makeButton("Forward", ICONS.forward)
local backBtn = makeButton("Back", ICONS.back)
local incBtn = makeButton("Increment", ICONS.increment)
local modeBtn = makeButton("Mode", ICONS.rotate)

bindTap(playBtn, function()
	if active then active.play() end
end)
bindStep(fwdBtn, 1)
bindStep(backBtn, -1)
local syncEclipseCtrl -- (below)
bindTap(incBtn, function()
	if active then active.toggleIncrements() end
	-- (Ctrl follows at once: off lets go of a held Ctrl, on holds it if a gizmo drag is already running.)
	if syncEclipseCtrl then syncEclipseCtrl() end
end)
bindTap(modeBtn, function()
	if active then active.mode() end
end)

local function endResizeDrag()
	if not resizing then return end
	resizing = false
	resizeTouchInput = nil
	if plugin then
		pcall(plugin.SetSetting, plugin, "share2", userShare)
	end
	refresh()
	notifyTouchLayout()
end

resizeGrip.InputBegan:Connect(function(input)
	if not alive or not active or lastTimelineAvailH < 120 then return end
	local isMouse = input.UserInputType == Enum.UserInputType.MouseButton1
	local isTouch = input.UserInputType == Enum.UserInputType.Touch
	if not (isMouse or isTouch) then return end
	markUiTap()
	resizing = true
	resizeIsTouch = isTouch
	resizeTouchInput = isTouch and input or nil
	resizeStartY = isTouch and input.Position.Y or UIS:GetMouseLocation().Y
	resizeStartH = lastTimelineH
	resizeAvailH = lastTimelineAvailH
	refresh()
end)

local resizeChangeConn = UIS.InputChanged:Connect(function(input)
	if not (alive and resizing) then return end
	local match = (not resizeIsTouch and input.UserInputType == Enum.UserInputType.MouseMovement)
		or (resizeIsTouch and input == resizeTouchInput)
	if not match then return end
	markUiTap()
	local curY = resizeIsTouch and input.Position.Y or UIS:GetMouseLocation().Y
	local targetH = resizeStartH + (curY - resizeStartY)
	local nextShare = math.clamp(targetH / math.max(120, resizeAvailH), MIN_SHARE, MAX_SHARE)
	if math.abs(nextShare - userShare) > 0.002 then
		userShare = nextShare
		if _G.__sdAnimatorsApply then
			pcall(_G.__sdAnimatorsApply)
		end
	end
end)

local resizeFocusConn = UIS.WindowFocusReleased:Connect(endResizeDrag)

local function getDockStyle()
	if active and active.dockStyle then
		local ok, st = pcall(active.dockStyle)
		if ok and type(st) == "table" then return st end
	end
	local t = getTheme()
	local neutralBg = t.btnA and t.btnA > 0.5 and t.bg2:Lerp(t.btn, 1 - t.btnA) or t.btn
	return {
		panelBg = t.bg, panelGrad = nil, panelBorder = t.stroke, panelBorderT = t.strokeA or 0.7,
		panelCorner = t.classic and 2 or 4, topAccent = nil, topAccentH = 0,
		btnCorner = t.classic and 2 or 4,
		btnBg = neutralBg, btnBorder = t.stroke, btnBorderT = t.strokeA or 0.8, btnText = t.text,
		dimBg = t.bg2, dimBorder = t.stroke, dimText = t.dim,
		playBg = neutralBg, playBorder = t.success, playText = t.success,
		playingBg = t.play, playingBorder = t.play, playingText = t.playInk,
		incBg = t.emph, incBorder = t.emph, incText = t.emphText,
		pressTint = t.text,
	}
end

local function styleButton(entry, st, bgColor, fgColor, borderColor, borderT, dimmed, iconAlpha)
	entry.corner.CornerRadius = UDim.new(0, st.btnCorner)
	local c = bgColor
	if entry.pressed then
		c = c:Lerp(st.pressTint, 0.24)
	end
	entry.button.BackgroundColor3 = c
	entry.button.BackgroundTransparency = dimmed and 0.35 or 0
	entry.icon.ImageColor3 = fgColor
	entry.icon.ImageTransparency = iconAlpha or (dimmed and 0.30 or 0)
	entry.stroke.Color = entry.pressed and st.pressTint or borderColor
	entry.stroke.Transparency = borderT or st.btnBorderT or 0
end

function refresh()
	if not active then return end
	local st = getDockStyle()

	panel.BackgroundColor3 = st.panelBg
	panelCorner.CornerRadius = UDim.new(0, st.panelCorner)
	panelStroke.Color = st.panelBorder
	panelStroke.Transparency = st.panelBorderT or 0
	if st.panelGrad then
		panelGrad.Color = st.panelGrad.Color
		panelGrad.Rotation = st.panelGrad.Rotation
		panelGrad.Enabled = true
		panel.BackgroundColor3 = Color3.new(1, 1, 1)
	else
		panelGrad.Enabled = false
	end
	if st.topAccent and (st.topAccentH or 0) > 0 then
		topAccent.BackgroundColor3 = st.topAccent
		topAccent.Size = UDim2.new(1, 0, 0, st.topAccentH)
		topAccent.Visible = true
	else
		topAccent.Visible = false
	end

	gripPill.BackgroundColor3 = resizing and st.pressTint or st.panelBorder
	gripPill.BackgroundTransparency = resizing and 0 or 0.25

	local hasFile = active.hasFile()
	local playing = active.isPlaying()
	local inc = active.increments()
	local rot = active.isRotate()

	playBtn.icon.Image = playing and ICONS.pause or ICONS.play
	if playing then
		styleButton(playBtn, st, st.playingBg, st.playingText, st.playingBorder, 0, false)
	elseif hasFile then
		styleButton(playBtn, st, st.playBg, st.playText, st.playBorder, 0, false)
	else
		styleButton(playBtn, st, st.dimBg, st.dimText, st.dimBorder, st.btnBorderT, true)
	end

	if hasFile then
		styleButton(fwdBtn, st, st.btnBg, st.btnText, st.btnBorder, st.btnBorderT, false)
		styleButton(backBtn, st, st.btnBg, st.btnText, st.btnBorder, st.btnBorderT, false)
	else
		styleButton(fwdBtn, st, st.dimBg, st.dimText, st.dimBorder, st.btnBorderT, true)
		styleButton(backBtn, st, st.dimBg, st.dimText, st.dimBorder, st.btnBorderT, true)
	end

	if inc then
		styleButton(incBtn, st, st.incBg, st.incText, st.incBorder, 0, false, 0)
	else
		styleButton(incBtn, st, st.btnBg, st.btnText, st.btnBorder, st.btnBorderT, false, 0.42)
	end

	modeBtn.icon.Image = rot and ICONS.rotate or ICONS.move
	if hasFile then
		styleButton(modeBtn, st, st.btnBg, st.btnText, st.btnBorder, st.btnBorderT, false)
	else
		styleButton(modeBtn, st, st.dimBg, st.dimText, st.dimBorder, st.btnBorderT, true)
	end
end

local dockButtons = { playBtn, fwdBtn, backBtn, incBtn, modeBtn }

local function layoutDock(x, topOffset, panelW, panelH, dp, topPadExtra, sideDp, horizontal)
	panelScale.Scale = dp
	panel.AnchorPoint = Vector2.zero
	panel.Position = UDim2.fromOffset(math.floor(x), math.floor(topOffset))
	local pad = 3
	local topExtra = topPadExtra or 0
	if horizontal then
		local w = math.max(100, panelW / dp)
		local h = math.max(24, panelH / dp)
		panel.Size = UDim2.fromOffset(w, h)
		local availW = math.max(80, w - 2 * pad)
		local availH = math.max(16, h - 2 * pad - topExtra)
		local side = math.min(sideDp or BTN_MAX_DP, availH, (availW - 8) / 5)
		side = math.max(16, math.floor(side))
		local gap = math.clamp((availW - 5 * side) / 4, 1.5, 8)
		local totalRowW = 5 * side + 4 * gap
		local startX = pad + math.max(0, (availW - totalRowW) * 0.5)
		local by = pad + topExtra + math.max(0, (availH - side) * 0.5)
		local ic = math.clamp(math.floor(side * 0.62 + 0.5), 12, 22)
		for i, entry in dockButtons do
			local b = entry.button
			b.Position = UDim2.fromOffset(startX + (i - 1) * (side + gap), by)
			b.Size = UDim2.fromOffset(side, side)
			entry.icon.Size = UDim2.fromOffset(ic, ic)
		end
		return
	end
	local w = math.max(26, panelW / dp)
	local h = math.max(70, panelH / dp)
	panel.Size = UDim2.fromOffset(w, h)

	local availH = math.max(50, h - 2 * pad - topExtra)
	local side = math.min(sideDp or BTN_MAX_DP, w - 2 * pad, (availH - 8) / 5)
	side = math.max(16, math.floor(side))
	local gap = math.clamp((availH - 5 * side) / 4, 1.5, 8)
	local totalStackH = 5 * side + 4 * gap
	local startY = pad + topExtra + math.max(0, (availH - totalStackH) * 0.5)
	local bx = (w - side) * 0.5
	local ic = math.clamp(math.floor(side * 0.62 + 0.5), 12, 22)

	for i, entry in dockButtons do
		local b = entry.button
		b.Position = UDim2.fromOffset(bx, startY + (i - 1) * (side + gap))
		b.Size = UDim2.fromOffset(side, side)
		entry.icon.Size = UDim2.fromOffset(ic, ic)
	end
end

---------------------------------------------------------------------------------------------------------------------
-- Window placement, restoration & chrome compacting

local saved = {}     -- [frame] = saved state table
local watched = {}   -- [frame] = { RBXScriptConnection... }
local applying = false

local function forget(frame)
	local s = saved[frame]
	if not s then return end
	saved[frame] = nil
	restoreFonts(frame)
	applying = true
	pcall(function()
		if s.AnchorPoint ~= nil then frame.AnchorPoint = s.AnchorPoint end
		if s.Position ~= nil then frame.Position = s.Position end
		if s.Size ~= nil then frame.Size = s.Size end
		if s.gui and s.gui.Parent then
			if s.guiScreenInsets ~= nil then s.gui.ScreenInsets = s.guiScreenInsets end
			if s.guiIgnoreInset ~= nil then s.gui.IgnoreGuiInset = s.guiIgnoreInset end
		end
		if s.createdScale and s.scaleObj then
			s.scaleObj:Destroy()
		elseif s.scaleObj and s.scaleObj.Parent then
			s.scaleObj.Scale = s.scale
		end
		if s.innerScale and s.innerScale.Parent then
			s.innerScale.Scale = s.innerScaleVal
		end
		if s.moonChrome then
			local mc = s.moonChrome
			if mc.titleBar and mc.titleBar.Parent then mc.titleBar.Size = mc.titleBarSize end
			if mc.menuBar and mc.menuBar.Parent then
				mc.menuBar.Position = mc.menuBarPos
				if mc.menuBarClips ~= nil then mc.menuBar.ClipsDescendants = mc.menuBarClips end
			end
			if mc.menuButtonsScale and mc.menuButtonsScale.Parent then
				mc.menuButtonsScale:Destroy()
			end
			if mc.menuButtons and mc.menuButtons.Parent then
				if mc.menuButtonsAnchor ~= nil then mc.menuButtons.AnchorPoint = mc.menuButtonsAnchor end
				if mc.menuButtonsPos ~= nil then mc.menuButtons.Position = mc.menuButtonsPos end
			end
			if mc.contents and mc.contents.Parent then
				mc.contents.Position = mc.contentsPos
				mc.contents.Size = mc.contentsSize
			end
			if mc.moonImg and mc.moonImg.Parent then
				mc.moonImg.Size = mc.moonImgSize
				mc.moonImg.Position = mc.moonImgPos
			end
			if mc.layerList and mc.layerList.Parent then mc.layerList.Size = mc.layerListSize end
			if mc.timeline and mc.timeline.Parent then
				mc.timeline.Position = mc.timelinePos
				mc.timeline.Size = mc.timelineSize
			end
			if mc.zoom and mc.zoom.Parent then mc.zoom.Size = mc.zoomSize end
			if mc.moonWin and mc.moonMinSize then
				mc.moonWin.MinSize = { mc.moonMinSize[1], mc.moonMinSize[2] }
			end
		end
		if s.eclipseMinConstraint and s.eclipseMinConstraint.Parent then
			s.eclipseMinConstraint.MinSize = s.eclipseMinSize
		end
	end)
	applying = false
	if watched[frame] then
		for _, c in watched[frame] do c:Disconnect() end
		watched[frame] = nil
	end
end

local function ensureWatched(frame, isTimeline)
	if watched[frame] then return end
	local function onPos()
		if applying or resizing or not alive then return end
		if isTimeline and UIS:IsMouseButtonPressed(Enum.UserInputType.MouseButton1) then
			pendingResizeApply = true
			return
		end
		if _G.__sdAnimatorsApply then
			task.defer(_G.__sdAnimatorsApply)
		end
	end
	local function onSize()
		if applying or resizing or not alive then return end
		-- If the user drags the plugin's own bottom border shorter or taller, adopt the new height cleanly
		-- without fighting mid-drag.
		if isTimeline then
			local s = saved[frame]
			-- Only a drag on the plugin's own border (button/finger held) may change the saved share. Moon
			-- also resizes w.UI by itself (window restore, file open, MinSize), and adopting those grew the
			-- timeline past its ratio and saved it; without a press we just re-apply our own size.
			local dragging = UIS:IsMouseButtonPressed(Enum.UserInputType.MouseButton1)
			if dragging and s and s.lastLogH and s.lastK and s.lastAvailH and s.lastAvailH > 120 then
				local newLogH = frame.Size.Y.Offset
				if newLogH >= 70 and math.abs(newLogH - s.lastLogH) >= 3 then
					local nextShare = math.clamp((newLogH * s.lastK) / s.lastAvailH, MIN_SHARE, MAX_SHARE)
					if math.abs(nextShare - userShare) > 0.005 then
						userShare = nextShare
						if plugin then
							pcall(plugin.SetSetting, plugin, "share2", userShare)
						end
					end
				end
			end
			if UIS:IsMouseButtonPressed(Enum.UserInputType.MouseButton1) then
				pendingResizeApply = true
				return
			end
		end
		if _G.__sdAnimatorsApply then
			task.defer(_G.__sdAnimatorsApply)
		end
	end
	watched[frame] = {
		frame:GetPropertyChangedSignal("Position"):Connect(onPos),
		frame:GetPropertyChangedSignal("Size"):Connect(onSize),
	}
end

local function placeTimeline(kind, frame, gui, area, topAbsY, topOffset, dp, landscape, tablet, edge, wantTransportBar)
	edge = edge or "right"
	local showBar = wantTransportBar ~= false
	local horizontal = edge == "top" or edge == "bottom"
	local s = saved[frame]
	if not s then
		s = {
			Position = frame.Position,
			Size = frame.Size,
			AnchorPoint = frame.AnchorPoint,
			gui = gui,
			guiScreenInsets = gui and gui.ScreenInsets,
			guiIgnoreInset = gui and gui.IgnoreGuiInset,
		}
		if kind.ownScale then
			-- Eclipse: scale its ScreenGui's UIScale (its input/dropdown math reads it there) and keep Animator's
			-- inner UIScale at 1. Leave LeftDiv at Eclipse's own 246px minimum so BottomContainer's 9 icons never
			-- overlap TopSlider/BottomSlider ("drag left to shorten") and bone names stay untruncated.
			local gScale = gui:FindFirstChildOfClass("UIScale")
			if not gScale then
				gScale = Instance.new("UIScale")
				gScale.Name = "StudioDroidTextScale"
				gScale.Archivable = false
				gScale.Parent = gui
				s.createdScale = true
			end
			s.scaleObj = gScale
			s.scale = gScale.Scale
			local inner = frame:FindFirstChildOfClass("UIScale")
			if inner then
				s.innerScale = inner
				s.innerScaleVal = inner.Scale
			end
			local minC = frame:FindFirstChild("EclipseMinimumSize") or frame:FindFirstChildOfClass("UISizeConstraint")
			if minC and minC:IsA("UISizeConstraint") then
				s.eclipseMinConstraint = minC
				s.eclipseMinSize = minC.MinSize
			end
		else
			-- Moon Animator 2: ALWAYS reuse w.UI's existing UIScale child! Adding a second UIScale sibling is
			-- ignored by Roblox and leaves scale at 1.
			local existing = frame:FindFirstChildOfClass("UIScale")
			if existing then
				s.scaleObj = existing
				s.scale = existing.Scale
			else
				local u = Instance.new("UIScale")
				u.Name = "StudioDroidTextScale"
				u.Archivable = false
				u.Parent = frame
				s.scaleObj = u
				s.scale = 1
				s.createdScale = true
			end
			local titleBar = frame:FindFirstChild("TitleBar")
			local menuBar = frame:FindFirstChild("MenuBar")
			local menuButtons = menuBar and menuBar:FindFirstChild("Buttons")
			local contents = frame:FindFirstChild("Contents")
			local moonImg = titleBar and titleBar:FindFirstChild("MoonImg")
			local ls = contents and contents:FindFirstChild("LayerSystem")
			local layerList = ls and ls:FindFirstChild("LayerList")
			local timeline = ls and ls:FindFirstChild("Timeline")
			local zoom = layerList and layerList:FindFirstChild("BottomSec") and layerList.BottomSec:FindFirstChild("Zoom")
			local moonWin = Moon.window()
			local moonMin = moonWin and type(moonWin.MinSize) == "table" and { moonWin.MinSize[1], moonWin.MinSize[2] } or nil
			s.moonChrome = {
				titleBar = titleBar, titleBarSize = titleBar and titleBar.Size,
				menuBar = menuBar, menuBarPos = menuBar and menuBar.Position,
				menuBarClips = menuBar and menuBar.ClipsDescendants,
				menuButtons = menuButtons,
				menuButtonsAnchor = menuButtons and menuButtons.AnchorPoint,
				menuButtonsPos = menuButtons and menuButtons.Position,
				menuButtonsScale = nil,
				contents = contents, contentsPos = contents and contents.Position, contentsSize = contents and contents.Size,
				moonImg = moonImg, moonImgSize = moonImg and moonImg.Size, moonImgPos = moonImg and moonImg.Position,
				layerList = layerList, layerListSize = layerList and layerList.Size,
				timeline = timeline, timelinePos = timeline and timeline.Position, timelineSize = timeline and timeline.Size,
				zoom = zoom, zoomSize = zoom and zoom.Size,
				moonWin = moonWin, moonMinSize = moonMin,
			}
		end
		saved[frame] = s
	end

	-- Pick up EclipseMinimumSize if Eclipse attached it after our first sight of the frame.
	if kind.ownScale and not s.eclipseMinConstraint then
		local minC = frame:FindFirstChild("EclipseMinimumSize") or frame:FindFirstChildOfClass("UISizeConstraint")
		if minC and minC:IsA("UISizeConstraint") then
			s.eclipseMinConstraint = minC
			s.eclipseMinSize = minC.MinSize
		end
	end

	local availH = math.max(120, area.Y - topOffset)
	local height = math.floor(availH * userShare)
	if landscape and math.abs(userShare - DEFAULT_SHARE) < 0.01 then
		height = math.max(height, math.min(math.floor(availH * 0.42), LANDSCAPE_MIN_H))
	end
	height = math.clamp(height, math.min(MIN_DOCK_H, math.floor(availH * 0.5)), math.floor(availH * MAX_SHARE))

	-- Transport bar sizing & placement along the preferred edge (right, left, top, or bottom).
	local padDp = 3
	local topExtraDp = kind == Moon and 3 or 0
	local btnMaxDp = tablet and 26 or BTN_MAX_DP
	local sideDp, panelW, barH
	if showBar and horizontal then
		sideDp = math.clamp(tablet and 24 or 28, BTN_MIN_DP, btnMaxDp)
		barH = math.clamp(math.floor((sideDp + 2 * padDp + topExtraDp) * dp + 0.5), 36, math.floor(area.Y * 0.14))
		panelW = 0
	elseif showBar then
		local dockAvailDp = math.max(50, (height - 2) / dp - 2 * padDp - topExtraDp - 10)
		sideDp = math.clamp(math.floor(dockAvailDp / 5), BTN_MIN_DP, btnMaxDp)
		panelW = math.clamp(math.floor((sideDp + 2 * padDp) * dp + 0.5), 44, math.floor(area.X * 0.14))
		barH = 0
	else
		sideDp, panelW, barH = btnMaxDp, 0, 0
	end
	local animW = (showBar and not horizontal) and math.max(240, area.X - panelW - 3) or math.max(240, area.X)
	local animX = (showBar and edge == "left") and (panelW + 3) or 0
	local animY = (showBar and edge == "top") and (topOffset + barH + 2) or topOffset
	if showBar and horizontal then
		height = math.min(height, math.max(MIN_DOCK_H, availH - barH - 12))
	end

	-- Optimal readability scale: 112% on phones, compact ~1.0x on tablets so the UI is never overscaled.
	local minW, minH = kind.minW, kind.minH
	if kind.minSize then minW, minH = kind.minSize() end
	local baseK = tablet and math.clamp(dp * 0.62, 0.90, 1.10) or math.clamp(dp * 0.84, 1.05, 1.55)
	local desiredK = tablet and baseK or (baseK * TEXT_FACTOR)
	local maxSafeK = math.max(0.75, math.min(animW / minW, height / minH))
	local k = math.clamp(desiredK, 0.70, maxSafeK)
	local logW = math.floor(animW / k)
	local logH = math.floor(height / k)

	s.lastLogH = logH
	s.lastK = k
	s.lastAvailH = availH

	applying = true
	-- Align the animator's ScreenGui to ScreenInsets.None (matching StudioDroidTouch and StudioDroidAnimatorBar)
	-- so there is no 20px safe-area gap under Void Studio's top ribbon bar.
	if gui and gui.Parent then
		if gui.ScreenInsets ~= Enum.ScreenInsets.None then gui.ScreenInsets = Enum.ScreenInsets.None end
		if not gui.IgnoreGuiInset then gui.IgnoreGuiInset = true end
	end
	if s.eclipseMinConstraint and s.eclipseMinConstraint.Parent then
		-- Allow Eclipse's bottom resizer to scale the timeline window shorter (down to 72 logical px).
		local wantMin = Vector2.new(math.min(320, logW), math.min(72, logH))
		if s.eclipseMinConstraint.MinSize ~= wantMin then
			s.eclipseMinConstraint.MinSize = wantMin
		end
	end
	if s.scaleObj and math.abs(s.scaleObj.Scale - k) > 1e-3 then
		s.scaleObj.Scale = k
	end
	if s.innerScale and math.abs(s.innerScale.Scale - 1) > 1e-3 then
		s.innerScale.Scale = 1
	end

	local divide = kind.ownScale and k or 1

	local anchor = Vector2.zero
	-- Both Moon's ScreenGui and Eclipse's full-screen wrapper start at (0, 0) of their ScreenInsets.None ScreenGui.
	local pos = UDim2.fromOffset(math.floor(animX / divide), math.floor(animY / divide))
	local size = UDim2.fromOffset(logW, logH)
	local sizeChanged = frame.Size ~= size
	if frame.AnchorPoint ~= anchor then frame.AnchorPoint = anchor end
	if frame.Position ~= pos then frame.Position = pos end
	if sizeChanged then frame.Size = size end

	-- Compact chrome inside Moon Animator and auto-fit its 8-item MenuBar so 112% scale never clips menus.
	if s.moonChrome then
		local mc = s.moonChrome
		if mc.moonWin and type(mc.moonWin.MinSize) == "table" then
			-- Allow Moon's own bottom resizer to drag the timeline window shorter (down to 72 logical px).
			mc.moonWin.MinSize[1] = math.min(300, logW)
			mc.moonWin.MinSize[2] = math.min(72, logH)
		end
		if mc.titleBar and mc.menuBar and mc.contents then
			local th = 20
			local targetTitle = UDim2.new(1, -2, 0, th)
			if mc.titleBar.Size ~= targetTitle then mc.titleBar.Size = targetTitle end
			local targetMenuPos = UDim2.new(0, 1, 0, th + 1)
			if mc.menuBar.Position ~= targetMenuPos then mc.menuBar.Position = targetMenuPos end
			if not mc.menuBar.ClipsDescendants then mc.menuBar.ClipsDescendants = true end
			local menuH = mc.menuBar.Size.Y.Offset
			local targetContPos = UDim2.new(0, 1, 0, th + 1 + menuH)
			local targetContSize = UDim2.new(1, -2, 1, -(th + 2 + menuH))
			if mc.contents.Position ~= targetContPos then mc.contents.Position = targetContPos end
			if mc.contents.Size ~= targetContSize then mc.contents.Size = targetContSize end
			if mc.moonImg then
				local imgSz = UDim2.fromOffset(14, 14)
				local imgPos = UDim2.new(0, 6, 0.5, -7)
				if mc.moonImg.Size ~= imgSz then mc.moonImg.Size = imgSz end
				if mc.moonImg.Position ~= imgPos then mc.moonImg.Position = imgPos end
			end
			if mc.menuButtons and mc.menuButtons.Parent then
				local naturalW = 0
				local padX = 0
				local ll = mc.menuButtons:FindFirstChildOfClass("UIListLayout")
				if ll then padX = ll.Padding.Offset end
				local count = 0
				for _, ch in mc.menuButtons:GetChildren() do
					if ch:IsA("GuiObject") and ch.Visible then
						naturalW += ch.Size.X.Offset
						count += 1
					end
				end
				if count > 1 then naturalW += padX * (count - 1) end
				local menuAvailW = logW - (Moon.hasFile() and 26 or 6)
				local mScale = naturalW > 0 and math.clamp(menuAvailW / naturalW, 0.66, 1) or 1
				if mScale < 0.995 then
					local ms = mc.menuButtonsScale
					if not (ms and ms.Parent == mc.menuButtons) then
						ms = mc.menuButtons:FindFirstChild("StudioDroidMenuScale") or Instance.new("UIScale")
						ms.Name = "StudioDroidMenuScale"
						ms.Archivable = false
						ms.Parent = mc.menuButtons
						mc.menuButtonsScale = ms
					end
					if math.abs(ms.Scale - mScale) > 1e-3 then ms.Scale = mScale end
					mc.menuButtons.AnchorPoint = Vector2.new(0, 0.5)
					mc.menuButtons.Position = UDim2.new(0, 0, 0.5, 0)
				elseif mc.menuButtonsScale and mc.menuButtonsScale.Parent then
					mc.menuButtonsScale.Scale = 1
					if mc.menuButtonsAnchor ~= nil then mc.menuButtons.AnchorPoint = mc.menuButtonsAnchor end
					if mc.menuButtonsPos ~= nil then mc.menuButtons.Position = mc.menuButtonsPos end
				end
			end
		end
		if mc.layerList and mc.timeline then
			local listW = logW < 475 and math.clamp(math.floor(logW * 0.38), 116, 195) or 200
			local lSize = UDim2.new(0, listW, 1, 0)
			local tPos = UDim2.new(0, listW, 0, 0)
			local tSize = UDim2.new(1, -listW, 1, 0)
			if mc.layerList.Size ~= lSize then mc.layerList.Size = lSize end
			if mc.timeline.Position ~= tPos then mc.timeline.Position = tPos end
			if mc.timeline.Size ~= tSize then mc.timeline.Size = tSize end
			if mc.zoom then
				local zSize = UDim2.new(0, math.max(84, listW - 14), 0, mc.zoom.Size.Y.Offset)
				if mc.zoom.Size ~= zSize then mc.zoom.Size = zSize end
			end
		end
	end
	applying = false

	ensureWatched(frame, true)

	-- Pass overflow (desiredK / k) to applyFontScale so micro-text and Eclipse labels match crisp 112% readability.
	applyFontScale(frame, desiredK / k, k)

	local animVisW = math.floor(logW * k)
	local animVisH = math.max(76, math.floor(logH * k))
	local totalH = animVisH
	local gripX = animX
	local gripSpanW = animVisW
	local gripY = animY + animVisH + 1

	if showBar then
		if edge == "left" then
			local dockW = math.max(40, panelW)
			local dockH = math.max(76, animVisH - 2)
			layoutDock(1, topOffset + 1, dockW, dockH, dp, topExtraDp, sideDp, false)
			totalH = dockH + 2
			gripY = topOffset + dockH + 1
		elseif edge == "top" then
			local barW = math.clamp(math.floor((sideDp * 5 + 2 * padDp + 24) * dp + 0.5), 140, area.X - 4)
			local bx = math.floor((area.X - barW) * 0.5)
			layoutDock(bx, topOffset + 1, barW, barH, dp, topExtraDp, sideDp, true)
			totalH = (barH + 2) + animVisH
			gripY = animY + animVisH + 1
		elseif edge == "bottom" then
			local barW = math.clamp(math.floor((sideDp * 5 + 2 * padDp + 24) * dp + 0.5), 140, area.X - 4)
			local bx = math.floor((area.X - barW) * 0.5)
			layoutDock(bx, animY + animVisH + 2, barW, barH, dp, topExtraDp, sideDp, true)
			totalH = animVisH + barH + 2
			gripY = animY + animVisH + barH + 3
		else
			local dockX = math.min(animW + 2, animVisW + 2)
			local dockW = math.max(40, area.X - dockX - 1)
			local dockH = math.max(76, animVisH - 2)
			layoutDock(dockX, topOffset + 1, dockW, dockH, dp, topExtraDp, sideDp, false)
			totalH = dockH + 2
			gripSpanW = dockX
			gripY = topOffset + dockH + 1
		end
	end

	lastTimelineH = animVisH
	lastTimelineAvailH = availH
	local gripW = math.clamp(math.floor(gripSpanW * 0.45), 110, 240)
	local gripH = math.max(14, math.floor(11 * dp))
	resizeGrip.Position = UDim2.fromOffset(math.floor(gripX + (gripSpanW - gripW) * 0.5), math.floor(gripY))
	resizeGrip.Size = UDim2.fromOffset(gripW, gripH)
	gripPill.Size = UDim2.fromOffset(math.clamp(math.floor(34 * dp), 36, 68), 3)
	return totalH, k
end

-- Fit Eclipse's Home / Recovery / Settings screen (Primary) cleanly on-screen when no Eclipse timeline is open.
local function placeEclipsePrimary(primary, gui, area, topAbsY, topOffset, dp, tablet)
	local s = saved[primary]
	if not s then
		s = {
			Position = primary.Position,
			Size = primary.Size,
			AnchorPoint = primary.AnchorPoint,
			gui = gui,
			guiScreenInsets = gui and gui.ScreenInsets,
			guiIgnoreInset = gui and gui.IgnoreGuiInset,
		}
		local gScale = gui:FindFirstChildOfClass("UIScale")
		if not gScale then
			gScale = Instance.new("UIScale")
			gScale.Name = "StudioDroidTextScale"
			gScale.Archivable = false
			gScale.Parent = gui
			s.createdScale = true
		end
		s.scaleObj = gScale
		s.scale = gScale.Scale
		local inner = primary:FindFirstChildOfClass("UIScale")
		if inner then
			s.innerScale = inner
			s.innerScaleVal = inner.Scale
		end
		saved[primary] = s
	end

	local baseW = math.max(540, s.Size.X.Offset > 100 and s.Size.X.Offset or 686)
	local baseH = math.max(280, s.Size.Y.Offset > 100 and s.Size.Y.Offset or 355)
	local availW = math.max(240, area.X - 12)
	local availH = math.max(180, (area.Y - topOffset) * 0.58)
	local k = math.clamp(math.min(availW / baseW, availH / baseH), 0.50, tablet and 1.0 or 1.25)

	applying = true
	if gui and gui.Parent then
		if gui.ScreenInsets ~= Enum.ScreenInsets.None then gui.ScreenInsets = Enum.ScreenInsets.None end
		if not gui.IgnoreGuiInset then gui.IgnoreGuiInset = true end
	end
	if s.scaleObj and math.abs(s.scaleObj.Scale - k) > 1e-3 then s.scaleObj.Scale = k end
	if s.innerScale and math.abs(s.innerScale.Scale - 1) > 1e-3 then s.innerScale.Scale = 1 end
	local px = math.floor((area.X - baseW * k) * 0.5)
	local py = math.floor(topOffset + 6)
	local anchor = Vector2.zero
	local pos = UDim2.fromOffset(math.floor(px / k), math.floor(py / k))
	local size = UDim2.fromOffset(baseW, baseH)
	if primary.AnchorPoint ~= anchor then primary.AnchorPoint = anchor end
	if primary.Position ~= pos then primary.Position = pos end
	if primary.Size ~= size then primary.Size = size end
	applying = false

	ensureWatched(primary, false)
	applyFontScale(primary, tablet and 1.0 or math.clamp(1.08 * TEXT_FACTOR, 0.85, 1.35), k)
end

-- Fits Eclipse Animator when running inside a Studio DockWidgetPluginGui (e.g. tablet floating
-- window): removes StudioDroidTouch's blind 1.4x tablet scale that clips the 3rd column, and
-- scales <= 1.0x if the widget is narrower than Eclipse's fixed content width.
local function fitEclipseDockWidget(widget, isPrimary)
	if not (widget and widget:IsA("DockWidgetPluginGui")) then return end
	local stale = widget:FindFirstChild("StudioDroidScale")
	if stale and stale:IsA("UIScale") then
		pcall(function() stale:Destroy() end)
	end
	local s = saved[widget]
	if not s then
		s = { gui = widget }
		local gScale = widget:FindFirstChild("StudioDroidEclipseFit")
		if not (gScale and gScale:IsA("UIScale")) then
			gScale = Instance.new("UIScale")
			gScale.Name = "StudioDroidEclipseFit"
			gScale.Archivable = false
			gScale.Parent = widget
			s.createdScale = true
		end
		s.scaleObj = gScale
		s.scale = gScale.Scale
		saved[widget] = s
	end
	local sz = widget.AbsoluteSize
	local k = 1.0
	if sz.X > 60 and sz.Y > 60 then
		local baseW = isPrimary and 686 or 520
		local baseH = isPrimary and 355 or 180
		k = math.clamp(math.min(1.0, (sz.X - 4) / baseW, (sz.Y - 4) / baseH), 0.55, 1.0)
	end
	if s.scaleObj and s.scaleObj.Parent == widget and math.abs(s.scaleObj.Scale - k) > 1e-3 then
		s.scaleObj.Scale = k
	end
end

-- Keep Moon Animator modals & MenuBar dropdowns readable and inside the phone viewport.
local moonModals = {}      -- [frame] = { scaleObj, scale, created, gui, screenInsets, ignoreInset }

local function restoreMoonModals(keep)
	for frame, s in moonModals do
		if not (keep and keep[frame]) then
			moonModals[frame] = nil
			pcall(function()
				if s.created and s.scaleObj then
					s.scaleObj:Destroy()
				elseif s.scaleObj and s.scaleObj.Parent then
					s.scaleObj.Scale = s.scale
				end
				if s.gui and s.gui.Parent then
					if s.screenInsets ~= nil then s.gui.ScreenInsets = s.screenInsets end
					if s.ignoreInset ~= nil then s.gui.IgnoreGuiInset = s.ignoreInset end
				end
			end)
		end
	end
end

---------------------------------------------------------------------------------------------------------------------
-- Moon's box select under a scaled window. Moon places its selection box (SelectionBoxArea.SelBox) at the press's
-- screen position minus the area's, as an Offset, and sizes it by the drag in screen pixels: right only at scale 1.
-- Under the timeline's UIScale (1.2-1.4 on a phone) every Offset is enlarged again, so the box started right of and
-- below the finger, more the further from the timeline's corner, and its end test (SelBox.AbsolutePosition +
-- Size.Offset against the tracks' screen positions) picked keyframes beside the box. The start Moon writes is put
-- back into the area's own units (divided by the scale), so AbsolutePosition is the finger again; the box's own
-- UIScale of 1/scale draws Moon's screen-pixel Size at its screen size. Size is left as Moon wrote it, so its end
-- test (screen pixels) is right too.
local selFix = { box = nil, conn = nil, ui = nil, written = nil }

local function inheritedScale(obj)
	local k = 1
	while obj and not obj:IsA("LayerCollector") do
		local u = obj:FindFirstChildOfClass("UIScale")
		if u then k *= u.Scale end
		obj = obj.Parent
	end
	return k
end

local function unfixMoonSelBox()
	if selFix.conn then selFix.conn:Disconnect() end
	if selFix.ui then selFix.ui:Destroy() end
	selFix.box, selFix.conn, selFix.ui, selFix.written = nil, nil, nil, nil
end

-- Whether OBJ is drawn: it and every frame above it Visible, its ScreenGui on.
local function shownOnScreen(obj)
	while obj and obj:IsA("GuiObject") do
		if not obj.Visible then return false end
		obj = obj.Parent
	end
	return obj ~= nil and (not obj:IsA("LayerCollector") or obj.Enabled)
end

---------------------------------------------------------------------------------------------------------------------
-- Moon's bottom adjusters: invisible touch zones, the controls left as Moon draws them. The timeline's range bar
-- (BottomSec.ScrollBar: drag to pan, its Start/End handles to zoom), the play range (BottomSec.PlayArea) and the zoom
-- slider's knob and -/+ are 7-12 units: about 4 dp on a phone. Each is published here with a pad (in GUI px) and the
-- area its zone may cover; StudioDroidTouch sends them to the app as "snaps", and a finger landing in one presses
-- the nearest point of the nearest control there instead, its drag keeping that offset (StudioControls). The zones
-- stay inside Moon's window (a little into the rows above the bars, none below: the resize grip is there).
local TARGET_PAD_DP = 12     -- how far around a control its zone reaches
local TARGET_UP_DP = 6       -- how far above the bars' strip the zones may reach
local targetWatch = { frame = nil, conns = {}, queued = false }

local function moonTargetParts(frame)
	local ls = frame:FindFirstChild("LayerSystem", true)
	local timeline = ls and ls:FindFirstChild("Timeline")
	local list = ls and ls:FindFirstChild("LayerList")
	local tBottom = timeline and timeline:FindFirstChild("BottomSec")
	local lBottom = list and list:FindFirstChild("BottomSec")
	if not (tBottom and lBottom) then return nil end
	local function at(root, ...)
		local o = root
		for _, name in { ... } do
			o = o and o:FindFirstChild(name)
		end
		return o
	end
	return {
		{ tBottom, at(tBottom, "ScrollBar", "Bar", "Start"), at(tBottom, "ScrollBar", "Bar", "End"),
			at(tBottom, "ScrollBar", "Bar"), at(tBottom, "PlayArea", "Bar", "Start"),
			at(tBottom, "PlayArea", "Bar", "End"), at(tBottom, "PlayArea", "Bar", "Middle") },
		{ lBottom, at(lBottom, "Zoom", "Slider", "Button"), at(lBottom, "Zoom", "Plus"), at(lBottom, "Zoom", "Minus") },
	}
end

-- For StudioDroidTouch: { { obj = GuiObject, pad = GUI px, clip = { x, y, w, h } }, ... } in GUI pixels.
function _G.__sdTouchTargets()
	local frame = targetWatch.frame
	if not (alive and frame and frame.Parent and Moon.window() and shownOnScreen(frame)) then return {} end
	local groups = moonTargetParts(frame)
	if not groups then return {} end
	local m = _G.__sdMobile
	local dp = type(m) == "table" and tonumber(m.dp) or 1
	local fy = frame.AbsolutePosition.Y + frame.AbsoluteSize.Y
	local out = {}
	for _, g in groups do
		local strip = g[1]
		local up = TARGET_UP_DP * dp
		local top = strip.AbsolutePosition.Y - up
		local clip = { strip.AbsolutePosition.X, top, strip.AbsoluteSize.X, math.max(0, math.min(fy, strip.AbsolutePosition.Y
			+ strip.AbsoluteSize.Y) - top) }
		for i = 2, #g do
			local o = g[i]
			if o and o:IsA("GuiObject") and shownOnScreen(o) and o.AbsoluteSize.X > 0 and o.AbsoluteSize.Y > 0 then
				table.insert(out, { obj = o, pad = TARGET_PAD_DP * dp, clip = clip })
			end
		end
	end
	return out
end

-- The zones follow the controls: the bars move with every pan and zoom, the knob with the slider.
function watchMoonTargets(frame)
	if targetWatch.frame == frame then return end
	for _, c in targetWatch.conns do c:Disconnect() end
	targetWatch.conns = {}
	targetWatch.frame = frame
	local groups = moonTargetParts(frame)
	local function changed()
		if targetWatch.queued then return end
		targetWatch.queued = true
		task.delay(0.25, function()
			targetWatch.queued = false
			if alive then notifyTouchLayout() end
		end)
	end
	for _, g in groups or {} do
		for i = 1, #g do
			local o = g[i]
			if o and o:IsA("GuiObject") then
				table.insert(targetWatch.conns, o:GetPropertyChangedSignal("AbsolutePosition"):Connect(changed))
				table.insert(targetWatch.conns, o:GetPropertyChangedSignal("AbsoluteSize"):Connect(changed))
			end
		end
	end
	notifyTouchLayout()
end

local function unwatchMoonTargets()
	for _, c in targetWatch.conns do c:Disconnect() end
	targetWatch.conns, targetWatch.frame = {}, nil
end

function fixMoonSelBox(frame)
	local areaObj = frame:FindFirstChild("SelectionBoxArea", true)
	local box = areaObj and areaObj:FindFirstChild("SelBox")
	if box == selFix.box and (box == nil or selFix.ui and selFix.ui.Parent == box) then return end
	unfixMoonSelBox()
	if not (box and box:IsA("GuiObject")) then return end
	local ui = Instance.new("UIScale")
	ui.Name = "StudioDroidSelBoxScale"
	ui.Archivable = false
	ui.Parent = box
	selFix.box, selFix.ui = box, ui
	selFix.conn = box:GetPropertyChangedSignal("Position"):Connect(function()
		local p = box.Position
		if p == selFix.written then return end   -- (our own write)
		local k = inheritedScale(box.Parent)
		ui.Scale = 1 / k
		if math.abs(k - 1) < 0.001 then return end
		selFix.written = UDim2.new(p.X.Scale, p.X.Offset / k, p.Y.Scale, p.Y.Offset / k)
		box.Position = selFix.written
	end)
end

local function fitMoonSubwindows(area, top, dockH, dp, mainScale, tablet)
	local g = Moon.global()
	if not g then return end
	local keep = {}
	local minY = top + dockH + 4
	local availW = math.max(120, area.X - 12)
	local availH = math.max(100, area.Y - minY - 8)
	for name, win in pairs(g.Windows) do
		if name ~= "MoonAnimator" and type(win) == "table" and win.Visible and win.UI and win.UI.Parent then
			local f = win.UI
			keep[f] = true
			local u = f:FindFirstChildOfClass("UIScale")
			local created = false
			if not u then
				u = Instance.new("UIScale")
				u.Name = "StudioDroidSubwinScale"
				u.Archivable = false
				u.Parent = f
				created = true
			end
			local mg = win.ScreenGui
			if not moonModals[f] then
				moonModals[f] = {
					scaleObj = u, scale = u.Scale, created = created,
					gui = mg, screenInsets = mg and mg.ScreenInsets, ignoreInset = mg and mg.IgnoreGuiInset,
				}
			end
			if mg and mg.Parent then
				if mg.ScreenInsets ~= Enum.ScreenInsets.None then mg.ScreenInsets = Enum.ScreenInsets.None end
				if not mg.IgnoreGuiInset then mg.IgnoreGuiInset = true end
			end
			local bw = math.max(80, f.Size.X.Offset)
			local bh = math.max(60, f.Size.Y.Offset)
			local maxK = math.min(availW / bw, availH / bh)
			-- Scale Character Inserter, Easy Weld, and other Moon tool windows generously to fit comfortably.
			local lowerName = string.lower(tostring(name))
			local isToolWin = string.find(lowerName, "char", 1, true) ~= nil
				or string.find(lowerName, "insert", 1, true) ~= nil
				or string.find(lowerName, "weld", 1, true) ~= nil
			local targetK
			if isToolWin then
				targetK = tablet and math.clamp(dp * 0.78, 1.15, 1.38) or math.clamp(dp * 0.96 * TEXT_FACTOR, 1.15, 1.65)
			else
				targetK = tablet and math.clamp(dp * 0.68, 0.95, 1.18) or (dp * 0.84 * TEXT_FACTOR)
			end
			local k = math.clamp(math.min(targetK, maxK), 0.72, math.max(0.72, maxK))
			if math.abs(u.Scale - k) > 1e-3 then u.Scale = k end
			local sw, sh = bw * k, bh * k
			local x = math.clamp(f.Position.X.Offset, 6, math.max(6, math.floor(area.X - sw - 6)))
			local y = math.clamp(f.Position.Y.Offset, minY, math.max(minY, math.floor(area.Y - sh - 6)))
			local p = UDim2.fromOffset(x, y)
			if f.Position ~= p then f.Position = p end
		end
	end
	-- Scale and clamp open Moon MenuBar dropdowns (children of MoonAnimator.ScreenGui other than Frame)
	-- so menu items are just as crisp and tappable as the timeline itself.
	local main = Moon.window()
	if main and main.ScreenGui then
		local dropK = math.clamp(mainScale or (dp * 0.80 * TEXT_FACTOR), 1.0, 1.45)
		local dropMinY = top + math.floor(38 * (mainScale or 1))
		for _, ch in main.ScreenGui:GetChildren() do
			if ch ~= main.UI and ch:IsA("GuiObject") and ch.Visible then
				local bw = ch.Size.X.Offset
				local bh = ch.Size.Y.Offset
				if bw > 10 and bh > 10 then
					keep[ch] = true
					local rec = moonModals[ch]
					local u = rec and rec.scaleObj or ch:FindFirstChildOfClass("UIScale")
					if not rec then
						local created = false
						if not u then
							u = Instance.new("UIScale")
							u.Name = "StudioDroidDropdownScale"
							u.Archivable = false
							u.Parent = ch
							created = true
						end
						moonModals[ch] = { scaleObj = u, scale = u.Scale, created = created }
					end
					local maxK = math.min((area.X - 8) / bw, math.max(80, area.Y - dropMinY - 4) / bh)
					local k = math.clamp(math.min(dropK, maxK), 0.85, math.max(0.85, maxK))
					if u and math.abs(u.Scale - k) > 1e-3 then u.Scale = k end
					local sw, sh = bw * k, bh * k
					local x = math.clamp(ch.Position.X.Offset, 2, math.max(2, math.floor(area.X - sw - 2)))
					local y = math.clamp(ch.Position.Y.Offset, dropMinY, math.max(dropMinY, math.floor(area.Y - sh - 2)))
					local p = UDim2.fromOffset(x, y)
					if ch.Position ~= p then ch.Position = p end
				end
			end
		end
	end
	restoreMoonModals(keep)
end

-- Keep Eclipse modals & Rig Tools (Eclipse Helpers) inside the phone viewport.
local function clampEclipsePopups(gui, area, topAbsY)
	if not gui then return end
	local gScale = gui:FindFirstChildOfClass("UIScale")
	local k = gScale and math.max(0.25, gScale.Scale) or 1
	local bottomAbsY = bar.AbsolutePosition.Y + area.Y
	local fl = gui:FindFirstChild("EclipseFloatingVisibility")
	local candidates = {}
	if fl then
		for _, nm in { "EclipseCustomize", "EclipseColorPicker" } do
			local f = fl:FindFirstChild(nm)
			if f and f:IsA("GuiObject") and f.Visible then table.insert(candidates, f) end
		end
	end
	for _, f in candidates do
		local absP, absS = f.AbsolutePosition, f.AbsoluteSize
		local dx, dy = 0, 0
		if absP.X < 4 then dx = 4 - absP.X
		elseif absP.X + absS.X > area.X - 4 then dx = (area.X - 4) - (absP.X + absS.X) end
		if absP.Y < topAbsY + 4 then dy = (topAbsY + 4) - absP.Y
		elseif absP.Y + absS.Y > bottomAbsY - 4 then dy = (bottomAbsY - 4) - (absP.Y + absS.Y) end
		if math.abs(dx) > 1 or math.abs(dy) > 1 then
			f.Position = f.Position + UDim2.fromOffset(math.floor(dx / k), math.floor(dy / k))
		end
	end
end

---------------------------------------------------------------------------------------------------------------------
-- Ctrl held ONLY during actual Eclipse gizmo drags when increments are ON
-- (Eclipse creates workspace.CurrentCamera._EclipseAnimator_DragGuides on the exact frame a gizmo drag starts
-- and destroys it on the exact frame it ends — zero interference with bone clicks or UI!)

local ctrlHeld = false
-- Sent in order: each change used to be its own request, and on a short drag "up" could reach fill.py before "down"
-- (Ctrl then stayed held until fill.py's 15 s watchdog: every drag snapped and every tap was a Ctrl-click, with
-- increments off too, since this side thought Ctrl was up). The touch plugin sends it when it is loaded (its requests
-- to fill.py are known to be allowed); else one request at a time from here, the latest state last.
local ctrlSent, ctrlBusy = false, false
local function setCtrl(down)
	if ctrlHeld == down then return end
	ctrlHeld = down
	local m = _G.__sdMobile
	if type(m) == "table" and typeof(m.ctrl) == "Instance" and m.ctrl:IsA("BindableEvent") then
		m.ctrl:Fire(down)
		ctrlSent = down
		return
	end
	if ctrlBusy then return end
	ctrlBusy = true
	task.spawn(function()
		while ctrlSent ~= ctrlHeld do
			local state = ctrlHeld
			pcall(Http.GetAsync, Http, "http://127.0.0.1:8791/key/ctrl/" .. (state and "down" or "up"), true)
			ctrlSent = state
		end
		ctrlBusy = false
	end)
end

function syncEclipseCtrl()
	if active == Eclipse and Eclipse.incrementsOn and bar.Enabled then
		local cam = workspace.CurrentCamera
		local dragging = cam ~= nil and cam:FindFirstChild("_EclipseAnimator_DragGuides") ~= nil
		setCtrl(dragging)
	else
		setCtrl(false)
	end
end

local camConns = {}
local function watchCamera(cam)
	for _, c in camConns do c:Disconnect() end
	table.clear(camConns)
	if not cam then return end
	table.insert(camConns, cam.ChildAdded:Connect(function(ch)
		if ch.Name == "_EclipseAnimator_DragGuides" then
			syncEclipseCtrl()
		elseif ch.Name == "_EclipseAnimator_Axis" then
			task.defer(refresh)
		end
	end))
	table.insert(camConns, cam.ChildRemoved:Connect(function(ch)
		if ch.Name == "_EclipseAnimator_DragGuides" then
			syncEclipseCtrl()
		end
	end))
end
watchCamera(workspace.CurrentCamera)
local camPropConn = workspace:GetPropertyChangedSignal("CurrentCamera"):Connect(function()
	watchCamera(workspace.CurrentCamera)
end)

local inputEndConn = UIS.InputEnded:Connect(function(input)
	if input.UserInputType == Enum.UserInputType.MouseButton1 then
		setCtrl(false)
		if not resizeIsTouch then endResizeDrag() end
		if pendingResizeApply then
			pendingResizeApply = false
			if alive and _G.__sdAnimatorsApply then
				task.defer(_G.__sdAnimatorsApply)
			end
		end
	elseif resizeIsTouch and input == resizeTouchInput then
		endResizeDrag()
	end
end)

local function hasOpenPopup(kind, gui)
	if kind == Moon then
		return next(moonModals) ~= nil
	elseif kind == Eclipse and gui then
		if not Eclipse.owns3DTap() then return true end
		local _, root = Eclipse.tabs(gui)
		local dd = root and root:FindFirstChild("MenuBarDropdowns")
		if dd then
			for _, ch in dd:GetChildren() do
				if ch:IsA("GuiObject") and ch.Visible then return true end
			end
		end
	end
	return false
end

---------------------------------------------------------------------------------------------------------------------
-- Main apply loop

local shown = {}   -- [frame] = true
local lastLayoutKey = ""

local function animOpt(key, defaultVal)
	local api = _G.VoidStudioAddons
	if api and api.getOption then
		return api.getOption("animators", key, defaultVal)
	end
	return defaultVal
end

local function edgeSnapFor(candidate, tablet)
	local key = candidate == Moon and "moonEdgeSnap" or "eclipseEdgeSnap"
	local api = _G.VoidStudioAddons
	if api and api.isEdgeSnapEnabled then
		return api.isEdgeSnapEnabled("animators", key)
	end
	return not tablet
end

local function controlsEdgeFor(candidate)
	local key = candidate == Moon and "moonControlsEdge" or "eclipseControlsEdge"
	local v = string.lower(tostring(animOpt(key, "right")))
	if v == "left" or v == "top" or v == "bottom" or v == "right" then
		return v
	end
	return "right"
end

-- Eclipse Animator maintains a hidden 1x1 TextBox ("EclipseFocusSink.Sink") and calls CaptureFocus()
-- whenever the pointer is over its UI so desktop Ctrl+C/V/A shortcuts work. On Android that marks Qt's
-- viewport ImEnabled=true and pulls up the on-screen keyboard on every tap. Neutralize only that hidden
-- focus sink in mobile mode so real Eclipse text fields (search, rename, numbers) still work normally.
local neutralizedSinks = setmetatable({}, { __mode = "k" })

local function isEclipseFocusSink(obj)
	return obj ~= nil and obj:IsA("TextBox") and obj.Name == "Sink"
		and obj.Parent ~= nil and obj.Parent.Name == "EclipseFocusSink"
end

local function neutralizeSinkBox(box)
	if not isEclipseFocusSink(box) then return end
	if not neutralizedSinks[box] then
		neutralizedSinks[box] = { Visible = box.Visible, TextEditable = box.TextEditable }
	end
	pcall(function()
		if box.TextEditable then box.TextEditable = false end
		if box.Visible then box.Visible = false end
		if box:IsFocused() then box:ReleaseFocus() end
	end)
end

local function neutralizeEclipseFocusSinks(mobile)
	if not mobile then
		for box, orig in neutralizedSinks do
			neutralizedSinks[box] = nil
			pcall(function()
				if box and box.Parent then
					box.Visible = orig.Visible
					box.TextEditable = orig.TextEditable
				end
			end)
		end
		return
	end
	for _, holder in CoreGui:GetChildren() do
		if holder.Name == "EclipseFocusSink" then
			local sink = holder:FindFirstChild("Sink")
			if sink then neutralizeSinkBox(sink) end
		end
	end
	local gui = Eclipse.gui()
	if gui and gui:IsA("DockWidgetPluginGui") then
		local holder = gui:FindFirstChild("EclipseFocusSink")
		local sink = holder and holder:FindFirstChild("Sink")
		if sink then neutralizeSinkBox(sink) end
	end
	local focused = UIS:GetFocusedTextBox()
	if focused and isEclipseFocusSink(focused) then
		neutralizeSinkBox(focused)
	end
end

local eclipseFocusConn = UIS.TextBoxFocused:Connect(function(box)
	if not alive then return end
	local m = _G.__sdMobile
	if type(m) == "table" and m.mobile == true and isEclipseFocusSink(box) then
		neutralizeSinkBox(box)
		task.defer(function()
			if alive and box and box.Parent and box:IsFocused() then
				pcall(function() box:ReleaseFocus() end)
			end
		end)
	end
end)

-- Track a floating (non-snapped) animator window's live position & size so the attached control bar
-- follows smoothly on every frame as the user drags or resizes Moon Animator or Eclipse Animator.
local floatingWatch = { frame = nil, conns = {}, kind = nil, area = nil, topOffset = 0, dp = 1, tablet = false, edge = "right" }
local layoutFloatingDock -- forward

local function unwatchFloatingFrame()
	for _, c in floatingWatch.conns do c:Disconnect() end
	floatingWatch.conns = {}
	floatingWatch.frame = nil
end

local function watchFloatingFrame(kind, frame, area, topOffset, dp, tablet, edge)
	floatingWatch.kind = kind
	floatingWatch.area = area
	floatingWatch.topOffset = topOffset
	floatingWatch.dp = dp
	floatingWatch.tablet = tablet
	floatingWatch.edge = edge
	if floatingWatch.frame == frame then return end
	unwatchFloatingFrame()
	if not (frame and frame:IsA("GuiObject")) then return end
	floatingWatch.frame = frame
	local function reposition()
		if not alive or not bar.Enabled or floatingWatch.frame ~= frame or not frame.Parent then return end
		layoutFloatingDock(floatingWatch.kind, frame, floatingWatch.area, floatingWatch.topOffset, floatingWatch.dp, floatingWatch.tablet, floatingWatch.edge)
	end
	table.insert(floatingWatch.conns, frame:GetPropertyChangedSignal("AbsolutePosition"):Connect(reposition))
	table.insert(floatingWatch.conns, frame:GetPropertyChangedSignal("AbsoluteSize"):Connect(reposition))
end

layoutFloatingDock = function(kind, frame, area, topOffset, dp, tablet, edge)
	edge = edge or "right"
	local horizontal = edge == "top" or edge == "bottom"
	local padDp = 3
	local topExtraDp = kind == Moon and 3 or 0
	local sideDp = tablet and 24 or 28
	local gapPx = 3
	local hasFrame = frame ~= nil and frame:IsA("GuiObject") and frame.AbsoluteSize.X > 40 and frame.AbsoluteSize.Y > 40
	local fx, fy, fw, fh
	if hasFrame then
		local barPos = bar.AbsolutePosition
		fx = frame.AbsolutePosition.X - barPos.X
		fy = frame.AbsolutePosition.Y - barPos.Y
		fw = frame.AbsoluteSize.X
		fh = frame.AbsoluteSize.Y
	end

	if horizontal then
		local dockH = math.clamp(math.floor((sideDp + 2 * padDp + topExtraDp) * dp + 0.5), 36, math.floor(area.Y * 0.14))
		local idealW = math.floor((sideDp * 5 + 2 * padDp + 16) * dp + 0.5)
		local dockW = math.clamp(idealW, 136, math.max(136, area.X - 8))
		local dockX, dockY
		if hasFrame then
			dockX = math.clamp(fx + (fw - dockW) * 0.5, 2, math.max(2, area.X - dockW - 2))
			if edge == "top" then
				dockY = math.clamp(fy - dockH - gapPx, topOffset + 2, math.max(topOffset + 2, area.Y - dockH - 2))
			else
				dockY = math.clamp(fy + fh + gapPx, topOffset + 2, math.max(topOffset + 2, area.Y - dockH - 2))
			end
		else
			dockX = math.max(2, math.floor((area.X - dockW) * 0.5))
			dockY = edge == "top" and (topOffset + 4) or math.max(topOffset + 4, area.Y - dockH - 4)
		end
		layoutDock(dockX, dockY, dockW, dockH, dp, topExtraDp, sideDp, true)
	else
		local dockW = math.clamp(math.floor((sideDp + 2 * padDp) * dp + 0.5), 36, math.floor(area.X * 0.14))
		local idealH = math.floor((sideDp * 5 + 2 * padDp + topExtraDp + 16) * dp + 0.5)
		local maxH = math.max(120, area.Y - topOffset - 8)
		local dockH = math.clamp(idealH, 120, maxH)
		if hasFrame and fh < dockH then
			dockH = math.clamp(fh, math.min(110, maxH), maxH)
		end
		local dockX, dockY
		if hasFrame then
			if edge == "left" then
				dockX = math.clamp(fx - dockW - gapPx, 2, math.max(2, area.X - dockW - 2))
			else
				dockX = math.clamp(fx + fw + gapPx, 2, math.max(2, area.X - dockW - 2))
			end
			dockY = math.clamp(fy, topOffset + 2, math.max(topOffset + 2, area.Y - dockH - 2))
		else
			dockX = edge == "left" and 2 or math.max(2, area.X - dockW - 2)
			dockY = topOffset + 6
		end
		layoutDock(dockX, dockY, dockW, dockH, dp, topExtraDp, sideDp, false)
	end
end

local ensurePresetScrollOverlay -- forward

function _G.__sdAnimatorsApply()
	if not alive then return end
	local m = _G.__sdMobile
	local mobile = type(m) == "table" and m.mobile == true
	local now = {}
	local kind = nil
	local kindGui = nil
	local dockH = 0
	local owns3D = false
	local wantTransportBar = tostring(animOpt("transportBar", "on")) ~= "off"
	local wantDockFit = tostring(animOpt("dockWidgetFit", "on")) ~= "off"
	local floatingDockActive = false
	neutralizeEclipseFocusSinks(mobile)
	if ensurePresetScrollOverlay then
		ensurePresetScrollOverlay(mobile)
	end

	if mobile then
		local camera = workspace.CurrentCamera
		local area = bar.AbsoluteSize
		if area.X < 100 or area.Y < 100 then
			area = camera and camera.ViewportSize or Vector2.zero
		end
		local topOffset = math.max(0, tonumber(m.top) or 0)
		local topAbsY = bar.AbsolutePosition.Y + topOffset
		local dp = math.max(0.1, tonumber(m.dp) or 1)
		local landscape = m.landscape == true or area.X > area.Y * 1.15
		local tablet = (_G.VoidStudioAddons and _G.VoidStudioAddons.isTablet and _G.VoidStudioAddons.isTablet())
			or m.formFactor == "tablet" or m.tablet == true

		if area.X > 100 and area.Y > 100 then
			-- 1. Check active timeline animators (Moon first if both timelines are open).
			for _, candidate in { Moon, Eclipse } do
				local frame, gui = candidate.find()
				if frame then
					local edge = controlsEdgeFor(candidate)
					if candidate == Eclipse then
						Eclipse.watchTimeLabel(frame)
					end
					if candidate == Eclipse and gui and gui:IsA("DockWidgetPluginGui") then
						if wantDockFit then
							fitEclipseDockWidget(gui, false)
							now[gui] = true
						end
						dockH = 0
						kind = candidate
						kindGui = gui
						owns3D = candidate.owns3DTap()
						if wantTransportBar then
							layoutFloatingDock(candidate, nil, area, topOffset, dp, tablet, edge)
						end
						break
					end
					if edgeSnapFor(candidate, tablet) then
						local mainScale
						dockH, mainScale = placeTimeline(candidate, frame, gui, area, topAbsY, topOffset, dp, landscape, tablet, edge, wantTransportBar)
						now[frame] = true
						kind = candidate
						kindGui = gui
						owns3D = candidate.owns3DTap()
						if candidate == Moon then
							fitMoonSubwindows(area, topOffset, dockH, dp, mainScale, tablet)
							fixMoonSelBox(frame)
							watchMoonTargets(frame)
						else
							clampEclipsePopups(gui, area, topAbsY)
						end
					else
						-- Edge snap is off (default on tablets): leave the animator window floating freely,
						-- while attaching the transport/toggle bar directly to the window's preferred edge.
						dockH = 0
						kind = candidate
						kindGui = gui
						owns3D = candidate.owns3DTap()
						if wantTransportBar then
							layoutFloatingDock(candidate, frame, area, topOffset, dp, tablet, edge)
							watchFloatingFrame(candidate, frame, area, topOffset, dp, tablet, edge)
							floatingDockActive = true
						end
						if candidate == Moon then
							fitMoonSubwindows(area, topOffset, 0, dp, 1.0, tablet)
							fixMoonSelBox(frame)
							watchMoonTargets(frame)
						end
					end
					break
				end
			end

			-- Also fit standalone Moon tool windows (Character Inserter, Easy Weld) even when
			-- Moon Animator's main timeline is not open.
			if kind ~= Moon and Moon.global() then
				fitMoonSubwindows(area, topOffset, dockH, dp, nil, tablet)
			end

			-- 2. If Eclipse's Home/Recovery/Settings screen (Primary) is open while no Eclipse timeline is active,
			--    fit it cleanly when edge snap is enabled (Phone default) or inside a DockWidgetPluginGui.
			if kind ~= Eclipse then
				local primary, gui = Eclipse.findPrimary()
				if primary then
					if gui and gui:IsA("DockWidgetPluginGui") then
						if wantDockFit then
							fitEclipseDockWidget(gui, true)
							now[gui] = true
						end
					elseif edgeSnapFor(Eclipse, tablet) then
						local primTop = kind ~= nil and (topOffset + dockH + 4) or topOffset
						placeEclipsePrimary(primary, gui, area, topAbsY, primTop, dp, tablet)
						now[primary] = true
						clampEclipsePopups(gui, area, topAbsY)
					end
				end
			end
		end
	end

	if not floatingDockActive then
		unwatchFloatingFrame()
	end

	if not mobile or (kind ~= Moon and not Moon.global()) then
		restoreMoonModals(nil)
	end

	local changed = false
	for frame in shown do
		if not now[frame] then
			forget(frame)
			changed = true
		end
	end
	for frame in now do
		if not shown[frame] then changed = true end
	end
	shown = now

	if kind ~= active then
		active = kind
		changed = true
		syncEclipseCtrl()
	end

	local wantBar = kind ~= nil and wantTransportBar
	if bar.Enabled ~= wantBar then
		bar.Enabled = wantBar
		changed = true
	end
	local wantGrip = wantBar and (dockH > 0) and not (kindGui and kindGui:IsA("DockWidgetPluginGui")) and (resizing or not hasOpenPopup(kind, kindGui))
	if resizeGrip.Visible ~= wantGrip then
		resizeGrip.Visible = wantGrip
		changed = true
	end

	_G.__sdAnimatorOwns3DTap = owns3D

	-- Notify StudioDroidTouch to refresh Android touch blocks immediately whenever animator geometry changes.
	local edgeNow = kind and controlsEdgeFor(kind) or "none"
	local pPos = panel.Position
	local key = string.format("%s:%s:%s:%s:%d:%d:%d:%d", kind and kind.name or "none", edgeNow, tostring(wantBar), tostring(wantGrip), dockH, next(shown) and 1 or 0, pPos.X.Offset, pPos.Y.Offset)
	if changed or key ~= lastLayoutKey then
		lastLayoutKey = key
		notifyTouchLayout()
	end

	refresh()
end

task.spawn(function()
	while alive do
		if not resizing then
			pcall(_G.__sdAnimatorsApply)
		end
		task.wait(0.25)
	end
end)

---------------------------------------------------------------------------------------------------------------------
-- Moon's lists scroll with a finger. Its lists (the timeline's rig/track list, the Character Inserter, file lists,
-- checklists...) are Moon's own scroller: a "View" frame whose "Canvas" moves on the mouse wheel, beside a narrow
-- "ScrollbarFrame". On the phone a finger drag on the rows did nothing and the bar is a few pixels wide. A vertical
-- drag that starts on a list now moves it with the finger (after a little travel, so a tap on a row stays a tap),
-- through Moon's own scroller code (clamping, its scrollbar; the timeline follows the rig list's canvas by itself).

local MOON_SCROLL_SLOP = 8   -- screen px of vertical travel before a press on a list becomes a scroll
local moonViewCache = { at = 0, views = {} }
local moonScroll = { global = nil, class = nil }
local moonDrag = nil         -- { view, input, startY, startPos, scale, scrolling }

local function moonViews()
	local now = os.clock()
	if now - moonViewCache.at < 2 then return moonViewCache.views end
	local views = {}
	local g = Moon.global()
	for _, w in pairs(g and g.Windows or {}) do
		local sg = type(w) == "table" and w.ScreenGui
		if typeof(sg) == "Instance" and sg.Parent then
			for _, d in sg:GetDescendants() do
				if d.Name == "View" and d:IsA("GuiObject") and d.Parent
					and d.Parent:FindFirstChild("ScrollbarFrame") then
					table.insert(views, d)
				end
			end
		end
	end
	moonViewCache.at, moonViewCache.views = now, views
	return views
end

-- Moon's Character Inserter -> Presets tab connects ViewportFrame.InputBegan (fires immediately on finger-down!),
-- so any scroll drag starting on a preset immediately inserted a rig before travel reached MOON_SCROLL_SLOP.
-- Place a transparent Active TextButton overlay directly over Presets' View while its Canvas is mounted so
-- finger-down is absorbed by the overlay; drags scroll cleanly without inserting, and taps (< slop) invoke
-- CharacterInserter.ParentRig on release for the preset under the tap point.
local presetOverlays = setmetatable({}, { __mode = "k" }) -- [view] = TextButton

local function findMoonPresetsView()
	local g = Moon.global()
	if not (g and type(g.Windows) == "table") then return nil, nil end
	local function extract(ci)
		if type(ci) ~= "table" or not ci.Visible or type(ci.ParentRig) ~= "function" then return nil, nil end
		local presets = type(ci.g_e) == "table" and ci.g_e.Presets or nil
		local ui = type(presets) == "table" and presets.UI or (typeof(presets) == "Instance" and presets or nil)
		local view = typeof(ui) == "Instance" and ui:FindFirstChild("View") or nil
		if view and view:IsA("GuiObject") then
			return view, ci
		end
		return nil, nil
	end
	local v, w = extract(g.Windows.CharacterInserter)
	if v then return v, w end
	for _, win in pairs(g.Windows) do
		v, w = extract(win)
		if v then return v, w end
	end
	return nil, nil
end

local function clearPresetOverlays()
	for view, ov in presetOverlays do
		presetOverlays[view] = nil
		if ov and ov.Parent then
			pcall(function() ov:Destroy() end)
		end
	end
end

ensurePresetScrollOverlay = function(mobile)
	if not mobile then
		clearPresetOverlays()
		return
	end
	local view = findMoonPresetsView()
	for v, ov in presetOverlays do
		if v ~= view or not (v and v.Parent) then
			presetOverlays[v] = nil
			if ov and ov.Parent then pcall(function() ov:Destroy() end) end
		end
	end
	if not view then return end
	local hasCanvas = view:FindFirstChild("Canvas") ~= nil
	local ov = presetOverlays[view]
	if not (ov and ov.Parent == view) then
		ov = view:FindFirstChild("StudioDroidPresetScrollOverlay")
		if not (ov and ov:IsA("TextButton")) then
			ov = Instance.new("TextButton")
			ov.Name = "StudioDroidPresetScrollOverlay"
			ov.Text = ""
			ov.AutoButtonColor = false
			ov.BackgroundTransparency = 1
			ov.BorderSizePixel = 0
			ov.Active = true
			ov.Size = UDim2.fromScale(1, 1)
			ov.ZIndex = 9999
			ov.Archivable = false
			ov.Parent = view
		end
		presetOverlays[view] = ov
	end
	if ov.Visible ~= hasCanvas then
		ov.Visible = hasCanvas
		moonViewCache.at = 0
	end
end

local function insertMoonPresetAt(view, ciWin, p)
	local g = Moon.global()
	local rigs = g and g.rigs
	local canvas = view and view:FindFirstChild("Canvas")
	if not (rigs and type(ciWin) == "table" and type(ciWin.ParentRig) == "function" and canvas) then
		return
	end
	for _, ch in canvas:GetChildren() do
		if ch:IsA("GuiObject") and ch.Visible then
			local pos, sz = ch.AbsolutePosition, ch.AbsoluteSize
			if p.X >= pos.X and p.Y >= pos.Y and p.X < pos.X + sz.X and p.Y < pos.Y + sz.Y then
				local template = typeof(rigs) == "Instance" and rigs:FindFirstChild(ch.Name)
					or (type(rigs) == "table" and rigs[ch.Name] or nil)
				if template then
					pcall(function()
						ciWin.ParentRig(template:Clone())
					end)
				end
				return
			end
		end
	end
end

local function moonViewAt(p)
	local best, bestArea = nil, math.huge
	for _, v in moonViews() do
		if v.Parent and v:FindFirstChild("Canvas") then
			local pos, size = v.AbsolutePosition, v.AbsoluteSize
			if p.X >= pos.X and p.Y >= pos.Y and p.X < pos.X + size.X and p.Y < pos.Y + size.Y
				and size.X * size.Y < bestArea and shownOnScreen(v) then
				best, bestArea = v, size.X * size.Y
			end
		end
	end
	return best
end

local function moonSetCanvas(view, y)
	local g = Moon.global()
	if moonScroll.global ~= g then
		moonScroll.global, moonScroll.class = g, false
		local mod = g and type(g.class) == "table" and g.class.MoonScroll
		if typeof(mod) == "Instance" and mod:IsA("ModuleScript") then
			local ok, cls = pcall(require, mod)
			if ok and type(cls) == "table" and type(cls.SetCanvasPosition) == "function" then moonScroll.class = cls end
		end
	end
	if moonScroll.class and pcall(moonScroll.class.SetCanvasPosition, { Canvas = view.Canvas, UI = view.Parent }, y) then
		return
	end
	local canvas = view.Canvas   -- (no scroller class: the canvas alone)
	local maxY = math.max(0, canvas.Size.Y.Offset - view.AbsoluteSize.Y)
	canvas.Position = UDim2.new(0, 0, 0, -math.clamp(y, 0, maxY))
end

local function pointerY(input)
	return input.UserInputType == Enum.UserInputType.Touch and input.Position.Y or UIS:GetMouseLocation().Y
end

local function releaseMoonScrollShield(d)
	if not d then return end
	if d.shield and d.shield.Parent then
		pcall(function() d.shield:Destroy() end)
	end
	d.shield = nil
	if d.mutedButtons then
		for _, btn in d.mutedButtons do
			pcall(function()
				if btn and btn.Parent then btn.Active = true end
			end)
		end
		d.mutedButtons = nil
	end
end

local function activateMoonScrollShield(d)
	if not (d and d.view and d.view.Parent) then return end
	-- Suppress button clicks (e.g. Character Inserter R6 preset buttons) once a vertical drag
	-- becomes a scroll, by muting child GuiButtons and absorbing the pointer release on a shield.
	local muted = {}
	local canvas = d.view:FindFirstChild("Canvas")
	if canvas then
		for _, desc in canvas:GetDescendants() do
			if desc:IsA("GuiButton") and desc.Active then
				pcall(function()
					desc.Active = false
					table.insert(muted, desc)
				end)
			end
		end
	end
	d.mutedButtons = muted
	local shield = Instance.new("TextButton")
	shield.Name = "StudioDroidScrollShield"
	shield.Text = ""
	shield.AutoButtonColor = false
	shield.BackgroundTransparency = 1
	shield.BorderSizePixel = 0
	shield.Size = UDim2.fromScale(1, 1)
	shield.ZIndex = 9999
	shield.Archivable = false
	shield.Parent = d.view
	d.shield = shield
end

local function pointerPos(input)
	if input.UserInputType == Enum.UserInputType.Touch then
		return Vector2.new(input.Position.X, input.Position.Y)
	end
	return UIS:GetMouseLocation()
end

local moonScrollBegan = UIS.InputBegan:Connect(function(input)
	local kind = input.UserInputType
	if kind ~= Enum.UserInputType.MouseButton1 and kind ~= Enum.UserInputType.Touch then return end
	if moonDrag then
		releaseMoonScrollShield(moonDrag)
		moonDrag = nil
	end
	if not Moon.global() then return end
	local p = pointerPos(input)
	local view = moonViewAt(p)
	if not view then return end
	local canvas = view:FindFirstChild("Canvas")
	if not canvas then return end
	local scale = canvas.Size.Y.Offset > 0 and canvas.AbsoluteSize.Y / canvas.Size.Y.Offset or 1
	local scrollable = canvas.Size.Y.Offset > view.AbsoluteSize.Y / math.max(scale, 0.01)
	local presetView, ciWin = findMoonPresetsView()
	local isPreset = (view == presetView) and presetOverlays[view] ~= nil and presetOverlays[view].Visible
	if not scrollable and not isPreset then return end   -- all of it shows
	moonDrag = { view = view, input = kind == Enum.UserInputType.Touch and input or nil, startY = p.Y, startP = p,
		startPos = -canvas.Position.Y.Offset, scale = math.max(scale, 0.01), scrolling = false, moved = false,
		scrollable = scrollable, presetWin = isPreset and ciWin or nil }
end)

local moonScrollChanged = UIS.InputChanged:Connect(function(input)
	local d = moonDrag
	if not d then return end
	if d.input then
		if input ~= d.input then return end
	elseif input.UserInputType ~= Enum.UserInputType.MouseMovement then
		return
	end
	if not d.view.Parent then
		releaseMoonScrollShield(d)
		moonDrag = nil
		return
	end
	local cur = pointerPos(input)
	if not d.moved and (cur - d.startP).Magnitude >= MOON_SCROLL_SLOP then
		d.moved = true
	end
	if not d.scrollable then return end
	local dy = cur.Y - d.startY
	if not d.scrolling then
		if math.abs(dy) < MOON_SCROLL_SLOP then return end
		d.scrolling = true
		if not d.presetWin then
			activateMoonScrollShield(d)
		end
		d.startY += dy > 0 and MOON_SCROLL_SLOP or -MOON_SCROLL_SLOP   -- no jump by the slop
		dy = cur.Y - d.startY
	end
	moonSetCanvas(d.view, d.startPos - dy / d.scale)
end)

local moonScrollEnded = UIS.InputEnded:Connect(function(input)
	local d = moonDrag
	if d and (input == d.input or (not d.input and input.UserInputType == Enum.UserInputType.MouseButton1)) then
		moonDrag = nil
		if d.scrolling then
			-- Release after the current frame so Roblox finishes dispatching MouseButton1Up onto the shield.
			task.delay(0.06, function() releaseMoonScrollShield(d) end)
		else
			local endP = pointerPos(input)
			local dragged = d.moved or (endP - d.startP).Magnitude >= MOON_SCROLL_SLOP
			if not dragged and d.presetWin and d.view and d.view.Parent then
				local vp, vs = d.view.AbsolutePosition, d.view.AbsoluteSize
				if endP.X >= vp.X and endP.Y >= vp.Y and endP.X < vp.X + vs.X and endP.Y < vp.Y + vs.Y then
					insertMoonPresetAt(d.view, d.presetWin, d.startP)
				end
			end
			releaseMoonScrollShield(d)
		end
	end
end)

local function cleanup()
	if not alive then return end
	alive = false
	unwatchFloatingFrame()
	neutralizeEclipseFocusSinks(false)
	clearPresetOverlays()
	if eclipseFocusConn then eclipseFocusConn:Disconnect() end
	releaseMoonScrollShield(moonDrag)
	moonDrag = nil
	unfixMoonSelBox()
	unwatchMoonTargets()
	_G.__sdTouchTargets = nil
	moonScrollBegan:Disconnect()
	moonScrollChanged:Disconnect()
	moonScrollEnded:Disconnect()
	resizing = false
	_G.__sdAnimatorOwns3DTap = false
	setCtrl(false)
	for _, c in camConns do c:Disconnect() end
	table.clear(camConns)
	if camPropConn then camPropConn:Disconnect() end
	if inputEndConn then inputEndConn:Disconnect() end
	if resizeChangeConn then resizeChangeConn:Disconnect() end
	if resizeFocusConn then resizeFocusConn:Disconnect() end
	if Eclipse.timeConn then Eclipse.timeConn:Disconnect() end
	restoreMoonModals(nil)
	for frame in shown do forget(frame) end
	shown = {}
	for root, rec in boostedRoots do
		if rec.conn then rec.conn:Disconnect() end
	end
	table.clear(boostedRoots)
	moonViewCache.at, moonViewCache.views = 0, {}
	moonScroll.global, moonScroll.class = nil, nil
	eclipseStyleCache, eclipseStyleAnim = nil, nil
	if bar and bar.Parent then bar:Destroy() end
	_G.__sdAnimatorsApply = nil
	_G.__sdAnimatorsCleanup = nil
	notifyTouchLayout()
end

_G.__sdAnimatorsCleanup = cleanup
local addonSpec = {
	id = "animators",
	name = "Moon & Eclipse Animators",
	version = "1.3",
	formFactors = { phone = true, tablet = true },
	excludeCoreGuis = { "StudioDroidAnimatorBar", "MoonAnimator", "Eclipse" },
	excludeWidgetScale = { "Eclipse Animator", "Eclipse Editor" },
	matchWidget = function(widget)
		if isEclipseDockWidget(widget) then
			return "allow-noscale"
		end
		return nil
	end,
	onStateChange = function()
		if alive and _G.__sdAnimatorsApply then
			pcall(_G.__sdAnimatorsApply)
		end
	end,
	touchTargets = function()
		local f = _G.__sdTouchTargets
		return type(f) == "function" and f() or {}
	end,
	cleanup = cleanup,
}
if _G.VoidStudioAddons and _G.VoidStudioAddons.register then
	_G.VoidStudioAddons.register(addonSpec)
else
	_G.__sdPendingAddons = _G.__sdPendingAddons or {}
	table.insert(_G.__sdPendingAddons, addonSpec)
end
if plugin then
	plugin.Unloading:Connect(cleanup)
end
