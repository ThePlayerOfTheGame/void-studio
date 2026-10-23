--!nonstrict
--[[
Studio Droid Touch: a touch layout for Roblox Studio on a phone, drawn by Studio itself.

A user plugin (installed by the app into the prefix's Plugins folder) that lays a touch UI over Studio's
3D view, made to look and work like WebStudio's phone layout: a dark top bar (place, play, undo, redo),
a navigation bar at the bottom (a rail in landscape) switching between the View (the 3D view with the
tools, camera pads and the selection) and full-size Explorer, Properties, Insert and Output panels. It is
on in the app's mobile mode (where the 3D view is all that shows and covers most of the display,
SD_DISPLAY); otherwise the Plugins tab's Touch UI button turns it on or off.

It talks to Studio directly (Selection, ChangeHistoryService, ReflectionService), so nothing goes through
the MCP server, a web page or screenshots. Its look comes from Roblox's Foundation design tokens (Studio's
own UI system), dark like WebStudio. User plugins cannot require Studio's CorePackages, so the app reads
the tokens from the installed Studio and writes them in below (SD_TOKENS), with the screen's density
(SD_UISCALE). Icons are Studio's own (rbxasset://), and the class icons come from StudioService.

The file also runs without a `plugin` (sent through MCP's execute_luau) for testing; then the ribbon
tools and opening scripts are unavailable.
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
local LogService = game:GetService("LogService")

local plugin = plugin -- nil when run outside a plugin
local NAME = "StudioDroidTouch"

-- Only in the edit datamodel: during a play test Studio's own play UI is what the user needs.
if RunService:IsRunning() and not RunService:IsEdit() then
	return
end

---------------------------------------------------------------- theme
-- Fallback: Foundation's Default dark theme (used only if the app did not write the tokens in).
local FALLBACK_DARK = { bg0 = { Color3.fromRGB(18, 18, 21), 0 }, bg1 = { Color3.fromRGB(25, 26, 31), 0 },
	bg2 = { Color3.fromRGB(32, 34, 39), 0 }, bg3 = { Color3.fromRGB(39, 41, 48), 0 }, nav = { Color3.fromRGB(18, 18, 21), 0 },
	scrim = { Color3.fromRGB(10, 10, 14), 0.25 }, shadow = { Color3.fromRGB(0, 0, 0), 0.5 },
	text = { Color3.fromRGB(247, 247, 248), 0 }, text2 = { Color3.fromRGB(213, 215, 221), 0 },
	text3 = { Color3.fromRGB(188, 190, 200), 0 }, link = { Color3.fromRGB(82, 139, 255), 0 },
	stroke = { Color3.fromRGB(208, 217, 251), 0.88 }, strokeMuted = { Color3.fromRGB(208, 217, 251), 0.92 },
	hover = { Color3.fromRGB(208, 217, 251), 0.92 }, press = { Color3.fromRGB(208, 217, 251), 0.88 },
	btn = { Color3.fromRGB(208, 217, 251), 0.88 }, btnText = { Color3.fromRGB(247, 247, 248), 0 },
	emph = { Color3.fromRGB(51, 95, 255), 0 }, emphText = { Color3.fromRGB(247, 247, 248), 0 },
	soft = { Color3.fromRGB(51, 95, 255), 0.6 }, success = { Color3.fromRGB(57, 197, 130), 0 },
	warning = { Color3.fromRGB(242, 186, 42), 0 }, alert = { Color3.fromRGB(223, 40, 31), 0 },
	overMedia = { Color3.fromRGB(25, 26, 31), 0.08 } }

-- Dark like WebStudio, whatever Studio's own theme. A few colours WebStudio mixes from the tokens.
local T = table.clone((TOKENS and TOKENS.Dark) or FALLBACK_DARK)
for k, v in FALLBACK_DARK do
	if T[k] == nil then T[k] = v end
end
T.dim = { T.text3[1]:Lerp(T.bg1[1], 0.42), 0 }                -- WebStudio --text-3
T.wash = { T.bg1[1]:Lerp(T.emph[1], 0.22), 0 }                -- selected row
T.wash2 = { T.bg1[1]:Lerp(T.emph[1], 0.34), 0 }               -- selected row, focused list
T.pad = { Color3.fromRGB(29, 32, 39), 0.4 }                   -- controls over the 3D view
T.padLine = { Color3.fromRGB(255, 255, 255), 0.8 }
T.play = { Color3.fromRGB(255, 176, 46), 0 }                  -- play test (Studio's amber)
T.playInk = { Color3.fromRGB(42, 26, 0), 0 }

local FONT = "rbxasset://fonts/families/BuilderSans.json"
local MONO = "rbxasset://fonts/families/BuilderMono.json"
local W = Enum.FontWeight

-- Studio's icons, from its content folder (dark variants, white glyphs).
local ICONS = {
	select = "Shared/DraggerTools/Dark/Standard/Select", move = "Shared/DraggerTools/Dark/Standard/Move",
	scale = "Shared/DraggerTools/Dark/Standard/Scale", rotate = "Shared/InsertableObjects/Dark/Standard/Rotate",
	undo = "Shared/Clipboard/Dark/Standard/Undo", redo = "Shared/Clipboard/Dark/Standard/Redo",
	duplicate = "Shared/Clipboard/Dark/Standard/Duplicate", explorer = "Shared/WidgetIcons/Dark/Standard/Explorer",
	properties = "Shared/WidgetIcons/Dark/Standard/Properties", insert = "Shared/WidgetIcons/Dark/Standard/InsertObject",
	focus = "Shared/Navigation/Dark/Standard/ZoomTo", zoomIn = "Shared/Navigation/Dark/Standard/ZoomIn",
	zoomOut = "Shared/Navigation/Dark/Standard/ZoomOut", close = "Shared/Navigation/Dark/Standard/CloseWidget",
	right = "Shared/Navigation/Dark/Standard/ArrowRight", down = "Shared/Navigation/Dark/Standard/ArrowDown",
	stop = "Shared/GenerativeAI/Dark/Standard/StopGray", pan = "Shared/Cursors/Dark/Standard/PanCamera",
	view = "Shared/InsertableObjects/Dark/Standard/Part", output = "Shared/WidgetIcons/Dark/Standard/Output",
	search = "Lua/DeveloperFramework/Dark/Standard/Search", more = "Shared/Navigation/Dark/Standard/More",
}
local function iconUrl(name)
	return "rbxasset://studio_svg_textures/" .. ICONS[name] .. "@2x.png"
end

---------------------------------------------------------------- tiny UI kit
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
-- Colours come in pairs (Color3, transparency); set both.
local function bg(inst, key)
	inst.BackgroundColor3, inst.BackgroundTransparency = T[key][1], T[key][2]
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
local function stroke(key, thickness)
	return make("UIStroke", { ApplyStrokeMode = Enum.ApplyStrokeMode.Border, Thickness = thickness or 1,
		Color = T[key][1], Transparency = T[key][2] })
end
local function fill() return make("UIFlexItem", { FlexMode = Enum.UIFlexMode.Fill }) end
-- A 1-point separator line along one edge of a frame.
local function edge(parent, side, key)
	local f = make("Frame", { BorderSizePixel = 0, ZIndex = 2, Parent = parent })
	bg(f, key or "strokeMuted")
	if side == "bottom" then f.AnchorPoint, f.Position, f.Size = Vector2.new(0, 1), UDim2.fromScale(0, 1), UDim2.new(1, 0, 0, 1)
	elseif side == "top" then f.Size = UDim2.new(1, 0, 0, 1)
	elseif side == "right" then f.AnchorPoint, f.Position, f.Size = Vector2.new(1, 0), UDim2.fromScale(1, 0), UDim2.new(0, 1, 1, 0)
	end
	return f
end
local function text(props)
	local t = make("TextLabel", { BackgroundTransparency = 1, FontFace = Font.new(props.mono and MONO or FONT, props.weight or W.Regular),
		TextSize = props.size or 14.5, TextXAlignment = props.align or Enum.TextXAlignment.Left,
		TextTruncate = Enum.TextTruncate.AtEnd, Size = props.frame or UDim2.new(0, 0, 1, 0),
		AutomaticSize = props.frame and Enum.AutomaticSize.None or Enum.AutomaticSize.X, Text = props.text or "",
		LayoutOrder = props.order or 0, TextColor3 = T[props.color or "text2"][1] })
	return t
end
local function icon(name, size, color)
	return make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(size or 20, size or 20), Image = iconUrl(name),
		ImageColor3 = T[color or "text2"][1] })
end

-- Taps vs. drags: touches reach Studio as a mouse, so lists scroll by dragging them ourselves. A button
-- ignores its click when the finger moved more than a few points since it went down.
local dragMovedAt = 0
local function tapped() return os.clock() - dragMovedAt > 0.25 end
local function onTap(b, fn)
	b.Activated:Connect(function() if tapped() then fn(b) end end)
	return b
end

-- WebStudio's icon button: borderless, the icon in a muted colour, a soft fill when on.
local function iconButton(name, props)
	props = props or {}
	local b = make("TextButton", { AutoButtonColor = false, Text = "", Size = props.size or UDim2.fromOffset(40, 40),
		LayoutOrder = props.order or 0, BackgroundTransparency = 1 }, { corner(props.radius or 8) })
	local img = icon(name, props.iconSize or 20, props.color or "text2")
	img.AnchorPoint, img.Position, img.Parent = Vector2.new(0.5, 0.5), UDim2.fromScale(0.5, 0.5), b
	b:SetAttribute("icon", name)
	if props.onTap then onTap(b, props.onTap) end
	return b
end
local function setOn(b, on, key)
	local c = T[key or "btn"]
	b.BackgroundColor3 = c[1]
	b.BackgroundTransparency = on and c[2] or 1
end
-- WebStudio's filled button (Foundation "standard" action).
local function pillButton(label, props)
	props = props or {}
	local b = make("TextButton", { AutoButtonColor = false, Text = label, FontFace = Font.new(FONT, W.SemiBold), TextSize = props.size or 14.5,
		TextColor3 = T[props.color or "text"][1], Size = props.frame or UDim2.fromOffset(0, 36), AutomaticSize = props.frame and Enum.AutomaticSize.None or Enum.AutomaticSize.X,
		LayoutOrder = props.order or 0 }, { corner(props.radius or 8), padding(0, 14) })
	bg(b, props.bg or "btn")
	if props.onTap then onTap(b, props.onTap) end
	return b
end
-- WebStudio's input: dark well, thin border, rounded.
local function field(props)
	local box = make("TextBox", { ClearTextOnFocus = false, Text = props.text or "", PlaceholderText = props.placeholder or "",
		TextSize = props.size or 14.5, FontFace = Font.new(props.mono and MONO or FONT, W.Regular), TextXAlignment = Enum.TextXAlignment.Left,
		TextTruncate = Enum.TextTruncate.AtEnd, Size = props.frame or UDim2.new(1, 0, 0, 38), LayoutOrder = props.order or 0,
		TextColor3 = T.text[1], PlaceholderColor3 = T.dim[1] }, { corner(8), padding(0, 10, 0, props.icon and 34 or 10) })
	bg(box, props.bg or "bg0")
	if props.border ~= false then stroke("stroke").Parent = box end
	if props.icon then
		local img = icon(props.icon, 16, "dim")
		img.AnchorPoint, img.Position, img.Parent = Vector2.new(0, 0.5), UDim2.new(0, -24, 0.5, 0), box
	end
	return box
end

---------------------------------------------------------------- root
local old = CoreGui:FindFirstChild(NAME)
if old then old:Destroy() end
if _G.__sdTouch then pcall(_G.__sdTouch) end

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

---------------------------------------------------------------- toast (WebStudio's: a dot in the message's colour)
local toast = make("Frame", { Name = "Toast", AnchorPoint = Vector2.new(0.5, 1), AutomaticSize = Enum.AutomaticSize.XY,
	Visible = false, ZIndex = 20, Parent = root }, { corner(8), padding(10, 14, 10, 12), row(10) })
bg(toast, "bg3")
stroke("stroke").Parent = toast
local toastDot = make("Frame", { Size = UDim2.fromOffset(8, 8), ZIndex = 21, Parent = toast }, { corner(4) })
local toastText = text({ text = "", color = "text", order = 1 })
toastText.ZIndex, toastText.TextWrapped, toastText.Parent = 21, true, toast
make("UISizeConstraint", { MaxSize = Vector2.new(300, 200), Parent = toastText })
local toastSeq = 0
local function say(message, kind)
	toastSeq += 1
	local n = toastSeq
	toastText.Text = message
	toastDot.BackgroundColor3 = T[kind == "ok" and "success" or kind == "info" and "emph" or "alert"][1]
	toast.Visible = true
	task.delay(2.8, function() if toastSeq == n then toast.Visible = false end end)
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
local function selected() return Selection:Get() end
local function boundsOf(list)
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
-- Studio keeps Camera.Focus just in front of the lens in edit mode, so the pads choose their own pivot
-- (as Studio's orbit does): the selection's centre, else what the middle of the view looks at.
local function viewPivot()
	local lo, hi = boundsOf(selected())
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
local function focusSelection()
	local lo, hi = boundsOf(selected())
	if not lo then say("Select a part or model to look at it", "info") return end
	local center, radius = (lo + hi) / 2, math.max((hi - lo).Magnitude / 2, 1)
	local c = cam()
	c.CFrame = CFrame.lookAt(center - c.CFrame.LookVector * radius * 2.6, center)
	c.Focus = CFrame.new(center)
end

---------------------------------------------------------------- top bar (WebStudio's: place, play, undo, redo)
local TOP, BAR, RAIL = 56, 64, 76
local topBarFrame = make("Frame", { Name = "TopBar", Active = true, BorderSizePixel = 0, Parent = root })
bg(topBarFrame, "nav")
edge(topBarFrame, "bottom", "strokeMuted")   -- separators live outside list layouts, which would place them
local topBar = make("Frame", { BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Parent = topBarFrame }, { padding(0, 8, 0, 10), row(4) })

local place = make("TextButton", { AutoButtonColor = false, Text = "", BackgroundTransparency = 1, Size = UDim2.new(0, 0, 0, 40),
	LayoutOrder = 1, Parent = topBar }, { corner(8), padding(0, 10), row(8), fill() })
local led = make("Frame", { Size = UDim2.fromOffset(8, 8), Parent = place }, { corner(4) })
bg(led, "success")
local ring = stroke("success", 3)
ring.Transparency, ring.Parent = 0.82, led
local title = text({ text = game.Name, weight = W.Bold, size = 16, color = "text", order = 1 })
title.Parent = place
make("UISizeConstraint", { MaxSize = Vector2.new(170, 40), Parent = title })
local chev = icon("down", 14, "dim")
chev.LayoutOrder, chev.Parent = 2, place
onTap(place, function() say(game.Name .. (game.PlaceId ~= 0 and ("  ·  place " .. game.PlaceId) or "  ·  not published"), "info") end)

-- Play: WebStudio's round play button; amber with a stop square while the simulation runs.
local playBtn = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.fromOffset(52, 40), LayoutOrder = 2,
	Parent = topBar }, { corner(20) })
local playIcon = icon("right", 18, "success")
playIcon.AnchorPoint, playIcon.Position, playIcon.Parent = Vector2.new(0.5, 0.5), UDim2.fromScale(0.5, 0.5), playBtn
local function drawPlay()
	local running = RunService:IsRunning()
	bg(playBtn, running and "play" or "btn")
	playIcon.Image = iconUrl(running and "stop" or "right")
	playIcon.ImageColor3 = (running and T.playInk or T.success)[1]
	led.BackgroundColor3 = (running and T.play or T.success)[1]
	ring.Color = led.BackgroundColor3
end
onTap(playBtn, function()
	local ok, err = pcall(function()
		if RunService:IsRunning() then RunService:Stop() else RunService:Run() end
	end)
	if not ok then say(tostring(err)) end
	task.wait(0.2)
	drawPlay()
end)
iconButton("undo", { order = 3, onTap = function() CHS:Undo() end }).Parent = topBar
iconButton("redo", { order = 4, onTap = function() CHS:Redo() end }).Parent = topBar
-- In mobile mode the app's Desktop button sits over the top right corner.
local appGap = make("Frame", { BackgroundTransparency = 1, Size = UDim2.fromOffset(0, 1), LayoutOrder = 9, Parent = topBar })

---------------------------------------------------------------- View tab: tools, selection, camera (WebStudio's game pad look)
local function padFrame(props)
	local f = make(props.class or "Frame", { Active = true, Size = props.size or UDim2.fromOffset(0, 52), AutomaticSize = props.auto,
		Parent = root }, { corner(props.radius or 26) })
	bg(f, "pad")
	stroke("padLine", 1.5).Parent = f
	return f
end
local toolPill = padFrame({ size = UDim2.fromOffset(0, 52), auto = Enum.AutomaticSize.X })
padding(0, 6).Parent = toolPill
row(2).Parent = toolPill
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
				say("Tools need the plugin (this is a test run)", "info")
			end
		end
	end
	currentTool = name
	for n, b in toolButtons do setOn(b, n == name, "padLine") end
end
for k, t in TOOLS do
	local b = iconButton(t[1], { order = k, size = UDim2.fromOffset(42, 42), radius = 21, color = "text", iconSize = 22,
		onTap = function() selectTool(t[1]) end })
	b.Parent = toolPill
	toolButtons[t[1]] = b
end

local chip = padFrame({ size = UDim2.fromOffset(0, 48), auto = Enum.AutomaticSize.X, radius = 24 })
chip.AnchorPoint, chip.Visible = Vector2.new(0, 1), false
padding(0, 4, 0, 14).Parent = chip
row(2).Parent = chip
local chipIcon = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(18, 18), LayoutOrder = 1, Parent = chip })
local chipName = text({ text = "", weight = W.SemiBold, color = "text", order = 2 })
chipName.Parent = chip
make("UISizeConstraint", { MaxSize = Vector2.new(140, 48), Parent = chipName })
make("UIPadding", { PaddingLeft = UDim.new(0, 8), PaddingRight = UDim.new(0, 4), Parent = chipName })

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
iconButton("focus", { order = 3, radius = 20, color = "text", onTap = focusSelection }).Parent = chip
iconButton("duplicate", { order = 4, radius = 20, color = "text", onTap = duplicateSelection }).Parent = chip
local del = make("TextButton", { AutoButtonColor = false, Text = "Delete", FontFace = Font.new(FONT, W.SemiBold), TextSize = 14,
	TextColor3 = T.alert[1]:Lerp(Color3.new(1, 1, 1), 0.25), BackgroundTransparency = 1, Size = UDim2.fromOffset(62, 40), LayoutOrder = 5,
	Parent = chip }, { corner(20) })
