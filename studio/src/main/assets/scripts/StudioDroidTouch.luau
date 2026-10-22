--!nonstrict
--[[
Studio Droid Touch: a touch layout for Roblox Studio on a phone, drawn by Studio itself.

A user plugin (installed by the app into the prefix's Plugins folder) that lays a touch UI over Studio's
3D view, laid out like WebStudio's phone layout: a tab bar (a rail in landscape) switches between the
View (the 3D view with the tools, camera pads and the selection) and full-size Explorer, Properties,
Insert and Output tabs. It is on in the app's mobile mode (where the 3D view is all that shows and covers
most of the display, SD_DISPLAY); otherwise the Plugins tab's Touch UI button turns it on or off.
It talks to Studio directly (Selection, ChangeHistoryService, ReflectionService), so nothing goes through
the MCP server, a web page or screenshots.

Its look comes from Roblox's Foundation design tokens (Studio's own UI system). User plugins cannot
require Studio's CorePackages, so the app reads the tokens from the installed Studio and writes them in
below (SD_TOKENS), with the screen's density (SD_UISCALE). Icons are Studio's own (rbxasset://), and the
class icons come from StudioService, so both follow Studio's theme and updates.

The file also runs without a `plugin` (pasted into Studio's command bar or sent through MCP's
execute_luau) for testing; then the ribbon tools and opening scripts are unavailable.
]]

local TOKENS = --[[SD_TOKENS]] nil
local UI_SCALE = --[[SD_UISCALE]] nil   -- Android dp per Studio GUI unit
local DISPLAY = --[[SD_DISPLAY]] nil    -- { width, height } of the phone's display in pixels
local DPI = --[[SD_DPI]] nil            -- Studio's DPI (a GUI unit is DPI / 96 pixels)

local CoreGui = game:GetService("CoreGui")
local Selection = game:GetService("Selection")
local CHS = game:GetService("ChangeHistoryService")
local StudioService = game:GetService("StudioService")
local ReflectionService = game:GetService("ReflectionService")
local UIS = game:GetService("UserInputService")
local RunService = game:GetService("RunService")

local plugin = plugin -- nil when run outside a plugin
local NAME = "StudioDroidTouch"

-- Only in the edit datamodel: during a play test Studio's own play UI is what the user needs.
if RunService:IsRunning() and not RunService:IsEdit() then
	return
end

---------------------------------------------------------------- theme
-- Fallback: Foundation's Default theme values (used only if the app did not write the tokens in).
local FALLBACK = {
	Dark = { bg0 = { Color3.fromRGB(18, 18, 21), 0 }, bg1 = { Color3.fromRGB(25, 26, 31), 0 }, bg2 = { Color3.fromRGB(32, 34, 39), 0 },
		bg3 = { Color3.fromRGB(39, 41, 48), 0 }, nav = { Color3.fromRGB(18, 18, 21), 0 }, scrim = { Color3.fromRGB(10, 10, 14), 0.25 },
		shadow = { Color3.fromRGB(0, 0, 0), 0.5 }, text = { Color3.fromRGB(247, 247, 248), 0 }, text2 = { Color3.fromRGB(213, 215, 221), 0 },
		text3 = { Color3.fromRGB(188, 190, 200), 0 }, link = { Color3.fromRGB(82, 139, 255), 0 }, stroke = { Color3.fromRGB(208, 217, 251), 0.88 },
		strokeMuted = { Color3.fromRGB(208, 217, 251), 0.92 }, hover = { Color3.fromRGB(208, 217, 251), 0.92 }, press = { Color3.fromRGB(208, 217, 251), 0.88 },
		btn = { Color3.fromRGB(208, 217, 251), 0.88 }, btnText = { Color3.fromRGB(247, 247, 248), 0 }, emph = { Color3.fromRGB(51, 95, 255), 0 },
		emphText = { Color3.fromRGB(247, 247, 248), 0 }, soft = { Color3.fromRGB(51, 95, 255), 0.6 }, success = { Color3.fromRGB(57, 197, 130), 0 },
		warning = { Color3.fromRGB(242, 186, 42), 0 }, alert = { Color3.fromRGB(223, 40, 31), 0 }, overMedia = { Color3.fromRGB(25, 26, 31), 0.08 },
		radiusS = 4, radiusM = 8, radiusL = 16, input = 40, inputS = 32, icon = 20 },
	Light = { bg0 = { Color3.fromRGB(255, 255, 255), 0 }, bg1 = { Color3.fromRGB(247, 247, 248), 0 }, bg2 = { Color3.fromRGB(255, 255, 255), 0 },
		bg3 = { Color3.fromRGB(247, 247, 248), 0 }, nav = { Color3.fromRGB(255, 255, 255), 0 }, scrim = { Color3.fromRGB(10, 10, 14), 0.5 },
		shadow = { Color3.fromRGB(0, 0, 0), 0.5 }, text = { Color3.fromRGB(32, 34, 39), 0 }, text2 = { Color3.fromRGB(73, 77, 90), 0 },
		text3 = { Color3.fromRGB(106, 111, 129), 0 }, link = { Color3.fromRGB(20, 70, 255), 0 }, stroke = { Color3.fromRGB(27, 37, 75), 0.88 },
		strokeMuted = { Color3.fromRGB(27, 37, 75), 0.92 }, hover = { Color3.fromRGB(27, 37, 75), 0.92 }, press = { Color3.fromRGB(27, 37, 75), 0.88 },
		btn = { Color3.fromRGB(27, 37, 75), 0.88 }, btnText = { Color3.fromRGB(32, 34, 39), 0 }, emph = { Color3.fromRGB(51, 95, 255), 0 },
		emphText = { Color3.fromRGB(247, 247, 248), 0 }, soft = { Color3.fromRGB(51, 95, 255), 0.7 }, success = { Color3.fromRGB(57, 197, 130), 0 },
		warning = { Color3.fromRGB(242, 186, 42), 0 }, alert = { Color3.fromRGB(223, 40, 31), 0 }, overMedia = { Color3.fromRGB(247, 247, 248), 0.08 },
		radiusS = 4, radiusM = 8, radiusL = 16, input = 40, inputS = 32, icon = 20 },
}
TOKENS = TOKENS or FALLBACK

local FONT = "rbxasset://fonts/families/BuilderSans.json"
local W = Enum.FontWeight

local function studioTheme()
	local ok, name = pcall(function() return settings().Studio.Theme.Name end)
	return (ok and name == "Light") and "Light" or "Dark"
end
local themeName = studioTheme()
local T = TOKENS[themeName] or FALLBACK[themeName]

