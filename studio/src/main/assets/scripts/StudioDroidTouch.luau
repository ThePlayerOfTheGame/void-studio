--!nonstrict
--[[
Void Studio Touch: a touch layout for Roblox Studio on a phone, drawn by Studio itself.

A user plugin (installed by the app into the prefix's Plugins folder) that lays a touch UI over Studio's
3D view, made to look and work like WebStudio's phone layout: a dark top bar (place, play, undo, redo),
a navigation bar at the bottom (a rail in landscape) switching between the View (the 3D view with the
tools, camera pads and the selection) and full-size Explorer, Properties and Output panels. It is on in
the app's mobile mode (reported by the local display helper);
otherwise the Plugins tab's Touch UI button turns it on or off.

Requests for the app (the place picker) are printed as "[StudioDroid] <request>": Studio writes its
output to its log, which the app's fill.py watches. Play runs a real play test with Studio's device
simulator set to the phone, so games get Roblox's own touch controls; in the test's client a Stop
button ends it through the test's server (StudioTestService:EndTest).

It talks to Studio directly (Selection, ChangeHistoryService, ReflectionService), so nothing goes through
the MCP server, a web page or screenshots. Its look comes from Roblox's Foundation design tokens (Studio's
own UI system), dark like WebStudio. User plugins cannot require Studio's CorePackages, so the app reads
the tokens from the installed Studio and writes them in below (SD_TOKENS), with the screen's density
(SD_UISCALE). Icons are Studio's own (rbxasset://), and the class icons come from StudioService.

The file also runs without a `plugin` (sent through MCP's execute_luau) for testing; then the ribbon
tools and opening scripts are unavailable.
]]

local TOKENS = --[[SD_TOKENS]] nil
-- Classic (2019-2021) Studio look: the app recovered the old icons from this Studio install into
-- content/studio_droid_classic (studio.sh install_classic), and ClassImages.PNG cells per class.
local CLASSIC = --[[SD_CLASSIC]] nil
local CLASS_INDEX = --[[SD_CLASSINDEX]] nil
local UI_SCALE = --[[SD_UISCALE]] nil   -- Android dp per Studio GUI unit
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
-- A play test's client or server. The layout is built here too, but only shows when the app asks
-- (its bars' Tools/tabs in Play): Explorer, Properties and Output then show this side of the test.
local PLAY_DM = not RunService:IsEdit()
-- The plugin panel the app shows as its own screen (opened from its Plugins ribbon), and the ribbon's
-- "a button is being pressed" window (set up by the edit-mode instance below).
local shownWidget, allowPluginWidgets = nil, function() end

-- During a play test: the game's own (touch) UI, plus a Stop button in the client that ends the test
-- through the server (only a test's server may end it).
if not RunService:IsEdit() then
	-- CoreGui can carry the edit layout into a test. Its transparent camera surface
	-- must not consume the game's touch controls, even though this plugin returns early.
	local editorGui = CoreGui:FindFirstChild(NAME)
	if editorGui then editorGui:Destroy() end
	local ReplicatedStorage = game:GetService("ReplicatedStorage")
	if RunService:IsServer() then
		local stop = Instance.new("RemoteEvent")
		stop.Name, stop.Archivable = "StudioDroidStop", false
		stop.OnServerEvent:Connect(function()
			pcall(function() game:GetService("StudioTestService"):EndTest(nil) end)
		end)
		stop.Parent = ReplicatedStorage
		-- The server datamodel only needs the stop RemoteEvent; the 193 ms layout build is for
		-- the client/editor view. Returning here removes one full plugin construction per Play.
		return
	elseif RunService:IsClient() then
		-- The app reads the game's own control rectangles over MCP (a play client cannot make
		-- HTTP requests) and drives the stick and jump with keys and the camera with Luau, so
		-- the single finger Wine passes on stays free for the game's buttons.
		-- Observe the actual client input path, rather than assuming that XInput2 contacts
		-- arriving at Wine are necessarily delivered as independent Roblox touches.
		local fingers, peak, traceCount = {}, 0, 0
		local inputIds, nextInputId = setmetatable({}, { __mode = "k" }), 0
		local function inputId(input)
			if not inputIds[input] then nextInputId += 1; inputIds[input] = nextInputId end
			return inputIds[input]
		end
		UIS.TouchStarted:Connect(function(input)
			fingers[input] = true
			local count = 0
			for _ in fingers do count += 1 end
			if count > peak and count <= 10 then
				peak = count
				print("[StudioDroid] touch contacts " .. peak)
			end
			if traceCount < 32 then
				print(string.format("[StudioDroid] touch begin #%d %.0f,%.0f held=%d state=%s",
					inputId(input), input.Position.X, input.Position.Y, count, tostring(input.UserInputState)))
			end
		end)
		UIS.TouchEnded:Connect(function(input)
			fingers[input] = nil
			if traceCount < 32 then
				traceCount += 1
				local count = 0
				for _ in fingers do count += 1 end
				print("[StudioDroid] touch released; remaining " .. count)
				local remaining = {}
				for finger in fingers do
					table.insert(remaining, inputId(finger) .. ":" .. tostring(finger.UserInputState))
				end
				print(string.format("[StudioDroid] touch end #%d %.0f,%.0f held=%d [%s]",
					inputId(input), input.Position.X, input.Position.Y, count, table.concat(remaining, ",")))
			end
		end)
		print("[StudioDroid] play input touch=" .. tostring(UIS.TouchEnabled))
		-- The game's text boxes (the chat bar): the app shows the phone's keyboard while one has focus. A play
		-- client cannot make HTTP requests, so it asks through Studio's log, which fill.py follows.
		UIS.TextBoxFocused:Connect(function() print("[StudioDroid] keyboardshow") end)
		UIS.TextBoxFocusReleased:Connect(function() print("[StudioDroid] keyboardhide") end)
		-- The app's top bar holds Stop (Shift+F5 in Studio), Pause and Client/Server: no floating controls.
		-- The app keeps its loading cover until this arrives. Wait for the game data and the local
		-- character, not just the plugin load, so Play does not uncover a half-loaded client.
		task.spawn(function()
			if not game:IsLoaded() then game.Loaded:Wait() end
			local Players = game:GetService("Players")
			local deadline = os.clock() + 20
			while os.clock() < deadline do
				local lp = Players.LocalPlayer
				if lp and lp.Character then break end
				task.wait(0.25)
			end
			task.wait(1)
			print("[StudioDroid] play")
		end)
	end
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

-- Light or dark like the app (StudioTheme): SD_THEME is its theme when the plugin was written, and the
-- /mode poll brings changes (the phone's dark theme, File > Theme) while editing; retheme() repaints.
THEME_NAME = --[[SD_THEME]] nil or "dark"
THEME_CHOICE = "auto"
function palette(name)
	local light = name == "light"
	local P = table.clone((TOKENS and TOKENS[light and "Light" or "Dark"]) or FALLBACK_DARK)
	for k, v in FALLBACK_DARK do
		if P[k] == nil then P[k] = v end
	end
	-- A few colours WebStudio mixes from the tokens.
	P.dim = { P.text3[1]:Lerp(P.bg1[1], 0.42), 0 }                -- WebStudio --text-3
	P.wash = { P.bg1[1]:Lerp(P.emph[1], 0.22), 0 }                -- selected row
	P.wash2 = { P.bg1[1]:Lerp(P.emph[1], 0.34), 0 }               -- selected row, focused list
	if light then
		P.pad = { Color3.fromRGB(247, 247, 248), 0.3 }            -- controls over the 3D view
		P.padLine = { Color3.fromRGB(27, 37, 75), 0.8 }
	else
		P.pad = { Color3.fromRGB(29, 32, 39), 0.4 }
		P.padLine = { Color3.fromRGB(255, 255, 255), 0.8 }
	end
	P.play = { Color3.fromRGB(255, 176, 46), 0 }                  -- play test (Studio's amber)
	P.playInk = { Color3.fromRGB(42, 26, 0), 0 }
	if CLASSIC then
		-- Classic themes, from that era's DarkTheme.json / LightTheme.json (MainBackground, Titlebar, Item, MainText...).
		local function c(hex, a) return { Color3.fromHex(hex), a or 0 } end
		if light then
			P.bg0, P.bg1, P.bg2, P.bg3, P.nav = c("FFFFFF"), c("FFFFFF"), c("F3F3F3"), c("EAEAEA"), c("F3F3F3")
			P.text, P.text2, P.text3, P.dim = c("1B1B1B"), c("333333"), c("888888"), c("AAAAAA")
			P.link, P.stroke, P.strokeMuted = c("0074BD"), c("B6B6B6"), c("D6D6D6")
			P.hover, P.press, P.btn, P.btnText = c("E4EEFE"), c("DBDBDB"), c("F3F3F3"), c("1B1B1B")
			P.emph, P.emphText, P.soft = c("00A2FF"), c("FFFFFF"), c("00A2FF", 0.6)
			P.wash, P.wash2 = c("DAEBFF"), c("C5DFFF")
			P.success, P.warning, P.alert = c("02B757"), c("D96B00"), c("D02B2B")
			P.scrim, P.overMedia = c("000000", 0.5), c("FFFFFF", 0.08)
			P.pad, P.padLine = c("F3F3F3", 0.25), c("B6B6B6")
		else
			P.bg0, P.bg1, P.bg2, P.bg3, P.nav = c("252525"), c("2E2E2E"), c("353535"), c("3C3C3C"), c("353535")
			P.text, P.text2, P.text3, P.dim = c("CCCCCC"), c("AAAAAA"), c("666666"), c("666666")
			P.link, P.stroke, P.strokeMuted = c("35B5FF"), c("222222"), c("222222")
			P.hover, P.press, P.btn, P.btnText = c("424242"), c("1C1C1C"), c("3C3C3C"), c("CCCCCC")
			P.emph, P.emphText, P.soft = c("00A2FF"), c("FFFFFF"), c("0B5AAF", 0.4)
			P.wash, P.wash2 = c("0B5AAF"), c("0B5AAF")                     -- Item/Selected
			P.success, P.warning, P.alert = c("80D7FF"), c("FF8E3C"), c("FF4444")
			P.scrim, P.overMedia = c("000000", 0.5), c("2E2E2E", 0.08)
			P.pad, P.padLine = c("2E2E2E", 0.25), c("222222")
		end
	end
	-- Classic panels' own colours (borders, scrollbars, the Properties table, dropdowns), dark or light.
	local function k(dark, lightHex) return { Color3.fromHex(light and lightHex or dark), 0 } end
	P.cBorder, P.cGrid, P.cPressed, P.cMarker = k("1A1A1A", "B6B6B6"), k("222222", "D6D6D6"), k("1C1C1C", "DBDBDB"), k("35B5FF", "00A2FF")
	P.cDrop, P.cThumb, P.cScroll, P.cTrack = k("2E2E2E", "FFFFFF"), k("5E5E5E", "C2C2C2"), k("555555", "C2C2C2"), k("292929", "F0F0F0")
	P.cArrowBg, P.cArrow, P.cChevron, P.cTable = k("333333", "E6E6E6"), k("9A9A9A", "606060"), k("AAAAAA", "707070"), k("2A2A2A", "FFFFFF")
	P.cItem, P.cSel = k("CCCCCC", "1B1B1B"), k("0B5AAF", "0074BD")
	return P
end
local T = palette(THEME_NAME)

local FONT = CLASSIC and "rbxasset://fonts/families/SourceSansPro.json" or "rbxasset://fonts/families/BuilderSans.json"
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
-- The classic ribbon icons (2021 Qt resource names), coloured: drawn untinted.
local RIBBON = "rbxasset://studio_droid_classic/RibbonBar/images/RibbonIcons/"
local CLASSIC_ICONS = {
	select = RIBBON .. "Home/Drag.png", move = RIBBON .. "Home/Translate.png", scale = RIBBON .. "Home/Resize.png",
	rotate = RIBBON .. "Home/Rotate.png", undo = RIBBON .. "Home/Undo.png", redo = RIBBON .. "Home/Redo.png",
	duplicate = RIBBON .. "Home/Copy-16x16.png", explorer = RIBBON .. "View/Explorer.png",
	properties = RIBBON .. "View/Properties.png", output = RIBBON .. "View/Output.png",
	view = RIBBON .. "Insert/Part.png", insert = RIBBON .. "Insert/Part.png",
}
function iconUrl(name)
	if CLASSIC and CLASSIC_ICONS[name] then return CLASSIC_ICONS[name] end
	return "rbxasset://studio_svg_textures/" .. ICONS[name] .. "@2x.png"
end

---------------------------------------------------------------- tiny UI kit
function make(class, props, children)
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
function bg(inst, key)
	inst.BackgroundColor3, inst.BackgroundTransparency = T[key][1], T[key][2]
	inst:SetAttribute("sdBg", key)   -- for retheme()
	return inst
end
-- Classic Studio is square-cornered (buttons 2-3 px); circles (the stick, round buttons) stay round.
function corner(r)
	if CLASSIC and r < 17 then r = math.min(r, 2) end
	return make("UICorner", { CornerRadius = UDim.new(0, r) })
end
function padding(t, r, b, l)
	return make("UIPadding", { PaddingTop = UDim.new(0, t), PaddingRight = UDim.new(0, r or t),
		PaddingBottom = UDim.new(0, b or t), PaddingLeft = UDim.new(0, l or r or t) })
end
function row(gap, align)
	return make("UIListLayout", { FillDirection = Enum.FillDirection.Horizontal, Padding = UDim.new(0, gap or 0),
		VerticalAlignment = Enum.VerticalAlignment.Center, HorizontalAlignment = align or Enum.HorizontalAlignment.Left,
		SortOrder = Enum.SortOrder.LayoutOrder })
end
function column(gap)
	return make("UIListLayout", { FillDirection = Enum.FillDirection.Vertical, Padding = UDim.new(0, gap or 0),
		SortOrder = Enum.SortOrder.LayoutOrder })
end
function stroke(key, thickness)
	local s = make("UIStroke", { ApplyStrokeMode = Enum.ApplyStrokeMode.Border, Thickness = thickness or 1,
		Color = T[key][1], Transparency = T[key][2] })
	s:SetAttribute("sdStroke", key)
	return s
end
function fill() return make("UIFlexItem", { FlexMode = Enum.UIFlexMode.Fill }) end
-- A 1-point separator line along one edge of a frame.
function edge(parent, side, key)
	local f = make("Frame", { BorderSizePixel = 0, ZIndex = 2, Parent = parent })
	bg(f, key or "strokeMuted")
	if side == "bottom" then f.AnchorPoint, f.Position, f.Size = Vector2.new(0, 1), UDim2.fromScale(0, 1), UDim2.new(1, 0, 0, 1)
	elseif side == "top" then f.Size = UDim2.new(1, 0, 0, 1)
	elseif side == "right" then f.AnchorPoint, f.Position, f.Size = Vector2.new(1, 0), UDim2.fromScale(1, 0), UDim2.new(0, 1, 1, 0)
	end
	return f
end
-- Type is a step heavier and larger than WebStudio's page: thin strokes are hard to read on a phone.
function text(props)
	local t = make("TextLabel", { BackgroundTransparency = 1, FontFace = Font.new(props.mono and MONO or FONT, props.weight or W.Medium),
		TextSize = props.size or 15.5, TextXAlignment = props.align or Enum.TextXAlignment.Left,
		TextTruncate = Enum.TextTruncate.AtEnd, Size = props.frame or UDim2.new(0, 0, 1, 0),
		AutomaticSize = props.frame and Enum.AutomaticSize.None or Enum.AutomaticSize.X, Text = props.text or "",
		LayoutOrder = props.order or 0, TextColor3 = T[props.color or "text2"][1] })
	t:SetAttribute("sdText", props.color or "text2")
	return t
end
function icon(name, size, color)
	local img = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(size or 20, size or 20), Image = iconUrl(name),
		ImageColor3 = (CLASSIC and CLASSIC_ICONS[name]) and Color3.new(1, 1, 1) or T[color or "text2"][1] })
	if not (CLASSIC and CLASSIC_ICONS[name]) then img:SetAttribute("sdImage", color or "text2") end
	return img
end

-- Taps vs. drags: touches reach Studio as a mouse, so lists scroll by dragging them ourselves. A button
-- ignores its click when the finger moved more than a few points since it went down.
-- While a list drag is under way it is math.huge: a finger that paused before lifting released over the
-- same row it pressed (the row moved with it), and Activated can fire before UIS.InputEnded.
local dragMovedAt = 0
function tapped() return os.clock() - dragMovedAt > 0.25 end
-- The app also sends a tap over the touch layout to the 3D view ("tapat"): one that landed on a button
-- here must not select or unselect (File > Export lost its selection that way). uiTappedAt marks it.
uiTappedAt = 0
function onTap(b, fn)
	b.Activated:Connect(function() if tapped() then uiTappedAt = os.clock(); fn(b) end end)
	return b
end

-- WebStudio's icon button: borderless, the icon in a muted colour, a soft fill when on.
function iconButton(name, props)
	props = props or {}
	local b = make("TextButton", { AutoButtonColor = false, Text = "", Size = props.size or UDim2.fromOffset(40, 40),
		LayoutOrder = props.order or 0, BackgroundTransparency = 1 }, { corner(props.radius or 8) })
	local img = icon(name, props.iconSize or 20, props.color or "text2")
	img.AnchorPoint, img.Position, img.Parent = Vector2.new(0.5, 0.5), UDim2.fromScale(0.5, 0.5), b
	b:SetAttribute("icon", name)
	if props.onTap then onTap(b, props.onTap) end
	return b
end
function setOn(b, on, key)
	local c = T[key or "btn"]
	b.BackgroundColor3 = c[1]
	b.BackgroundTransparency = on and c[2] or 1
end
-- WebStudio's filled button (Foundation "standard" action).
function pillButton(label, props)
	props = props or {}
	local b = make("TextButton", { AutoButtonColor = false, Text = label, FontFace = Font.new(FONT, W.Bold), TextSize = props.size or 15.5,
		TextColor3 = T[props.color or "text"][1], Size = props.frame or UDim2.fromOffset(0, 36), AutomaticSize = props.frame and Enum.AutomaticSize.None or Enum.AutomaticSize.X,
		LayoutOrder = props.order or 0 }, { corner(props.radius or 8), padding(0, 14) })
	bg(b, props.bg or "btn")
	b:SetAttribute("sdText", props.color or "text")
	if props.onTap then onTap(b, props.onTap) end
	return b
end
-- WebStudio's input: dark well, thin border, rounded.
function field(props)
	local box = make("TextBox", { ClearTextOnFocus = false, Text = props.text or "", PlaceholderText = props.placeholder or "",
		TextSize = props.size or 15.5, FontFace = Font.new(props.mono and MONO or FONT, W.Medium), TextXAlignment = Enum.TextXAlignment.Left,
		TextTruncate = Enum.TextTruncate.AtEnd, Size = props.frame or UDim2.new(1, 0, 0, 38), LayoutOrder = props.order or 0,
		TextColor3 = T.text[1], PlaceholderColor3 = T.dim[1] },
		{ corner(8), padding(0, 10, 0, (props.icon and not CLASSIC) and 34 or 10) })
	bg(box, props.bg or "bg0")
	if props.border ~= false then
		if CLASSIC then
			make("UIStroke", { ApplyStrokeMode = Enum.ApplyStrokeMode.Border, Color = T.cBorder[1], Parent = box })
		else stroke("stroke").Parent = box end
	end
	-- Classic filter boxes have no search glyph, only the placeholder.
	if props.icon and not CLASSIC then
		local img = icon(props.icon, 16, "dim")
		img.AnchorPoint, img.Position, img.Parent = Vector2.new(0, 0.5), UDim2.new(0, -24, 0.5, 0), box
	end
	-- A clear button over the box takes the touch, so only a real tap (onTap) focuses it: a TextBox
	-- focuses itself on the press, and a scroll that started on a property field popped the
	-- phone's keyboard. It covers the padding too and steps aside while the box is being edited.
	local left = (props.icon and not CLASSIC) and 34 or 10
	local cover = make("TextButton", { Name = "TapToEdit", Text = "", AutoButtonColor = false, BackgroundTransparency = 1,
		Position = UDim2.fromOffset(-left, 0), Size = UDim2.new(1, left + 10, 1, 0), Parent = box })
	onTap(cover, function() box:CaptureFocus() end)
	box.Focused:Connect(function() cover.Visible = false end)
	box.FocusLost:Connect(function() cover.Visible = true end)
	return box
end

---------------------------------------------------------------- root
local old = CoreGui:FindFirstChild(NAME)
if old then old:Destroy() end
if _G.__sdTouch then pcall(_G.__sdTouch) end

local conns = {}
function on(signal, fn) local c = signal:Connect(fn); table.insert(conns, c); return c end

-- ScreenInsets None: the simulated phone (edit mode's touch) has a ~21-unit top safe area that Roblox's
-- default (DeviceSafeInsets) leaves out, so the strips sat below a band of the 3D view and shifted
-- under the app's top bar when the bars changed the view's shape. The whole device screen instead.
local gui = make("ScreenGui", { Name = NAME, IgnoreGuiInset = true, ScreenInsets = Enum.ScreenInsets.None,
	ZIndexBehavior = Enum.ZIndexBehavior.Sibling,
	DisplayOrder = 50, ResetOnSpawn = false, Archivable = false })
local scaler = make("UIScale")
local root = make("Frame", { Name = "Root", BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Parent = gui }, { scaler })
-- The camera's touch surface in a layer of its own under every other GUI: plugins that draw their windows in
-- the 3D view (Moon Animator, Archimedes: ScreenGuis in CoreGui, DisplayOrder 0) are above it and get their
-- touches. In this GUI (DisplayOrder 50) it covered them, and they could only be used with a tool on (which
-- hides it). Follows the GUI in and out of CoreGui, shown and scaled with it.
local cameraGui = make("ScreenGui", { Name = NAME .. "Camera", IgnoreGuiInset = true, ScreenInsets = Enum.ScreenInsets.None,
	DisplayOrder = -1000, ResetOnSpawn = false, Archivable = false })
local cameraScaler = make("UIScale")
local cameraRoot = make("Frame", { Name = "Root", BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1),
	Parent = cameraGui }, { cameraScaler })
gui:GetPropertyChangedSignal("Parent"):Connect(function() cameraGui.Parent = gui.Parent end)
gui:GetPropertyChangedSignal("Enabled"):Connect(function() cameraGui.Enabled = gui.Enabled end)
gui.Destroying:Connect(function() cameraGui:Destroy() end)

-- Repaint the live layout in the other palette. Every colour a helper set carries its key (sdBg, sdText,
-- sdImage, sdStroke); one set directly is matched by value against the old palette, in this order so the
-- common keys win where two share a colour (text and emphText are both white in the dark theme).
local THEME_KEYS = { "bg0", "bg1", "bg2", "bg3", "nav", "text", "text2", "text3", "dim", "link", "stroke", "strokeMuted",
	"hover", "press", "btn", "btnText", "emph", "emphText", "soft", "wash", "wash2", "success", "warning", "alert",
	"scrim", "shadow", "overMedia", "pad", "padLine", "play", "playInk", "cBorder", "cGrid", "cPressed", "cMarker",
	"cDrop", "cThumb", "cScroll", "cTrack", "cArrowBg", "cArrow", "cChevron", "cTable", "cItem", "cSel" }
function retheme(name)
	if name == THEME_NAME then return end
	local old, byColor = table.clone(T), {}
	for _, k in THEME_KEYS do
		local v = old[k]
		if v then
			local hex = v[1]:ToHex()
			local pair = string.format("%s|%.2f", hex, v[2])
			byColor[pair] = byColor[pair] or k
			byColor[hex] = byColor[hex] or k
		end
	end
	THEME_NAME = name
	table.clear(T)
	for k, v in palette(name) do T[k] = v end
	local function same(a, b) return math.abs(a - b) < 0.005 end
	-- colour (and transparency) property, with its tag
	local function swap(inst, prop, alpha, tag)
		local c = inst[prop]
		local k = inst:GetAttribute(tag)
		if not (k and old[k] and old[k][1]:ToHex() == c:ToHex()) then
			k = (alpha and byColor[string.format("%s|%.2f", c:ToHex(), inst[alpha])]) or byColor[c:ToHex()]
		end
		if not k or not T[k] then return end
		inst[prop] = T[k][1]
		-- An off button (setOn) is fully transparent: only a transparency that is the key's own changes.
		if alpha and same(inst[alpha], old[k][2]) then inst[alpha] = T[k][2] end
	end
	for _, inst in gui:GetDescendants() do
		if inst:IsA("GuiObject") then
			if inst.BackgroundTransparency < 1 or inst:GetAttribute("sdBg") then
				swap(inst, "BackgroundColor3", "BackgroundTransparency", "sdBg")
			end
			if inst:IsA("TextLabel") or inst:IsA("TextButton") or inst:IsA("TextBox") then
				swap(inst, "TextColor3", nil, "sdText")
				if inst:IsA("TextBox") then swap(inst, "PlaceholderColor3", nil, "sdPlaceholder") end
			elseif inst:IsA("ImageLabel") or inst:IsA("ImageButton") then
				if inst:GetAttribute("sdImage") or inst.ImageColor3 ~= Color3.new(1, 1, 1) then
					swap(inst, "ImageColor3", nil, "sdImage")
				end
			end
			if inst:IsA("ScrollingFrame") and not CLASSIC then swap(inst, "ScrollBarImageColor3", nil, "sdScroll") end
		elseif inst:IsA("UIStroke") then
			swap(inst, "Color", "Transparency", "sdStroke")
		end
	end
	-- Not Studio's own theme (settings().Studio.Theme): set from this polling thread it hard-asserts
	-- "UIContext::requireUIContext not on UI thread" and Studio hangs.
	if retheme_hooks then
		for _, fn in retheme_hooks do pcall(fn) end
	end
end

-- An explicit mode flag: viewport area is unreliable at reduced render resolutions and while
-- desktop docks are being resized. Only a tiny loopback request is made, once per second.
local appMobile = false
local current -- name of the open panel (nil = View)
local appArea = nil    -- the game area the app reports, in pixels ("mobile W H")
local appTopCover = 0  -- dp of the 3D view's top under the app's document tabs (the mode line's last field)
local displayArea = nil -- actual phone pixels, before the reduced rendering resolution
local alive = true
-- Studio reports the low-memory phone's full Android density to the plugin. Keep the mobile chrome
-- compact enough to leave useful room for the viewport; desktop/plugin mode keeps the normal scale.
local MOBILE_UI_FACTOR = 1.0
function fullScreen()
	return appMobile
end

-- Sizes are in Android dp. UI_SCALE = GUI units per dp (density / Studio's DPI scale). A view too small
-- for the layout (portrait needs 340 dp across, landscape 330 dp down) shrinks it just enough.
local relayout -- forward
local landscape = false
function rescale()
	local abs = gui.AbsoluteSize
	if abs.X < 1 then return end
	landscape = abs.X > abs.Y * 1.15
	local s = (UI_SCALE or 1) * (appMobile and MOBILE_UI_FACTOR or 1)
	if appMobile and displayArea and displayArea.X > 0 and displayArea.Y > 0 then
		-- Android enlarges the reduced Studio framebuffer. Cancel that magnification so one
		-- layout unit stays a phone dp instead of being scaled a second time by the renderer.
		s *= math.min(abs.X / displayArea.X, abs.Y / displayArea.Y) * ((DPI or 96) / 96)
	end
	if landscape then s = math.min(s, abs.Y / 330, abs.X / 520) else s = math.min(s, abs.X / 340, abs.Y / 480) end
	s = math.max(s, 0.1)
	scaler.Scale = s
	root.Size = UDim2.fromScale(1 / s, 1 / s)
	cameraScaler.Scale = s
	cameraRoot.Size = root.Size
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
function say(message, kind)
	toastSeq += 1
	local n = toastSeq
	toastText.Text = message
	toastDot.BackgroundColor3 = T[kind == "ok" and "success" or kind == "info" and "emph" or "alert"][1]
	toast.Visible = true
	task.delay(2.8, function() if toastSeq == n then toast.Visible = false end end)
end

---------------------------------------------------------------- changes
function record(name, fn)
	local rec = CHS:TryBeginRecording("Touch: " .. name)
	local ok, err = pcall(fn)
	if rec then
		CHS:FinishRecording(rec, ok and Enum.FinishRecordingOperation.Commit or Enum.FinishRecordingOperation.Cancel)
	end
	if not ok then say(tostring(err)) end
	return ok
end

---------------------------------------------------------------- camera
function cam() return workspace.CurrentCamera end
function selected() return Selection:Get() end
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
-- Studio keeps Camera.Focus just in front of the lens in edit mode, so the pads choose their own pivot
-- (as Studio's orbit does): the selection's centre, else what the middle of the view looks at.
function viewPivot()
	local lo, hi = boundsOf(selected())
	if lo then return (lo + hi) / 2 end
	local c = cam()
	local hit = workspace:Raycast(c.CFrame.Position, c.CFrame.LookVector * 2000)
	if hit then return hit.Position end
	return c.CFrame.Position + c.CFrame.LookVector * 40
end
function orbit(dx, dy, pivot)
	local c = cam()
	local offset = c.CFrame.Position - pivot
	local pitched = CFrame.fromAxisAngle(c.CFrame.RightVector, -math.rad(dy * 0.35)) * offset
	-- keep away from the poles so the view never flips
	if math.abs(pitched.Unit.Y) < 0.98 then offset = pitched end
	offset = CFrame.Angles(0, -math.rad(dx * 0.45), 0) * offset
	c.CFrame = CFrame.lookAt(pivot + offset, pivot)
	c.Focus = CFrame.new(pivot)
end
function pan(dx, dy, pivot)
	local c = cam()
	local k = math.max((c.CFrame.Position - pivot).Magnitude, 4) * 0.004
	local move = (-c.CFrame.RightVector * dx + c.CFrame.UpVector * dy) * k
	c.CFrame += move
	return pivot + move
end
function zoom(factor)
	local c = cam()
	local pivot = viewPivot()
	local offset = (c.CFrame.Position - pivot) * factor
	if offset.Magnitude < 1 then return end
	c.CFrame = c.CFrame.Rotation + (pivot + offset)
	c.Focus = CFrame.new(pivot)
end
function focusSelection()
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
local topBar = make("ScrollingFrame", { BackgroundTransparency = 1, Active = true, Size = UDim2.fromScale(1, 1),
	CanvasSize = UDim2.fromScale(0, 0), AutomaticCanvasSize = Enum.AutomaticSize.X, ScrollingDirection = Enum.ScrollingDirection.X,
	ScrollBarThickness = 0, Parent = topBarFrame }, { padding(0, 8, 0, 10), row(4) })

local place = make("TextButton", { AutoButtonColor = false, Text = "", BackgroundTransparency = 1, Size = UDim2.fromOffset(190, 40),
	LayoutOrder = 2, Parent = topBar }, { corner(8), padding(0, 10), row(8) })
local led = make("Frame", { Size = UDim2.fromOffset(8, 8), Parent = place }, { corner(4) })
bg(led, "success")
local ring = stroke("success", 3)
ring.Transparency, ring.Parent = 0.82, led
local title = text({ text = game.Name, weight = W.Bold, size = 17.5, color = "text", order = 1 })
title.Parent = place
make("UISizeConstraint", { MaxSize = Vector2.new(170, 40), Parent = title })
-- A cloud place's DataModel is just "Game": ask Roblox for the place's real name.
if game.PlaceId ~= 0 then
	task.spawn(function()
		local ok, info = pcall(function() return game:GetService("MarketplaceService"):GetProductInfoAsync(game.PlaceId) end)
		if ok and info and info.Name then title.Text = info.Name end
	end)
end
local chev = icon("down", 14, "dim")
chev.LayoutOrder, chev.Parent = 2, place
-- The place name opens the app's place picker (another place, a new one); without the app, it says where this is.
onTap(place, function()
	if fullScreen() then print("[StudioDroid] places") else
		say(game.Name .. (game.PlaceId ~= 0 and ("  ·  place " .. game.PlaceId) or "  ·  not published"), "info")
	end
end)

-- Play: WebStudio's round play button; amber with a stop square while the simulation runs.
local playBtn = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.fromOffset(52, 40), LayoutOrder = 3,
	Parent = topBar }, { corner(20) })
local playIcon = icon("right", 18, "success")
playIcon.AnchorPoint, playIcon.Position, playIcon.Parent = Vector2.new(0.5, 0.5), UDim2.fromScale(0.5, 0.5), playBtn
local testing -- forward: a play test is on
local hideCameraControls -- forward: the editor's camera overlays come off during a test
function drawPlay()
	local running = testing
	bg(playBtn, running and "play" or "btn")
	playIcon.Image = iconUrl(running and "stop" or "right")
	playIcon.ImageColor3 = (running and T.playInk or T.success)[1]
	led.BackgroundColor3 = (running and T.play or T.success)[1]
	ring.Color = led.BackgroundColor3
end
-- A play test as the phone: a device the size of the 3D view in pixels, at the phone's resolution scale
-- and form, so games see a touch screen and Roblox shows its own touch controls (touches reach Studio
-- as a mouse, which a simulated phone treats as touch). Only for the test; edit mode is left as it was.
local DEVICE = "StudioDroid_phone"
testing = PLAY_DM -- in a test's own DMs the editor's camera controls never show
local configuringEditorTouch = false
local editorTouchAttempted = false
local editorDeviceArea = nil -- the app area the simulated phone was made for
function enableEditorTouch()
	if not appMobile or testing or not RunService:IsEdit() or configuringEditorTouch then return end
	local area = appArea or workspace.CurrentCamera.ViewportSize
	if editorTouchAttempted then
		-- Already simulating: only a new shape of the app's area (its bars changed) needs a new
		-- device, or Studio letterboxes the old one and the app crops the view's sides off.
		if not editorDeviceArea or area.Y < 1 or editorDeviceArea.Y < 1
			or math.abs(area.X / area.Y - editorDeviceArea.X / editorDeviceArea.Y) < 0.01 then return end
	else
		-- Always our own device at the app's current shape, even when touch is already on: Studio keeps
		-- the last simulated device across sessions, and one of another shape is letterboxed (a strip of
		-- the 3D view showed between the app's top bar and the strips).
		editorTouchAttempted = true
		print("[StudioDroid] editor input touch=" .. tostring(UIS.TouchEnabled))
	end
	editorDeviceArea = area
	configuringEditorTouch = true
	task.spawn(function()
		-- Switching devices resets Studio's camera: keep the view where the user left it.
		local cam = workspace.CurrentCamera
		local view, focus = cam.CFrame, cam.Focus
		local ok, err = pcall(function()
			local sim = game:GetService("StudioDeviceSimulatorService")
			local scale = (UI_SCALE or 1) * ((DPI or 96) / 96)
			pcall(function() sim:RemoveDeviceAsync(DEVICE) end)
			sim:CreateDeviceAsync({ Name = DEVICE, Width = math.round(area.X), Height = math.round(area.Y),
				PixelDensity = math.round(160 * scale), ResolutionScale = scale, DeviceForm = Enum.DeviceForm.Phone })
			sim:SetDeviceAsync(DEVICE)
			sim:SetScalingModeAsync(Enum.DeviceSimulatorScalingMode.FitToWindow)
		end)
		for _ = 1, 3 do -- the reset can land a frame or two after the switch
			task.wait()
			local c = workspace.CurrentCamera
			c.CFrame, c.Focus = view, focus
		end
		configuringEditorTouch = false
		print("[StudioDroid] editor touch simulator=" .. tostring(ok) .. " touch=" .. tostring(UIS.TouchEnabled))
		if not ok then warn("[StudioDroid] editor touch: " .. tostring(err)) end
	end)
end
function play(area)
	if testing then return end
	while configuringEditorTouch do task.wait(0.1) end
	testing = true
	print("[StudioDroid] playstarting")
	drawPlay()
	-- The test runs the game full-screen: the editor's camera controls must not sit on top of it.
	if hideCameraControls then hideCameraControls() end
	local sim = game:GetService("StudioDeviceSimulatorService")
	-- The game area the app shows (its mode report): the phone's picture the game fills, so its aspect is the phone's.
	local vs = area or appArea or (workspace.CurrentCamera.ViewportSize * ((DPI or 96) / 96))
	local scale = (UI_SCALE or 1) * ((DPI or 96) / 96)   -- device pixels per point (density / 160)
	local simulated = pcall(function()
		pcall(function() sim:RemoveDeviceAsync(DEVICE) end)
		sim:CreateDeviceAsync({ Name = DEVICE, Width = math.round(vs.X), Height = math.round(vs.Y),
			PixelDensity = math.round(160 * scale), ResolutionScale = scale, DeviceForm = Enum.DeviceForm.Phone })
		sim:SetDeviceAsync(DEVICE)
		sim:SetScalingModeAsync(Enum.DeviceSimulatorScalingMode.FitToWindow)
	end)
	local ok, err = pcall(function() (game:GetService("StudioTestService") :: any):ExecutePlayModeAsync({}) end)
	if simulated then
		pcall(function() sim:StopSimulationAsync() end)
		pcall(function() sim:RemoveDeviceAsync(DEVICE) end)
	end
	testing = false
	print("[StudioDroid] playend")
	drawPlay()
	editorTouchAttempted = false
	enableEditorTouch()
	rescale()
	if not ok then say(tostring(err)) end
end
onTap(playBtn, function() task.spawn(play) end)
iconButton("undo", { order = 4, onTap = function() CHS:Undo() end }).Parent = topBar
iconButton("redo", { order = 5, onTap = function() CHS:Redo() end }).Parent = topBar

---------------------------------------------------------------- View tab: tools, selection, camera (WebStudio's game pad look)
function padFrame(props)
	local f = make(props.class or "Frame", { Active = true, Size = props.size or UDim2.fromOffset(0, 52), AutomaticSize = props.auto,
		Parent = root }, { corner(props.radius or 26) })
	bg(f, "pad")
	stroke("padLine", 1.5).Parent = f
	return f
end
local toolPill = padFrame({ size = UDim2.fromOffset(0, 42), auto = Enum.AutomaticSize.X })
padding(0, 3).Parent = toolPill
row(2).Parent = toolPill
local toolButtons = {}
local TOOLS = { { "select", Enum.RibbonTool.Select }, { "move", Enum.RibbonTool.Move }, { "scale", Enum.RibbonTool.Scale },
	{ "rotate", Enum.RibbonTool.Rotate } }
local currentTool = nil -- camera navigation is the default; tapping an active tool turns it off
local cameraSurface
-- Another plugin's 3D handles are up (handleGrips): like a transform tool, the camera surface is put away, or it
-- took the mouse press their handles need (and turned the camera with the drag).
handlesUp = false
function selectTool(name, absolute)
	if name == "none" then name = nil end
	-- Android sends the desired state, while the plugin's own buttons toggle on a repeated tap.
	-- Treating a repeated Android command as a toggle desynchronizes Studio from the highlighted button.
	if not absolute and name == currentTool then name = nil end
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
	if cameraSurface then cameraSurface.Visible = appMobile and name == nil and not testing and not handlesUp end
	for n, b in toolButtons do setOn(b, n == name, "padLine") end
end
for k, t in TOOLS do
	local b = iconButton(t[1], { order = k, size = UDim2.fromOffset(34, 34), radius = 17, color = "text", iconSize = 18,
		onTap = function() selectTool(t[1]) end })
	b.Parent = toolPill
	toolButtons[t[1]] = b
end
-- Keep the tool strip in the top bar so the viewport remains clear for camera gestures.
toolPill.Parent, toolPill.LayoutOrder = topBar, 6

local openPalette -- forward: the selection strip's Color button (the BrickColor palette)
local chip = padFrame({ size = UDim2.fromOffset(0, 48), auto = Enum.AutomaticSize.X, radius = 24 })
-- CameraNavigation is a full-viewport transparent button created later. With equal ZIndex it
-- intercepts the selection strip even though the selected part and its buttons remain visible.
chip.AnchorPoint, chip.Visible, chip.ZIndex = Vector2.zero, false, 10
padding(0, 4, 0, 14).Parent = chip
row(2).Parent = chip
local chipIcon = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(18, 18), LayoutOrder = 1, Parent = chip })
local chipName = text({ text = "", weight = W.Bold, color = "text", order = 2 })
chipName.Parent = chip
make("UISizeConstraint", { MaxSize = Vector2.new(140, 48), Parent = chipName })
make("UIPadding", { PaddingLeft = UDim.new(0, 8), PaddingRight = UDim.new(0, 4), Parent = chipName })

function deleteSelection()
	local list = selected()
	if #list == 0 then return end
	record("Delete", function()
		for _, i in list do
			if i.Parent and i.Parent ~= game and not i:IsA("Terrain") and not i:IsA("Camera") then i.Parent = nil end
		end
	end)
	Selection:Set({})
end
function duplicateSelection()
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
local del = make("TextButton", { AutoButtonColor = false, Text = "Delete", FontFace = Font.new(FONT, W.Bold), TextSize = 15.5,
	TextColor3 = T.alert[1]:Lerp(Color3.new(1, 1, 1), 0.25), BackgroundTransparency = 1, Size = UDim2.fromOffset(62, 40), LayoutOrder = 5,
	Parent = chip }, { corner(20) })
onTap(del, deleteSelection)
if CLASSIC then
	-- Classic: a flat strip flush under the Snap to Grid strip (relayout), the selection's class icon and
	-- name, then Studio's small ribbon buttons (icon beside label): Zoom To, Duplicate, Delete.
	for _, c in chip:GetChildren() do
		if c:IsA("UICorner") or c:IsA("UIStroke") or c:IsA("UIPadding") or (c:IsA("GuiButton") and c ~= del) then c:Destroy() end
	end
	del:Destroy()
	chip.AutomaticSize = Enum.AutomaticSize.None
	bg(chip, "bg1")
	stroke("stroke").Parent = chip
	padding(0, 6, 0, 10).Parent = chip
	chipIcon.ResampleMode = Enum.ResamplerMode.Pixelated
	chipIcon.Size = UDim2.fromOffset(16, 16)
	chipName.FontFace = Font.new(FONT, W.Regular)
	chipName.TextSize = 15.5
	fill().Parent = chipName
	local function smallButton(order, image, label, fn)
		local b = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.fromOffset(0, 32),
			AutomaticSize = Enum.AutomaticSize.X, LayoutOrder = order, BackgroundTransparency = 1, Parent = chip },
			{ padding(0, 6), row(5) })
		make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(16, 16), Image = image, Parent = b })
		if label then
			local t = text({ text = label, size = 14.5, color = "text", order = 2 })
			t.Parent = b
		end
		on(b.InputBegan, function(input)
			if input.UserInputType == Enum.UserInputType.Touch or input.UserInputType == Enum.UserInputType.MouseButton1 then
				b.BackgroundColor3, b.BackgroundTransparency = T.cPressed[1], 0 -- RibbonButton/Pressed
			end
		end)
		on(b.InputEnded, function() b.BackgroundTransparency = 1 end)
		onTap(b, fn)
		return b
	end
	smallButton(3, "rbxasset://studio_droid_classic/images/c_zoomExtent_old.png", nil, focusSelection)
	-- The Home tab's Color: the BrickColor palette (openPalette, set with the other menus).
	smallButton(4, RIBBON .. "Home/Color.png", nil, function() if openPalette then openPalette() end end)
	smallButton(5, RIBBON .. "Home/Copy-16x16.png", "Duplicate", duplicateSelection)
	smallButton(6, RIBBON .. "Home/Delete.png", "Delete", deleteSelection)