onTap(del, deleteSelection)

local function classIcon(img, className)
	local ok, info = pcall(function() return StudioService:GetClassIcon(className) end)
	if ok and info then
		img.Image = info.Image
		img.ImageRectOffset = info.ImageRectOffset or Vector2.zero
		img.ImageRectSize = info.ImageRectSize or Vector2.zero
	end
end

local camPad = make("Frame", { Name = "Camera", AnchorPoint = Vector2.new(1, 1), BackgroundTransparency = 1,
	Size = UDim2.fromOffset(52, 0), AutomaticSize = Enum.AutomaticSize.Y, Parent = root }, { column(10) })
local camList = camPad:FindFirstChildWhichIsA("UIListLayout")
local function padButton(name, order, fn)
	local b = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.fromOffset(52, 52), LayoutOrder = order, Parent = camPad },
		{ corner(26) })
	bg(b, "pad")
	stroke("padLine", 1.5).Parent = b
	local img = icon(name, 22, "text")
	img.AnchorPoint, img.Position, img.Parent = Vector2.new(0.5, 0.5), UDim2.fromScale(0.5, 0.5), b
	if fn then onTap(b, fn) end
	return b
end
padButton("zoomIn", 1, function() zoom(0.75) end)
padButton("zoomOut", 2, function() zoom(1.33) end)
local orbitPad = padButton("rotate", 3)
local panPad = padButton("pan", 4)