-- Studio's icons, from its content folder; the theme picks the Dark or Light variant.
local ICONS = {
	select = "DraggerTools/%s/Standard/Select", move = "DraggerTools/%s/Standard/Move", scale = "DraggerTools/%s/Standard/Scale",
	rotate = "InsertableObjects/%s/Standard/Rotate", undo = "Clipboard/%s/Standard/Undo", redo = "Clipboard/%s/Standard/Redo",
	duplicate = "Clipboard/%s/Standard/Duplicate", explorer = "WidgetIcons/%s/Standard/Explorer",
	properties = "WidgetIcons/%s/Standard/Properties", insert = "WidgetIcons/%s/Standard/InsertObject",
	focus = "Navigation/%s/Standard/ZoomTo", zoomIn = "Navigation/%s/Standard/ZoomIn", zoomOut = "Navigation/%s/Standard/ZoomOut",
	close = "Navigation/%s/Standard/CloseWidget", more = "Navigation/%s/Standard/More", group = "Utility/%s/Standard/Group",
	right = "Navigation/%s/Standard/ArrowRight", down = "Navigation/%s/Standard/ArrowDown", stop = "GenerativeAI/%s/Standard/StopGray",
	pan = "Cursors/%s/Standard/PanCamera", view = "InsertableObjects/%s/Standard/Part",
	output = "WidgetIcons/%s/Standard/Output",
}
local function iconUrl(name)
	return "rbxasset://studio_svg_textures/Shared/" .. ICONS[name]:format(themeName) .. "@2x.png"
end

---------------------------------------------------------------- tiny UI kit
local painted = {} -- { instance, property, token } re-applied when Studio's theme changes
local TRANSPARENCY = { BackgroundColor3 = "BackgroundTransparency", TextColor3 = "TextTransparency",
	ImageColor3 = "ImageTransparency", Color = "Transparency", PlaceholderColor3 = false }

local function applyPaint(p)
	local inst, prop, key = p[1], p[2], p[3]
	if prop == "Image" then
		inst.Image = iconUrl(key)
		return
	end
	local c = T[key]
	inst[prop] = c[1]
	local tp = TRANSPARENCY[prop]
	if tp then inst[tp] = c[2] end
end
local function paint(inst, prop, key)
	local p = { inst, prop, key }
	table.insert(painted, p)
	applyPaint(p)
	return inst
end

local function make(class, props, children)
	local inst = Instance.new(class)
	local parent
	for k, v in props or {} do
		if k == "Parent" then parent = v else inst[k] = v end
	end
	for _, c in children or {} do c.Parent = inst end
	if parent then inst.Parent = parent end
	return inst
end
local function corner(r) return make("UICorner", { CornerRadius = UDim.new(0, r) }) end
local function padding(t, r, b, l)
	return make("UIPadding", { PaddingTop = UDim.new(0, t), PaddingRight = UDim.new(0, r or t),
		PaddingBottom = UDim.new(0, b or t), PaddingLeft = UDim.new(0, l or r or t) })
end
local function row(gap, align)
	return make("UIListLayout", { FillDirection = Enum.FillDirection.Horizontal, Padding = UDim.new(0, gap or 0),
		VerticalAlignment = Enum.VerticalAlignment.Center, HorizontalAlignment = align or Enum.HorizontalAlignment.Left,
		SortOrder = Enum.SortOrder.LayoutOrder })
end
local function column(gap)
	return make("UIListLayout", { FillDirection = Enum.FillDirection.Vertical, Padding = UDim.new(0, gap or 0),
		SortOrder = Enum.SortOrder.LayoutOrder })
end
local function stroke(key)
	return paint(make("UIStroke", { ApplyStrokeMode = Enum.ApplyStrokeMode.Border, Thickness = 1 }), "Color", key)
end
local function fill() return make("UIFlexItem", { FlexMode = Enum.UIFlexMode.Fill }) end
local function text(props)
	local t = make("TextLabel", { BackgroundTransparency = 1, FontFace = Font.new(FONT, props.weight or W.Regular),
		TextSize = props.size or 15, TextXAlignment = props.align or Enum.TextXAlignment.Left,
		TextTruncate = Enum.TextTruncate.AtEnd, Size = props.frame or UDim2.new(0, 0, 1, 0),
		AutomaticSize = props.frame and Enum.AutomaticSize.None or Enum.AutomaticSize.X, Text = props.text or "",
		LayoutOrder = props.order or 0 })
	paint(t, "TextColor3", props.color or "text")
	return t
end

-- Taps vs. drags: touches reach Studio as a mouse, so lists scroll by dragging them ourselves. A button
-- ignores its click when the finger moved more than a few points since it went down.
local dragMovedAt = 0
local function tapped() return os.clock() - dragMovedAt > 0.25 end

local function button(props)
	local b = make("TextButton", { AutoButtonColor = false, Text = "", Size = props.size or UDim2.fromOffset(48, 48),
		LayoutOrder = props.order or 0, BackgroundTransparency = 1 })
	corner(props.radius or 14).Parent = b
	paint(b, "BackgroundColor3", props.bg or "btn")
	if not props.bg then b.BackgroundTransparency = 1 end
	if props.icon then
		local img = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(props.iconSize or 24, props.iconSize or 24),
			AnchorPoint = Vector2.new(0.5, 0.5), Position = UDim2.fromScale(0.5, 0.5), Parent = b })
		paint(img, "Image", props.icon)
		if props.tint then paint(img, "ImageColor3", props.tint) end
		b:SetAttribute("icon", props.icon)
	end
	if props.label then
		local l = text({ text = props.label, weight = W.SemiBold, size = props.textSize or 15, color = props.color or "text",
			align = Enum.TextXAlignment.Center, frame = UDim2.fromScale(1, 1) })
		l.Parent = b
	end
	if props.onTap then
		b.Activated:Connect(function()
			if tapped() then props.onTap(b) end
		end)
	end
	return b
end