end

function classIcon(img, className)
	-- Classic Explorer icons: the installed ClassImages.PNG's cells (ReflectionMetadata's index).
	local index = CLASSIC and CLASS_INDEX and CLASS_INDEX[className]
	if index then
		-- ClassGrid.png: ClassImages.PNG repacked 32 cells per row (classgrid.py), under Roblox's 1024 px cap.
		img.Image = "rbxasset://studio_droid_classic/ClassGrid.png"
		img.ImageRectOffset, img.ImageRectSize = Vector2.new(index % 32 * 16, index // 32 * 16), Vector2.new(16, 16)
		img.ImageColor3 = Color3.new(1, 1, 1)
		return
	end
	local ok, info = pcall(function() return StudioService:GetClassIcon(className) end)
	if ok and info then
		img.Image = info.Image
		img.ImageRectOffset = info.ImageRectOffset or Vector2.zero
		img.ImageRectSize = info.ImageRectSize or Vector2.zero
	end
end

---------------------------------------------------------------- compact top-bar shortcuts
function topIcon(name, order, fn)
	local b = iconButton(name, { order = order, size = UDim2.fromOffset(34, 34), radius = 17,
		color = "text", iconSize = 18, onTap = fn })
	b.Parent = topBar
	return b
end
topIcon("focus", 8, focusSelection)
topIcon("duplicate", 9, duplicateSelection)
topIcon("close", 10, deleteSelection)

function menuFrame(name, size)
	local f = make("Frame", { Name = name, Visible = false, ZIndex = 40, Size = size, Parent = root },
		{ corner(10), padding(8, 8, 8, 8), column(3) })
	bg(f, "bg2")
	stroke("stroke").Parent = f
	return f
end

-- File stays as a compact top-bar button; its long place menu scrolls inside the phone viewport.
local colorMenu, insertMenu, modeMenu
local scrollers = {} -- lists that scroll by dragging (touch reaches Studio as a mouse)
local fileMenu = make("ScrollingFrame", { Name = "FileMenu", Visible = false, Active = true, ZIndex = 40,
	Size = UDim2.fromOffset(248, 420), CanvasSize = UDim2.fromScale(0, 0), AutomaticCanvasSize = Enum.AutomaticSize.Y,
	ScrollingDirection = Enum.ScrollingDirection.Y, ScrollBarThickness = 3, Parent = root },
	{ corner(4), padding(4, 0, 4, 0), column(0) })   -- Studio's own menu: one flat panel, rows edge to edge
bg(fileMenu, "bg2")
stroke("stroke").Parent = fileMenu
scrollers[fileMenu] = true   -- it outgrew its height: the Theme row and Studio's own items
on(fileMenu:GetPropertyChangedSignal("Visible"), function() if relayout then relayout() end end)
function fileAction(action, message)
	fileMenu.Visible = false
	-- A function opens a mobile view here; a word is a request for the helper (fill.py's StudioLog).
	if type(action) == "function" then action()
	elseif action then
		-- Studio's own File items can open a panel (Open Configs, the glTF exporter's options): let it stay
		-- up as the app's plugin screen instead of hiding it as a stray docked panel.
		if (action:sub(1, 5) == "menu " or action:sub(1, 7) == "export ") and allowPluginWidgets then allowPluginWidgets() end
		print("[StudioDroid] " .. action)
	end
	if message then say(message, "info") end
end
-- Studio's shortcuts beside its File items, as its menu shows them (the helper presses the save and publish
-- ones: fill.py STUDIO_KEYS).
FILE_KEYS = { ["New"] = "Ctrl+N", ["Open from File"] = "Ctrl+O", ["Save to Roblox"] = "Ctrl+S",
	["Save to Roblox As"] = "Ctrl+Shift+S", ["Publish"] = "Alt+P", ["Publish As"] = "Alt+Shift+P",
	["Studio Settings"] = "Alt+S" }