---------------------------------------------------------------- dragging (lists and camera pads)
local scrollers = {}
local drag -- { kind, target, start, last, canvas, moved, pivot }
local function shown(gobj)
	local a = gobj
	while a and a ~= gui do
		if a:IsA("GuiObject") and not a.Visible then return false end
		a = a.Parent
	end
	return a == gui
end
local function inside(gobj, p)
	if not shown(gobj) then return false end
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
			if inside(sf, p) then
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

---------------------------------------------------------------- panels (WebStudio's side panels, one per tab)
local panel = make("Frame", { Name = "Panel", Active = true, BorderSizePixel = 0, Visible = false, ZIndex = 1, Parent = root })
bg(panel, "bg1")
local panelEdge = edge(panel, "right", "strokeMuted")
local head = make("Frame", { Size = UDim2.new(1, 0, 0, 48), BackgroundTransparency = 1, Parent = panel }, { padding(0, 6, 0, 16), row(2) })
local panelTitle = text({ text = "", weight = W.Bold, size = 15.5, color = "text", order = 1 })
panelTitle.Parent = head
fill().Parent = panelTitle
local panelTools = make("Frame", { Size = UDim2.fromOffset(0, 40), AutomaticSize = Enum.AutomaticSize.X, BackgroundTransparency = 1,
	LayoutOrder = 2, Parent = head }, { row(0) })
-- Fixed controls under the header (filters); then the scrolling list.
local subhead = make("Frame", { Position = UDim2.fromOffset(0, 48), Size = UDim2.new(1, 0, 0, 0), BackgroundTransparency = 1, Parent = panel },
	{ padding(0, 12, 0, 12) })
local body = make("ScrollingFrame", { Active = true, Position = UDim2.fromOffset(0, 48), Size = UDim2.new(1, 0, 1, -48), BackgroundTransparency = 1,
	BorderSizePixel = 0, ScrollBarThickness = 3, ScrollBarImageColor3 = T.dim[1], CanvasSize = UDim2.new(),
	AutomaticCanvasSize = Enum.AutomaticSize.Y, ScrollingDirection = Enum.ScrollingDirection.Y, ElasticBehavior = Enum.ElasticBehavior.Never,
	Parent = panel }, { column(0), padding(2, 6, 14, 6) })
scrollers[body] = true
-- Header and filter heights; the list starts below them.
local function setSubhead(h)
	subhead.Size = UDim2.new(1, 0, 0, h)
	body.Position = UDim2.fromOffset(0, 48 + h)
	body.Size = UDim2.new(1, 0, 1, -(48 + h))
end

local current -- name of the open panel (nil = View)
local renderPanel -- forward
local panelConns = {}
local function clearPanel(keepSubhead)
	for _, c in panelConns do c:Disconnect() end
	table.clear(panelConns)
	for _, c in body:GetChildren() do
		if c:IsA("GuiObject") then c:Destroy() end
	end
	for _, c in panelTools:GetChildren() do
		if c:IsA("GuiObject") then c:Destroy() end
	end
	if not keepSubhead then
		for _, c in subhead:GetChildren() do
			if c:IsA("GuiObject") then c:Destroy() end
		end
		setSubhead(0)
	end
end
local function watch(signal, fn) table.insert(panelConns, signal:Connect(fn)) end

local rerenderQueued = false
local function rerender()
	if rerenderQueued then return end
	rerenderQueued = true
	task.delay(0.12, function()
		rerenderQueued = false
		if current then renderPanel(true) end
	end)
end
-- A filter field kept across re-renders (re-creating it would drop the keyboard).
local filters = {}
local function filterField(key, placeholder)
	local f = filters[key]
	if not (f and f.Parent == subhead) then
		f = field({ placeholder = placeholder, icon = "search", frame = UDim2.new(1, 0, 0, 38) })
		f.Parent = subhead
		f:GetPropertyChangedSignal("Text"):Connect(function() rerender() end)
		filters[key] = f
	end
	setSubhead(46)
	return f.Text:lower()
end

---------------------------------------------------------------- explorer
local SERVICES = { "Workspace", "Players", "Lighting", "MaterialService", "ReplicatedFirst", "ReplicatedStorage",
	"ServerScriptService", "ServerStorage", "StarterGui", "StarterPack", "StarterPlayer", "Teams", "SoundService",
	"TextChatService" }
local expanded = setmetatable({}, { __mode = "k" })
expanded[workspace] = true
local lastTap = { inst = nil, at = 0 }
local setTab -- forward

local function isScript(i) return i:IsA("LuaSourceContainer") end
local function openScript(i)
	if plugin then
		local ok, err = pcall(function() plugin:OpenScript(i) end)
		if not ok then say(tostring(err)) end
	else
		say("Opening scripts needs the plugin", "info")
	end
end

local function explorerRow(i, depth, order, match)
	local sel = table.find(selected(), i) ~= nil
	local r = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, 40), LayoutOrder = order,
		BackgroundTransparency = 1, Parent = body }, { corner(4), padding(0, 4, 0, 4 + depth * 16), row(6) })
	if sel then bg(r, "wash") end
	local kids = #i:GetChildren() > 0
	local tw = make("ImageButton", { BackgroundTransparency = 1, Size = UDim2.fromOffset(24, 24), LayoutOrder = 1, Parent = r,
		Image = iconUrl(expanded[i] and "down" or "right"), ImageColor3 = T.dim[1], ImageTransparency = kids and 0 or 1,
		AutoButtonColor = false }, { padding(4) })
	local ic = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(18, 18), LayoutOrder = 2, Parent = r })
	classIcon(ic, i.ClassName)
	local n = text({ text = i.Name, weight = sel and W.SemiBold or W.Regular, size = 14.5, order = 3, color = sel and "text" or "text2" })
	if match then n.RichText = true; n.Text = match end
	n.Parent = r
	local fillTarget = n
	if i.Name ~= i.ClassName then
		local c = text({ text = i.ClassName, size = 12, order = 4, color = "dim" })
		c.Parent = r
		fillTarget = c
	end
	fill().Parent = fillTarget
	-- WebStudio's row actions, on the selected row: its properties.
	if sel then
		local props = iconButton("properties", { order = 9, size = UDim2.fromOffset(34, 34), radius = 4, iconSize = 18 })
		props.Parent = r
		onTap(props, function() setTab("properties") end)
	end
	local function toggle()
		if kids then
			expanded[i] = not expanded[i] or nil
			rerender()
		end
	end
	onTap(tw, toggle)
	onTap(r, function()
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

local function escape(s) return (s:gsub("&", "&amp;"):gsub("<", "&lt;"):gsub(">", "&gt;")) end
local function renderExplorer()
	panelTitle.Text = "Explorer"
	iconButton("insert", { onTap = function() setTab("insert") end }).Parent = panelTools
	iconButton("focus", { order = 1, onTap = function() setTab(nil); focusSelection() end }).Parent = panelTools
	local q = filterField("explorer", "Filter open folders")
	-- With a filter: loaded rows that match, and the rows on the way to them (as WebStudio does).
	local keep
	if q ~= "" then
		keep = {}
		local function scan(i)
			if i.Name:lower():find(q, 1, true) then
				local a = i
				while a and a ~= game do keep[a] = true; a = a.Parent end
			end
			if expanded[i] then for _, c in i:GetChildren() do scan(c) end end
		end
		for _, name in SERVICES do
			local ok, svc = pcall(game.GetService, game, name)
			if ok and svc then scan(svc) end
		end
	end
	local order, count = 0, 0
	local function walk(i, depth)
		if count > 300 or (keep and not keep[i]) then return end
		order += 1
		count += 1
		local match
		if q ~= "" then
			local at = i.Name:lower():find(q, 1, true)
			if at then
				local a, b, c = i.Name:sub(1, at - 1), i.Name:sub(at, at + #q - 1), i.Name:sub(at + #q)
				match = escape(a) .. ('<font color="#%s"><b>%s</b></font>'):format(T.link[1]:ToHex(), escape(b)) .. escape(c)
			end
		end
		explorerRow(i, depth, order, match)
		if expanded[i] or keep then
			if expanded[i] then
				watch(i.ChildAdded, rerender)
				watch(i.ChildRemoved, rerender)
			end
			if expanded[i] then
				local kids = i:GetChildren()
				table.sort(kids, function(a, b)
					if a.ClassName ~= b.ClassName then return a.ClassName < b.ClassName end
					return a.Name < b.Name
				end)
				for _, c in kids do walk(c, depth + 1) end
			end
		end
	end
	for _, name in SERVICES do
		local ok, svc = pcall(game.GetService, game, name)
		if ok and svc then walk(svc, 0) end
	end
	if count == 0 then
		text({ text = "Nothing open matches.", color = "dim", frame = UDim2.new(1, 0, 0, 44) }).Parent = body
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
local ALSO = { Color = true }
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
			local visible = d.Serialized == true or display.Category == "Transform" or ALSO[d.Name]
			if permits.Read ~= nil and visible and display.DeprecationMessage == nil and not HIDDEN[d.Name] then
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
local enumPicker -- { inst, prop, enum } while choosing an enum value

local function propRow(i, d, order)
	local r = make("Frame", { Active = true, Size = UDim2.new(1, 0, 0, 40), LayoutOrder = order, BackgroundTransparency = 1, Parent = body },
		{ padding(0, 4, 0, 18) })
	local label = text({ text = d.name, size = 13.5, color = "dim", frame = UDim2.new(0.42, -8, 1, 0) })
	label.Parent = r
	local slot = make("Frame", { Position = UDim2.fromScale(0.42, 0), Size = UDim2.new(0.58, 0, 1, 0), BackgroundTransparency = 1, Parent = r },
		{ row(8) })
	local ok, v = pcall(function() return i[d.name] end)
	if not ok then return end
	local editable = d.write and EDITABLE[d.ty or ""]
	if d.ty == "boolean" and editable then
		-- WebStudio's checkbox (accent-coloured).
		local box = make("TextButton", { AutoButtonColor = false, Text = v and "✓" or "", FontFace = Font.new(FONT, W.Bold), TextSize = 14,
			TextColor3 = T.emphText[1], Size = UDim2.fromOffset(20, 20), Parent = slot }, { corner(4) })
		if v then bg(box, "emph") else
			bg(box, "bg0")
			stroke("stroke", 1.5).Parent = box
		end
		local hit = make("TextButton", { Text = "", BackgroundTransparency = 1, Size = UDim2.fromOffset(44, 40), Position = UDim2.fromOffset(-12, -10),
			Parent = box })
		onTap(hit, function() record("Set " .. d.name, function() i[d.name] = not i[d.name] end) end)
	elseif d.ty == "EnumItem" and editable then
		-- WebStudio's select: a filled control with a chevron.
		local b = make("TextButton", { AutoButtonColor = false, Text = enc(v), FontFace = Font.new(FONT, W.Medium), TextSize = 14,
			TextColor3 = T.text[1], TextXAlignment = Enum.TextXAlignment.Left, TextTruncate = Enum.TextTruncate.AtEnd,
			Size = UDim2.new(1, 0, 0, 32), Parent = slot }, { corner(8), padding(0, 28, 0, 10) })
		bg(b, "btn")
		local c = icon("down", 14, "dim")
		c.AnchorPoint, c.Position, c.Parent = Vector2.new(1, 0.5), UDim2.new(1, 20, 0.5, 0), b
		onTap(b, function()
			enumPicker = { inst = i, prop = d.name, enum = d.enum }
			renderPanel()
		end)
	elseif editable then
		if d.ty == "Color3" then
			make("Frame", { Size = UDim2.fromOffset(20, 20), BackgroundColor3 = v, Parent = slot }, { corner(5), stroke("stroke") })
		end
		-- WebStudio's value fields: plain text until touched.
		local box = field({ text = enc(v), size = 14, bg = "bg1", border = false, frame = UDim2.new(1, d.ty == "Color3" and -28 or 0, 0, 34) })
		box.TextColor3 = T.text[1]
		box.Parent = slot
		local line = stroke("emph")
		line.Enabled, line.Parent = false, box
		box.Focused:Connect(function() line.Enabled = true; bg(box, "bg0") end)
		box.FocusLost:Connect(function()
			line.Enabled = false
			bg(box, "bg1")
			if box.Text == enc(v) then return end
			local okDec, value = pcall(dec, box.Text, d.ty)
			if not okDec then say(tostring(value)); box.Text = enc(v); return end
			record("Set " .. d.name, function() i[d.name] = value end)
		end)
	else
		local l = text({ text = enc(v), size = 13.5, mono = true, color = "dim", frame = UDim2.fromScale(1, 1) })
		make("UIPadding", { PaddingLeft = UDim.new(0, 10), Parent = l })
		l.Parent = slot
	end
end

local function renderEnumPicker()
	local p = enumPicker
	panelTitle.Text = p.prop
	iconButton("close", { onTap = function() enumPicker = nil; renderPanel() end }).Parent = panelTools
	local currentValue = p.inst[p.prop]
	for k, item in (Enum :: any)[p.enum]:GetEnumItems() do
		local b = make("TextButton", { AutoButtonColor = false, Text = item.Name, FontFace = Font.new(FONT, item == currentValue and W.SemiBold or W.Regular),
			TextSize = 15, TextColor3 = T[item == currentValue and "text" or "text2"][1], TextXAlignment = Enum.TextXAlignment.Left,
			Size = UDim2.new(1, 0, 0, 44), LayoutOrder = k, BackgroundTransparency = 1, Parent = body }, { corner(8), padding(0, 14) })
		if item == currentValue then bg(b, "wash") end
		onTap(b, function()
			record("Set " .. p.prop, function() p.inst[p.prop] = item end)
			enumPicker = nil
			renderPanel()
		end)
	end
end

local function renderProperties()
	local i = selected()[1]
	if enumPicker then return renderEnumPicker() end
	panelTitle.Text = "Properties"
	if not i then
		text({ text = "Select an instance to see and change its properties.", color = "dim", frame = UDim2.new(1, 0, 0, 44) }).Parent = body
		padding(0, 8, 0, 8).Parent = body:FindFirstChildWhichIsA("TextLabel")
		return
	end
	-- WebStudio's title block: class icon, name, class and path.
	if not subhead:FindFirstChild("Title") then
		for _, c in subhead:GetChildren() do if c:IsA("GuiObject") then c:Destroy() end end
	end
	local titleRow = subhead:FindFirstChild("Title") or make("Frame", { Name = "Title", Size = UDim2.new(1, 0, 0, 44), BackgroundTransparency = 1,
		Parent = subhead }, { row(10) })
	for _, c in titleRow:GetChildren() do if c:IsA("GuiObject") then c:Destroy() end end
	local ic = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(22, 22), Parent = titleRow })
	classIcon(ic, i.ClassName)
	local words = make("Frame", { Size = UDim2.new(1, -32, 0, 40), BackgroundTransparency = 1, LayoutOrder = 1, Parent = titleRow }, { column(1) })
	text({ text = i.Name, weight = W.Bold, size = 16, color = "text", frame = UDim2.new(1, 0, 0, 20) }).Parent = words
	local sub = text({ text = i.ClassName .. "  " .. i:GetFullName(), size = 11.5, mono = true, color = "dim", frame = UDim2.new(1, 0, 0, 16) })
	sub.LayoutOrder, sub.Parent = 1, words
	local f = filters.properties
	if not (f and f.Parent == subhead) then
		f = field({ placeholder = "Filter properties", icon = "search", frame = UDim2.new(1, 0, 0, 38) })
		f.Position, f.Parent = UDim2.fromOffset(0, 48), subhead
		f:GetPropertyChangedSignal("Text"):Connect(function() rerender() end)
		filters.properties = f
	end
	setSubhead(94)
	local q = f.Text:lower()

	watch(i.Changed, function()
		local focused = UIS:GetFocusedTextBox()
		if not (focused and focused:IsDescendantOf(panel)) then rerender() end
	end)
	local groups = {}
	for _, d in classProps(i.ClassName) do
		if q == "" or d.name:lower():find(q, 1, true) then
			groups[d.cat] = groups[d.cat] or {}
			table.insert(groups[d.cat], d)
		end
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
		-- WebStudio's category row: a divider, a chevron, the name in bold.
		local shut = shutCats[cat] and q == ""
		local h = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, 40), LayoutOrder = order,
			BackgroundTransparency = 1, Parent = body })
		edge(h, "top", "strokeMuted")
		local hrow = make("Frame", { BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Parent = h }, { padding(0, 8, 0, 6), row(6) })
		icon(shut and "right" or "down", 14, "dim").Parent = hrow
		text({ text = cat, weight = W.Bold, size = 13.5, color = "text", order = 1 }).Parent = hrow
		onTap(h, function() shutCats[cat] = not shutCats[cat] or nil; rerender() end)
		if not shut then
			for _, d in groups[cat] do
				order += 1
				propRow(i, d, order)
			end
		end
	end
	local tags = i:GetTags()
	if #tags > 0 then
		order += 1
		local chips = make("Frame", { Size = UDim2.new(1, 0, 0, 0), AutomaticSize = Enum.AutomaticSize.Y, LayoutOrder = order,
			BackgroundTransparency = 1, Parent = body }, { padding(6, 8, 12, 18),
			make("UIListLayout", { FillDirection = Enum.FillDirection.Horizontal, Wraps = true, Padding = UDim.new(0, 4) }) })
		for _, t in tags do
			pillButton(t, { size = 12.5, frame = nil, radius = 99 }).Parent = chips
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
		say("Inserted " .. class .. " into " .. made.Parent.Name, "ok")
	end