local function setActive(b, on, key)
	-- An "on" button gets the standard action fill (Foundation's selected look); off is transparent.
	local c = T[key or "btn"]
	b.BackgroundColor3 = c[1]
	b.BackgroundTransparency = on and c[2] or 1
	b:SetAttribute("on", on)
end

---------------------------------------------------------------- root
local old = CoreGui:FindFirstChild(NAME)
if old then old:Destroy() end
if _G.__sdTouch then pcall(_G.__sdTouch) end
local probe = CoreGui:FindFirstChild("SDP2")
if probe then probe:Destroy() end

local conns = {}
local function on(signal, fn) local c = signal:Connect(fn); table.insert(conns, c); return c end

local gui = make("ScreenGui", { Name = NAME, IgnoreGuiInset = true, ZIndexBehavior = Enum.ZIndexBehavior.Sibling,
	DisplayOrder = 50, ResetOnSpawn = false })
local scaler = make("UIScale")
local root = make("Frame", { Name = "Root", BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Parent = gui }, { scaler })

-- Mobile mode: the 3D view covers most of the display (in desktop mode Studio's panels take two thirds).
local function fullScreen()
	if not (DISPLAY and DPI) or DISPLAY[1] == 0 then return false end
	local px = workspace.CurrentCamera.ViewportSize * (DPI / 96)
	return px.X * px.Y >= 0.6 * DISPLAY[1] * DISPLAY[2]
end

-- Sizes are in Android dp. UI_SCALE = GUI units per dp (density / Studio's DPI scale). A view too small
-- for the layout (portrait needs 340 dp across, landscape 330 dp down) shrinks it just enough.
local relayout -- forward
local landscape = false
local function rescale()
	local abs = gui.AbsoluteSize
	if abs.X < 1 then return end
	landscape = abs.X > abs.Y * 1.15
	local s = UI_SCALE or 1
	if landscape then s = math.min(s, abs.Y / 330, abs.X / 520) else s = math.min(s, abs.X / 340, abs.Y / 480) end
	s = math.max(s, 0.55)
	scaler.Scale = s
	root.Size = UDim2.fromScale(1 / s, 1 / s)
	if relayout then relayout() end
end

---------------------------------------------------------------- toast
local toast = make("TextLabel", { Name = "Toast", AnchorPoint = Vector2.new(0.5, 0), Position = UDim2.new(0.5, 0, 0, 72),
	AutomaticSize = Enum.AutomaticSize.XY, BackgroundTransparency = 0, TextSize = 15, FontFace = Font.new(FONT, W.Medium),
	Visible = false, ZIndex = 20, TextWrapped = true, Parent = root }, { corner(12), padding(10, 14) })
paint(toast, "BackgroundColor3", "bg3")
paint(toast, "TextColor3", "text")
local toastSeq = 0
local function say(message)
	toastSeq += 1
	local n = toastSeq
	toast.Text = message
	toast.Visible = true
	task.delay(2.5, function() if toastSeq == n then toast.Visible = false end end)
end

---------------------------------------------------------------- changes
local function record(name, fn)
	local rec = CHS:TryBeginRecording("Touch: " .. name)
	local ok, err = pcall(fn)
	if rec then
		CHS:FinishRecording(rec, ok and Enum.FinishRecordingOperation.Commit or Enum.FinishRecordingOperation.Cancel)
	end
	if not ok then say(tostring(err)) end
	return ok
end

---------------------------------------------------------------- camera
local function cam() return workspace.CurrentCamera end
-- Studio keeps Camera.Focus just in front of the lens in edit mode, so the pads choose their own pivot
-- (as Studio's orbit does): the selection's centre, else what the middle of the view looks at.
local boundsOf -- forward
local function viewPivot()
	local lo, hi = boundsOf(Selection:Get())
	if lo then return (lo + hi) / 2 end
	local c = cam()
	local hit = workspace:Raycast(c.CFrame.Position, c.CFrame.LookVector * 2000)
	if hit then return hit.Position end
	return c.CFrame.Position + c.CFrame.LookVector * 40
end
local function orbit(dx, dy, pivot)
	local c = cam()
	local offset = c.CFrame.Position - pivot
	local pitched = CFrame.fromAxisAngle(c.CFrame.RightVector, -math.rad(dy * 0.35)) * offset
	-- keep away from the poles so the view never flips
	if math.abs(pitched.Unit.Y) < 0.98 then offset = pitched end
	offset = CFrame.Angles(0, -math.rad(dx * 0.45), 0) * offset
	c.CFrame = CFrame.lookAt(pivot + offset, pivot)
	c.Focus = CFrame.new(pivot)
end
local function pan(dx, dy, pivot)
	local c = cam()
	local k = math.max((c.CFrame.Position - pivot).Magnitude, 4) * 0.004
	local move = (-c.CFrame.RightVector * dx + c.CFrame.UpVector * dy) * k
	c.CFrame += move
	return pivot + move
end
local function zoom(factor)
	local c = cam()
	local pivot = viewPivot()
	local offset = (c.CFrame.Position - pivot) * factor
	if offset.Magnitude < 1 then return end
	c.CFrame = c.CFrame.Rotation + (pivot + offset)
	c.Focus = CFrame.new(pivot)
end
function boundsOf(list)
	local lo, hi
	for _, i in list do
		local cf, size
		if i:IsA("BasePart") then cf, size = i.CFrame, i.Size
		elseif i:IsA("Model") then cf, size = i:GetBoundingBox()
		end
		if cf then
			local h = size / 2
			for _, s in { Vector3.new(1, 1, 1), Vector3.new(-1, -1, -1) } do
				local p = cf.Position + s * Vector3.new(math.abs(h.X), math.abs(h.Y), math.abs(h.Z))
				lo = lo and lo:Min(p) or p
				hi = hi and hi:Max(p) or p
			end
		end
	end
	return lo, hi
end
local function focusSelection()
	local lo, hi = boundsOf(Selection:Get())
	if not lo then say("Select a part or model to look at it") return end
	local center, radius = (lo + hi) / 2, math.max((hi - lo).Magnitude / 2, 1)
	local c = cam()
	local dir = -c.CFrame.LookVector
	c.CFrame = CFrame.lookAt(center + dir * radius * 2.6, center)
	c.Focus = CFrame.new(center)
end

---------------------------------------------------------------- top bar
local topBar = make("Frame", { Name = "TopBar", Active = true, Position = UDim2.fromOffset(8, 8), Size = UDim2.new(1, -16, 0, 52), Parent = root },
	{ corner(26), padding(0, 6, 0, 6), row(2) })
paint(topBar, "BackgroundColor3", "nav")
stroke("strokeMuted").Parent = topBar

button({ icon = "undo", order = 1, onTap = function() CHS:Undo() end }).Parent = topBar
button({ icon = "redo", order = 2, onTap = function() CHS:Redo() end }).Parent = topBar
-- In mobile mode the app's Desktop button sits over the top right corner.
local appGap = make("Frame", { BackgroundTransparency = 1, Size = UDim2.fromOffset(0, 1), LayoutOrder = 9, Parent = topBar })
local title = text({ text = game.Name, weight = W.Bold, size = 17, order = 3, frame = UDim2.new(0, 0, 1, 0) })
title.Parent = topBar
fill().Parent = title
make("UIPadding", { PaddingLeft = UDim.new(0, 8), Parent = title })

local runBtn
local function drawRun()
	local running = RunService:IsRunning()
	runBtn:FindFirstChildWhichIsA("TextLabel").Text = running and "Stop" or "Run"
	local key = running and "alert" or "emph"
	runBtn.BackgroundColor3 = T[key][1]
	runBtn.BackgroundTransparency = 0
end
runBtn = button({ label = "Run", order = 4, size = UDim2.fromOffset(84, 40), radius = 20, bg = "emph", color = "emphText",
	onTap = function()
		local ok, err = pcall(function()
			if RunService:IsRunning() then RunService:Stop() else RunService:Run() end
		end)
		if not ok then say(tostring(err)) end
		task.wait(0.2)
		drawRun()
	end })
runBtn.Parent = topBar

---------------------------------------------------------------- tools (View tab)
local toolPill = make("Frame", { Name = "Tools", Active = true, Size = UDim2.fromOffset(0, 56), AutomaticSize = Enum.AutomaticSize.X,
	Parent = root }, { corner(28), padding(0, 6), row(2) })
paint(toolPill, "BackgroundColor3", "nav")
stroke("strokeMuted").Parent = toolPill

local toolButtons = {}
local TOOLS = { { "select", Enum.RibbonTool.Select }, { "move", Enum.RibbonTool.Move }, { "scale", Enum.RibbonTool.Scale },
	{ "rotate", Enum.RibbonTool.Rotate } }
local currentTool = "select"
local function selectTool(name)
	for _, t in TOOLS do
		if t[1] == name then
			if plugin then
				local ok, err = pcall(function() plugin:SelectRibbonTool(t[2], UDim2.new()) end)
				if not ok then say(tostring(err)) return end
			else
				say("Tools need the plugin (this is a test run)")
			end
		end
	end
	currentTool = name
	for n, b in toolButtons do setActive(b, n == name) end
end
for k, t in TOOLS do
	local b = button({ icon = t[1], order = k, size = UDim2.fromOffset(44, 44), radius = 22, onTap = function() selectTool(t[1]) end })
	b.Parent = toolPill
	toolButtons[t[1]] = b
end

---------------------------------------------------------------- tab bar (bottom in portrait, a rail in landscape)
local TABS = { { "view", "View" }, { "explorer", "Explorer" }, { "properties", "Properties" }, { "insert", "Insert" },
	{ "output", "Output" } }
local nav = make("Frame", { Name = "Tabs", Active = true, Parent = root }, { corner(24) })
paint(nav, "BackgroundColor3", "nav")
stroke("strokeMuted").Parent = nav
local navList = make("UIListLayout", { Padding = UDim.new(0, 2), SortOrder = Enum.SortOrder.LayoutOrder,
	HorizontalAlignment = Enum.HorizontalAlignment.Center, VerticalAlignment = Enum.VerticalAlignment.Center, Parent = nav })
local tabButtons = {}
local setTab -- forward
for k, t in TABS do
	-- Foundation navigation item: the active one gets a pill behind its icon.
	local b = make("TextButton", { AutoButtonColor = false, Text = "", BackgroundTransparency = 1, LayoutOrder = k,
		Size = UDim2.fromOffset(64, 60), Parent = nav })
	b.Activated:Connect(function() if tapped() then setTab(t[1]) end end)
	local pill = make("Frame", { Name = "Pill", AnchorPoint = Vector2.new(0.5, 0), Position = UDim2.new(0.5, 0, 0, 4),
		Size = UDim2.fromOffset(52, 30), BackgroundTransparency = 1, Parent = b }, { corner(15) })
	local img = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(22, 22), AnchorPoint = Vector2.new(0.5, 0.5),
		Position = UDim2.fromScale(0.5, 0.5), Parent = pill })
	paint(img, "Image", t[1])
	local l = text({ text = t[2], size = 12, weight = W.SemiBold, color = "text3", align = Enum.TextXAlignment.Center,
		frame = UDim2.new(1, 0, 0, 16) })
	l.AnchorPoint = Vector2.new(0.5, 1)
	l.Position = UDim2.new(0.5, 0, 1, -4)
	l.Parent = b
	tabButtons[t[1]] = { button = b, pill = pill, label = l }
end
local function drawTabs(currentName)
	for name, t in tabButtons do
		local on = name == currentName
		t.pill.BackgroundColor3 = T.btn[1]
		t.pill.BackgroundTransparency = on and T.btn[2] or 1
		t.label.TextColor3 = (on and T.text or T.text3)[1]
	end
end

---------------------------------------------------------------- selection chip and camera pads
local chip = make("Frame", { Name = "Selection", Active = true, AnchorPoint = Vector2.new(0, 1),
	Size = UDim2.fromOffset(0, 48), AutomaticSize = Enum.AutomaticSize.X, Visible = false, Parent = root },
	{ corner(24), padding(0, 4, 0, 14), row(2) })
paint(chip, "BackgroundColor3", "bg2")
stroke("stroke").Parent = chip
local chipIcon = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(20, 20), LayoutOrder = 1, Parent = chip })
local chipName = text({ text = "", weight = W.SemiBold, size = 15, order = 2 })
chipName.Parent = chip
make("UISizeConstraint", { MaxSize = Vector2.new(150, 48), Parent = chipName })
make("UIPadding", { PaddingLeft = UDim.new(0, 8), PaddingRight = UDim.new(0, 6), Parent = chipName })