-- Like Studio's menu rows: plain text left of a shortcut, no box around each; lit only while pressed.
FILE_ROW, FILE_INDENT = 30, 28
function fileItem(label, action, message)
	local b = make("TextButton", { AutoButtonColor = false, Text = label, TextSize = 14, TextXAlignment = Enum.TextXAlignment.Left,
		FontFace = Font.new(FONT, W.Regular), TextColor3 = T.text[1], Size = UDim2.new(1, 0, 0, FILE_ROW),
		BackgroundTransparency = 1, ZIndex = 41, Parent = fileMenu }, { padding(0, 12, 0, FILE_INDENT) })
	b:SetAttribute("sdText", "text")
	if FILE_KEYS[label] then
		local k = text({ text = FILE_KEYS[label], size = 13, weight = W.Regular, color = "text3",
			align = Enum.TextXAlignment.Right, frame = UDim2.fromScale(1, 1) })
		k.ZIndex, k.Parent = 41, b
	end
	local function lit(on) setOn(b, on, "hover") end
	b.MouseButton1Down:Connect(function() lit(true) end)
	b.MouseButton1Up:Connect(function() lit(false) end)
	b.MouseLeave:Connect(function() lit(false) end)
	onTap(b, function() lit(false); fileAction(action, message) end)
	return b
end
function fileSeparator()
	local holder = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 9), ZIndex = 41, Parent = fileMenu })
	local line = make("Frame", { BorderSizePixel = 0, Position = UDim2.new(0, FILE_INDENT - 4, 0.5, 0),
		Size = UDim2.new(1, -(FILE_INDENT - 4) - 8, 0, 1), ZIndex = 41, Parent = holder })
	bg(line, "strokeMuted")
	return holder
end
-- File > Theme: Auto (the phone's dark theme setting), Light or Dark. The app keeps the choice (fill.py
-- /theme/...) and the new theme comes back through /mode, which repaints everything (retheme).
THEME_TAPPED = 0
function themeRow()
	local r = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, FILE_ROW), ZIndex = 41, Parent = fileMenu }, { row(2) })
	local label = text({ text = "Theme", size = 14, weight = W.Regular, color = "text", frame = UDim2.new(0, FILE_INDENT + 58, 1, 0) })
	label.ZIndex, label.Parent = 41, r
	make("UIPadding", { PaddingLeft = UDim.new(0, FILE_INDENT), Parent = label })
	local buttons = {}
	local function mark()
		for choice, b in buttons do
			local on = choice == THEME_CHOICE
			setOn(b, on, "btn")
			b.TextColor3 = T[on and "text" or "text2"][1]
			b:SetAttribute("sdText", on and "text" or "text2")
		end
	end
	for i, choice in { "auto", "light", "dark" } do
		local b = make("TextButton", { AutoButtonColor = false, Text = ({ auto = "Auto", light = "Light", dark = "Dark" })[choice],
			TextSize = 13, FontFace = Font.new(FONT, W.Regular), Size = UDim2.fromOffset(48, 24), LayoutOrder = i,
			ZIndex = 41, Parent = r }, { corner(3) })
		buttons[choice] = b
		onTap(b, function()
			THEME_CHOICE, THEME_TAPPED = choice, os.clock()
			mark()
			task.spawn(function()
				pcall(function() game:GetService("HttpService"):GetAsync("http://127.0.0.1:8791/theme/" .. choice, true) end)
			end)
		end)
	end
	mark()
	THEME_MARK = mark
	retheme_hooks = retheme_hooks or {}
	table.insert(retheme_hooks, mark)
end
function fileMenuItems()
	fileItem("Desktop mode", "desktop")
	fileSeparator()
	fileItem("New", "newplace")
	fileItem("Open from File", "openfile")
	fileItem("Open from Roblox", "places")
	fileItem("Recent", "recentplaces")
	fileSeparator()
	-- Local files have PlaceId 0 too; they must be closable with Studio's save prompt.
	fileItem("Close Place", "closeplace")
	fileSeparator()
	-- Importing and exporting work on local files too, not only on places saved to Roblox.
	fileItem("Import", "import")
	fileItem("Import Roblox Model", "importmodel")
	-- Studio's own commands through its menu (fill.py STUDIO_EXPORTS / STUDIO_MENU): an export is written
	-- to the runtime's /tmp and then saved where the user picks on the phone.
	for _, item in { "Export as .obj", "Export as glTF" } do
		fileItem(item, function()   -- Studio exports the selection
			if #Selection:Get() == 0 then say("Select what to export first", "info")
			else
				if allowPluginWidgets then allowPluginWidgets() end
				print("[StudioDroid] export " .. item)
			end
		end)
	end
	fileSeparator()
	if game.PlaceId ~= 0 then
		-- Studio's own shortcuts, pressed on the X display by the helper (fill.py STUDIO_KEYS):
		-- Ctrl+S, Ctrl+Shift+S, Alt+P and Alt+Shift+P. The dialogs they open are mirrored natively.
		fileItem("Save to Roblox", "save")
		fileItem("Save to Roblox with Notes", "menu Save to Roblox with Notes")
		fileItem("Save to Roblox As", "saveas")
		fileSeparator()
		fileItem("Publish", "publish")
		fileItem("Publish As", "publishas")
		-- Native settings screens (ExperienceSettingsActivity) for the published experience: "<what> <GameId>".
		local published = game.GameId ~= 0
		fileItem("Manage Audience", published and ("audience " .. game.GameId) or nil,
			not published and "Publish this place to Roblox to manage its audience" or nil)
		fileSeparator()
		fileItem("Download a Copy", "export Download a Copy")
		fileItem("Experience Settings", published and ("experiencesettings " .. game.GameId) or nil,
			not published and "Publish this place to Roblox to edit its experience settings" or nil)
		fileItem("Avatar Settings", published and ("avatarsettings " .. game.GameId) or nil,
			not published and "Publish this place to Roblox to edit its avatar settings" or nil)
		fileItem("Open Configs", "menu Open Configs")
		fileSeparator()
	end
	-- settings() through the Properties rows (studioSettings, with the panels; global at tap time).
	fileItem("Studio Settings", function() studioSettings.open() end)
	themeRow()
	fileItem("Beta Features", "menu Beta Features")
	fileItem("Customize Shortcuts", "menu Customize Shortcuts")
	fileItem("Open Auto Saves", "menu Open Auto Saves")
	fileItem("About Roblox Studio", "menu About Roblox Studio")
	fileItem("Exit", "closeplace")
end
fileMenuItems()
local fileButton = make("TextButton", { AutoButtonColor = false, Text = "File", TextSize = 13, FontFace = Font.new(FONT, W.Bold),
	TextColor3 = T.text2[1], Size = UDim2.fromOffset(40, 34), LayoutOrder = 1, BackgroundTransparency = 1, Parent = topBar },
	{ corner(8), padding(0, 6) })
onTap(fileButton, function()
	fileMenu.Visible = not fileMenu.Visible
	if fileMenu.Visible then fileMenu.CanvasPosition = Vector2.zero end
	colorMenu.Visible, insertMenu.Visible, modeMenu.Visible = false, false, false
end)

colorMenu = menuFrame("ColorMenu", UDim2.fromOffset(214, 168))
text({ text = "Part color", size = 14, weight = W.Bold, color = "text", frame = UDim2.new(1, 0, 0, 24) }).Parent = colorMenu
local colorRow = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 116), Parent = colorMenu },
	{ make("UIGridLayout", { CellSize = UDim2.fromOffset(34, 34), CellPadding = UDim2.fromOffset(5, 5), SortOrder = Enum.SortOrder.LayoutOrder }) })
local COLORS = {
	Color3.fromRGB(255, 255, 255), Color3.fromRGB(190, 195, 205), Color3.fromRGB(45, 48, 58),
	Color3.fromRGB(223, 64, 67), Color3.fromRGB(255, 148, 52), Color3.fromRGB(255, 211, 61),
	Color3.fromRGB(67, 196, 111), Color3.fromRGB(55, 163, 255), Color3.fromRGB(126, 92, 255),
}
function applyColor(c)
	local list = selected()
	if #list == 0 then say("Select a part first", "info"); return end
	record("Color", function()
		for _, i in list do if i:IsA("BasePart") then i.Color = c end end
	end)
	colorMenu.Visible = false
end
for k, c in COLORS do
	local b = make("TextButton", { AutoButtonColor = false, Text = "", LayoutOrder = k, BackgroundColor3 = c,
		Size = UDim2.fromOffset(34, 34), ZIndex = 41, Parent = colorRow }, { corner(17), stroke("padLine", 1) })
	b.Activated:Connect(function() applyColor(c) end)
end
local colorButton = make("TextButton", { AutoButtonColor = false, Text = "●", TextSize = 22, FontFace = Font.new(FONT, W.Bold),
	TextColor3 = COLORS[7], Size = UDim2.fromOffset(34, 34), LayoutOrder = 11, BackgroundTransparency = 1, Parent = topBar }, { corner(17) })

insertMenu = menuFrame("InsertMenu", UDim2.fromOffset(220, 268))
text({ text = "Insert", size = 14, weight = W.Bold, color = "text", frame = UDim2.new(1, 0, 0, 24) }).Parent = insertMenu
function insertionParent()
	local i = selected()[1]
	if i and (i:IsA("Model") or i:IsA("Folder") or i:IsA("Configuration")) then return i end
	return workspace
end
-- Select something a menu tap just created. The menu closes on that tap, and the rest of the tap
-- (its release) lands on the 3D view behind it, where Studio's select tool takes it as a click on empty
-- space and clears the selection again. So select now and once more after the tap has ended.
function selectInserted(object)   -- global: the top level is at Luau's local limit
	Selection:Set({ object })
	task.delay(0.35, function()
		if object.Parent and table.find(Selection:Get(), object) == nil then Selection:Set({ object }) end
	end)
end
function insertClass(className)
	local ok, object = pcall(Instance.new, className)
	if not ok or not object then say("Cannot insert " .. className, "alert"); return end
	record("Insert " .. className, function() object.Parent = insertionParent() end)
	selectInserted(object)
	insertMenu.Visible = false
end
for k, className in { "Part", "Model", "Folder", "Script", "LocalScript", "RemoteEvent" } do
	local b = make("TextButton", { AutoButtonColor = false, Text = className, TextSize = 14, TextXAlignment = Enum.TextXAlignment.Left,
		FontFace = Font.new(FONT, W.SemiBold), TextColor3 = T.text2[1], Size = UDim2.new(1, 0, 0, 32), LayoutOrder = k,
		ZIndex = 41, Parent = insertMenu }, { corner(6), padding(0, 10) })
	bg(b, "bg3")
	onTap(b, function() insertClass(className) end)
end

-- The app's top "+" (Studio's Part dropdown) and a double tap on the 3D view (Studio's right-click
-- Insert Object): "parts" and "insertobject" commands.
function placeAhead(part)
	-- Like Studio: in front of the camera, on the grid, above the ground.
	local c = cam()
	local at = c.CFrame.Position + c.CFrame.LookVector * 16
	part.CFrame = CFrame.new(math.round(at.X), math.max(math.round(at.Y), part.Size.Y / 2), math.round(at.Z))
end
local partMenu = menuFrame("PartMenu", UDim2.fromOffset(200, 0))
partMenu.AutomaticSize = Enum.AutomaticSize.Y
local PARTS = {
	{ "Block", "Part", function(p) p.Shape = Enum.PartType.Block end, "Part.png" },
	{ "Sphere", "Part", function(p) p.Shape = Enum.PartType.Ball; p.Size = Vector3.new(2, 2, 2) end, "Sphere.png" },
	{ "Wedge", "WedgePart", nil, "Wedge.png" },
	{ "Corner Wedge", "CornerWedgePart", nil, "Wedge.png" },
	{ "Cylinder", "Part", function(p) p.Shape = Enum.PartType.Cylinder; p.Size = Vector3.new(2, 2, 2) end, "Cylinder.png" },
}
for k, item in PARTS do
	local b = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, 36), LayoutOrder = k,
		ZIndex = 41, Parent = partMenu }, { corner(6), padding(0, 8), row(10) })
	bg(b, "bg3")
	local img = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(24, 24), ZIndex = 42, Parent = b,
		Image = CLASSIC and (RIBBON .. "Insert/" .. item[4]) or iconUrl("view") })
	if not CLASSIC then img.ImageColor3 = T.text2[1] end
	local l = text({ text = item[1], size = 15, color = "text", order = 2 })
	l.ZIndex, l.Parent = 42, b
	onTap(b, function()
		local part = Instance.new(item[2])
		if item[3] then item[3](part) end
		part.Anchored = true
		placeAhead(part)
		record("Insert " .. item[1], function() part.Parent = workspace end)
		selectInserted(part)
		partMenu.Visible = false
	end)
end

-- Insert Object: every class this plugin may create (ReflectionService Permits.New), filtered by name.
local objectMenu = menuFrame("InsertObject", UDim2.fromOffset(300, 420))
local objectTitle = text({ text = "Insert Object", size = 15, color = "text2", frame = UDim2.new(1, 0, 0, 24) })
objectTitle.TextXAlignment, objectTitle.Parent = Enum.TextXAlignment.Center, objectMenu
local objectFilter = field({ placeholder = "Search object", frame = UDim2.new(1, 0, 0, 34), order = 1 })
objectFilter.ZIndex, objectFilter.Parent = 41, objectMenu
local objectList = make("ScrollingFrame", { Active = true, BackgroundTransparency = 1, BorderSizePixel = 0, ZIndex = 41,
	Size = UDim2.new(1, 0, 1, -68), LayoutOrder = 2, CanvasSize = UDim2.new(), AutomaticCanvasSize = Enum.AutomaticSize.Y,
	ScrollingDirection = Enum.ScrollingDirection.Y, ScrollBarThickness = CLASSIC and 8 or 3, Parent = objectMenu }, { column(0) })
scrollers[objectList] = true
local creatable
function creatableClasses()
	if creatable then return creatable end
	creatable = {}
	local ok, all = pcall(function() return ReflectionService:GetClasses() end)
	if ok then
		for _, c in all do
			local display = c.Display or {}
			if c.Permits and c.Permits.New ~= nil and display.DeprecationMessage == nil then table.insert(creatable, c.Name) end
		end
	end
	table.sort(creatable)
	return creatable
end
function insertObject(className)
	local ok, object = pcall(Instance.new, className)
	if not ok or not object then say("Cannot insert " .. className, "alert"); return end
	local parent = selected()[1] or workspace
	if object:IsA("BasePart") and not parent:IsA("BasePart") then
		object.Anchored = true
		placeAhead(object)
	end
	record("Insert " .. className, function() object.Parent = parent end)
	if object.Parent then selectInserted(object) end
	objectMenu.Visible = false
end
function drawObjects()
	for _, c in objectList:GetChildren() do if c:IsA("GuiObject") then c:Destroy() end end
	local q, shown = objectFilter.Text:lower(), 0
	for _, name in creatableClasses() do
		if shown >= 80 then break end
		if q == "" or name:lower():find(q, 1, true) then
			shown += 1
			local b = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, 32), LayoutOrder = shown,
				BackgroundTransparency = 1, ZIndex = 42, Parent = objectList }, { padding(0, 6), row(8) })
			local ic = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(16, 16), ZIndex = 43, Parent = b,
				ResampleMode = Enum.ResamplerMode.Pixelated })
			classIcon(ic, name)
			local l = text({ text = name, size = 15, color = "text", order = 2 })
			l.ZIndex, l.Parent = 43, b
			onTap(b, function() insertObject(name) end)
		end
	end
end
objectFilter:GetPropertyChangedSignal("Text"):Connect(drawObjects)
-- The Color menu: two tabs on top, Studio's classic BrickColor palette (128 swatches, the name of the one
-- under the finger) and a custom colour (a hue/saturation wheel, a value bar, Hex, RGB, Color3 and HSV
-- fields kept in step). Either colours every selected part (one undo step).
-- Built in its own scope: the plugin's top level is close to Luau's 200-local limit.
local paletteMenu, prepareColorMenu
do
paletteMenu = menuFrame("ColorMenu2", UDim2.fromOffset(340, 0))
paletteMenu.AutomaticSize = Enum.AutomaticSize.Y
-- A backdrop button: the whole menu is the app's tap area (no camera turns from its empty spots).
make("TextButton", { Text = "", AutoButtonColor = false, BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1),
	ZIndex = 40, Parent = make("Folder", { Parent = paletteMenu }) })
function selectedParts()
	local list = {}
	for _, i in selected() do
		if i:IsA("BasePart") then table.insert(list, i) end
		for _, d in i:GetDescendants() do if d:IsA("BasePart") then table.insert(list, d) end end
	end
	return list
end
-- What the menu colours: one property (a Properties swatch: Color, IconTint, BrickColor...) or,
-- from the selection strip, the selected parts.
local target = nil
function paint(label, value)   -- value: a BrickColor or a Color3
	if target then
		local inst, prop = target.inst, target.prop
		local ok, current = pcall(function() return inst[prop] end)
		if not ok then paletteMenu.Visible = false return end
		local v = value
		if typeof(current) == "BrickColor" and typeof(v) == "Color3" then v = BrickColor.new(v) end
		if typeof(current) == "Color3" and typeof(v) == "BrickColor" then v = v.Color end
		record(label, function() inst[prop] = v end)
		paletteMenu.Visible = false
		return
	end
	local list = selectedParts()
	if #list == 0 then say("Select a part first", "info") return end
	record(label, function()
		for _, part in list do
			if typeof(value) == "BrickColor" then part.BrickColor = value else part.Color = value end
		end
	end)
	paletteMenu.Visible = false
end

local paletteTabs = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 30), LayoutOrder = 0, ZIndex = 41,
	Parent = paletteMenu }, { row(0) })
local palettePage = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 0), AutomaticSize = Enum.AutomaticSize.Y,
	LayoutOrder = 1, ZIndex = 41, Parent = paletteMenu }, { column(4) })
local customPage = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 0), AutomaticSize = Enum.AutomaticSize.Y,
	LayoutOrder = 1, ZIndex = 41, Visible = false, Parent = paletteMenu }, { column(6) })
local colorTabButtons = {}
function showColorTab(name)
	palettePage.Visible, customPage.Visible = name == "palette", name == "custom"
	for key, b in colorTabButtons do
		local on = key == name
		b.BackgroundColor3 = Color3.fromHex(on and "2E2E2E" or "353535")
		b.TextColor3 = Color3.fromHex(on and "E5E5E5" or "AAAAAA")
		b:FindFirstChild("Marker").Visible = on
	end
end
for k, tab in { { "palette", "Palette" }, { "custom", "Custom" } } do
	local b = make("TextButton", { AutoButtonColor = false, Text = tab[2], TextSize = 14.5, FontFace = Font.new(FONT, W.Regular),
		Size = UDim2.new(0.5, 0, 1, 0), LayoutOrder = k, BorderSizePixel = 0, ZIndex = 42, Parent = paletteTabs })
	make("Frame", { Name = "Marker", BorderSizePixel = 0, BackgroundColor3 = T.cMarker[1], Size = UDim2.new(1, 0, 0, 2),
		ZIndex = 43, Parent = b })
	colorTabButtons[tab[1]] = b
	onTap(b, function() showColorTab(tab[1]) end)
end

-- Palette page
local paletteName = text({ text = "Color", size = 14.5, color = "text2", frame = UDim2.new(1, 0, 0, 22) })
paletteName.TextXAlignment, paletteName.ZIndex, paletteName.Parent = Enum.TextXAlignment.Center, 41, palettePage
local paletteGrid = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 0), AutomaticSize = Enum.AutomaticSize.Y,
	LayoutOrder = 1, ZIndex = 41, Parent = palettePage },
	{ make("UIGridLayout", { CellSize = UDim2.fromOffset(18, 18), CellPadding = UDim2.fromOffset(2, 2),
		HorizontalAlignment = Enum.HorizontalAlignment.Center, SortOrder = Enum.SortOrder.LayoutOrder }) })