end
local function renderInsert()
	panelTitle.Text = "Insert"
	local q = filterField("insert", "Find an object to insert")
	local into = selected()[1]
	text({ text = "Into the selection, or where it usually goes" .. (into and (" (" .. into.Name .. " selected)") or ""),
		size = 12.5, color = "dim", frame = UDim2.new(1, 0, 0, 28) }).Parent = body
	body:FindFirstChildWhichIsA("TextLabel").LayoutOrder = 0
	padding(0, 8, 0, 8).Parent = body:FindFirstChildWhichIsA("TextLabel")
	local grid = make("Frame", { Size = UDim2.new(1, 0, 0, 0), AutomaticSize = Enum.AutomaticSize.Y, BackgroundTransparency = 1, LayoutOrder = 1,
		Parent = body }, { padding(4, 4, 0, 4), make("UIGridLayout", { CellSize = UDim2.new(1 / 3, -6, 0, 76), CellPadding = UDim2.fromOffset(8, 8),
			SortOrder = Enum.SortOrder.LayoutOrder }) })
	for k, class in INSERTS do
		if q == "" or class:lower():find(q, 1, true) then
			local b = make("TextButton", { AutoButtonColor = false, Text = "", LayoutOrder = k, Parent = grid }, { corner(8), stroke("strokeMuted") })
			bg(b, "bg2")
			local ic = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(24, 24), AnchorPoint = Vector2.new(0.5, 0),
				Position = UDim2.new(0.5, 0, 0, 14), Parent = b })
			classIcon(ic, class)
			local l = text({ text = class, size = 12.5, weight = W.Medium, color = "text2", align = Enum.TextXAlignment.Center,
				frame = UDim2.new(1, -8, 0, 16) })
			l.AnchorPoint, l.Position, l.TextScaled = Vector2.new(0.5, 1), UDim2.new(0.5, 0, 1, -10), true
			make("UITextSizeConstraint", { MaxTextSize = 12.5, MinTextSize = 8, Parent = l })
			l.Parent = b
			onTap(b, function() insert(class) end)
		end
	end