local function selected() return Selection:Get() end
local function deleteSelection()
	local list = selected()
	if #list == 0 then return end
	record("Delete", function()
		for _, i in list do
			if i.Parent and i.Parent ~= game and not i:IsA("Terrain") and not i:IsA("Camera") then i.Parent = nil end
		end
	end)
	Selection:Set({})
end
local function duplicateSelection()
	local out = {}
	record("Duplicate", function()
		for _, i in selected() do
			if i.Parent and i.Parent ~= game and i.Archivable then
				local c = i:Clone()
				c.Parent = i.Parent
				table.insert(out, c)
			end
		end
	end)
	if #out > 0 then Selection:Set(out) end
end

button({ icon = "focus", order = 3, size = UDim2.fromOffset(40, 40), radius = 20, onTap = focusSelection }).Parent = chip
button({ icon = "duplicate", order = 4, size = UDim2.fromOffset(40, 40), radius = 20, onTap = duplicateSelection }).Parent = chip
button({ label = "Delete", order = 5, size = UDim2.fromOffset(64, 40), radius = 20, color = "alert", onTap = deleteSelection }).Parent = chip

local function classIcon(img, className)
	local ok, info = pcall(function() return StudioService:GetClassIcon(className) end)
	if ok and info then
		img.Image = info.Image
		img.ImageRectOffset = info.ImageRectOffset or Vector2.zero
		img.ImageRectSize = info.ImageRectSize or Vector2.zero
	end
end

-- Camera: zoom buttons and two drag pads (orbit, pan) on the right edge.
local camPad = make("Frame", { Name = "Camera", AnchorPoint = Vector2.new(1, 1),
	Size = UDim2.fromOffset(56, 0), AutomaticSize = Enum.AutomaticSize.Y, BackgroundTransparency = 1, Parent = root }, { column(8) })
local function padButton(icon, order, onTap)
	local b = button({ icon = icon, order = order, size = UDim2.fromOffset(56, 56), radius = 28, bg = "overMedia", onTap = onTap })
	b.BackgroundTransparency = T.overMedia[2]
	stroke("stroke").Parent = b
	b.Parent = camPad
	return b
end
padButton("zoomIn", 1, function() zoom(0.75) end)
padButton("zoomOut", 2, function() zoom(1.33) end)
local orbitPad = padButton("rotate", 3)
local panPad = padButton("pan", 4)

---------------------------------------------------------------- dragging (lists and camera pads)
local scrollers = {}
local drag -- { kind, target, start, last, canvas, moved }
local function inside(gobj, p)
	if not gobj.Visible or not gobj:IsDescendantOf(gui) then return false end
	local a, s = gobj.AbsolutePosition, gobj.AbsoluteSize
	return p.X >= a.X and p.Y >= a.Y and p.X <= a.X + s.X and p.Y <= a.Y + s.Y
end
local function pointer(input) return Vector2.new(input.Position.X, input.Position.Y) end
on(UIS.InputBegan, function(input)
	if input.UserInputType ~= Enum.UserInputType.MouseButton1 and input.UserInputType ~= Enum.UserInputType.Touch then return end
	local p = pointer(input)
	if inside(orbitPad, p) then drag = { kind = "orbit", last = p, start = p, pivot = viewPivot() }
	elseif inside(panPad, p) then drag = { kind = "pan", last = p, start = p, pivot = viewPivot() }
	else
		for sf in scrollers do
			local visible = sf.Visible
			local a = sf
			while visible and a and a ~= gui do visible = a.Visible; a = a.Parent end
			if visible and inside(sf, p) then
				drag = { kind = "scroll", target = sf, start = p, canvas = sf.CanvasPosition }
				break
			end
		end
	end
end)
on(UIS.InputChanged, function(input)
	if not drag or (input.UserInputType ~= Enum.UserInputType.MouseMovement and input.UserInputType ~= Enum.UserInputType.Touch) then return end
	local p = pointer(input)
	local s = scaler.Scale
	if drag.kind == "scroll" then
		local dy = (p.Y - drag.start.Y) / s
		if math.abs(dy) > 6 then drag.moved = true end
		if drag.moved then
			local sf = drag.target
			local max = math.max(0, sf.AbsoluteCanvasSize.Y - sf.AbsoluteWindowSize.Y) / s
			sf.CanvasPosition = Vector2.new(0, math.clamp(drag.canvas.Y - dy, 0, max))
			dragMovedAt = os.clock()
		end
	else
		local d = (p - drag.last) / s
		drag.last = p
		if (p - drag.start).Magnitude / s > 4 then dragMovedAt = os.clock() end
		if drag.kind == "orbit" then orbit(d.X, d.Y, drag.pivot) else drag.pivot = pan(d.X, d.Y, drag.pivot) end
	end
end)
on(UIS.InputEnded, function(input)
	if input.UserInputType == Enum.UserInputType.MouseButton1 or input.UserInputType == Enum.UserInputType.Touch then
		if drag and drag.moved then dragMovedAt = os.clock() end
		drag = nil
	end
end)