for index = 0, 127 do
	local brick = BrickColor.palette(index)
	local swatch = make("TextButton", { AutoButtonColor = false, Text = "", LayoutOrder = index, BackgroundColor3 = brick.Color,
		BorderSizePixel = 0, ZIndex = 42, Parent = paletteGrid })
	make("UIStroke", { ApplyStrokeMode = Enum.ApplyStrokeMode.Border, Color = T.cGrid[1], Parent = swatch })
	on(swatch.InputBegan, function() paletteName.Text = brick.Name end)
	onTap(swatch, function() paint("Color " .. brick.Name, brick) end)
end

-- Custom page: hue/saturation wheel + value bar, then the fields.
local hue, sat, val = 0, 0, 1
local drawCustom -- forward
local pickRow = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 170), ZIndex = 41, Parent = customPage },
	{ row(10, Enum.HorizontalAlignment.Center) })
local WHEEL = 170
local wheel = make("ImageButton", { AutoButtonColor = false, BackgroundTransparency = 1, Size = UDim2.fromOffset(WHEEL, WHEEL),
	Image = "rbxasset://studio_droid_classic/ColorWheel.png", LayoutOrder = 1, ZIndex = 42, Parent = pickRow })
local wheelMark = make("Frame", { AnchorPoint = Vector2.new(0.5, 0.5), Size = UDim2.fromOffset(10, 10), BackgroundTransparency = 1,
	ZIndex = 43, Parent = wheel }, { make("UICorner", { CornerRadius = UDim.new(1, 0) }),
	make("UIStroke", { Color = Color3.new(1, 1, 1), Thickness = 2 }) })
local valueBar = make("ImageButton", { AutoButtonColor = false, Size = UDim2.fromOffset(22, WHEEL), BackgroundColor3 = Color3.new(1, 1, 1),
	BorderSizePixel = 0, LayoutOrder = 2, ZIndex = 42, Parent = pickRow },
	{ make("UIStroke", { Color = T.cGrid[1] }) })
local valueGradient = make("UIGradient", { Rotation = 90, Parent = valueBar })
local valueMark = make("Frame", { AnchorPoint = Vector2.new(0.5, 0.5), Size = UDim2.new(1, 6, 0, 3), BackgroundColor3 = Color3.new(1, 1, 1),
	BorderSizePixel = 0, ZIndex = 43, Parent = valueBar })
local preview = make("Frame", { Size = UDim2.fromOffset(40, WHEEL), BorderSizePixel = 0, LayoutOrder = 3, ZIndex = 42, Parent = pickRow },
	{ make("UIStroke", { Color = T.cGrid[1] }) })

local fields = {}
function fieldRow(order, label, keys)
	local r = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 28), LayoutOrder = 10 + order, ZIndex = 41,
		Parent = customPage }, { row(4) })
	local t = text({ text = label, size = 14, color = "text2", frame = UDim2.fromOffset(56, 28) })
	t.ZIndex, t.Parent = 42, r
	for k, key in keys do
		local f = field({ text = "", size = 13.5, frame = UDim2.fromOffset(keys[2] and 82 or 250, 26), order = k })
		f.ZIndex, f.Parent = 42, r
		local pad = f:FindFirstChildWhichIsA("UIPadding")
		if pad then pad.PaddingLeft, pad.PaddingRight = UDim.new(0, 5), UDim.new(0, 3) end
		fields[key] = f
	end
end
fieldRow(1, "Hex", { "hex" })
fieldRow(2, "RGB", { "r255", "g255", "b255" })
fieldRow(3, "Color3", { "r1", "g1", "b1" })
fieldRow(4, "HSV", { "h", "s", "v" })
local apply = make("TextButton", { AutoButtonColor = false, Text = "Apply", TextSize = 15, FontFace = Font.new(FONT, W.Regular),
	TextColor3 = Color3.new(1, 1, 1), BackgroundColor3 = Color3.fromHex("00A2FF"), Size = UDim2.new(1, 0, 0, 32), LayoutOrder = 20,
	ZIndex = 42, Parent = customPage }, { corner(2) })

function customColor() return Color3.fromHSV(hue, sat, val) end
function drawCustom(except)
	local c = customColor()
	local r, g, b = math.round(c.R * 255), math.round(c.G * 255), math.round(c.B * 255)
	local values = { hex = "#" .. c:ToHex():upper(), r255 = r, g255 = g, b255 = b,
		r1 = string.format("%.3f", c.R), g1 = string.format("%.3f", c.G), b1 = string.format("%.3f", c.B),
		h = math.round(hue * 360), s = math.round(sat * 100), v = math.round(val * 100) }
	for key, f in fields do
		if key ~= except then f.Text = tostring(values[key]) end
	end
	preview.BackgroundColor3 = c
	wheel.ImageColor3 = Color3.fromHSV(0, 0, val)
	valueGradient.Color = ColorSequence.new(Color3.fromHSV(hue, sat, 1), Color3.new(0, 0, 0))
	local angle, radius = hue * 2 * math.pi, sat * WHEEL / 2
	wheelMark.Position = UDim2.fromOffset(WHEEL / 2 + math.cos(angle) * radius, WHEEL / 2 - math.sin(angle) * radius)
	valueMark.Position = UDim2.new(0.5, 0, 1 - val, 0)
end
function setColor(c, except)
	hue, sat, val = c:ToHSV()
	drawCustom(except)
end
-- Fields: typing any of them sets the colour and updates the others.
local function num(key) return tonumber((fields[key].Text:gsub("[^%d%.%-]", ""))) end
function fromFields(key)
	local ok = pcall(function()
		if key == "hex" then setColor(Color3.fromHex((fields.hex.Text:gsub("[^%x]", ""))), key)
		elseif key == "r255" or key == "g255" or key == "b255" then
			setColor(Color3.fromRGB(math.clamp(num("r255"), 0, 255), math.clamp(num("g255"), 0, 255), math.clamp(num("b255"), 0, 255)), key)
		elseif key == "r1" or key == "g1" or key == "b1" then
			setColor(Color3.new(math.clamp(num("r1"), 0, 1), math.clamp(num("g1"), 0, 1), math.clamp(num("b1"), 0, 1)), key)
		else
			hue, sat, val = (math.clamp(num("h"), 0, 360) % 360) / 360, math.clamp(num("s"), 0, 100) / 100, math.clamp(num("v"), 0, 100) / 100
			drawCustom(key)
		end
	end)
	if not ok then drawCustom() end
end
for key, f in fields do f.FocusLost:Connect(function() fromFields(key); drawCustom() end) end
-- Wheel and bar follow the finger (touches reach Studio as a mouse).
local picking -- "wheel" or "value" while a finger is down on it
function pick(position)
	if picking == "wheel" then
		local d = (position - wheel.AbsolutePosition) / (wheel.AbsoluteSize / 2) - Vector2.one
		local r = math.min(d.Magnitude, 1)
		hue = (math.atan2(-d.Y, d.X) / (2 * math.pi)) % 1
		sat = r
	elseif picking == "value" then
		val = 1 - math.clamp((position.Y - valueBar.AbsolutePosition.Y) / valueBar.AbsoluteSize.Y, 0, 1)
	end
	drawCustom()
end
function startPick(kind)
	return function(input)
		if input.UserInputType == Enum.UserInputType.MouseButton1 or input.UserInputType == Enum.UserInputType.Touch then
			picking = kind
			pick(Vector2.new(input.Position.X, input.Position.Y))
		end
	end
end
on(wheel.InputBegan, startPick("wheel"))
on(valueBar.InputBegan, startPick("value"))
on(UIS.InputChanged, function(input)
	if picking and (input.UserInputType == Enum.UserInputType.MouseMovement or input.UserInputType == Enum.UserInputType.Touch) then
		pick(Vector2.new(input.Position.X, input.Position.Y))
	end
end)
on(UIS.InputEnded, function(input)
	if input.UserInputType == Enum.UserInputType.MouseButton1 or input.UserInputType == Enum.UserInputType.Touch then picking = nil end
end)
onTap(apply, function()
	local c = customColor()
	paint("Color #" .. c:ToHex():upper(), c)
end)
showColorTab("palette")
drawCustom()
prepareColorMenu = function(newTarget)
	target = newTarget
	paletteName.Text = "Color"
	if target then
		local ok, current = pcall(function() return target.inst[target.prop] end)
		if ok and typeof(current) == "BrickColor" then current = current.Color end
		paletteName.Text = target.prop
		if ok and typeof(current) == "Color3" then setColor(current) end   -- Custom starts from it
		return
	end
	local first = selectedParts()[1]
	if first then
		paletteName.Text = first.BrickColor.Name
		setColor(first.Color)   -- Custom starts from the part's colour
	end
end
end

function showMenu(menu)
	for _, m in { partMenu, objectMenu, fileMenu, colorMenu, insertMenu, paletteMenu } do
		if m and m ~= menu then m.Visible = false end
	end
	menu.Visible = not menu.Visible
	if menu.Visible then
		local size = root.AbsoluteSize / math.max(scaler.Scale, 0.01)
		local w = math.min(menu.Size.X.Offset, size.X - 24)
		menu.Size = UDim2.new(0, w, menu.Size.Y.Scale, menu.Size.Y.Offset)
		-- Drops flush from the top bar like a ribbon dropdown (the app's own bar sits above y = 0), below the app's
		-- document tabs when they lie over the view.
		menu.Position = UDim2.fromOffset(math.max(12, (size.X - w) / 2), appMobile and appTopCover or TOP)
		if menu == objectMenu then
			objectMenu.Size = UDim2.fromOffset(w, math.min(420, size.Y - 48))
			objectFilter.Text = ""
			drawObjects()
		end
	end
end
_G.__sdMenu = showMenu
openPalette = function(colorTarget)
	prepareColorMenu(colorTarget)
	-- A property's swatch always opens the menu: showMenu toggles, so a menu still marked visible from
	-- earlier closed on the first tap and Ambient's swatch needed two.
	if colorTarget then paletteMenu.Visible = false end
	showMenu(paletteMenu)
	-- Under the selection strip, like a ribbon dropdown, rather than over the top bar.
	if paletteMenu.Visible and not colorTarget then
		paletteMenu.Position = UDim2.fromOffset(paletteMenu.Position.X.Offset,
			(chip.AbsolutePosition.Y + chip.AbsoluteSize.Y - root.AbsolutePosition.Y) / math.max(scaler.Scale, 0.01) + 4)
	end
end

local insertButton = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.fromOffset(34, 34),
	LayoutOrder = 12, BackgroundTransparency = 1, Parent = topBar }, { corner(17) })
local insertIcon = icon("insert", 18, "text")
insertIcon.AnchorPoint, insertIcon.Position, insertIcon.Parent = Vector2.new(0.5, 0.5), UDim2.fromScale(0.5, 0.5), insertButton
local insertHold, insertHeld = nil, false
insertButton.InputBegan:Connect(function(input)
	if input.UserInputType ~= Enum.UserInputType.MouseButton1 and input.UserInputType ~= Enum.UserInputType.Touch then return end
	insertHold = task.delay(0.45, function()
		insertHeld = true
		insertMenu.Visible, colorMenu.Visible = true, false
	end)
end)
insertButton.InputEnded:Connect(function(input)
	if input.UserInputType == Enum.UserInputType.MouseButton1 or input.UserInputType == Enum.UserInputType.Touch then
		if insertHold then task.cancel(insertHold); insertHold = nil end
	end
end)

local modeButton = make("TextButton", { AutoButtonColor = false, Text = "Edit", TextSize = 12.5, FontFace = Font.new(FONT, W.Bold),
	TextColor3 = T.text2[1], Size = UDim2.fromOffset(42, 30), LayoutOrder = 13, BackgroundTransparency = 1, Parent = topBar }, { corner(8) })
modeMenu = menuFrame("ModeMenu", UDim2.fromOffset(132, 126))
text({ text = "Run as", size = 14, weight = W.Bold, color = "text", frame = UDim2.new(1, 0, 0, 24) }).Parent = modeMenu
function modeName()
	if RunService:IsServer() then return "Server" elseif RunService:IsClient() then return "Client" end
	return "Edit"
end
modeButton.Text = modeName()
function chooseMode(name)
	modeMenu.Visible = false
	if name == "Client" then
		modeButton.Text = "Client"
		task.spawn(play)
	elseif name == "Server" then
		modeButton.Text = "Server"
		task.spawn(function()
			local ok, err = pcall(function() (game:GetService("StudioTestService") :: any):ExecuteRunModeAsync({}) end)
			if not ok then say(tostring(err), "alert") end
		end)
	else
		modeButton.Text = "Edit"
		say("Edit mode", "info")
	end
end
for k, name in { "Edit", "Client", "Server" } do
	local b = make("TextButton", { AutoButtonColor = false, Text = name, TextSize = 13, TextXAlignment = Enum.TextXAlignment.Left,
		FontFace = Font.new(FONT, W.SemiBold), TextColor3 = T.text2[1], Size = UDim2.new(1, 0, 0, 28),
		LayoutOrder = k, ZIndex = 41, Parent = modeMenu }, { corner(6), padding(0, 10) })
	bg(b, "bg3")
	onTap(b, function() chooseMode(name) end)
end

onTap(colorButton, function() colorMenu.Visible = not colorMenu.Visible; insertMenu.Visible, fileMenu.Visible, modeMenu.Visible = false, false, false end)
onTap(insertButton, function()
	if insertHeld then insertHeld = false; return end
	insertMenu.Visible, colorMenu.Visible, fileMenu.Visible, modeMenu.Visible = not insertMenu.Visible, false, false, false
end)
onTap(modeButton, function() modeMenu.Visible = not modeMenu.Visible; colorMenu.Visible, insertMenu.Visible, fileMenu.Visible = false, false, false end)

-- Tapping anywhere outside an open menu closes every menu: a clear layer sits just under them
-- while one is open and takes that tap (so it doesn't also select or move anything behind).
do
	-- Properties' enum dropdown (Material...): drops from the field like Studio's, scrolls when long.
	-- A global: the plugin's top level is at Luau's local limit.
	enumDropdown = make("ScrollingFrame", { Name = "EnumDropdown", Visible = false, Active = true, ZIndex = 45,
		BorderSizePixel = 0, BackgroundColor3 = T.cDrop[1], ScrollBarThickness = 6,
		ScrollBarImageColor3 = T.cThumb[1], CanvasSize = UDim2.new(), AutomaticCanvasSize = Enum.AutomaticSize.Y,
		ScrollingDirection = Enum.ScrollingDirection.Y, ElasticBehavior = Enum.ElasticBehavior.Never, Parent = root }, { column(0) })
	make("UIStroke", { Color = T.cBorder[1], ApplyStrokeMode = Enum.ApplyStrokeMode.Border, Parent = enumDropdown })
	scrollers[enumDropdown] = true
	local menus = { partMenu, objectMenu, fileMenu, colorMenu, insertMenu, modeMenu, paletteMenu, enumDropdown }
	touchMenus = menus   -- a global, for the drag code: a touch on an open menu never drags the list under it
	local dismiss = make("TextButton", { Name = "MenuDismiss", Text = "", AutoButtonColor = false, Visible = false,
		BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), ZIndex = 39, Parent = root })
	local function sync()
		local open = false
		for _, m in menus do open = open or m.Visible end
		dismiss.Visible = open
	end
	for _, m in menus do on(m:GetPropertyChangedSignal("Visible"), sync) end
	onTap(dismiss, function()
		for _, m in menus do m.Visible = false end
	end)
end

local camPad = make("Frame", { Name = "Camera", AnchorPoint = Vector2.new(1, 1), BackgroundTransparency = 1,
	Size = UDim2.fromOffset(0, 42), AutomaticSize = Enum.AutomaticSize.X, Parent = root }, { row(2) })
local camList = camPad:FindFirstChildWhichIsA("UIListLayout")
function padButton(name, order, fn)
	local b = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.fromOffset(34, 34), LayoutOrder = order, Parent = camPad },
		{ corner(17) })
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
camPad.Parent, camPad.LayoutOrder = topBar, 7

---------------------------------------------------------------- dragging (lists and camera pads)
local drag -- { kind, target, start, last, canvas, moved, pivot }
local cameraDrag -- a finger drag in the 3D viewport pans the Studio camera
function shown(gobj)
	local a = gobj
	while a and a ~= gui do
		if a:IsA("GuiObject") and not a.Visible then return false end
		a = a.Parent
	end
	return a == gui
end
function inside(gobj, p)
	if not shown(gobj) then return false end
	local a, s = gobj.AbsolutePosition, gobj.AbsoluteSize
	return p.X >= a.X and p.Y >= a.Y and p.X <= a.X + s.X and p.Y <= a.Y + s.Y
end
function pointer(input) return Vector2.new(input.Position.X, input.Position.Y) end
on(UIS.InputBegan, function(input)
	if testing or not RunService:IsEdit() then return end
	if input.UserInputType ~= Enum.UserInputType.MouseButton1 and input.UserInputType ~= Enum.UserInputType.Touch then return end
	local p = pointer(input)
	if dragMovedAt == math.huge then dragMovedAt = os.clock() end   -- a drag whose finger-up was never seen
	if inside(orbitPad, p) then drag = { kind = "orbit", last = p, start = p, pivot = viewPivot() }
	elseif inside(panPad, p) then drag = { kind = "pan", last = p, start = p, pivot = viewPivot() }
	else
		-- The topmost list under the finger: the enum dropdown and the menus' lists sit over the panel's
		-- list, and `scrollers` is a hash, so a drag in the dropdown used to scroll (and close it from)
		-- the panel behind it whenever that came first.
		local hit
		for sf in scrollers do
			if inside(sf, p) and (not hit or sf.ZIndex > hit.ZIndex) then hit = sf end
		end
		-- A touch on an open menu (the colour menu over the Properties list) is the menu's, not a drag of
		-- the list under it: finger jitter scrolled the list and ate the swatch's tap.
		if hit and touchMenus then
			for _, m in touchMenus do
				if m ~= hit and not hit:IsDescendantOf(m) and inside(m, p) then hit = nil; break end
			end
		end
		-- A new touch catches a list that is still coasting. While it visibly moves that tap only stops
		-- it, as on a phone; the slow tail of a coast (it looks stopped) no longer eats the tap, which
		-- left a field's dropdown or colour menu needing a second tap.
		local f = scrollFling
		if f then
			scrollFling = nil
			if f.target == hit and math.abs(f.v) / math.max(scaler.Scale, 0.01) > 200 then dragMovedAt = os.clock() end
		end
		if hit then drag = { kind = "scroll", target = hit, start = p, canvas = hit.CanvasPosition, samples = {} } end
	end
end)
on(UIS.InputChanged, function(input)
	if testing or not RunService:IsEdit() then
		drag = nil
		if dragMovedAt == math.huge then dragMovedAt = os.clock() end
		return
	end
	if not drag or (input.UserInputType ~= Enum.UserInputType.MouseMovement and input.UserInputType ~= Enum.UserInputType.Touch) then return end
	local p = pointer(input)
	local s = scaler.Scale
	if drag.kind == "scroll" then
		-- CanvasPosition is in screen pixels, like AbsoluteCanvasSize and the pointer, not in the
		-- UIScale's units: dividing by the scale stopped the list ~40% short of its end (the last
		-- rows, TextChatService, could not be reached) and scrolled slower than the finger.
		local dy = p.Y - drag.start.Y
		if math.abs(dy) / s > 6 then drag.moved = true end
		if drag.moved then
			local sf = drag.target
			local max = math.max(0, sf.AbsoluteCanvasSize.Y - sf.AbsoluteWindowSize.Y)
			sf.CanvasPosition = Vector2.new(0, math.clamp(drag.canvas.Y - dy, 0, max))
			dragMovedAt = math.huge   -- no tap until the finger lifts (InputEnded sets the time)
			-- A dropdown stays with its field: scrolling the list under it closes it.
			if enumDropdown and enumDropdown.Visible and sf ~= enumDropdown then enumDropdown.Visible = false end
			-- The finger's recent path, for the coast after it lifts.
			table.insert(drag.samples, { os.clock(), p.Y })
			if #drag.samples > 6 then table.remove(drag.samples, 1) end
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
		-- Momentum: a list keeps going after a flick and slows down, as phone lists do (it stopped dead
		-- the moment the finger lifted, so long lists took many short drags).
		if drag and drag.kind == "scroll" and drag.moved and #drag.samples >= 2 then
			local a, b = drag.samples[1], drag.samples[#drag.samples]
			local dt = b[1] - a[1]
			if dt > 0 and os.clock() - b[1] < 0.1 then
				local v = -(b[2] - a[2]) / dt          -- screen pixels per second, canvas direction
				if math.abs(v) > 150 then scrollFling = { target = drag.target, v = math.clamp(v, -6000, 6000) } end
			end
		end
		drag = nil
	end
end)
on(RunService.RenderStepped, function(dt)
	local f = scrollFling
	if not f then return end
	local sf = f.target
	local max = math.max(0, sf.AbsoluteCanvasSize.Y - sf.AbsoluteWindowSize.Y)
	local y = sf.CanvasPosition.Y + f.v * dt
	-- A list that was hidden mid-coast (its menu closed, another tab) stops: it went on closing the
	-- enum dropdown below every frame.
	if y <= 0 or y >= max or not sf.Parent or not shown(sf) then
		scrollFling = nil
		y = math.clamp(y, 0, max)
	end
	sf.CanvasPosition = Vector2.new(0, y)
	f.v *= math.exp(-3.2 * dt)               -- friction: about a third of the speed left each second
	if math.abs(f.v) < 25 then scrollFling = nil end
	if enumDropdown and enumDropdown.Visible and sf ~= enumDropdown then enumDropdown.Visible = false end
end)