end

---------------------------------------------------------------- output (WebStudio's log: muted text, coloured errors)
local logLines = {} -- { text, kind } (Studio's history first, then what comes in while the plugin runs)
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
local function renderOutput()
	panelTitle.Text = "Output"
	iconButton("close", { onTap = function() table.clear(logLines); rerender() end }).Parent = panelTools
	local first = math.max(1, #logLines - LOG_MAX + 1)
	for k = first, #logLines do
		local line = logLines[k]
		local l = text({ text = line[1], size = 12, mono = true, color = line[2], frame = UDim2.new(1, 0, 0, 0) })
		l.AutomaticSize, l.TextWrapped, l.TextTruncate, l.LayoutOrder = Enum.AutomaticSize.Y, true, Enum.TextTruncate.None, k
		if line[2] == "alert" then l.TextColor3 = T.alert[1]:Lerp(Color3.new(1, 1, 1), 0.3) end
		make("UIPadding", { PaddingTop = UDim.new(0, 2), PaddingBottom = UDim.new(0, 2), PaddingLeft = UDim.new(0, 10),
			PaddingRight = UDim.new(0, 8), Parent = l })
		l.Parent = body
	end
	if #logLines == 0 then
		text({ text = "Nothing printed yet.", color = "dim", frame = UDim2.new(1, 0, 0, 44) }).Parent = body
	end
	task.defer(function() body.CanvasPosition = Vector2.new(0, 1e6) end)
end
on(LogService.MessageOut, function(message, t)
	table.insert(logLines, { message, logKind(t) })
	if #logLines > LOG_MAX * 2 then for _ = 1, LOG_MAX do table.remove(logLines, 1) end end
	if current == "output" then rerender() end
end)

---------------------------------------------------------------- navigation (WebStudio's bottom bar; a rail in landscape)
local TABS = { { "view", "View" }, { "explorer", "Explorer" }, { "properties", "Properties" }, { "insert", "Insert" },
	{ "output", "Output" } }
local nav = make("Frame", { Name = "Tabs", Active = true, BorderSizePixel = 0, Parent = root })
bg(nav, "nav")
local navEdge = edge(nav, "top", "strokeMuted")
local navItems = make("Frame", { BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Parent = nav })
local navList = make("UIListLayout", { SortOrder = Enum.SortOrder.LayoutOrder, HorizontalAlignment = Enum.HorizontalAlignment.Center,
	VerticalAlignment = Enum.VerticalAlignment.Center, Parent = navItems })
local tabButtons = {}
for k, t in TABS do
	local b = make("TextButton", { AutoButtonColor = false, Text = "", BackgroundTransparency = 1, LayoutOrder = k, Parent = navItems })
	onTap(b, function() setTab(t[1]) end)
	local pill = make("Frame", { AnchorPoint = Vector2.new(0.5, 0), Position = UDim2.new(0.5, 0, 0, 6), Size = UDim2.fromOffset(52, 30),
		BackgroundTransparency = 1, Parent = b }, { corner(15) })
	local img = icon(t[1], 21, "dim")
	img.AnchorPoint, img.Position, img.Parent = Vector2.new(0.5, 0.5), UDim2.fromScale(0.5, 0.5), pill
	local l = text({ text = t[2], size = 11.5, weight = W.SemiBold, color = "dim", align = Enum.TextXAlignment.Center, frame = UDim2.new(1, 0, 0, 16) })
	l.AnchorPoint, l.Position, l.Parent = Vector2.new(0.5, 0), UDim2.new(0.5, 0, 0, 39), b
	tabButtons[t[1]] = { button = b, pill = pill, img = img, label = l }
end
local function drawTabs(name)
	for n, t in tabButtons do
		local isOn = n == name
		setOn(t.pill, isOn, "btn")
		t.img.ImageColor3 = (isOn and T.text or T.dim)[1]
		t.label.TextColor3 = (isOn and T.text or T.dim)[1]
	end
end

---------------------------------------------------------------- tabs
function renderPanel(again)
	clearPanel(again)
	if current == "explorer" then renderExplorer()
	elseif current == "properties" then renderProperties()
	elseif current == "insert" then renderInsert()
	elseif current == "output" then renderOutput()
	end
end
local drawSelection -- forward
function setTab(name)
	if name == "view" then name = nil end
	local changed = name ~= current
	current = name
	enumPicker = nil
	drawTabs(name or "view")
	panel.Visible = name ~= nil
	-- the View tab's own controls only show on the View tab (WebStudio shows the panels instead of the view)
	camPad.Visible = name == nil
	toolPill.Visible = name == nil
	if changed then
		body.CanvasPosition = Vector2.zero
		clearPanel(false)
	end
	renderPanel(not changed)
	drawSelection()
end

-- Places everything for the current size: portrait has the navigation bar along the bottom, landscape a
-- rail on the left; a panel takes the whole area between the bars (at most 480 dp wide in landscape, so
-- the 3D view stays in sight beside it).
function relayout()
	local size = root.AbsoluteSize / scaler.Scale
	local w, h = size.X, size.Y
	local left, bottom
	if landscape then
		nav.Position, nav.Size = UDim2.fromOffset(0, 0), UDim2.new(0, RAIL, 1, 0)
		navList.FillDirection = Enum.FillDirection.Vertical
		navEdge.AnchorPoint, navEdge.Position, navEdge.Size = Vector2.new(1, 0), UDim2.fromScale(1, 0), UDim2.new(0, 1, 1, 0)
		left, bottom = RAIL, h
	else
		nav.Position, nav.Size = UDim2.new(0, 0, 1, -BAR), UDim2.new(1, 0, 0, BAR)
		navList.FillDirection = Enum.FillDirection.Horizontal
		navEdge.AnchorPoint, navEdge.Position, navEdge.Size = Vector2.zero, UDim2.fromScale(0, 0), UDim2.new(1, 0, 0, 1)
		left, bottom = 0, h - BAR
	end
	for _, t in tabButtons do
		t.button.Size = landscape and UDim2.fromOffset(RAIL, 64) or UDim2.new(1 / #TABS, 0, 1, 0)
	end
	topBarFrame.Position = UDim2.fromOffset(left, 0)
	topBarFrame.Size = UDim2.new(1, -left, 0, TOP)
	appGap.Size = UDim2.fromOffset(fullScreen() and 96 or 0, 1)
	panel.Position = UDim2.fromOffset(left, TOP)
	local pw = landscape and math.min(w - left, 480) or w - left
	panel.Size = UDim2.fromOffset(pw, bottom - TOP)
	panelEdge.Visible = landscape and pw < w - left
	-- View tab: tools centred at the bottom, the selection above them on the left, camera pads on the right
	toolPill.AnchorPoint = Vector2.new(0.5, 1)
	toolPill.Position = UDim2.fromOffset(left + (w - left) / 2, bottom - 12)
	chip.Position = UDim2.fromOffset(left + 12, bottom - 12 - 52 - 10)
	local short = landscape and h < 420
	camList.FillDirection = short and Enum.FillDirection.Horizontal or Enum.FillDirection.Vertical
	camPad.AutomaticSize = short and Enum.AutomaticSize.XY or Enum.AutomaticSize.Y
	camPad.Position = UDim2.fromOffset(w - 12, bottom - 12 - (short and 0 or 52 + 10))
	toast.Position = UDim2.new(0, left + (w - left) / 2, 0, bottom - 80)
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
end
on(Selection.SelectionChanged, function()
	drawSelection()
	if current == "explorer" or current == "properties" or current == "insert" then
		enumPicker = nil
		rerender()
	end
end)
on(gui:GetPropertyChangedSignal("AbsoluteSize"), rescale)

---------------------------------------------------------------- mount / unmount
local function unmount()
	for _, c in conns do c:Disconnect() end
	table.clear(conns)
	for _, c in panelConns do c:Disconnect() end
	gui:Destroy()
	_G.__sdTouch = nil
end
_G.__sdTouch = unmount

local function mount()
	gui.Parent = CoreGui
	rescale()
	setTab(current or "view")
	drawPlay()
	for n, b in toolButtons do setOn(b, n == currentTool, "padLine") end
end

if plugin then
	local toolbar = plugin:CreateToolbar("Studio Droid")
	local toggle = toolbar:CreateButton("Touch UI", "Touch layout for phones (on by itself in the app's mobile mode)",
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