---------------------------------------------------------------- sheet
local sheet = make("Frame", { Name = "Panel", Active = true, Visible = false, ZIndex = 5, Parent = root }, { corner(20) })
paint(sheet, "BackgroundColor3", "bg1")
stroke("stroke").Parent = sheet
local sheetHead = make("Frame", { Size = UDim2.new(1, 0, 0, 56), BackgroundTransparency = 1, Parent = sheet },
	{ padding(0, 6, 0, 18), row(4) })
local sheetTitle = text({ text = "", weight = W.Bold, size = 18, order = 1 })
sheetTitle.Parent = sheetHead
fill().Parent = sheetTitle
local sheetTools = make("Frame", { Size = UDim2.fromOffset(0, 48), AutomaticSize = Enum.AutomaticSize.X, BackgroundTransparency = 1,
	LayoutOrder = 2, Parent = sheetHead }, { row(2) })
local body = make("ScrollingFrame", { Active = true, Position = UDim2.fromOffset(0, 56), Size = UDim2.new(1, 0, 1, -56), BackgroundTransparency = 1,
	BorderSizePixel = 0, ScrollBarThickness = 4, CanvasSize = UDim2.new(), AutomaticCanvasSize = Enum.AutomaticSize.Y,
	ScrollingDirection = Enum.ScrollingDirection.Y, ElasticBehavior = Enum.ElasticBehavior.Never, Parent = sheet },
	{ column(0), padding(0, 8, 12, 8) })
paint(body, "ScrollBarImageColor3", "text3")
scrollers[body] = true

local current -- name of the open sheet
local renderSheet -- forward
local sheetConns = {}
local function clearBody()
	for _, c in sheetConns do c:Disconnect() end
	table.clear(sheetConns)
	for _, c in body:GetChildren() do
		if c:IsA("GuiObject") then c:Destroy() end
	end
	for _, c in sheetTools:GetChildren() do
		if c:IsA("GuiObject") then c:Destroy() end
	end
	-- forget the painted parts of what was just destroyed
	local keep = {}
	for _, p in painted do
		if p[1]:IsDescendantOf(gui) then table.insert(keep, p) end
	end
	painted = keep
end
local function watch(signal, fn) table.insert(sheetConns, signal:Connect(fn)) end

local rerenderQueued = false
local function rerender()
	if rerenderQueued then return end
	rerenderQueued = true
	task.delay(0.12, function()
		rerenderQueued = false
		if current then renderSheet() end
	end)
end

---------------------------------------------------------------- explorer
local SERVICES = { "Workspace", "Players", "Lighting", "MaterialService", "ReplicatedFirst", "ReplicatedStorage",
	"ServerScriptService", "ServerStorage", "StarterGui", "StarterPack", "StarterPlayer", "Teams", "SoundService",
	"TextChatService" }
local expanded = setmetatable({}, { __mode = "k" })
expanded[workspace] = true
local lastTap = { inst = nil, at = 0 }

local function isScript(i) return i:IsA("LuaSourceContainer") end
local function openScript(i)
	if plugin then
		local ok, err = pcall(function() plugin:OpenScript(i) end)
		if not ok then say(tostring(err)) end
	else
		say("Opening scripts needs the plugin")
	end
end

local function explorerRow(i, depth, order)
	local sel = table.find(selected(), i) ~= nil
	local r = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, 44), LayoutOrder = order,
		BackgroundTransparency = 1, Parent = body }, { corner(10), padding(0, 8, 0, 4 + depth * 18), row(6) })
	if sel then
		r.BackgroundColor3 = T.soft[1]
		r.BackgroundTransparency = T.soft[2]
	end
	local kids = #i:GetChildren() > 0
	local tw = make("ImageButton", { BackgroundTransparency = 1, Size = UDim2.fromOffset(28, 28), LayoutOrder = 1, Parent = r,
		ImageTransparency = kids and 0.2 or 1, AutoButtonColor = false })
	paint(tw, "Image", expanded[i] and "down" or "right")
	paint(tw, "ImageColor3", "text3")
	tw.ImageTransparency = kids and 0.1 or 1
	local ic = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(20, 20), LayoutOrder = 2, Parent = r })
	classIcon(ic, i.ClassName)
	local n = text({ text = i.Name, weight = sel and W.SemiBold or W.Regular, size = 16, order = 3, color = sel and "text" or "text2" })
	n.Parent = r
	if i.Name ~= i.ClassName then
		local c = text({ text = i.ClassName, size = 13, order = 4, color = "text3" })
		c.Parent = r
		fill().Parent = c
	end
	local props = make("ImageButton", { BackgroundTransparency = 1, Size = UDim2.fromOffset(36, 36), LayoutOrder = 9,
		AutoButtonColor = false, Visible = sel, Parent = r })
	paint(props, "Image", "properties")
	props.Activated:Connect(function()
		if tapped() then Selection:Set({ i }); setTab("properties") end
	end)
	if i.Name == i.ClassName then fill().Parent = n end
	local function toggle()
		if kids then
			expanded[i] = not expanded[i] or nil
			rerender()
		end
	end
	tw.Activated:Connect(function() if tapped() then toggle() end end)
	r.Activated:Connect(function()
		if not tapped() then return end
		local now = os.clock()
		if lastTap.inst == i and now - lastTap.at < 0.45 then
			lastTap.inst = nil
			if isScript(i) then openScript(i) else toggle() end
			return
		end
		lastTap.inst, lastTap.at = i, now
		Selection:Set({ i })
	end)
end

local function renderExplorer()
	sheetTitle.Text = "Explorer"
	local order, count = 0, 0
	local function walk(i, depth)
		if count > 300 then return end
		order += 1
		count += 1
		explorerRow(i, depth, order)
		if expanded[i] then
			watch(i.ChildAdded, rerender)
			watch(i.ChildRemoved, rerender)
			local kids = i:GetChildren()
			table.sort(kids, function(a, b)
				if a.ClassName ~= b.ClassName then
					return a.ClassName < b.ClassName
				end
				return a.Name < b.Name
			end)
			for _, c in kids do walk(c, depth + 1) end
		end
	end
	for _, name in SERVICES do
		local ok, svc = pcall(game.GetService, game, name)
		if ok and svc then walk(svc, 0) end
	end
end