-- An active GUI surface consumes viewport clicks before Studio's selection tool sees them.
-- It occupies only the camera area; the tool row and tabs remain independently clickable.
local stickHeld = false
local cameraZoomPending = 0
-- The 3D view drawn again (the app asks while a plugin's panel is dragged over it): Studio draws it only when
-- something changes, and with no compositor where the panel had been stayed black. The camera's field of view
-- nudged by a thousandth of a degree for a few frames, then put back exactly.
local redrawLeft, redrawFov = 0, nil
function redrawView()
	local idle = redrawLeft == 0
	redrawLeft = 8
	if idle then
		redrawFov = cam().FieldOfView
		task.spawn(function()
			while redrawLeft > 0 do
				redrawLeft -= 1
				local c = cam()
				if redrawLeft == 0 then c.FieldOfView = redrawFov
				else c.FieldOfView = redrawFov + (redrawLeft % 2 == 1 and 0.001 or 0) end
				RunService.Heartbeat:Wait()
			end
		end)
	end
end
cameraSurface = make("TextButton", { Name = "CameraNavigation", Text = "", AutoButtonColor = false,
	BackgroundTransparency = 1, Active = true, Visible = false, ZIndex = 1, Parent = cameraRoot })
on(cameraSurface.InputBegan, function(input)
	if testing or not RunService:IsEdit() then return end
	local touch = input.UserInputType == Enum.UserInputType.Touch
	if not fullScreen() or currentTool ~= nil or cameraDrag
		or (not touch and input.UserInputType ~= Enum.UserInputType.MouseButton1) then return end
	local p = pointer(input)
	cameraDrag = { last = p, input = touch and input or nil }
end)
on(UIS.InputChanged, function(input)
	if testing or not RunService:IsEdit() then cameraDrag = nil; return end
	if not cameraDrag then return end
	if cameraDrag.input then
		if input ~= cameraDrag.input then return end
	elseif input.UserInputType ~= Enum.UserInputType.MouseMovement then return end
	local p = pointer(input)
	local d = (p - cameraDrag.last) / scaler.Scale
	cameraDrag.last = p
	if d.Magnitude > 0.5 then
		local c = cam()
		local look = c.CFrame.LookVector
		local yaw = math.atan2(-look.X, -look.Z) - math.rad(d.X * 0.25)
		local pitch = math.clamp(math.asin(look.Y) - math.rad(d.Y * 0.25), math.rad(-85), math.rad(85))
		c.CFrame = CFrame.new(c.CFrame.Position) * CFrame.fromOrientation(pitch, yaw, 0)
		c.Focus = c.CFrame * CFrame.new(0, 0, -20)
	end
end)
on(cameraSurface.InputChanged, function(input)
	if testing or not RunService:IsEdit() then return end
	if input.UserInputType == Enum.UserInputType.MouseWheel then
		local c = cam()
		local distance = math.max((c.CFrame.Position - viewPivot()).Magnitude, 4)
		local step = c.CFrame.LookVector * input.Position.Z * distance * 0.1
		c.CFrame += step
		c.Focus += step
	end
end)
on(UIS.InputEnded, function(input)
	if cameraDrag and (input == cameraDrag.input or
		(not cameraDrag.input and input.UserInputType == Enum.UserInputType.MouseButton1)) then cameraDrag = nil end
end)

-- The editor's camera stick: forward/back follows the camera's look direction, left/right strafes. The app
-- draws it (TouchVisuals) and routes the touches by this rectangle, so the pad itself shows nothing.
local stick = make("TextButton", { Name = "CameraMove", Text = "", AutoButtonColor = false,
	Size = UDim2.fromOffset(88, 88), Visible = false, Active = true, ZIndex = 5, Parent = root },
	{ corner(44) })
bg(stick, "pad")
stick.BackgroundTransparency = 1
local stickKnob = make("Frame", { Size = UDim2.fromOffset(34, 34), AnchorPoint = Vector2.new(0.5, 0.5),
	Position = UDim2.fromScale(0.5, 0.5), ZIndex = 6, Visible = false, Parent = stick }, { corner(17) })
bg(stickKnob, "btn")
local stickTouch = nil
local stickAxis = Vector2.zero
-- The app's stick finger (controlbridge), independent of Studio's one mouse, and when it last arrived.
local appStick = { axis = Vector2.zero, at = 0 }
function moveStick(p)
	local delta = (p - (stick.AbsolutePosition + stick.AbsoluteSize / 2)) / (stick.AbsoluteSize.X * 0.35)
	if delta.Magnitude > 1 then delta = delta.Unit end
	stickAxis = delta.Magnitude < 0.12 and Vector2.zero or delta
	stickKnob.Position = UDim2.fromScale(0.5 + delta.X * 0.35, 0.5 + delta.Y * 0.35)
end
function releaseStick()
	stickHeld, stickAxis, appStick.axis = false, Vector2.zero, Vector2.zero
	stickTouch = nil
	stickKnob.Position = UDim2.fromScale(0.5, 0.5)
end
hideCameraControls = function()
	cameraSurface.Visible, stick.Visible = false, false
	cameraDrag = nil
	cameraZoomPending = 0
	drag = nil
	releaseStick()
end
on(stick.InputBegan, function(input)
	if testing or not RunService:IsEdit() then return end
	local touch = input.UserInputType == Enum.UserInputType.Touch
	if not stickHeld and (touch or input.UserInputType == Enum.UserInputType.MouseButton1) then
		if not touch then cameraDrag = nil end
		stickTouch = touch and input or nil
		stickHeld = true
		moveStick(pointer(input))
	end
end)
on(UIS.InputChanged, function(input)
	if stickHeld and (input == stickTouch or
		(not stickTouch and input.UserInputType == Enum.UserInputType.MouseMovement)) then moveStick(pointer(input)) end
end)
on(UIS.InputEnded, function(input)
	if stickHeld and (input == stickTouch or
		(not stickTouch and input.UserInputType == Enum.UserInputType.MouseButton1)) then releaseStick() end
end)
-- Android recognizes edit pinches and sends wheel dolly input to cameraSurface.
-- Do not also consume TouchPinch here: the same gesture must never zoom twice.
on(UIS.WindowFocusReleased, function() releaseStick(); cameraDrag = nil end)
on(RunService.RenderStepped, function(dt)
	if testing or not RunService:IsEdit() then hideCameraControls(); return end
	if current == nil and appMobile and gui.Enabled and math.abs(cameraZoomPending) > 0.00001 then
		local amount = cameraZoomPending * (1 - math.exp(-math.min(dt, 0.1) * 18))
		cameraZoomPending -= amount
		local c = cam()
		local distance = math.max((c.Focus.Position - c.CFrame.Position).Magnitude, 10)
		local step = c.CFrame.LookVector * distance * amount
		c.CFrame += step
		c.Focus += step
	elseif current ~= nil or not gui.Enabled then
		cameraZoomPending = 0
	end
	if not stick.Visible or not gui.Enabled then releaseStick(); return end
	-- The bridge re-answers a held stick every 0.25 s and a release at once: a stick not heard of
	-- since is stale (a late or failed poll), and must not fly the camera on after the finger lifted.
	if not stickHeld and appStick.axis.Magnitude > 0 and os.clock() - appStick.at > 0.75 then releaseStick() end
	local axis = stickAxis.Magnitude > 0 and stickAxis or appStick.axis
	if axis.Magnitude > 0 then
		local c = cam()
		local step = (c.CFrame.RightVector * axis.X - c.CFrame.LookVector * axis.Y) * 32 * math.min(dt, 0.1)
		c.CFrame += step
		c.Focus += step
	end
end)

-- Simultaneous edit controls. Wine passes Studio only one finger, so in mobile mode the app owns
-- the stick and camera fingers (StudioInput -> controlbridge) and only taps and touches on these
-- overlays reach Studio. Published rectangles are viewport pixels, like the play layout.
-- Studio's own GUIs in CoreGui (a play test's, the chat's): never another plugin's window.
local STUDIO_GUIS = { RobloxGui = true, RobloxPromptGui = true, RobloxLoadingGui = true, PurchasePromptApp = true,
	TeleportGui = true, DevConsoleMaster = true, ExperienceChat = true, BubbleChat = true, TopBarApp = true,
	PlayerList = true, HeadsetDisconnectedDialog = true, ThemeProvider = true }
function foreignWindows(blocks, vs)
	local inset = Vector2.zero
	pcall(function() inset = game:GetService("GuiService"):GetGuiInset() end)
	local whole = vs.X * vs.Y
	local function windows(parent, off, depth)
		for _, f in parent:GetChildren() do
			if #blocks >= 120 then return end
			if f:IsA("GuiObject") and f.Visible then
				local size = f.AbsoluteSize
				if size.X * size.Y >= whole * 0.6 then
					-- A container over the whole view (windows inside it): its windows, not it.
					if depth < 4 then windows(f, off, depth + 1) end
				elseif size.X >= 8 and size.Y >= 8 and (f.BackgroundTransparency < 1 or f:IsA("GuiButton")
					or f:IsA("TextBox") or f:IsA("ScrollingFrame") or #f:GetChildren() > 0) then
					table.insert(blocks, { f.AbsolutePosition.X + off.X, f.AbsolutePosition.Y + off.Y, size.X, size.Y })
				end
			end
		end
	end
	local function layers(parent, depth)
		for _, c in parent:GetChildren() do
			if #blocks >= 120 then return end
			if c:IsA("ScreenGui") then
				if c ~= gui and c ~= cameraGui and c.Enabled and not STUDIO_GUIS[c.Name] then
					windows(c, c.IgnoreGuiInset and Vector2.zero or inset, 0)
				end
			elseif (c:IsA("Folder") or c:IsA("Configuration")) and depth < 3 then
				layers(c, depth + 1)
			end
		end
	end
	pcall(layers, CoreGui, 0)
end
-- 3D handles another plugin shows (Moon Animator's, Eclipse's: Handles, ArcHandles, HandleAdornments). A finger
-- starting on one is the mouse, as with a transform tool (else one finger turned the camera and they never moved):
-- each one's screen area goes to the app as a "grip".
do
	local handleSet = {}
	-- (Not Studio's own dragger's, DraggerUI: its tools are the app's tool mode, and with the Select tool it draws
	-- the hover and snap marks there. Wireframes are drawings only.)
	local function watchHandle(o)
		if (o:IsA("HandlesBase") or (o:IsA("HandleAdornment") and not o:IsA("WireframeHandleAdornment")))
			and not o:FindFirstAncestor("DraggerUI") then
			handleSet[o] = true
		end
	end
	for _, where in { CoreGui, workspace } do
		pcall(function()
			for _, d in where:GetDescendants() do watchHandle(d) end
			on(where.DescendantAdded, watchHandle)
			on(where.DescendantRemoving, function(d) handleSet[d] = nil end)
		end)
	end
	-- Studio draws Handles' arrows a fixed size on screen: about 130 viewport pixels.
	local HANDLE_PX = 140
	function handleGrips(vs)
		local c = cam()
		local tanHalf = math.tan(math.rad(c.FieldOfView) / 2)
		local grips = {}
		local function adornee(a)
			if not a or not a:IsDescendantOf(game) or a:IsA("Terrain") then return nil end
			if a:IsA("BasePart") then return a.CFrame, a.Size end
			if a:IsA("Model") then return a:GetBoundingBox() end
			return nil
		end
		-- The screen rectangle around world points (each with a margin of r studs), grown by pad pixels.
		local function add(points, r, pad)
			local x0, y0, x1, y1 = math.huge, math.huge, -math.huge, -math.huge
			for _, p in points do
				local s = c:WorldToViewportPoint(p)
				if s.Z > 0.1 then
					local m = r * vs.Y / (2 * s.Z * tanHalf) + pad
					x0, y0 = math.min(x0, s.X - m), math.min(y0, s.Y - m)
					x1, y1 = math.max(x1, s.X + m), math.max(y1, s.Y + m)
				end
			end
			x0, y0, x1, y1 = math.max(x0, 0), math.max(y0, 0), math.min(x1, vs.X), math.min(y1, vs.Y)
			-- (Never most of the view: a box drawn around a whole model would take the camera's finger everywhere.)
			if x1 - x0 >= 4 and y1 - y0 >= 4 and (x1 - x0) * (y1 - y0) < vs.X * vs.Y * 0.4 and #grips < 32 then
				local q = 4   -- whole multiples: a camera turning a little does not post a new layout each time
				table.insert(grips, { math.floor(x0 / q) * q, math.floor(y0 / q) * q,
					math.ceil((x1 - x0) / q) * q, math.ceil((y1 - y0) / q) * q })
			end
		end
		-- How many studs HANDLE_PX is at a point's depth.
		local function studs(p)
			local z = c:WorldToViewportPoint(p).Z
			return z > 0.1 and HANDLE_PX * 2 * z * tanHalf / vs.Y or 0
		end
		for o in handleSet do
			local ok = pcall(function()
				if not o.Parent or not o.Visible then return end
				if o:IsA("HandlesBase") then
					local cf, size = adornee(o.Adornee)
					if not cf then return end
					local half = size / 2
					if o:IsA("ArcHandles") then
						-- A knob at each end of each axis it turns about, past the part (measured: 1.1 times the
						-- part's half diagonal, and 1 stud).
						local r = half.Magnitude * 1.1 + 1
						for _, axis in { { "X", cf.RightVector }, { "Y", cf.UpVector }, { "Z", cf.LookVector } } do
							if o.Axes[axis[1]] then
								for _, sign in { -1, 1 } do add({ cf.Position + axis[2] * sign * r }, 0, 30) end
							end
						end
					else
						-- An arrow (or a resize ball) out of each of its faces.
						for _, face in { { "Right", cf.RightVector, half.X }, { "Left", -cf.RightVector, half.X },
							{ "Top", cf.UpVector, half.Y }, { "Bottom", -cf.UpVector, half.Y },
							{ "Front", cf.LookVector, half.Z }, { "Back", -cf.LookVector, half.Z } } do
							if o.Faces[face[1]] then
								local at = cf.Position + face[2] * face[3]
								add({ at, at + face[2] * studs(at) }, 0, 24)
							end
						end
					end
				else
					local cf = adornee(o.Adornee)
					if not cf or o.Transparency >= 1 then return end
					local at = cf * o.CFrame
					if o:IsA("LineHandleAdornment") then
						add({ at.Position, at.Position + at.LookVector * o.Length }, 0, 18 + o.Thickness / 2)   -- (Thickness: pixels)
					else
						local r = 1
						if o:IsA("BoxHandleAdornment") then r = o.Size.Magnitude / 2
						elseif o:IsA("SphereHandleAdornment") then r = o.Radius
						elseif o:IsA("ConeHandleAdornment") or o:IsA("CylinderHandleAdornment") then
							r = math.max(o.Radius, o.Height)
						elseif o:IsA("ImageHandleAdornment") then r = o.Size.Magnitude / 2 end
						add({ at.Position }, r, 16)
					end
				end
			end)
			if not ok then handleSet[o] = nil end
		end
		return grips
	end
end
function editLayout()
	local vs = cam().ViewportSize
	-- Also with a transform tool on: the app then gives one finger to the tool and two to the camera.
	local active = appMobile and gui.Enabled and current == nil and not testing and RunService:IsEdit()
	local function rect(o) return { o.AbsolutePosition.X, o.AbsolutePosition.Y, o.AbsoluteSize.X, o.AbsoluteSize.Y } end
	local blocks = {}
	for _, o in root:GetDescendants() do
		if #blocks >= 120 then break end
		-- Buttons and menus only; never a layout container spanning the view, or every finger is a tap.
		if (o:IsA("GuiButton") or o:IsA("ScrollingFrame")) and o ~= cameraSurface and o ~= stick
			and not o:IsDescendantOf(stick) and o.AbsoluteSize.X >= 8 and o.AbsoluteSize.Y >= 8
			and o.AbsoluteSize.X * o.AbsoluteSize.Y < vs.X * vs.Y * 0.5 then
			local shown, at = true, o
			while at and at ~= root do
				if at:IsA("GuiObject") and not at.Visible then shown = false; break end
				at = at.Parent
			end
			if shown then table.insert(blocks, rect(o)) end
		end
	end
	-- Other plugins' windows in the 3D view (ScreenGuis in CoreGui: Moon Animator, Archimedes): touches on them are
	-- theirs, not the camera's (each window as one block, so no gap between its buttons turns the camera).
	if active then foreignWindows(blocks, vs) end
	local grips = active and handleGrips(vs) or {}
	return { mode = "edit", screen = { vs.X, vs.Y }, camera = active, scale = scaler.Scale,
		stick = stick.Visible and rect(stick) or { 0, 0, 0, 0 }, jump = { 0, 0, 0, 0 }, blocks = blocks, grips = grips }
end
if not PLAY_DM then task.spawn(function()
	local http = game:GetService("HttpService")
	local sent, sentAt, layout, scannedAt, posting = nil, 0, nil, 0, false
	while alive do
		-- Every second; five times a second while another plugin's handles are up (they move with the camera).
		if appMobile and (not layout or os.clock() - scannedAt > (layout.grips and #layout.grips > 0 and 0.2 or 1.0)) then
			layout, scannedAt = editLayout(), os.clock()
			if (#layout.grips > 0) ~= handlesUp then
				handlesUp = #layout.grips > 0
				cameraSurface.Visible = appMobile and current == nil and currentTool == nil and not testing and not handlesUp
				if handlesUp then cameraDrag = nil end
			end
			local body = http:JSONEncode(layout)
			if not posting and (body ~= sent or os.clock() - sentAt > 2) then
				-- Off the poll's path: posted inline, it held the stick's release up by a round trip.
				posting = true
				task.spawn(function()
					if pcall(function() http:PostAsync("http://127.0.0.1:8791/controls/layout", body,
						Enum.HttpContentType.ApplicationJson, false) end) then sent, sentAt = body, os.clock() end
					posting = false
				end)
			end
		end
		if layout and layout.camera then
			local ok, result = pcall(function()
				-- Long poll: answered at once when the app has input or the stick changes, every 0.25 s
				-- while it is held, else after half a second.
				return http:JSONDecode(http:GetAsync("http://127.0.0.1:8791/controls/editor?wait=0.5", true))
			end)
			if ok and type(result) == "table" and not testing and RunService:IsEdit() then
				local m, l, z = result.move, result.look, tonumber(result.zoom)
				if type(m) == "table" and not stickHeld then
					local a = Vector2.new(tonumber(m[1]) or 0, tonumber(m[2]) or 0)
					if a.Magnitude > 1 then a = a.Unit end
					appStick.axis, appStick.at = a, os.clock()
					stickKnob.Position = UDim2.fromScale(0.5 + a.X * 0.35, 0.5 + a.Y * 0.35)
				end
				if type(l) == "table" then
					local dx, dy = tonumber(l[1]) or 0, tonumber(l[2]) or 0
					if dx == dx and dy == dy and math.abs(dx) + math.abs(dy) > 0 then
						local c = cam()
						local look = c.CFrame.LookVector
						local yaw = math.atan2(-look.X, -look.Z) - math.rad(dx * 0.25)
						local pitch = math.clamp(math.asin(look.Y) - math.rad(dy * 0.25), math.rad(-85), math.rad(85))
						c.CFrame = CFrame.new(c.CFrame.Position) * CFrame.fromOrientation(pitch, yaw, 0)
						c.Focus = c.CFrame * CFrame.new(0, 0, -20)
					end
				end
				if z and z == z and math.abs(z) <= 4 then cameraZoomPending += z end
				if result.redraw then redrawView() end
			elseif not ok and not stickHeld and appStick.axis.Magnitude > 0 then
				releaseStick()   -- no answer: never keep flying on the last one
			end
			-- The poll itself waits at the bridge; a fixed 1/30 s here only delayed the next answer.
			task.wait(ok and 0 or 0.1)
		else
			if appStick.axis.Magnitude > 0 and not stickHeld then releaseStick() end
			task.wait(0.5)
		end
	end
end) end

---------------------------------------------------------------- panels (WebStudio's side panels, one per tab)
local panel = make("Frame", { Name = "Panel", Active = true, BorderSizePixel = 0, Visible = false, ZIndex = 1, Parent = root })
bg(panel, "bg1")
local panelEdge = edge(panel, "right", "strokeMuted")
-- Classic: a compact #353535 title bar with the panel's name centred in grey (Studio's dock title).
local HEAD = CLASSIC and 30 or 48
local head = make("Frame", { Size = UDim2.new(1, 0, 0, HEAD), BackgroundTransparency = 1, Parent = panel }, { padding(0, 6, 0, 16), row(2) })
local panelTitle = text({ text = "", weight = CLASSIC and W.Regular or W.Bold, size = CLASSIC and 15 or 18,
	color = CLASSIC and "text2" or "text", order = 1 })
panelTitle.Parent = head
fill().Parent = panelTitle
if CLASSIC then
	bg(head, "bg2")
	-- The line under the title bar lives on the panel, not in the bar: inside the bar's row layout it
	-- became a full-width row item and squeezed the title to nothing (a stray line, no "Explorer").
	bg(make("Frame", { BorderSizePixel = 0, ZIndex = 2, Position = UDim2.fromOffset(0, HEAD - 1),
		Size = UDim2.new(1, 0, 0, 1), Parent = panel }), "stroke")
	panelTitle.TextXAlignment = Enum.TextXAlignment.Center
end
local panelTools = make("Frame", { Size = UDim2.fromOffset(0, 40), AutomaticSize = Enum.AutomaticSize.X, BackgroundTransparency = 1,
	LayoutOrder = 2, Parent = head }, { row(0) })
-- Fixed controls under the header (filters); then the scrolling list.
local subhead = make("Frame", { Position = UDim2.fromOffset(0, HEAD), Size = UDim2.new(1, 0, 0, 0), BackgroundTransparency = 1, Parent = panel },
	{ CLASSIC and padding(0) or padding(0, 12, 0, 12) })
local body = make("ScrollingFrame", { Active = true, Position = UDim2.fromOffset(0, HEAD), Size = UDim2.new(1, CLASSIC and -14 or 0, 1, -HEAD), BackgroundTransparency = 1,
	BorderSizePixel = 0, ScrollBarThickness = CLASSIC and 8 or 3, ScrollBarImageColor3 = CLASSIC and T.cScroll[1] or T.dim[1],
	CanvasSize = UDim2.new(),
	AutomaticCanvasSize = Enum.AutomaticSize.Y, ScrollingDirection = Enum.ScrollingDirection.Y, ElasticBehavior = Enum.ElasticBehavior.Never,
	Parent = panel }, { column(0), CLASSIC and padding(2, 0, 14, 0) or padding(2, 6, 14, 6) })
scrollers[body] = true
-- Classic panels: Studio's own scrollbar (a track with arrow buttons and a grey thumb) instead of
-- the engine's thin bar. The thumb is placed from the scroll position itself, so it reaches the
-- bottom exactly when the list does (the engine's bar stopped short of it).
local panelScroll = { w = CLASSIC and 14 or 0, place = function() end }   -- one local: the top level is near Luau's limit
if CLASSIC then do
	local SCROLL_W = panelScroll.w
	body.ScrollBarThickness = 0
	local track = make("Frame", { Name = "Scrollbar", AnchorPoint = Vector2.new(1, 0), BorderSizePixel = 0,
		BackgroundColor3 = T.cTrack[1], ZIndex = 3, Parent = panel })
	local function arrow(down)
		local b = make("TextButton", { AutoButtonColor = false, Text = "", BorderSizePixel = 0, ZIndex = 4,
			BackgroundColor3 = T.cArrowBg[1], Size = UDim2.new(1, 0, 0, SCROLL_W),
			AnchorPoint = Vector2.new(0, down and 1 or 0), Position = UDim2.fromScale(0, down and 1 or 0), Parent = track })
		make("TextLabel", { BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), ZIndex = 5,
			Text = down and "\u{25BC}" or "\u{25B2}", TextSize = 9, FontFace = Font.new(FONT, W.Regular),
			TextColor3 = T.cArrow[1], Parent = b })
		onTap(b, function()
			local max = math.max(0, body.AbsoluteCanvasSize.Y - body.AbsoluteWindowSize.Y)
			local step = 3 * 34 * scaler.Scale   -- three rows, in screen pixels like CanvasPosition
			body.CanvasPosition = Vector2.new(0, math.clamp(body.CanvasPosition.Y + (down and step or -step), 0, max))
		end)
	end
	arrow(false); arrow(true)
	local thumb = make("Frame", { BorderSizePixel = 0, BackgroundColor3 = T.cThumb[1], ZIndex = 4,
		Size = UDim2.new(1, -4, 0, 0), Position = UDim2.fromOffset(2, 0), Parent = track })
	local function update()
		local s = math.max(scaler.Scale, 0.01)
		local window, canvas = body.AbsoluteWindowSize.Y / s, body.AbsoluteCanvasSize.Y / s
		local room = track.AbsoluteSize.Y / s - 2 * SCROLL_W
		if canvas <= window + 1 or room <= 8 then thumb.Visible = false; return end
		local h = math.max(24, room * window / canvas)
		-- CanvasPosition is in screen pixels (see the drag code); the rest here is in UI units.
		local t = math.clamp(body.CanvasPosition.Y / (body.AbsoluteCanvasSize.Y - body.AbsoluteWindowSize.Y), 0, 1)
		thumb.Visible = true
		thumb.Size = UDim2.new(1, -4, 0, h)
		thumb.Position = UDim2.fromOffset(2, SCROLL_W + (room - h) * t)
	end
	for _, prop in { "CanvasPosition", "AbsoluteCanvasSize", "AbsoluteWindowSize" } do
		on(body:GetPropertyChangedSignal(prop), update)
	end
	on(track:GetPropertyChangedSignal("AbsoluteSize"), update)
	panelScroll.place = function(top)
		track.Position = UDim2.new(1, 0, 0, top)
		track.Size = UDim2.new(0, SCROLL_W, 1, -top)
		update()
	end
end end
-- Header and filter heights; the list starts below them.
function setSubhead(h)
	subhead.Size = UDim2.new(1, 0, 0, h)
	body.Position = UDim2.fromOffset(0, HEAD + h)
	body.Size = UDim2.new(1, -panelScroll.w, 1, -(HEAD + h))
	panelScroll.place(HEAD + h)
end

local renderPanel -- forward
local panelConns = {}
function clearPanel(keepSubhead)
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
function watch(signal, fn) table.insert(panelConns, signal:Connect(fn)) end

local rerenderQueued = false
function rerender()
	if rerenderQueued then return end
	rerenderQueued = true
	task.delay(0.12, function()
		rerenderQueued = false
		-- Not while a finger is down on a list or the enum dropdown is open: a rebuild (an instance's
		-- Changed, a filter) destroyed the row between press and release, so its Activated never came,
		-- and renderPanel closes the dropdown that had just opened. It waits for them instead.
		if drag or (enumDropdown and enumDropdown.Visible) then return rerender() end
		if current then renderPanel(true) end
	end)
end
-- A filter field kept across re-renders (re-creating it would drop the keyboard).
local filters = {}
function filterField(key, placeholder)
	local f = filters[key]
	if not (f and f.Parent == subhead) then
		-- Classic: a full-width filter box flush under the title bar, as in Studio's Explorer.
		f = field({ placeholder = placeholder, icon = "search", frame = UDim2.new(1, 0, 0, CLASSIC and 32 or 38),
			size = CLASSIC and 14 or nil, bg = CLASSIC and "bg0" or nil })
		f.Parent = subhead
		f:GetPropertyChangedSignal("Text"):Connect(function() rerender() end)
		filters[key] = f
	end
	setSubhead(CLASSIC and 32 or 46)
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

function isScript(i) return i:IsA("LuaSourceContainer") end
function openScript(i)
	if plugin then
		local ok, err = pcall(function() plugin:OpenScript(i) end)
		if not ok then say(tostring(err)) end
	else
		say("Opening scripts needs the plugin", "info")
	end
end

function explorerRow(i, depth, order, match)
	local sel = table.find(selected(), i) ~= nil
	-- Classic Explorer: flat full-width rows, 16 px class icons, the name in regular weight, blue selection.
	local r = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, CLASSIC and 34 or 40), LayoutOrder = order,
		BackgroundTransparency = 1, Parent = body },
		{ CLASSIC and padding(0, 4, 0, 4 + depth * 20) or padding(0, 4, 0, 4 + depth * 16), row(6), not CLASSIC and corner(4) or nil })
	if sel then bg(r, "wash") end
	local kids = #i:GetChildren() > 0
	local tw = make("ImageButton", { BackgroundTransparency = 1, Size = UDim2.fromOffset(24, 24), LayoutOrder = 1, Parent = r,
		Image = CLASSIC and "" or iconUrl(expanded[i] and "down" or "right"), ImageColor3 = T.dim[1], ImageTransparency = kids and 0 or 1,
		AutoButtonColor = false }, { padding(4) })
	if CLASSIC and kids then
		-- Studio's thin chevron: ">" closed, turned down when open.
		make("TextLabel", { BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Text = "\u{203A}", TextSize = 24,
			FontFace = Font.new(FONT, W.Regular), TextColor3 = T.cChevron[1], Rotation = expanded[i] and 90 or 0,
			Parent = tw })
	end
	local ic = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(CLASSIC and 16 or 18, CLASSIC and 16 or 18),
		LayoutOrder = 2, Parent = r, ResampleMode = CLASSIC and Enum.ResamplerMode.Pixelated or Enum.ResamplerMode.Default })
	classIcon(ic, i.ClassName)
	local n = text({ text = i.Name, weight = CLASSIC and W.Regular or (sel and W.Bold or W.SemiBold), size = 16, order = 3,
		color = (sel or CLASSIC) and "text" or "text2" })
	if CLASSIC and sel then n.TextColor3 = Color3.new(1, 1, 1) end
	if match then n.RichText = true; n.Text = match end
	n.Parent = r
	local fillTarget = n
	if i.Name ~= i.ClassName and not CLASSIC then
		local c = text({ text = i.ClassName, size = 13, order = 4, color = "dim" })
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
	if kids then
		-- Studio's tree opens from the strip left of the icon (the indent and the chevron), so a
		-- finger there expands or collapses without selecting. A Folder keeps it out of the row's layout.
		local left = (CLASSIC and 4 + depth * 20 or 4 + depth * 16)
		make("TextButton", { Text = "", AutoButtonColor = false, BackgroundTransparency = 1, ZIndex = 3,
			Position = UDim2.new(0, -left, 0, 0), Size = UDim2.new(0, left + 30, 1, 0),
			Parent = make("Folder", { Name = "Expander", Parent = r }) }).Activated:Connect(function()
			if tapped() then toggle() end
		end)
	end
	onTap(r, function()
		local now = os.clock()
		if lastTap.inst == i and now - lastTap.at < 0.45 then
			-- A double tap opens a script, or Insert Object for a child of this instance (the chevron
			-- is what expands a row).
			lastTap.inst = nil
			Selection:Set({ i })
			if isScript(i) then openScript(i)
			else
				objectMenu.Visible = false   -- showMenu toggles: always open it
				showMenu(objectMenu)
			end
			return
		end
		lastTap.inst, lastTap.at = i, now
		if sel then
			-- A tap on the selected row unselects it, once the double-tap window has passed without a
			-- second tap (which opens Insert Object instead).
			task.delay(0.45, function()
				if lastTap.inst == i and lastTap.at == now then
					local list = selected()
					local at = table.find(list, i)
					if at then table.remove(list, at); Selection:Set(list) end
				end
			end)
		else
			Selection:Set({ i })
		end
	end)
end

function escape(s) return (s:gsub("&", "&amp;"):gsub("<", "&lt;"):gsub(">", "&gt;")) end
function renderExplorer()
	panelTitle.Text = "Explorer"
	-- Classic Explorer's title bar is just its name (the selection strip has Focus).
	if not CLASSIC then
		iconButton("focus", { order = 1, onTap = function() setTab(nil); focusSelection() end }).Parent = panelTools
	end
	local q = filterField("explorer", CLASSIC and "Filter workspace (Ctrl+Shift+X)" or "Filter open folders")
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
	-- Empty space under the tree: a tap there unselects everything, as in Studio's Explorer.
	onTap(make("TextButton", { Text = "", AutoButtonColor = false, BackgroundTransparency = 1, LayoutOrder = order + 1,
		Size = UDim2.new(1, 0, 0, 160), Parent = body }), function()
		lastTap.inst = nil
		Selection:Set({})
	end)
end

---------------------------------------------------------------- properties
local function num(x)
	if x ~= x then return "nan" end
	if math.abs(x) == math.huge then return x > 0 and "inf" or "-inf" end
	local r = math.round(x * 1000) / 1000
	if r == math.floor(r) then return string.format("%d", r) end
	return (string.format("%.3f", r):gsub("0+$", ""))
end
function nums(...)
	local t = { ... }
	for k, v in t do t[k] = num(v) end
	return table.concat(t, ", ")
end
function enc(v)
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
function parse(s, count)
	local t = {}
	for m in string.gmatch(s, "[-+]?[%d%.]+[eE]?[-+]?%d*") do t[#t + 1] = tonumber(m) end
	if #t ~= count then error(("expected %d numbers"):format(count), 0) end
	return t
end
function dec(s, ty)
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
function classProps(class)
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

-- Opens the enum dropdown under (or, without room, over) a property's field, on its current value.
function openEnumDropdown(anchor, inst, prop, enumName)
	scrollFling = nil   -- a coasting list closes the dropdown (see RenderStepped)
	for _, c in enumDropdown:GetChildren() do if c:IsA("GuiObject") then c:Destroy() end end
	local s = math.max(scaler.Scale, 0.01)
	local items = (Enum :: any)[enumName]:GetEnumItems()
	local current = inst[prop]
	local ROW = 30
	for k, item in items do
		local on = item == current
		local b = make("TextButton", { AutoButtonColor = false, Text = item.Name, TextSize = 15, FontFace = Font.new(FONT, W.Regular),
			TextXAlignment = Enum.TextXAlignment.Left, TextColor3 = on and Color3.new(1, 1, 1) or T.cItem[1],
			BackgroundColor3 = T.cSel[1], BackgroundTransparency = on and 0 or 1, BorderSizePixel = 0,
			Size = UDim2.new(1, 0, 0, ROW), LayoutOrder = k, ZIndex = 46, Parent = enumDropdown }, { padding(0, 10) })
		onTap(b, function()
			record("Set " .. prop, function() inst[prop] = item end)
			enumDropdown.Visible = false
			rerender()
		end)
	end
	local x = (anchor.AbsolutePosition.X - root.AbsolutePosition.X) / s
	local y = (anchor.AbsolutePosition.Y - root.AbsolutePosition.Y) / s
	local w, h = anchor.AbsoluteSize.X / s, anchor.AbsoluteSize.Y / s
	local full = #items * ROW
	local below = root.AbsoluteSize.Y / s - (y + h) - 8
	local above = y - 8
	local height
	if full <= below or below >= above then
		height = math.max(math.min(full, below), math.min(full, ROW * 3))
		enumDropdown.Position = UDim2.fromOffset(x, y + h)
	else
		height = math.min(full, above)
		enumDropdown.Position = UDim2.fromOffset(x, y - height)
	end
	enumDropdown.Size = UDim2.fromOffset(w, height)
	enumDropdown.Visible = true
	-- Open on the current value, as Studio's list does.
	local index = table.find(items, current) or 1
	task.defer(function() enumDropdown.CanvasPosition = Vector2.new(0, math.max(0, (index - 3) * ROW * s)) end)
end

function propRow(i, d, order)
	local r = make("Frame", { Active = true, Size = UDim2.new(1, 0, 0, CLASSIC and 34 or 40), LayoutOrder = order, BackgroundTransparency = 1, Parent = body },
		{ padding(0, 4, 0, 18) })
	local label = text({ text = d.name, size = 14.5, weight = CLASSIC and W.Regular or W.SemiBold, color = CLASSIC and "text2" or "dim",
		frame = UDim2.new(0.42, -8, 1, 0) })
	label.Parent = r
	if CLASSIC then
		-- Classic Properties: a two-column table (TableItem #2A2A2A) with thin #222222 grid lines.
		r.BackgroundColor3, r.BackgroundTransparency = T.cTable[1], 0
		local line = make("Frame", { BorderSizePixel = 0, BackgroundColor3 = T.cGrid[1], Size = UDim2.new(1, 22, 0, 1),
			Position = UDim2.new(0, -18, 1, -1), Parent = r })
		line.ZIndex = 2
		make("Frame", { BorderSizePixel = 0, BackgroundColor3 = T.cGrid[1], Size = UDim2.new(0, 1, 1, 0),
			Position = UDim2.new(0.42, -6, 0, 0), Parent = r })
	end
	local slot = make("Frame", { Position = UDim2.fromScale(0.42, 0), Size = UDim2.new(0.58, 0, 1, 0), BackgroundTransparency = 1, Parent = r },
		{ row(8) })
	local ok, v = pcall(function() return i[d.name] end)
	if not ok then return end
	local editable = d.write and EDITABLE[d.ty or ""]
	if d.ty == "boolean" and editable then
		-- WebStudio's checkbox (accent-coloured).
		local box = make("TextButton", { AutoButtonColor = false, Text = v and "✓" or "", FontFace = Font.new(FONT, W.Bold), TextSize = 14,
			TextColor3 = T.emphText[1], Size = UDim2.fromOffset(20, 20), Parent = slot }, { corner(4) })
		box:SetAttribute("sdText", "emphText")
		if v then bg(box, "emph") else
			bg(box, "bg0")
			stroke("stroke", 1.5).Parent = box
		end
		local hit = make("TextButton", { Text = "", BackgroundTransparency = 1, Size = UDim2.fromOffset(44, 40), Position = UDim2.fromOffset(-12, -10),
			Parent = box })
		onTap(hit, function() record("Set " .. d.name, function() i[d.name] = not i[d.name] end) end)
	elseif d.ty == "EnumItem" and editable then
		-- WebStudio's select: a filled control with a chevron.
		local b = make("TextButton", { AutoButtonColor = false, Text = enc(v), FontFace = Font.new(FONT, W.SemiBold), TextSize = 15,
			TextColor3 = T.text[1], TextXAlignment = Enum.TextXAlignment.Left, TextTruncate = Enum.TextTruncate.AtEnd,
			Size = UDim2.new(1, 0, 0, 32), Parent = slot }, { corner(8), padding(0, 28, 0, 10) })
		bg(b, "btn")
		local c = icon("down", 14, "dim")
		c.AnchorPoint, c.Position, c.Parent = Vector2.new(1, 0.5), UDim2.new(1, 20, 0.5, 0), b
		onTap(b, function() openEnumDropdown(b, i, d.name, d.enum) end)
	elseif editable then
		if d.ty == "Color3" or d.ty == "BrickColor" then
			-- The swatch opens the colour picker for this very property (Color, IconTint, ...).
			local sw = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.fromOffset(20, 20),
				BackgroundColor3 = d.ty == "BrickColor" and v.Color or v, Parent = slot }, { corner(5), stroke("stroke") })
			local hit = make("TextButton", { Text = "", BackgroundTransparency = 1, Size = UDim2.fromOffset(40, 40),
				Position = UDim2.fromOffset(-10, -10), Parent = sw })
			onTap(hit, function() if openPalette then openPalette({ inst = i, prop = d.name }) end end)
		end
		-- WebStudio's value fields: plain text until touched.
		local box = field({ text = enc(v), size = 15.5, bg = "bg1", border = false, frame = UDim2.new(1, (d.ty == "Color3" or d.ty == "BrickColor") and -28 or 0, 0, 34) })
		box.FontFace = Font.new(FONT, W.SemiBold)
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
		local l = text({ text = enc(v), size = 14, mono = true, color = "dim", frame = UDim2.fromScale(1, 1) })
		make("UIPadding", { PaddingLeft = UDim.new(0, 10), Parent = l })
		l.Parent = slot
	end
end

function renderEnumPicker()
	local p = enumPicker
	panelTitle.Text = p.prop
	iconButton("close", { onTap = function() enumPicker = nil; renderPanel() end }).Parent = panelTools
	local currentValue = p.inst[p.prop]
	for k, item in (Enum :: any)[p.enum]:GetEnumItems() do
		local b = make("TextButton", { AutoButtonColor = false, Text = item.Name, FontFace = Font.new(FONT, item == currentValue and W.Bold or W.SemiBold),
			TextSize = 16.5, TextColor3 = T[item == currentValue and "text" or "text2"][1], TextXAlignment = Enum.TextXAlignment.Left,
			Size = UDim2.new(1, 0, 0, 44), LayoutOrder = k, BackgroundTransparency = 1, Parent = body }, { corner(8), padding(0, 14) })
		if item == currentValue then bg(b, "wash") end
		onTap(b, function()
			record("Set " .. p.prop, function() p.inst[p.prop] = item end)
			enumPicker = nil
			renderPanel()
		end)
	end
end

function renderProperties()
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
	text({ text = i.Name, weight = W.Bold, size = 17.5, color = "text", frame = UDim2.new(1, 0, 0, 22) }).Parent = words
	local sub = text({ text = i.ClassName .. "  " .. i:GetFullName(), size = 12.5, mono = true, color = "dim", frame = UDim2.new(1, 0, 0, 16) })
	sub.LayoutOrder, sub.Parent = 1, words
	local f = filters.properties
	if not (f and f.Parent == subhead) then
		f = field({ placeholder = "Filter properties", icon = "search", frame = UDim2.new(1, 0, 0, 38) })
		f.Position, f.Parent = UDim2.fromOffset(0, CLASSIC and 46 or 48), subhead
		f:GetPropertyChangedSignal("Text"):Connect(function() rerender() end)
		filters.properties = f
	end
	setSubhead(94)
	local q = f.Text:lower()

	watch(i.Changed, function()
		local focused = UIS:GetFocusedTextBox()
		if focused and focused:IsDescendantOf(panel) then return end
		-- Dragging a part changes several properties at once. A full row rebuild at 8 Hz stalls
		-- the main thread during the primary edit gesture; update at most 4 Hz and never while a
		-- button is down (the next change catches up).
		if #UIS:GetMouseButtonsPressed() > 0 then return end
		if os.clock() - (_G.__sdPropRenderAt or 0) < 0.25 then return end
		_G.__sdPropRenderAt = os.clock()
		rerender()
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
		local h = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, CLASSIC and 32 or 40), LayoutOrder = order,
			BackgroundTransparency = 1, Parent = body })
		edge(h, "top", CLASSIC and "stroke" or "strokeMuted")
		if CLASSIC then bg(h, "bg2") end -- CategoryItem #353535
		local hrow = make("Frame", { BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Parent = h }, { padding(0, 8, 0, 6), row(6) })
		icon(shut and "right" or "down", 14, "dim").Parent = hrow
		text({ text = cat, weight = W.Bold, size = 15, color = "text", order = 1 }).Parent = hrow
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

---------------------------------------------------------------- studio settings (File > Studio Settings)
-- settings().Studio, .Rendering, .Physics... in the Properties rows (propRow: toggles, enum dropdowns,
-- swatches, text boxes). A global table, not locals: the top level is at Luau's 200-local limit.
-- The "settings" panel: a list of sections, then one section's properties; the title's close goes back.
studioSettings = { section = nil, back = nil, cache = {}, shut = {},
	ORDER = { "Studio", "Rendering", "Physics", "Network", "Diagnostics", "Game", "Lua", "Task" } }
function studioSettings.sections()
	local list, seen = {}, {}
	local okRoot, root = pcall(settings)
	if not okRoot or not root then return list end
	local function add(sec)
		if typeof(sec) == "Instance" and not seen[sec] then seen[sec] = true; table.insert(list, sec) end
	end
	for _, name in studioSettings.ORDER do
		local ok, sec = pcall(function() return root[name] end)
		if ok then add(sec) end
	end
	local ok, kids = pcall(function() return root:GetChildren() end)
	if ok then
		local rest = {}
		for _, sec in kids do if not seen[sec] then table.insert(rest, sec) end end
		table.sort(rest, function(a, b) return a.Name < b.Name end)
		for _, sec in rest do add(sec) end
	end
	return list
end
-- One section's rows, in propRow's shape: what the plugin can read (Instance's own ones left out).
function studioSettings.props(inst)
	local cache = studioSettings.cache
	if cache[inst] then return cache[inst] end
	local list, base = {}, {}
	pcall(function() for _, d in ReflectionService:GetPropertiesOfClass("Instance") do base[d.Name] = true end end)
	base.Name, base.Parent, base.ClassName, base.Archivable = true, true, true, true
	local ok, all = pcall(function() return ReflectionService:GetPropertiesOfClass(inst.ClassName) end)
	if not (ok and all) then
		-- ReflectionService lists nothing for Studio, RenderSettings, PhysicsSettings and DebugSettings,
		-- though their properties can be read and set: use the list the helper has from the API dump.
		if not studioSettings.api then
			local got, api = pcall(function()
				return game:GetService("HttpService"):JSONDecode(game:GetService("HttpService")
					:GetAsync("http://127.0.0.1:8791/settings/api", true))
			end)
			if got and type(api) == "table" then studioSettings.api = api end   -- else asked again next time
		end
		local known = (studioSettings.api or {})[inst.ClassName]
		if type(known) == "table" then
			for _, d in known do
				if not base[d.name] and pcall(function() return inst[d.name] end) then
					table.insert(list, { name = d.name, cat = d.cat or "General", ty = d.ty, enum = d.enum, write = d.write == true })
				end
			end
			table.sort(list, function(a, b) return a.name < b.name end)
		end
	elseif ok and all then
		for _, d in all do
			local permits, display, ty = d.Permits or {}, d.Display or {}, d.Type or {}
			if not base[d.Name] and display.DeprecationMessage == nil and pcall(function() return inst[d.Name] end) then
				table.insert(list, { name = d.Name, cat = display.Category or "General", ty = ty.ScriptType, enum = ty.EnumType,
					write = permits.Write ~= nil and (ty.ScriptType ~= "EnumItem" or ty.EnumType ~= nil) })
			end
		end
		table.sort(list, function(a, b) return a.name < b.name end)
	end
	if #list > 0 then cache[inst] = list end
	return list
end
function studioSettings.open()
	if current ~= "settings" then studioSettings.back = current end
	studioSettings.section = nil
	setTab("settings")
end
function studioSettings.close()
	local back = studioSettings.back
	studioSettings.back, studioSettings.section = nil, nil
	setTab(back or "view")
end
function studioSettings.render()
	local s = studioSettings
	local inst = s.section
	if not inst then
		panelTitle.Text = "Studio Settings"
		iconButton("close", { onTap = s.close }).Parent = panelTools
		local order = 0
		for _, sec in s.sections() do
			local count = #s.props(sec)
			if count > 0 then
				order += 1
				local r = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, CLASSIC and 34 or 44),
					LayoutOrder = order, BackgroundTransparency = 1, Parent = body })
				-- The line goes on the button and the texts in a frame of their own: inside the row layout the
				-- line counted as its first item and pushed the name and count off the row (empty rows).
				edge(r, "bottom", CLASSIC and "stroke" or "strokeMuted")
				if CLASSIC then bg(r, "bg2") end
				local line = make("Frame", { BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Parent = r },
					{ padding(0, 10, 0, 14), row(8) })
				local name = text({ text = sec.Name, weight = CLASSIC and W.Regular or W.SemiBold, size = 16, color = "text", order = 1 })
				name.Parent = line
				fill().Parent = name
				text({ text = count .. (count == 1 and " setting" or " settings"), size = 13, color = "dim", order = 2 }).Parent = line
				local chevron = icon("right", 14, "dim")
				chevron.LayoutOrder, chevron.Parent = 3, line
				onTap(r, function()
					s.section = sec
					body.CanvasPosition = Vector2.zero
					renderPanel()
				end)
			end
		end
		if order == 0 then
			local l = text({ text = "Studio's settings can't be read from the plugin.", color = "dim", frame = UDim2.new(1, 0, 0, 44) })
			padding(0, 8, 0, 8).Parent = l
			l.Parent = body
		end
		return
	end
	panelTitle.Text = inst.Name
	iconButton("close", { onTap = function()
		s.section = nil
		body.CanvasPosition = Vector2.zero
		renderPanel()
	end }).Parent = panelTools
	local q = filterField("settings", "Filter settings")
	watch(inst.Changed, function()
		local focused = UIS:GetFocusedTextBox()
		if not (focused and focused:IsDescendantOf(panel)) then rerender() end
	end)
	local groups, cats = {}, {}
	for _, d in s.props(inst) do
		if q == "" or d.name:lower():find(q, 1, true) then
			if not groups[d.cat] then groups[d.cat] = {}; table.insert(cats, d.cat) end
			table.insert(groups[d.cat], d)
		end
	end
	table.sort(cats)
	local order = 0
	for _, cat in cats do
		order += 1
		local shut = s.shut[cat] and q == ""
		local h = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, CLASSIC and 32 or 40), LayoutOrder = order,
			BackgroundTransparency = 1, Parent = body })
		edge(h, "top", CLASSIC and "stroke" or "strokeMuted")
		if CLASSIC then bg(h, "bg2") end
		local hrow = make("Frame", { BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Parent = h }, { padding(0, 8, 0, 6), row(6) })
		icon(shut and "right" or "down", 14, "dim").Parent = hrow
		text({ text = cat, weight = W.Bold, size = 15, color = "text", order = 1 }).Parent = hrow
		onTap(h, function() s.shut[cat] = not s.shut[cat] or nil; rerender() end)
		if not shut then
			for _, d in groups[cat] do
				order += 1
				propRow(inst, d, order)   -- reads and writes are pcall'd there (record)
			end
		end
	end
	if order == 0 then
		text({ text = q ~= "" and "No settings match." or "Nothing here can be read.", color = "dim", frame = UDim2.new(1, 0, 0, 44) }).Parent = body
	end
end

---------------------------------------------------------------- output (WebStudio's log: muted text, coloured errors)
local logLines = {} -- { text, kind } (Studio's history first, then what comes in while the plugin runs)
local LOG_MAX = 300
function logKind(t)
	if t == Enum.MessageType.MessageError then return "alert" end
	if t == Enum.MessageType.MessageWarning then return "warning" end
	if t == Enum.MessageType.MessageInfo then return "link" end
	return "text2"
end
pcall(function()
	local history = LogService:GetLogHistory()
	for index = math.max(1, #history - LOG_MAX + 1), #history do
		local m = history[index]
		table.insert(logLines, { m.message, logKind(m.messageType) })
	end
end)
function renderOutput()
	panelTitle.Text = "Output"
	iconButton("close", { onTap = function() table.clear(logLines); rerender() end }).Parent = panelTools
	local first = math.max(1, #logLines - LOG_MAX + 1)
	for k = first, #logLines do
		local line = logLines[k]
		local l = text({ text = line[1], size = 13, mono = true, color = line[2], frame = UDim2.new(1, 0, 0, 0) })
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
	if current == "output" and os.clock() - (_G.__sdOutputRenderAt or 0) > 0.25 then
		_G.__sdOutputRenderAt = os.clock()
		rerender()
	end
end)

---------------------------------------------------------------- navigation (WebStudio's bottom bar; a rail in landscape)
local TABS = { { "view", "View" }, { "explorer", "Explorer" }, { "properties", "Properties" }, { "output", "Output" } }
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
	local l = text({ text = t[2], size = 12.5, weight = W.Bold, color = "dim", align = Enum.TextXAlignment.Center, frame = UDim2.new(1, 0, 0, 16) })
	l.AnchorPoint, l.Position, l.Parent = Vector2.new(0.5, 0), UDim2.new(0.5, 0, 0, 39), b
	tabButtons[t[1]] = { button = b, pill = pill, img = img, label = l }
end
function drawTabs(name)
	for n, t in tabButtons do
		local isOn = n == name
		setOn(t.pill, isOn, "btn")
		t.img.ImageColor3 = (isOn and T.text or T.dim)[1]
		t.label.TextColor3 = (isOn and T.text or T.dim)[1]
	end
end

---------------------------------------------------------------- tabs
function renderPanel(again)
	-- A dropdown belongs to a row that is about to be rebuilt.
	if enumDropdown then enumDropdown.Visible = false end
	-- Rebuilding the same tab (a checkbox toggled, a value changed) keeps the list where it was: while
	-- the rows are rebuilt the list is briefly empty, which reset it to the top.
	local keep = again and body.CanvasPosition or nil
	clearPanel(again)
	if current == "explorer" then renderExplorer()
	elseif current == "properties" then renderProperties()
	elseif current == "settings" then studioSettings.render()
	elseif current == "output" then renderOutput()
	end
	if keep then
		body.CanvasPosition = keep
		task.defer(function() body.CanvasPosition = keep end)   -- once the list has its height back
	end
end
local drawSelection -- forward
local snapBox -- forward: Studio's Snap to Grid box (set with the selection chip)
local SNAP_H = 40 -- its strip's height
function setTab(name)
	if name == "view" then name = nil end
	local changed = name ~= current
	current = name
	-- The selection and Snap to Grid strips belong to the View tab. They only updated on a
	-- selection change, so switching to a panel left them over its title bar.
	if drawSelection then drawSelection() end
	enumPicker = nil
	drawTabs(name or "view")
	panel.Visible = name ~= nil
	cameraDrag = nil
	cameraSurface.Visible = appMobile and name == nil and currentTool == nil and not testing and not handlesUp
	stick.Visible = appMobile and name == nil and not testing
	releaseStick()
	-- the View tab's own controls only show on the View tab (WebStudio shows the panels instead of the view)
	camPad.Visible = name == nil
	toolPill.Visible = name == nil and not appMobile   -- mobile: the app's tool strip replaces it
	if changed then
		body.CanvasPosition = Vector2.zero
		clearPanel(false)
	end
	renderPanel(not changed)
	drawSelection()
	if relayout then relayout() end
end

-- Places everything for the current size: portrait has the navigation bar along the bottom, landscape a
-- rail on the left; a panel takes the whole area between the bars (at most 480 dp wide in landscape, so
-- the 3D view stays in sight beside it).
function relayout()
	local size = gui.AbsoluteSize / scaler.Scale
	local w, h = size.X, size.Y
	local left, bottom
	if landscape then
		nav.Position, nav.Size = UDim2.fromOffset(0, 0), UDim2.new(0, RAIL, 1, 0)
		navList.FillDirection = Enum.FillDirection.Vertical
		navEdge.AnchorPoint, navEdge.Position, navEdge.Size = Vector2.new(1, 0), UDim2.fromScale(1, 0), UDim2.new(0, 1, 1, 0)
		left, bottom = appMobile and 0 or RAIL, h
	else
		nav.Position, nav.Size = UDim2.new(0, 0, 1, -BAR), UDim2.new(1, 0, 0, BAR)
		navList.FillDirection = Enum.FillDirection.Horizontal
		navEdge.AnchorPoint, navEdge.Position, navEdge.Size = Vector2.zero, UDim2.fromScale(0, 0), UDim2.new(1, 0, 0, 1)
		left, bottom = 0, h - (appMobile and 0 or BAR)
	end
	for _, t in tabButtons do
		t.button.Size = landscape and UDim2.fromOffset(RAIL, 64) or UDim2.new(1 / #TABS, 0, 1, 0)
	end
	topBarFrame.Position = UDim2.fromOffset(left, 0)
	topBarFrame.Size = UDim2.new(1, -left, 0, TOP)
	local top = appMobile and 0 or TOP
	panel.Position = UDim2.fromOffset(left, top)
	local pw = landscape and math.min(w - left, 480) or w - left
	panel.Size = UDim2.fromOffset(pw, bottom - top)
	panelEdge.Visible = landscape and pw < w - left
	stick.Visible = appMobile and current == nil and not testing
	stick.Position = UDim2.fromOffset(left + 16, bottom - 16 - 88)
	cameraSurface.Position = UDim2.fromOffset(left, top)
	cameraSurface.Size = UDim2.fromOffset(w - left, math.max(0, bottom - top))
	cameraSurface.Visible = appMobile and current == nil and currentTool == nil and not testing and not handlesUp
	-- View controls live in the top bar; keep the remaining overlays limited to selection feedback and toast.
	toolPill.AnchorPoint, toolPill.Position = Vector2.zero, UDim2.fromOffset(0, 0)
	-- Top left, not over the thumbstick: the selection's name and its Duplicate/Delete actions.
	-- Mobile mode: flush under the app's own bar (y = 0), like a ribbon dropdown, not floating below it.
	local fileTop = appMobile and top + appTopCover or top + 16   -- (below the app's document tabs)
	-- No taller than the room under it (landscape), so its last rows can be scrolled to.
	fileMenu.Size = UDim2.fromOffset(248, math.clamp(bottom - fileTop - 8, 120, 420))
	local selectionTop = fileMenu.Visible and fileTop + fileMenu.Size.Y.Offset + 8 or top + 24
	-- Classic: the Snap to Grid strip flush under the bar, the selection strip flush under that, both
	-- the view's full width (the File menu drops over them).
	if CLASSIC then
		local y = top
		if snapBox and snapBox.Visible then
			snapBox.Position, snapBox.Size = UDim2.fromOffset(left, y), UDim2.fromOffset(w - left, SNAP_H)
			y += SNAP_H
		end
		chip.Position, chip.Size = UDim2.fromOffset(left, y), UDim2.fromOffset(w - left, 40)
	else
		if snapBox and snapBox.Visible then
			snapBox.Position = UDim2.fromOffset(left + 12, selectionTop)
			selectionTop += snapBox.Size.Y.Offset + 8
		end
		chip.Position = UDim2.fromOffset(left + 12, selectionTop)
	end
	camList.FillDirection = Enum.FillDirection.Horizontal
	camPad.AutomaticSize, camPad.AnchorPoint, camPad.Position = Enum.AutomaticSize.X, Vector2.zero, UDim2.fromOffset(0, 0)
	camPad.Visible = not appMobile and current == nil
	fileMenu.Position = UDim2.fromOffset(left + 2.5, fileTop)
	colorMenu.Position = UDim2.fromOffset(math.max(left + 8, w - 230), TOP + 8)
	insertMenu.Position = UDim2.fromOffset(math.max(left + 8, w - 236), TOP + 8)
	modeMenu.Position = UDim2.fromOffset(math.max(left + 8, w - 146), TOP + 8)
	toast.Position = UDim2.new(0, left + (w - left) / 2, 0, bottom - 80)
end

---------------------------------------------------------------- selection
-- Studio's classic "Snap to Grid" box (Model tab): Rotate and Move increments, each with a checkbox
-- (unchecked = free rotation / free move). DraggerService holds what Studio's draggers use.
local Dragger = game:GetService("DraggerService")
local ROTATE_STEPS = { 1, 5, 10, 15, 22.5, 30, 45, 90 }
local MOVE_STEPS = { 0.01, 0.05, 0.1, 0.125, 0.2, 0.25, 0.5, 1, 2, 4, 5, 8, 10 }
-- A strip flush under the top bar (relayout): Rotate and Move side by side, the group's caption below,
-- like the ribbon's Snap to Grid group.
-- One row to save height: the group's name on the left, Rotate and Move pushed to the right.
snapBox = make("Frame", { Name = "SnapToGrid", Visible = false, Active = true, ZIndex = 30, Size = UDim2.new(1, 0, 0, SNAP_H),
	Parent = root }, { padding(0, 8, 0, 10), row(10) })
bg(snapBox, "bg1")
stroke("stroke").Parent = snapBox
local snapRows = make("Frame", { BackgroundTransparency = 1, Size = UDim2.fromOffset(0, 30), AutomaticSize = Enum.AutomaticSize.X,
	LayoutOrder = 2, ZIndex = 31, Parent = snapBox }, { row(8, Enum.HorizontalAlignment.Right) })
function nice(v)
	return (string.format("%.3f", v):gsub("0+$", ""):gsub("%.$", ""))
end
function snapRow(order, label, enabledProp, valueProp, unit, steps)
	local r = make("Frame", { BackgroundTransparency = 1, Size = UDim2.fromOffset(0, 28), AutomaticSize = Enum.AutomaticSize.X,
		LayoutOrder = order, ZIndex = 31, Parent = snapRows }, { row(4) })
	local check = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.fromOffset(18, 18), ZIndex = 32, Parent = r },
		{ corner(2) })
	bg(check, "bg0")
	make("UIStroke", { ApplyStrokeMode = Enum.ApplyStrokeMode.Border, Color = T.cGrid[1], Parent = check })
	local mark = make("TextLabel", { BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Text = "✓", TextSize = 15, ZIndex = 33,
		FontFace = Font.new(FONT, W.Bold), TextColor3 = T.cMarker[1], Parent = check })
	local name = text({ text = label, size = 14.5, color = "text", order = 2, frame = UDim2.fromOffset(40, 28) })
	name.ZIndex, name.Parent = 32, r
	local value = field({ text = "", size = 13.5, frame = UDim2.fromOffset(66, 26), order = 3 })
	local pad = value:FindFirstChildWhichIsA("UIPadding")
	if pad then pad.PaddingLeft, pad.PaddingRight = UDim.new(0, 4), UDim.new(0, 2) end
	value.ZIndex, value.Parent = 32, r
	local arrows = make("Frame", { BackgroundTransparency = 1, Size = UDim2.fromOffset(18, 26), LayoutOrder = 4, ZIndex = 32,
		Parent = r }, { column(0) })
	local function draw()
		local on, v = Dragger[enabledProp], Dragger[valueProp]
		mark.Visible = on
		value.Text = nice(v) .. unit
		value.TextColor3 = (on and T.text or T.dim)[1]
	end
	local function set(v)
		if v and v == v and v > 0 then pcall(function() Dragger[valueProp] = v end) end
		draw()
	end
	local function step(dir)
		local v, pick = Dragger[valueProp], nil
		if dir > 0 then
			for _, s in steps do if s > v + 1e-6 then pick = s; break end end
		else
			for k = #steps, 1, -1 do if steps[k] < v - 1e-6 then pick = steps[k]; break end end
		end
		set(pick or v)
	end
	for k, glyph in { "▲", "▼" } do
		local b = make("TextButton", { AutoButtonColor = false, Text = glyph, TextSize = 9, Size = UDim2.fromOffset(18, 13),
			LayoutOrder = k, ZIndex = 33, FontFace = Font.new(FONT, W.Regular), TextColor3 = T.text2[1], Parent = arrows })
		bg(b, "bg3")
		onTap(b, function() step(k == 1 and 1 or -1) end)
	end
	onTap(check, function()
		pcall(function() Dragger[enabledProp] = not Dragger[enabledProp] end)
		draw()
	end)
	value.FocusLost:Connect(function() set(tonumber((value.Text:gsub("[^%d%.]", "")))) end)
	on(Dragger:GetPropertyChangedSignal(enabledProp), draw)
	on(Dragger:GetPropertyChangedSignal(valueProp), draw)
	draw()
end
snapRow(1, "Rotate", "AngleSnapEnabled", "AngleSnapIncrement", " °", ROTATE_STEPS)
snapRow(2, "Move", "LinearSnapEnabled", "LinearSnapIncrement", " studs", MOVE_STEPS)
-- On two short lines, as the ribbon's group captions wrap when space is tight.
local snapCaption = text({ text = "Snap to\nGrid", size = 12.5, color = "text2", frame = UDim2.fromOffset(46, 34) })
snapCaption.TextWrapped, snapCaption.LineHeight, snapCaption.TextTruncate = true, 0.95, Enum.TextTruncate.None
snapCaption.LayoutOrder, snapCaption.ZIndex, snapCaption.Parent = 1, 31, snapBox
fill().Parent = snapCaption -- takes the room left, pushing the options right

function drawSelection()
	local list = selected()
	chip.Visible = #list > 0 and current == nil
	-- The Color menu belongs to the selection: it goes when the selection does.
	if #list == 0 then paletteMenu.Visible = false end
	-- The increments matter while a part or model is selected on the View tab, as in Studio's Model tab.
	local pv = false
	for _, i in list do if i:IsA("PVInstance") then pv = true; break end end
	local wasSnap = snapBox.Visible
	snapBox.Visible = pv and appMobile and current == nil and not testing
	if wasSnap ~= snapBox.Visible and relayout then relayout() end
	if #list > 0 then
		local i = list[1]
		chipName.Text = #list == 1 and i.Name or (#list .. " selected")
		classIcon(chipIcon, i.ClassName)
	end
end
-- Android's keyboard for the layout's text boxes (properties, filters, Snap to Grid): Studio only sees
-- the X display, so the app shows the phone's keyboard when one takes focus and hides it after.
do
	local http = game:GetService("HttpService")
	local function keyboard(show)
		task.spawn(pcall, function()
			http:GetAsync("http://127.0.0.1:8791/keyboard/" .. (show and "show" or "hide"), true)
		end)
	end
	on(UIS.TextBoxFocused, function(box)
		if shownWidget and box:IsDescendantOf(shownWidget) then
			if appMobile then keyboard(true) end
			return
		end
		if not box:IsDescendantOf(gui) then return end
		-- Fields focus only from a tap (field's TapToEdit cover). A focus that still arrives mid-scroll
		-- or while a list coasts is let go without asking for the keyboard.
		if not tapped() or scrollFling then
			task.defer(function() if box:IsFocused() then box:ReleaseFocus() end end)
			return
		end
		if appMobile then keyboard(true) end
	end)
	on(UIS.TextBoxFocusReleased, function(box)
		if appMobile and (box:IsDescendantOf(gui) or (shownWidget and box:IsDescendantOf(shownWidget))) then keyboard(false) end
	end)
end
on(Selection.SelectionChanged, function()
	drawSelection()
	if current == "explorer" or current == "properties" then
		enumPicker = nil
		rerender()
	end
end)
on(gui:GetPropertyChangedSignal("AbsoluteSize"), rescale)

---------------------------------------------------------------- mount / unmount
function unmount()
	alive = false
	for _, c in conns do c:Disconnect() end
	table.clear(conns)
	for _, c in panelConns do c:Disconnect() end
	gui:Destroy()
	_G.__sdTouch = nil
end
_G.__sdTouch = unmount
-- The plugin object for the app's MCP side (plugin components such as the Tools list need it).
_G.__sdPlugin = plugin

function mount()
	gui.Parent = CoreGui
	-- Cloud edit / Team Create can leave Studio's loading ScreenGui over the viewport after the
	-- place has loaded. Hide only loading/splash/intro GUIs, never the touch layout itself.
	-- Never in a play test: those are the game's own loading screens.
	if not PLAY_DM then task.spawn(function()
		for _ = 1, 20 do
			for _, root in ipairs({CoreGui, game:GetService("ReplicatedFirst"), game:GetService("StarterGui")}) do
				for _, obj in ipairs(root:GetDescendants()) do
					if obj:IsA("ScreenGui") and obj ~= gui then
						local n = obj.Name:lower()
						if n:find("load") or n:find("splash") or n:find("intro") then
							obj.Enabled = false
						end
					end
				end
			end
			task.wait(0.5)
		end
	end) end
	rescale()
	setTab(current or "view")
	drawPlay()
	for n, b in toolButtons do setOn(b, n == currentTool, "padLine") end
	-- The app keeps its loading cover until this reaches the screen: the 3D view exists a few seconds
	-- before the touch layout is drawn, and Studio's desktop UI must not flash in between.
	-- (Not from a test's DMs: the helper reads "ui" as the editor being back.)
	task.delay(0.3, function()
		if gui.Parent and not PLAY_DM then print("[StudioDroid] ui") end
	end)
end

if plugin and PLAY_DM then
	-- Other plugins' docked panels (Tool Grip Editor) reopen in a play test too and squeeze the view:
	-- hidden here as in the editor's mobile mode (the editor's instance brings them back after).
	pcall(function()
		local service = game:GetService("PluginGuiService")
		local function hide(g)
			if g:IsA("DockWidgetPluginGui") and g.Enabled then pcall(function() g.Enabled = false end) end
		end
		for _, g in service:GetChildren() do
			hide(g)
			if g:IsA("DockWidgetPluginGui") then on(g:GetPropertyChangedSignal("Enabled"), function() hide(g) end) end
		end
		on(service.ChildAdded, function(g)
			hide(g)
			if g:IsA("DockWidgetPluginGui") then on(g:GetPropertyChangedSignal("Enabled"), function() hide(g) end) end
		end)
	end)
	-- A play client cannot make HTTP requests, so the app drives this side of the test over MCP
	-- (controlbridge.PANEL): "mobile W H [DW DH]" sizes it, "showui"/"hideui" follow the app's
	-- Tools button, "tab:<name>" and "tool:<name>" are the app's tabs and transform tools.
	plugin.Unloading:Connect(unmount)
	_G.__sdPlay = function(cmd)
		cmd = tostring(cmd)
		local w, h = cmd:match("^mobile (%d+) (%d+)")
		if w then
			local dw, dh = cmd:match("^mobile %d+ %d+ (%d+) (%d+)")
			appMobile, appArea = true, Vector2.new(tonumber(w), tonumber(h))
			displayArea = dw and Vector2.new(tonumber(dw), tonumber(dh)) or nil
			if gui.Parent then rescale() end
			return "ok"
		end
		if cmd == "hideui" then
			gui.Enabled = false
			if currentTool then selectTool("none") end
			return "ok"
		end
		appMobile = true
		if not gui.Parent then mount() end
		gui.Enabled = true
		topBarFrame.Visible, nav.Visible = false, false
		if cmd:sub(1, 4) == "tab:" then setTab(cmd:sub(5))
		elseif cmd:sub(1, 5) == "tool:" then selectTool(cmd:sub(6), true)
		elseif cmd ~= "showui" then return "unknown" end
		return "ok"
	end
elseif plugin then
	local toolbar = plugin:CreateToolbar("Void Studio")
	local toggle = toolbar:CreateButton("Touch UI", "Touch layout for phones (on by itself in the app's mobile mode)",
		"rbxasset://studio_svg_textures/Shared/WidgetIcons/Dark/Standard/Explorer@2x.png")
	toggle.ClickableWhenViewportHidden = true
	-- Shown in mobile mode, and wherever the button turned it on (remembered).
	local wanted = plugin:GetSetting("enabled") == true
	-- Mobile mode is the 3D view alone: other plugins' docked panels (Tool Grip Editor opens itself
	-- at every start) would take the view's width and squeeze the phone's picture. They are hidden
	-- while in mobile mode, also when they reopen, and the ones hidden here come back in desktop mode.
	local hiddenWidgets = setmetatable({}, { __mode = "k" })
	-- A panel opened from the app's Plugins ribbon (it says "pluginpress" first) stays open: the app shows it
	-- as its own screen (studiomenu.dll finds where Studio docked it by its title), one at a time.
	local allowWidgetsUntil = 0
	-- A shown panel's UI larger, as the app shows Explorer and Properties larger: a UIScale in the panel itself
	-- (one under a LayerCollector scales what is sized in pixels, while what fills the panel still just fills
	-- it), so Archimedes' buttons and text are big enough to tap. The app floats a panel that asked for a size
	-- that much larger (MobileOverlay.PLUGIN_UI_SCALE). Not added to a panel that has its own UIScale.
	local PLUGIN_UI_SCALE = 1.5
	local scaledGuis = setmetatable({}, { __mode = "k" })   -- plugins' ScreenGuis scaled (below)
	-- A plugin that sizes its UI from what it measures (AbsoluteContentSize, as Archimedes' Roact components do)
	-- would be scaled twice (the measure is already scaled), its sections stretched past the panel. Once it has
	-- laid itself out, its UIScale is taken off for a moment: sizes that shrink back by the scale mean it measures
	-- itself, and its UI is left as it is from then on (that plugin's, for the session); otherwise the UIScale goes
	-- back on.
	local unscalable = {}
	local function offsets(g)
		local sizes = {}
		local n = 0
		for _, d in g:GetDescendants() do
			if d:IsA("GuiObject") then
				sizes[d] = d.Size
				if d:IsA("ScrollingFrame") then sizes[{ d }] = d.CanvasSize end
				n += 1
				if n > 3000 then break end
			end
		end
		return sizes
	end
	local function grewByScale(before)   -- BEFORE: the sizes unscaled, compared with now (scaled)
		local function grew(a, b)
			return math.abs(a) >= 8 and math.abs(b - a * PLUGIN_UI_SCALE) <= math.max(3, math.abs(a) * 0.08)
		end
		for d, size in before do
			local now
			if typeof(d) == "table" then
				local ok, v = pcall(function() return d[1].CanvasSize end)
				now = ok and v or nil
			else
				local ok, v = pcall(function() return d.Size end)
				now = ok and v or nil
			end
			if now and now ~= size and (grew(size.X.Offset, now.X.Offset) or grew(size.Y.Offset, now.Y.Offset)) then
				return true
			end
		end
		return false
	end
	-- DONE runs once the panel's UI has its final size (the app shows the panel then: it waits off screen, kept
	-- there by studiomenu.dll, so it is seen once, not shrinking and growing again while it is checked).
	local function scaleWidget(g, on, done)
		local finished = false
		local function finish()
			if not finished then
				finished = true
				if done then done() end
			end
		end
		local ok = pcall(function()
			local mine = g:FindFirstChild("StudioDroidScale")
			if not on then
				if mine then mine:Destroy() end
				return finish()
			end
			if mine or unscalable[g.Name] then return finish() end
			for _, c in g:GetChildren() do
				if c:IsA("UIScale") then return finish() end
			end
			local u = Instance.new("UIScale")
			u.Name = "StudioDroidScale"
			u.Scale = PLUGIN_UI_SCALE
			u.Archivable = false
			u.Parent = g
			task.delay(0.35, function()
				if u.Parent ~= g then return finish() end
				u.Parent = nil
				task.wait(0.2)
				local unscaled = offsets(g)
				u.Parent = g
				task.wait(0.25)
				if u.Parent == g and grewByScale(unscaled) then
					unscalable[g.Name] = true
					u:Destroy()
					print("[StudioDroid] plugin UI kept at its size (it measures itself): " .. g.Name)
				end
				finish()
			end)
		end)
		if not ok then finish() end
	end
	local function showWidget(g)
		if shownWidget and shownWidget ~= g then
			local old = shownWidget
			pcall(function() old.Enabled = false end)
		end
		shownWidget = g
		allowWidgetsUntil = 0
		-- Where Studio showed it for a moment before it was taken off screen: the 3D view drawn again there.
		redrawView()
		scaleWidget(g, true, function()
			if shownWidget ~= g then return end
			local title = g.Title ~= "" and g.Title or g.Name
			print("[StudioDroid] pluginui " .. title:gsub("[\r\n]", " "))
		end)
	end
	local function hideWidget(g)
		if appMobile and g:IsA("DockWidgetPluginGui") and g.Enabled and g ~= shownWidget then
			if os.clock() < allowWidgetsUntil then showWidget(g) return end
			hiddenWidgets[g] = true
			pcall(function() g.Enabled = false end)
		end
	end
	local function watchWidget(g)
		if not g:IsA("DockWidgetPluginGui") then return end
		on(g:GetPropertyChangedSignal("Enabled"), function()
			if g == shownWidget and not g.Enabled then
				shownWidget = nil
				print("[StudioDroid] pluginui0")
			end
			hideWidget(g)
		end)
		hideWidget(g)
	end
	-- (30 s: a big plugin, Moon Animator, builds its window for longer than that under FEX on a phone; with 8 its
	-- window was hidden the moment it came.)
	allowPluginWidgets = function() allowWidgetsUntil = os.clock() + 30 end
	local function syncWidgets()
		local ok, guis = pcall(function() return game:GetService("PluginGuiService"):GetChildren() end)
		if not ok then return end
		for _, g in guis do
			if not appMobile and g:IsA("DockWidgetPluginGui") then scaleWidget(g, false) end
			if not appMobile then
				for s in scaledGuis do scaleWidget(s, false) end
				table.clear(scaledGuis)
			end
			if appMobile then hideWidget(g)
			elseif hiddenWidgets[g] then
				hiddenWidgets[g] = nil
				pcall(function() g.Enabled = true end)
			end
		end
	end
	pcall(function()
		local service = game:GetService("PluginGuiService")
		for _, g in service:GetChildren() do watchWidget(g) end
		on(service.ChildAdded, watchWidget)
	end)
	-- A plugin that draws its window in the 3D view instead (Archimedes: a ScreenGui in CoreGui) gets the same
	-- larger UI: a ScreenGui added to CoreGui while a pressed plugin may open its UI is that plugin's (Studio's
	-- own are there from the start).
	pcall(function()
		on(game:GetService("CoreGui").ChildAdded, function(g)
			if appMobile and os.clock() < allowWidgetsUntil and g:IsA("ScreenGui") and g ~= gui then
				scaledGuis[g] = true
				scaleWidget(g, true)
			end
		end)
	end)
	local function update()
		syncWidgets()
		local show = wanted or fullScreen()
		toggle:SetActive(show)
		if show and not gui.Parent then mount()
		elseif not show and gui.Parent then
			gui.Parent = nil
			print("[StudioDroid] ui0")
		end
		-- The app draws the bars around the picture in mobile mode (Studio's tabs and transform tools), so
		-- this layout keeps only its panels and the View overlays.
		gui.Enabled = true
		topBarFrame.Visible = not appMobile
		nav.Visible = not appMobile
		if gui.Parent then rescale() end
		enableEditorTouch()
	end
	toggle.Click:Connect(function()
		wanted = not gui.Parent
		plugin:SetSetting("enabled", wanted)
		update()
	end)
	on(workspace.CurrentCamera:GetPropertyChangedSignal("ViewportSize"), update)
	_G.__sdTouch = function() wanted = false; update() end
	plugin.Unloading:Connect(unmount)
	task.spawn(function()
		local http = game:GetService("HttpService")
		local warned = false
		while alive do
			local ok, result = pcall(function() return http:GetAsync("http://127.0.0.1:8791/mode", true) end)
			if not alive then break end
			if ok then
				local mobile = string.match(result, "^mobile %d+ %d+") ~= nil
				local w, h = string.match(result, "^mobile (%d+) (%d+)")
				local dw, dh = string.match(result, "^mobile %d+ %d+ (%d+) (%d+)")
				local display = dw and Vector2.new(tonumber(dw), tonumber(dh)) or nil
				local cover = tonumber(string.match(result, "^mobile %d+ %d+ %d+ %d+ %d+ (%d+)")) or 0
				local coverChanged = cover ~= appTopCover
				appTopCover = cover
				local themeName, themeChoice = string.match(result, "\ntheme (%a+) (%a+)")
				-- A choice made on the places screen; just after a tap here the app may not have stored it yet.
				if themeChoice and themeChoice ~= THEME_CHOICE and os.clock() - THEME_TAPPED > 3 then
					THEME_CHOICE = themeChoice
					if THEME_MARK then THEME_MARK() end
				end
				if themeName == "light" or themeName == "dark" then retheme(themeName) end
				local area = w and Vector2.new(tonumber(w), tonumber(h)) or nil
				if mobile ~= appMobile or area ~= appArea or display ~= displayArea or coverChanged then
					displayArea = display
					appArea, appMobile = area, mobile
					update()
				end
				warned = false
			elseif not warned then
				warn("[StudioDroid] mode unavailable: " .. tostring(result))
				warned = true
			end
			task.wait(1)
		end
	end)
	-- The plugin owns the editor chrome in both desktop and mobile mode. The app still accepts commands for
	-- compatibility with older builds, but normal mobile taps use these Studio-native controls directly.
	task.spawn(function()
		local http = game:GetService("HttpService")
		-- "tapat X Y": a tap on the 3D view (its click goes to Studio too). Tapping what is already selected
		-- unselects it. Studio would keep it, or move the selection onto a Decal on the tapped face: whatever
		-- the click did, a tap on the object selected before it (or a part of it) ends with nothing selected.
		-- The command and Studio's click arrive in either order, so "before" is the selection before both.
		local before, beforeAt, selected = {}, 0, Selection:Get()
		on(Selection.SelectionChanged, function()
			before, beforeAt, selected = selected, os.clock(), Selection:Get()
		end)
		local function tapAt(x, y)
			if os.clock() - uiTappedAt < 0.8 then return end
			if currentTool == "select" and not testing and RunService:IsEdit() then
				-- Studio's Select tool doesn't select on a click here (a real X click neither), so the tap does:
				-- the tapped part, or the top-level Model it is in, as Studio picks; nothing, or a locked part
				-- (the Baseplate), unselects; the selected object tapped again unselects too.
				-- A moment later, so a button of the layout under the finger is pressed first (uiTappedAt).
				task.wait(0.15)
				if os.clock() - uiTappedAt < 0.8 then return end
				local ray = cam():ViewportPointToRay(x, y)
				local hit = workspace:Raycast(ray.Origin, ray.Direction * 5000)
				local target = hit and hit.Instance
				if target and (not target:IsA("BasePart") or target.Locked or target:IsA("Terrain")) then target = nil end
				if target then
					local up = target.Parent
					while up and up ~= workspace do
						if up:IsA("Model") then target = up end
						up = up.Parent
					end
				end
				local list = Selection:Get()
				if target == nil or (#list == 1 and list[1] == target) then
					if #list > 0 then Selection:Set({}) end
				else Selection:Set({ target }) end
				return
			end
			local at = os.clock()
			task.delay(0.35, function()
				if testing or not RunService:IsEdit() or os.clock() - uiTappedAt < 1 then return end
				-- The selection this tap started from: the one replaced by a change around the tap, else the current one.
				local list = beforeAt > at - 0.6 and before or Selection:Get()
				if #list == 0 then return end
				local ray = cam():ViewportPointToRay(x, y)
				local hit = workspace:Raycast(ray.Origin, ray.Direction * 5000)
				if not hit then return end
				for _, o in list do
					if typeof(o) == "Instance" and o.Parent and (hit.Instance == o or hit.Instance:IsDescendantOf(o)
						or o:IsDescendantOf(hit.Instance)) then
						Selection:Set({})
						return
					end
				end
			end)
		end
		while alive do
			local ok, body = pcall(function() return http:GetAsync("http://127.0.0.1:8791/plugincmd", true) end)
			local cmd = ok and (string.match(body, "^[^\r\n]*") or "") or ""
			local zoomInput = ok and tonumber(body:match("\nzoom ([^\r\n]+)")) or nil
			if zoomInput and zoomInput == zoomInput and math.abs(zoomInput) <= 4
				and not testing and RunService:IsEdit() and cameraSurface.Visible then
				cameraZoomPending += zoomInput
			end
			-- One failing command must not stop this loop: an undo outside the change history, or a
			-- play rejected mid-transition, used to end the task and leave every later tap ignored
			-- (play stopped responding until the place was reloaded).
			if cmd ~= "" then
				local handled, problem = pcall(function()
					if cmd == "hideui" then gui.Enabled = false
					elseif cmd == "showui" then gui.Enabled = true
					elseif cmd == "undo" then CHS:Undo()
					elseif cmd == "redo" then CHS:Redo()
					elseif cmd == "parts" then showMenu(partMenu)
					elseif cmd == "insertobject" then showMenu(objectMenu)
					elseif cmd:sub(1, 6) == "tapat " then
						local x, y = cmd:match("^tapat ([%d%.]+) ([%d%.]+)$")
						if x then task.spawn(tapAt, tonumber(x), tonumber(y)) end
					elseif cmd:sub(1, 10) == "scripttab " or cmd:sub(1, 11) == "openscript " or cmd:sub(1, 9) == "closetab " then
						-- The app's tab strip: show (Studio's own OpenScript) or close one script tab.
						local close = cmd:sub(1, 9) == "closetab "
						local id = close and cmd:sub(10) or cmd:match("^%a+ (.+)$")
						for _, doc in game:GetService("ScriptEditorService"):GetScriptDocuments() do
							local okScript, s = pcall(function() return doc:GetScript() end)
							if not doc:IsCommandBar() and okScript and s and s:GetDebugId() == id then
								if close then doc:CloseAsync() else plugin:OpenScript(s) end
								break
							end
						end
					elseif cmd == "closescript" then
						-- Back to the 3D view: close the open script tabs (Studio keeps unsaved edits in the place).
						for _, doc in game:GetService("ScriptEditorService"):GetScriptDocuments() do
							if not doc:IsCommandBar() then doc:CloseAsync() end
						end
					elseif cmd == "pluginpress" then
						allowPluginWidgets()
					elseif cmd == "closepluginui" then
						if shownWidget then
							local g = shownWidget
							pcall(function() g.Enabled = false end)
						end
					elseif cmd == "pluginui" then
						-- The app switches to the whole Studio window for these (its mobile crop only shows
						-- the 3D view); enable every docked panel so one the user asked for is not left hidden.
						for _, g in game:GetService("PluginGuiService"):GetChildren() do
							if g:IsA("DockWidgetPluginGui") then pcall(function() g.Enabled = true end) end
						end
					elseif cmd == "file" then
						fileMenu.Visible = not fileMenu.Visible
						if fileMenu.Visible then fileMenu.CanvasPosition = Vector2.zero end   -- from its first item
						colorMenu.Visible, insertMenu.Visible, modeMenu.Visible = false, false, false
					elseif cmd == "play" then task.spawn(play)
					elseif cmd:sub(1, 5) == "play:" then
						local w, h = cmd:match("^play:(%d+):(%d+)$")
						if w and h and tonumber(w) > 0 and tonumber(h) > 0 then
							task.spawn(play, Vector2.new(tonumber(w), tonumber(h)))
						end
					elseif cmd:sub(1, 5) == "tool:" then
						-- A tool picked from a panel tab brings back the 3D view it works in.
						if current ~= nil then setTab("view") end
						selectTool(cmd:sub(6), true)
					elseif cmd:sub(1, 4) == "tab:" then gui.Enabled = true; setTab(cmd:sub(5))
					end
				end)
				if not handled then
					warn("[StudioDroid] command failed (" .. cmd .. "): " .. tostring(problem))
				end
			end
			task.wait(0.25)
		end
	end)
	-- A script open in Studio's editor: the app shows the editor instead of the 3D view (fill.py follows
	-- these lines in Studio's log).
	local function reportScript()
		print("[StudioDroid] " .. (StudioService.ActiveScript and "script" or "noscript"))
	end
	on(StudioService:GetPropertyChangedSignal("ActiveScript"), reportScript)
	if StudioService.ActiveScript then reportScript() end
	-- The app's own script editor. The open script's text goes to the app (fill.py keeps it), and the app's
	-- edits come back and go in through ScriptEditorService, the way Studio's collaborative editing takes
	-- them: in Team Create each edit reaches the others at once, and theirs arrive here as document changes
	-- and go on to the app. "ack" is the app's last edit taken, so the app knows which text an answer is from.
	do
		local SES = game:GetService("ScriptEditorService")
		local Players = game:GetService("Players")
		local http = game:GetService("HttpService")
		local editing, rev, ack, queued = nil, 0, 0, false
		local known = setmetatable({}, { __mode = "v" })   -- scripts by id: an edit can arrive after its script closed
		local function push()
			if queued then return end
			queued = true
			task.delay(0.1, function()
				queued = false
				local s = editing
				local ok, source = pcall(function() return s and SES:GetEditorSource(s) end)
				rev += 1
				local body = "{}"
				if s and ok and type(source) == "string" then
					body = http:JSONEncode({ id = s:GetDebugId(), name = s.Name, path = s:GetFullName(),
						class = s.ClassName, rev = rev, ack = ack, source = source, people = #Players:GetPlayers() })
				end
				pcall(function()
					http:PostAsync("http://127.0.0.1:8791/scriptdoc", body, Enum.HttpContentType.ApplicationJson)
				end)
			end)
		end
		-- The app's change (base -> new, one replaced stretch) made to the script's current text: where the
		-- stretch and the text around it still are, so a collaborator's edit elsewhere in the meantime stays.
		local function merge(old, base, new)
			if old == base then return new end
			local nb, nn, p, s = #base, #new, 0, 0
			while p < nb and p < nn and base:byte(p + 1) == new:byte(p + 1) do p += 1 end
			while s < nb - p and s < nn - p and base:byte(nb - s) == new:byte(nn - s) do s += 1 end
			local cut, put = base:sub(p + 1, nb - s), new:sub(p + 1, nn - s)
			local before, after = base:sub(math.max(1, p - 39), p), base:sub(nb - s + 1, math.min(nb, nb - s + 40))
			local at = string.find(old, before .. cut .. after, 1, true)
			if not at then return nil end
			at += #before
			return old:sub(1, at - 1) .. put .. old:sub(at + #cut)
		end
		local function follow()
			local s = StudioService.ActiveScript
			editing = s and s:IsA("LuaSourceContainer") and s or nil
			if editing then known[editing:GetDebugId()] = editing end
			push()
		end
		on(StudioService:GetPropertyChangedSignal("ActiveScript"), follow)
		-- Studio's script tabs for the app's tab strip (fill.py follows "tabs" in Studio's log): the open
		-- scripts in Studio's order, the one on screen marked. The place's own tab is the app's.
		local lastTabs = nil
		local function reportTabs()
			local list = {}
			for _, doc in SES:GetScriptDocuments() do
				local okScript, s = pcall(function() return doc:GetScript() end)
				if not doc:IsCommandBar() and okScript and s then
					known[s:GetDebugId()] = s
					table.insert(list, { id = s:GetDebugId(), name = s.Name, class = s.ClassName,
						active = StudioService.ActiveScript == s })
				end
			end
			local text = http:JSONEncode(list)
			if text ~= lastTabs then
				lastTabs = text
				print("[StudioDroid] tabs " .. text)
			end
		end
		local function tabsChanged() task.defer(reportTabs) end
		on(StudioService:GetPropertyChangedSignal("ActiveScript"), tabsChanged)
		on(SES.TextDocumentDidOpen, tabsChanged)
		on(SES.TextDocumentDidClose, tabsChanged)
		reportTabs()
		on(SES.TextDocumentDidChange, function(doc)
			local ok, s = pcall(function() return doc:GetScript() end)
			if ok and s and s == editing then push() end
		end)
		follow()
		task.spawn(function()
			while alive do
				-- Long poll: fill.py answers when the app has an edit, else after a second.
				local ok, body = pcall(function() return http:GetAsync("http://127.0.0.1:8791/scriptedit", true) end)
				if ok and body ~= "" then
					local okj, e = pcall(function() return http:JSONDecode(body) end)
					local s = okj and type(e) == "table" and known[e.id]
					if s and s.Parent and type(e.base) == "string" and type(e.source) == "string" then
						local done, problem = pcall(function()
							SES:UpdateSourceAsync(s, function(old) return merge(old, e.base, e.source) or old end)
						end)
						if not done then warn("[StudioDroid] script edit failed: " .. tostring(problem)) end
					end
					if okj and type(e) == "table" then
						ack = math.max(ack, tonumber(e.seq) or 0)
						push()
					end
				elseif not ok then
					task.wait(1)
				end
			end
		end)
	end
	update()
else
	mount()
	return "mounted " .. tostring(gui.AbsoluteSize) .. " scale " .. scaler.Scale
end