---------------------------------------------------------------- properties
local function num(x)
	if x ~= x then return "nan" end
	if math.abs(x) == math.huge then return x > 0 and "inf" or "-inf" end
	local r = math.round(x * 1000) / 1000
	if r == math.floor(r) then return string.format("%d", r) end
	return (string.format("%.3f", r):gsub("0+$", ""))
end
local function nums(...)
	local t = { ... }
	for k, v in t do t[k] = num(v) end
	return table.concat(t, ", ")
end
local function enc(v)
	local t = typeof(v)
	if t == "string" then return v end
	if t == "number" then return num(v) end
	if t == "Vector3" then return nums(v.X, v.Y, v.Z) end
	if t == "Vector2" then return nums(v.X, v.Y) end
	if t == "Color3" then return nums(math.round(v.R * 255), math.round(v.G * 255), math.round(v.B * 255)) end
	if t == "CFrame" then
		local rx, ry, rz = v:ToOrientation()
		return nums(v.X, v.Y, v.Z) .. " | " .. nums(math.deg(rx), math.deg(ry), math.deg(rz))
	end
	if t == "UDim2" then return nums(v.X.Scale, v.X.Offset, v.Y.Scale, v.Y.Offset) end
	if t == "UDim" then return nums(v.Scale, v.Offset) end
	if t == "BrickColor" or t == "EnumItem" then return v.Name end
	if t == "Instance" then return v.Name end
	if t == "nil" then return "" end
	return tostring(v)
end
local function parse(s, count)
	local t = {}
	for m in string.gmatch(s, "[-+]?[%d%.]+[eE]?[-+]?%d*") do t[#t + 1] = tonumber(m) end
	if #t ~= count then error(("expected %d numbers"):format(count), 0) end
	return t
end
local function dec(s, ty)
	if ty == "string" then return s end
	if ty == "number" then return tonumber(s) or error("not a number", 0) end
	if ty == "Vector3" then local t = parse(s, 3); return Vector3.new(t[1], t[2], t[3]) end
	if ty == "Vector2" then local t = parse(s, 2); return Vector2.new(t[1], t[2]) end
	if ty == "Color3" then local t = parse(s, 3); return Color3.fromRGB(t[1], t[2], t[3]) end
	if ty == "CFrame" then
		local t = parse(s, 6)
		return CFrame.new(t[1], t[2], t[3]) * CFrame.fromOrientation(math.rad(t[4]), math.rad(t[5]), math.rad(t[6]))
	end
	if ty == "UDim2" then local t = parse(s, 4); return UDim2.new(t[1], t[2], t[3], t[4]) end
	if ty == "UDim" then local t = parse(s, 2); return UDim.new(t[1], t[2]) end
	if ty == "BrickColor" then return BrickColor.new(s) end
	error("can't edit " .. tostring(ty) .. " here", 0)
end
local EDITABLE = { string = true, number = true, boolean = true, Vector3 = true, Vector2 = true, Color3 = true, CFrame = true,
	UDim = true, UDim2 = true, BrickColor = true, EnumItem = true }

local HIDDEN = { Parent = true, CFrame = true, PivotOffset = true, Rotation = true, ClassName = true,
	ExtentsCFrame = true, ExtentsSize = true }
local ALSO = { Color = true, BrickColor = false }
local propCache = {}
local function classProps(class)
	if propCache[class] then return propCache[class] end
	local list = {}
	local ok, all = pcall(function() return ReflectionService:GetPropertiesOfClass(class) end)
	if ok then
		for _, d in all do
			local permits, display, ty = d.Permits or {}, d.Display or {}, d.Type or {}
			-- What Studio's Properties panel shows: saved properties, plus derived Transform values
			-- (Position, Orientation). Engine-only ones (LocalTransparencyModifier...) stay out.
			local shown = d.Serialized == true or display.Category == "Transform" or ALSO[d.Name]
			if permits.Read ~= nil and shown and display.DeprecationMessage == nil and not HIDDEN[d.Name] then
				table.insert(list, { name = d.Name, cat = display.Category or "Data", ty = ty.ScriptType, enum = ty.EnumType,
					write = permits.Write ~= nil or d.Serialized == true })
			end
		end
		table.sort(list, function(a, b) return a.name < b.name end)
	end
	propCache[class] = list
	return list
end
local CATS = { "Data", "Appearance", "Transform", "Pivot", "Behavior", "Part", "Collision", "Text", "Image" }
local shutCats = { Behavior = true, Pivot = true }
local enumPicker -- { inst, prop } while choosing an enum value

local function propRow(i, d, order)
	local r = make("Frame", { Active = true, Size = UDim2.new(1, 0, 0, 44), LayoutOrder = order, BackgroundTransparency = 1, Parent = body },
		{ padding(0, 10, 0, 14) })
	local label = text({ text = d.name, size = 15, color = "text3", frame = UDim2.new(0.42, -8, 1, 0) })
	label.Parent = r
	local slot = make("Frame", { Position = UDim2.fromScale(0.42, 0), Size = UDim2.new(0.58, 0, 1, 0), BackgroundTransparency = 1, Parent = r },
		{ row(8) })
	local ok, v = pcall(function() return i[d.name] end)
	if not ok then return end
	local editable = d.write and EDITABLE[d.ty or ""]
	if d.ty == "boolean" and editable then
		local track = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.fromOffset(44, 26), Parent = slot }, { corner(13) })
		local knob = make("Frame", { Size = UDim2.fromOffset(20, 20), AnchorPoint = Vector2.new(0, 0.5),
			Position = UDim2.new(0, v and 21 or 3, 0.5, 0), Parent = track }, { corner(10) })
		local c = v and T.emph or T.btn
		track.BackgroundColor3, track.BackgroundTransparency = c[1], c[2]
		knob.BackgroundColor3 = v and T.emphText[1] or T.text2[1]
		track.Activated:Connect(function()
			if tapped() then record("Set " .. d.name, function() i[d.name] = not i[d.name] end) end
		end)
	elseif d.ty == "EnumItem" and editable then
		local b = button({ label = enc(v), size = UDim2.new(1, 0, 0, 36), radius = 10, bg = "btn", textSize = 15,
			onTap = function()
				enumPicker = { inst = i, prop = d.name, enum = d.enum }
				renderSheet()
			end })
		b.BackgroundTransparency = T.btn[2]
		b:FindFirstChildWhichIsA("TextLabel").TextXAlignment = Enum.TextXAlignment.Left
		padding(0, 12).Parent = b
		local chev = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(16, 16), AnchorPoint = Vector2.new(1, 0.5),
			Position = UDim2.new(1, -10, 0.5, 0), Parent = b })
		paint(chev, "Image", "down")
		paint(chev, "ImageColor3", "text3")
		b.Parent = slot
	elseif editable then
		if d.ty == "Color3" then
			make("Frame", { Size = UDim2.fromOffset(22, 22), BackgroundColor3 = v, Parent = slot }, { corner(6) })
		end
		local box = make("TextBox", { Size = UDim2.new(1, d.ty == "Color3" and -30 or 0, 0, 36), ClearTextOnFocus = false,
			Text = enc(v), TextSize = 15, FontFace = Font.new(FONT, W.Medium), TextXAlignment = Enum.TextXAlignment.Left,
			TextTruncate = Enum.TextTruncate.AtEnd, Parent = slot }, { corner(10), padding(0, 10) })
		paint(box, "BackgroundColor3", "bg0")
		paint(box, "TextColor3", "text")
		stroke("stroke").Parent = box
		box.FocusLost:Connect(function(enter)
			if box.Text == enc(v) then return end
			local okDec, value = pcall(dec, box.Text, d.ty)
			if not okDec then say(tostring(value)); box.Text = enc(v); return end
			record("Set " .. d.name, function() i[d.name] = value end)
		end)
	else
		local l = text({ text = enc(v), size = 15, color = "text2", frame = UDim2.fromScale(1, 1) })
		l.Parent = slot
	end
end

local function renderEnumPicker()
	local p = enumPicker
	sheetTitle.Text = p.prop
	local currentValue = p.inst[p.prop]
	for k, item in (Enum :: any)[p.enum]:GetEnumItems() do
		local b = button({ label = item.Name, size = UDim2.new(1, 0, 0, 44), radius = 10, order = k, textSize = 16,
			color = item == currentValue and "text" or "text2",
			onTap = function()
				record("Set " .. p.prop, function() p.inst[p.prop] = item end)
				enumPicker = nil
				renderSheet()
			end })
		b:FindFirstChildWhichIsA("TextLabel").TextXAlignment = Enum.TextXAlignment.Left
		padding(0, 14).Parent = b
		if item == currentValue then setActive(b, true, "soft") end
		b.Parent = body
	end
end

local function renderProperties()
	local i = selected()[1]
	if enumPicker then return renderEnumPicker() end
	if not i then
		sheetTitle.Text = "Properties"
		text({ text = "Select something to see its properties.", color = "text3", size = 15, frame = UDim2.new(1, 0, 0, 44) }).Parent = body
		return
	end
	sheetTitle.Text = i.Name
	watch(i.Changed, function()
		local f = UIS:GetFocusedTextBox()
		if not (f and f:IsDescendantOf(body)) then rerender() end
	end)
	local groups = {}
	for _, d in classProps(i.ClassName) do
		groups[d.cat] = groups[d.cat] or {}
		table.insert(groups[d.cat], d)
	end
	local cats = {}
	for c in groups do table.insert(cats, c) end
	table.sort(cats, function(a, b)
		local x, y = table.find(CATS, a) or 99, table.find(CATS, b) or 99
		if x ~= y then return x < y end
		return a < b
	end)
	local order = 0
	for _, cat in cats do
		order += 1
		local head = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, 40), LayoutOrder = order,
			BackgroundTransparency = 1, Parent = body }, { padding(0, 8, 0, 6), row(6) })
		local tw = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(20, 20), Parent = head })
		paint(tw, "Image", shutCats[cat] and "right" or "down")
		paint(tw, "ImageColor3", "text3")
		text({ text = cat, weight = W.Bold, size = 15, order = 1 }).Parent = head
		head.Activated:Connect(function()
			if tapped() then shutCats[cat] = not shutCats[cat] or nil; rerender() end
		end)
		if not shutCats[cat] then
			for _, d in groups[cat] do
				order += 1
				propRow(i, d, order)
			end
		end
	end
end

---------------------------------------------------------------- insert
local INSERTS = { "Part", "SpawnLocation", "Model", "Folder", "Script", "LocalScript", "ModuleScript", "PointLight",
	"SpotLight", "Attachment", "ProximityPrompt", "ClickDetector", "Sound", "ParticleEmitter", "ScreenGui", "Frame",
	"TextLabel", "TextButton", "ImageLabel", "RemoteEvent" }
local function insertParent(class)
	local sel = selected()[1]
	if sel and sel ~= workspace.Terrain then
		local probeInst = Instance.new(class)
		local ok = pcall(function() probeInst.Parent = sel end)
		probeInst:Destroy()
		if ok and not (sel:IsA("BasePart") and (class == "Part" or class == "SpawnLocation" or class == "Model")) then
			return sel
		end
	end
	if class == "Script" then return game:GetService("ServerScriptService") end
	if class == "LocalScript" then return game:GetService("StarterPlayer"):FindFirstChildOfClass("StarterPlayerScripts") end
	if class == "ModuleScript" or class == "RemoteEvent" then return game:GetService("ReplicatedStorage") end
	if class == "ScreenGui" then return game:GetService("StarterGui") end
	return workspace
end
local function insert(class)
	local made
	record("Insert " .. class, function()
		made = Instance.new(class)
		if made:IsA("BasePart") then
			made.Anchored = true
			local c = cam()
			made.CFrame = CFrame.new(c.CFrame.Position + c.CFrame.LookVector * 16)
		end
		made.Parent = insertParent(class)
	end)
	if made and made.Parent then
		Selection:Set({ made })
		say("Inserted " .. class .. " into " .. made.Parent.Name)
	end
end
local function renderInsert()
	sheetTitle.Text = "Insert"
	local grid = make("Frame", { Size = UDim2.new(1, 0, 0, 0), AutomaticSize = Enum.AutomaticSize.Y, BackgroundTransparency = 1, Parent = body },
		{ make("UIGridLayout", { CellSize = UDim2.new(0.25, -6, 0, 84), CellPadding = UDim2.fromOffset(8, 8),
			SortOrder = Enum.SortOrder.LayoutOrder }) })
	for k, class in INSERTS do
		local b = button({ size = UDim2.fromOffset(80, 84), radius = 14, order = k, bg = "bg2", onTap = function() insert(class) end })
		b.BackgroundTransparency = T.bg2[2]
		stroke("strokeMuted").Parent = b
		local ic = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(28, 28), AnchorPoint = Vector2.new(0.5, 0),
			Position = UDim2.new(0.5, 0, 0, 14), Parent = b })
		classIcon(ic, class)
		local l = text({ text = class, size = 13, weight = W.Medium, color = "text2", align = Enum.TextXAlignment.Center,
			frame = UDim2.new(1, -8, 0, 30) })
		l.AnchorPoint = Vector2.new(0.5, 1)
		l.Position = UDim2.new(0.5, 0, 1, -8)
		l.Size = UDim2.new(1, -8, 0, 18)
		l.TextScaled = true -- long class names shrink instead of breaking mid-word
		make("UITextSizeConstraint", { MaxTextSize = 13, MinTextSize = 8, Parent = l })
		l.Parent = b
		b.Parent = grid
	end
end

---------------------------------------------------------------- output
local LogService = game:GetService("LogService")
local MONO = Font.fromEnum(Enum.Font.RobotoMono)
local logLines = {} -- { text, kind } kept while the plugin runs (Studio's history covers what came before)
local LOG_MAX = 300
local function logKind(t)
	if t == Enum.MessageType.MessageError then return "alert" end
	if t == Enum.MessageType.MessageWarning then return "warning" end
	if t == Enum.MessageType.MessageInfo then return "link" end
	return "text2"
end
pcall(function()
	for _, m in LogService:GetLogHistory() do table.insert(logLines, { m.message, logKind(m.messageType) }) end
end)
local outputRow -- forward
local function renderOutput()
	sheetTitle.Text = "Output"
	local clear = button({ label = "Clear", size = UDim2.fromOffset(64, 36), radius = 18, onTap = function()
		table.clear(logLines)
		rerender()
	end })
	clear.BackgroundTransparency = T.btn[2]
	clear.Parent = sheetTools
	local first = math.max(1, #logLines - LOG_MAX + 1)
	for k = first, #logLines do outputRow(logLines[k], k) end
	if #logLines == 0 then
		text({ text = "Nothing printed yet.", color = "text3", size = 15, frame = UDim2.new(1, 0, 0, 44) }).Parent = body
	end
	task.defer(function() body.CanvasPosition = Vector2.new(0, 1e6) end)
end
function outputRow(line, order)
	local l = text({ text = line[1], size = 13, color = line[2], frame = UDim2.new(1, 0, 0, 0) })
	l.FontFace = MONO
	l.AutomaticSize = Enum.AutomaticSize.Y
	l.TextWrapped = true
	l.TextTruncate = Enum.TextTruncate.None
	l.LayoutOrder = order
	make("UIPadding", { PaddingTop = UDim.new(0, 3), PaddingBottom = UDim.new(0, 3), PaddingLeft = UDim.new(0, 6), Parent = l })
	l.Parent = body
end
on(LogService.MessageOut, function(message, t)
	table.insert(logLines, { message, logKind(t) })
	if #logLines > LOG_MAX * 2 then for _ = 1, LOG_MAX do table.remove(logLines, 1) end end
	if current == "output" then rerender() end
end)

---------------------------------------------------------------- tabs
function renderSheet()
	clearBody()
	if current == "explorer" then renderExplorer()
	elseif current == "properties" then renderProperties()
	elseif current == "insert" then renderInsert()
	elseif current == "output" then renderOutput()
	end
end
local drawSelection -- forward
function setTab(name)
	if name == "view" then name = nil end
	if name ~= current then body.CanvasPosition = Vector2.zero end
	current = name
	enumPicker = nil
	drawTabs(name or "view")
	sheet.Visible = name ~= nil
	-- the View tab's own controls only show on the View tab
	camPad.Visible = name == nil
	toolPill.Visible = name == nil
	renderSheet()
	drawSelection()
end

-- Places everything for the current size: portrait has the tab bar at the bottom, landscape a rail on
-- the left; a tab's panel takes the whole area between the bars (at most 560 dp wide in landscape, so
-- the 3D view stays in sight beside it).
local M, TOP, BAR, RAIL = 8, 52, 68, 76
function relayout()
	local size = root.AbsoluteSize / scaler.Scale
	local w, h = size.X, size.Y
	local left, bottom -- the content area's left edge and bottom edge
	if landscape then
		nav.Position = UDim2.fromOffset(M, M)
		nav.Size = UDim2.new(0, RAIL, 1, -2 * M)
		navList.FillDirection = Enum.FillDirection.Vertical
		left, bottom = M + RAIL + M, h - M
	else
		nav.Position = UDim2.new(0, M, 1, -(M + BAR))
		nav.Size = UDim2.new(1, -2 * M, 0, BAR)
		navList.FillDirection = Enum.FillDirection.Horizontal
		left, bottom = M, h - M - BAR - M
	end
	for _, t in tabButtons do
		t.button.Size = landscape and UDim2.fromOffset(RAIL - 8, 60) or UDim2.new(1 / #TABS, -2, 1, -8)
	end
	topBar.Position = UDim2.fromOffset(left, M)
	topBar.Size = UDim2.new(1, -(left + M), 0, TOP)
	appGap.Size = UDim2.fromOffset(fullScreen() and 100 or 0, 1)
	local top = M + TOP + M
	sheet.Position = UDim2.fromOffset(left, top)
	sheet.Size = UDim2.fromOffset(landscape and math.min(w - left - M, 560) or w - left - M, bottom - top)
	-- View tab: tools centred at the bottom, the selection above them on the left, camera pads on the right
	toolPill.AnchorPoint = Vector2.new(0.5, 1)
	toolPill.Position = UDim2.fromOffset(left + (w - left - M) / 2, bottom)
	chip.Position = UDim2.fromOffset(left, bottom - 56 - M)
	camPad.Position = UDim2.fromOffset(w - M, bottom - (landscape and 0 or 56 + M))
	-- short landscape views: zoom buttons only beside the drag pads
	camPad:FindFirstChildWhichIsA("UIListLayout").FillDirection = landscape and h < 380 and Enum.FillDirection.Horizontal
		or Enum.FillDirection.Vertical
	camPad.Size = UDim2.fromOffset(56, 0)
	camPad.AutomaticSize = landscape and h < 380 and Enum.AutomaticSize.XY or Enum.AutomaticSize.Y
end

---------------------------------------------------------------- selection
function drawSelection()
	local list = selected()
	chip.Visible = #list > 0 and current == nil
	if #list > 0 then
		local i = list[1]
		chipName.Text = #list == 1 and i.Name or (#list .. " selected")
		classIcon(chipIcon, i.ClassName)
	end
	if current == "explorer" or current == "properties" then
		enumPicker = nil
		rerender()
	end
end
on(Selection.SelectionChanged, drawSelection)

---------------------------------------------------------------- theme changes, size
local function retheme()
	themeName = studioTheme()
	T = TOKENS[themeName] or FALLBACK[themeName]
	for _, p in painted do
		if p[1].Parent or p[1] == gui then applyPaint(p) end
	end
	for n, b in toolButtons do setActive(b, n == currentTool) end
	drawTabs(current or "view")
	drawRun()
	if current then renderSheet() end
end
pcall(function() on(settings().Studio.ThemeChanged, retheme) end)
on(gui:GetPropertyChangedSignal("AbsoluteSize"), rescale)
on(RunService.Heartbeat, function() end) -- keeps the connection list non-empty for teardown symmetry

---------------------------------------------------------------- mount / unmount
local function unmount()
	for _, c in conns do c:Disconnect() end
	table.clear(conns)
	for _, c in sheetConns do c:Disconnect() end
	gui:Destroy()
	_G.__sdTouch = nil
end
_G.__sdTouch = unmount

local function mount()
	gui.Parent = CoreGui
	rescale()
	setTab(current or "view")
	drawRun()
	for n, b in toolButtons do setActive(b, n == currentTool) end
end


if plugin then
	local toolbar = plugin:CreateToolbar("Studio Droid")
	local toggle = toolbar:CreateButton("Touch UI", "Touch layout for phones",
		"rbxasset://studio_svg_textures/Shared/WidgetIcons/Dark/Standard/Explorer@2x.png")
	toggle.ClickableWhenViewportHidden = true
	-- Shown in mobile mode, and wherever the button turned it on (remembered).
	local wanted = plugin:GetSetting("enabled") == true
	local function update()
		local show = wanted or fullScreen()
		toggle:SetActive(show)
		if show and not gui.Parent then mount()
		elseif not show and gui.Parent then gui.Parent = nil end
		if gui.Parent then relayout() end
	end
	toggle.Click:Connect(function()
		wanted = not gui.Parent
		plugin:SetSetting("enabled", wanted)
		update()
	end)
	on(workspace.CurrentCamera:GetPropertyChangedSignal("ViewportSize"), update)
	_G.__sdTouch = function() wanted = false; update() end
	plugin.Unloading:Connect(unmount)
	update()
else
	mount()
	return "mounted " .. tostring(gui.AbsoluteSize) .. " scale " .. scaler.Scale
end
