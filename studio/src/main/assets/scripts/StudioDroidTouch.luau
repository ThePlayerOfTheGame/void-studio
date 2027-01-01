--!nonstrict
--[[
Void Studio Touch: a touch layout for Roblox Studio on a phone, drawn by Studio itself.

A user plugin (installed by the app into the prefix's Plugins folder) that lays a touch UI over Studio's
3D view, made to look and work like WebStudio's phone layout: a dark top bar (place, play, undo, redo),
the View (the 3D view with the tools, camera pads and the selection); File > Studio Settings opens
Studio's own Studio Settings window. Explorer, Properties and Output are Studio's own windows, which the app
shows beside it. It is on in the app's mobile mode (reported by the local display helper);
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
local DISPLAY = --[[SD_DISPLAY]] nil    -- Full Android display pixels { W, H }
SD_TABLET = --[[SD_TABLET]] nil         -- Android Runtime.isTablet() decision (smallestWidth >= 600dp)
SD_LOW_MEM = tonumber(--[[SD_LOW_MEMORY]] nil) or 0

local CoreGui = game:GetService("CoreGui")
local Selection = game:GetService("Selection")
local CHS = game:GetService("ChangeHistoryService")
local StudioService = game:GetService("StudioService")
local ReflectionService = game:GetService("ReflectionService")
local UIS = game:GetService("UserInputService")
local RunService = game:GetService("RunService")

local plugin = plugin -- nil when run outside a plugin
local NAME = "StudioDroidTouch"
-- A play test's client or server. The layout is built here too, but only shows when the app asks
-- (its bars' Tools/tabs in Play): the tools then work on this side of the test.
local PLAY_DM = not RunService:IsEdit()
-- The app's requests ("ui", "tabs [...]", "script", "pluginui NAME"...): sent to fill.py over HTTP from the edit
-- DataModel, one at a time and in order, so they stay out of the user's Output (each one was a "[StudioDroid] ..."
-- line there). Printed instead, for studiolog.py to read from Studio's log, when fill.py can't be reached (and for
-- 10 s after, so a dead bridge costs no timeouts) and in a play test, whose client can't make HTTP requests.
local signalQueue, signalSending, signalPrintUntil = {}, false, 0
function signal(msg)
	local open = _G.__sdStream and _G.__sdStream.open
	if PLAY_DM or os.clock() < signalPrintUntil and not open then
		print("[StudioDroid] " .. msg)
		return
	end
	table.insert(signalQueue, msg)
	if signalSending then return end
	signalSending = true
	task.spawn(function()
		local http = game:GetService("HttpService")
		while #signalQueue > 0 do
			local m = table.remove(signalQueue, 1)
			local streamRef = _G.__sdStream
			if not (streamRef and streamRef.open) then
				-- (A failed try is repeated every 2 s, and a slow start of Studio needs a few.)
				local deadline = os.clock() + (os.clock() < signalPrintUntil and 0 or 12)
				while os.clock() < deadline do
					streamRef = _G.__sdStream
					if streamRef and (streamRef.open or streamRef.unsupported) then break end
					task.wait(0.05)
				end
			end
			local ok = streamRef and streamRef.open and streamRef.send and streamRef.send(m)
			if not ok and os.clock() >= signalPrintUntil then
				ok = pcall(function()
					http:PostAsync("http://127.0.0.1:8791/plugin/signal", m, Enum.HttpContentType.TextPlain, false)
				end)
			end
			if not ok then
				signalPrintUntil = os.clock() + 10
				print("[StudioDroid] " .. m)
			end
		end
		signalSending = false
	end)
end

-- The editor's 3D quality, capped from inside Studio. studiosettings.py lowers EditQualityLevel in the
-- settings file before Studio starts, but Studio 0.747 no longer keeps it there (a POCO F1 ran at 21,
-- the highest, after the file was set to 10). Level 10 looks almost the same as 21 and drew ~52 frames/s
-- instead of ~28 on an Adreno 630; lower settings are left alone. The cap is the device's SD_EDIT_QUALITY
-- (studio.sh fills it in: 3 on low-memory phones; 0 leaves Studio's setting alone). The log line says what
-- it found.
if not PLAY_DM then
	local cap = tonumber(--[[SD_EDIT_QUALITY]] nil) or 10
	local ok, problem = pcall(function()
		if cap <= 0 then return end
		local target = nil
		for _, item in Enum.QualityLevel:GetEnumItems() do
			if item ~= Enum.QualityLevel.Automatic and item.Value == cap then target = item end
		end
		target = target or Enum.QualityLevel.Level10
		local rendering = settings().Rendering
		local before = rendering.EditQualityLevel
		if before == Enum.QualityLevel.Automatic or before.Value > target.Value then
			rendering.EditQualityLevel = target
		end
	end)
end
-- The plugin panel the app shows as its own screen (opened from its Plugins ribbon), and the ribbon's
-- "a button is being pressed" window (set up by the edit-mode instance below).
local shownWidget, shownWidgetOwner, allowPluginWidgets = nil, nil, function() end
local showWidgetFn = nil

-- Modular mobile addon registry (_G.VoidStudioAddons, v1).
-- Built-in (Animators, SBS, Rojo) and community addons in Studio's Plugins folder register here so they
-- receive mobile state/theme updates, declare CoreGui exclusions, supply DockWidgetPluginGui rules
-- ("allow" | "ignore"), and contribute enlarged touch targets without editing StudioDroidTouch.luau.
local addons, addonOrder, addonReg = {}, {}, { options = {}, optionsRaw = "" }
function addonReg.currentFormFactor(state)
	local s = state or _G.__sdMobile
	if type(s) == "table" then
		if s.formFactor == "tablet" or s.formFactor == "phone" then return s.formFactor end
		if s.tablet == true then return "tablet" end
	end
	return "phone"
end
function addonReg.supportsFormFactor(spec, ff)
	if not spec then return false end
	local target = ff or addonReg.currentFormFactor()
	local raw = spec.formFactors
	if raw == nil then raw = spec.formFactor end
	if raw == nil then return true end
	if type(raw) == "string" then
		local v = string.lower(raw)
		return v == "all" or v == "both" or v == target
	end
	if type(raw) == "table" then
		if raw[target] ~= nil then return raw[target] == true end
		local hasAny = false
		for k, v in raw do
			if type(k) == "number" and type(v) == "string" then
				hasAny = true
				local lv = string.lower(v)
				if lv == "all" or lv == "both" or lv == target then return true end
			elseif k == "phone" or k == "tablet" then
				hasAny = true
			end
		end
		return not hasAny
	end
	return true
end
function addonReg.dispatchState(spec, state)
	if not spec or not state then return end
	local ff = addonReg.currentFormFactor(state)
	if addonReg.supportsFormFactor(spec, ff) then
		if type(spec.onStateChange) == "function" then
			task.defer(function() pcall(spec.onStateChange, state) end)
		end
		if ff == "tablet" and type(spec.onTabletChange) == "function" then
			task.defer(function() pcall(spec.onTabletChange, state) end)
		elseif ff == "phone" and type(spec.onPhoneChange) == "function" then
			task.defer(function() pcall(spec.onPhoneChange, state) end)
		end
	elseif type(spec.onFormFactorMismatch) == "function" then
		task.defer(function() pcall(spec.onFormFactorMismatch, state) end)
	end
end
local function notifyAddonsState()
	local state = _G.__sdMobile
	for _, id in addonOrder do
		addonReg.dispatchState(addons[id], state)
	end
end
local function addonCoreGuiExcluded(name)
	local ff = addonReg.currentFormFactor()
	for _, id in addonOrder do
		local spec = addons[id]
		if spec and addonReg.supportsFormFactor(spec, ff) and type(spec.excludeCoreGuis) == "table" then
			for _, pat in spec.excludeCoreGuis do
				if type(pat) == "string" and pat ~= "" and (name == pat or string.find(name, pat, 1, true)) then
					return true
				end
			end
		end
	end
	return false
end
local function addonWidgetRule(widget)
	local ff = addonReg.currentFormFactor()
	for _, id in addonOrder do
		local spec = addons[id]
		if spec and addonReg.supportsFormFactor(spec, ff) and type(spec.matchWidget) == "function" then
			local ok, rule = pcall(spec.matchWidget, widget)
			if ok and (rule == "allow" or rule == "ignore" or rule == "allow-noscale") then
				return rule == "allow-noscale" and "allow" or rule, id
			end
		end
	end
	return nil, nil
end
function addonReg.widgetScaleExcluded(widget)
	if not widget or not widget:IsA("DockWidgetPluginGui") then return false end
	local ff = addonReg.currentFormFactor()
	local title = tostring(widget.Title or "")
	local name = tostring(widget.Name or "")
	for _, id in addonOrder do
		local spec = addons[id]
		if spec and addonReg.supportsFormFactor(spec, ff) then
			if type(spec.excludeWidgetScale) == "table" then
				for _, pat in spec.excludeWidgetScale do
					if type(pat) == "string" and pat ~= ""
						and (string.find(title, pat, 1, true) or string.find(name, pat, 1, true)) then
						return true
					end
				end
			end
			if type(spec.matchWidget) == "function" then
				local ok, rule = pcall(spec.matchWidget, widget)
				if ok and (rule == "allow-noscale" or rule == "noscale") then
					return true
				end
			end
		end
	end
	return false
end
local function unregisterAddon(id)
	local old = addons[id]
	if not old then return end
	addons[id] = nil
	for i = #addonOrder, 1, -1 do
		if addonOrder[i] == id then table.remove(addonOrder, i) end
	end
	if type(old.cleanup) == "function" then pcall(old.cleanup) end
end
local function registerAddon(spec)
	if type(spec) ~= "table" or type(spec.id) ~= "string" or spec.id == "" then
		return function() end
	end
	local id = spec.id
	if addons[id] then unregisterAddon(id) end
	addons[id] = spec
	table.insert(addonOrder, id)
	if _G.__sdMobile then
		addonReg.dispatchState(spec, _G.__sdMobile)
	end
	return function() unregisterAddon(id) end
end
_G.VoidStudioAddons = {
	version = 1,
	register = registerAddon,
	unregister = unregisterAddon,
	list = function()
		local out = {}
		local ff = addonReg.currentFormFactor()
		for _, id in addonOrder do
			local s = addons[id]
			if s then
				table.insert(out, {
					id = s.id,
					name = s.name or s.id,
					version = s.version or "1.0",
					formFactors = s.formFactors or s.formFactor or "all",
					active = addonReg.supportsFormFactor(s, ff),
				})
			end
		end
		return out
	end,
	getState = function() return _G.__sdMobile end,
	getFormFactor = function() return addonReg.currentFormFactor() end,
	isTablet = function() return addonReg.currentFormFactor() == "tablet" end,
	isPhone = function() return addonReg.currentFormFactor() == "phone" end,
	matchesFormFactor = function(specOrTarget)
		if type(specOrTarget) == "string" then
			return addonReg.supportsFormFactor({ formFactor = specOrTarget })
		end
		return addonReg.supportsFormFactor(specOrTarget)
	end,
	getOptions = function(addonId)
		local tbl = type(addonId) == "string" and addonReg.options[addonId] or nil
		return type(tbl) == "table" and tbl or {}
	end,
	getOption = function(addonId, key, defaultVal)
		local tbl = type(addonId) == "string" and addonReg.options[addonId] or nil
		if type(tbl) == "table" and tbl[key] ~= nil then
			return tbl[key]
		end
		return defaultVal
	end,
	isEdgeSnapEnabled = function(addonId, key)
		local tbl = type(addonId) == "string" and addonReg.options[addonId] or nil
		local raw = (type(tbl) == "table" and tbl[key]) or "auto"
		if type(raw) == "boolean" then return raw end
		local v = string.lower(tostring(raw))
		if v == "on" or v == "true" or v == "all" then return true end
		if v == "off" or v == "false" or v == "none" then return false end
		local ff = addonReg.currentFormFactor()
		if v == "tablet" then return ff == "tablet" end
		if v == "phone" then return ff == "phone" end
		-- "auto" default: edge snap ON for phones, OFF for tablets.
		return ff == "phone"
	end,
	markUiTap = function() _G.__sdUiTappedAt = os.clock() end,
	notifyLayout = function()
		local f = _G.__sdNotifyLayout
		if type(f) == "function" then pcall(f) end
	end,
	allowWidgets = function(seconds)
		if allowPluginWidgets then allowPluginWidgets(seconds) end
	end,
	showWidget = function(widget, ownerId)
		if showWidgetFn and typeof(widget) == "Instance" and widget:IsA("DockWidgetPluginGui") then
			showWidgetFn(widget, ownerId)
		end
	end,
	closeWidget = function(widget)
		if typeof(widget) == "Instance" and widget:IsA("DockWidgetPluginGui") then
			pcall(function() widget.Enabled = false end)
		end
	end,
	showMenu = function(...)
		local f = _G.__sdMenu
		if type(f) == "function" then return f(...) end
		return nil
	end,
}

-- During a play test: the game's own (touch) UI, plus a Stop button in the client that ends the test
-- through the server (only a test's server may end it).
if not RunService:IsEdit() then
	-- CoreGui can carry the edit layout into a test. Its transparent camera surface
	-- must not consume the game's touch controls, even though this plugin returns early.
	for _, name in { NAME, NAME .. "Camera" } do   -- (the second has the assistants' avatars in it)
		local editorGui = CoreGui:FindFirstChild(name)
		if editorGui then editorGui:Destroy() end
	end
	local ReplicatedStorage = game:GetService("ReplicatedStorage")
	if RunService:IsServer() then
		-- Persistent loopback WebSocket for Play Server signals ("play", "keyboardshow", "keyboardhide"):
		-- faster than per-event HTTP POSTs and keeps Output completely silent; falls back to HTTP/print only if unavailable.
		local playWs, playWsOpen, playWsQueue = nil, false, {}
		local function sendPlayWs(msg)
			if playWs and playWsOpen and pcall(function() playWs:Send(msg) end) then return true end
			if playWs and not playWsOpen then
				table.insert(playWsQueue, msg)
				return true
			end
			return false
		end
		_G.__sdPlayWsSend = sendPlayWs
		local function serverSignal(msg)
			if sendPlayWs(msg) then return end
			task.spawn(function()
				local ok = pcall(function()
					game:GetService("HttpService"):PostAsync("http://127.0.0.1:8791/plugin/signal", msg,
						Enum.HttpContentType.TextPlain, false)
				end)
				if not ok then print("[StudioDroid] " .. msg) end
			end)
		end
		do
			local ok, client = pcall(function()
				return game:GetService("HttpService"):CreateWebStreamClient(Enum.WebStreamClientType.WebSocket,
					{ Url = "ws://127.0.0.1:8791/ws?play=1" })
			end)
			if ok and client then
				playWs = client
				client.Opened:Connect(function()
					playWsOpen = true
					while #playWsQueue > 0 do
						local queued = table.remove(playWsQueue, 1)
						if not pcall(function() client:Send(queued) end) then
							playWs, playWsOpen = nil, false
							serverSignal(queued)
							break
						end
					end
				end)
				local function dropPlayWs()
					local pending = playWsQueue
					playWs, playWsOpen, playWsQueue = nil, false, {}
					for _, queued in pending do serverSignal(queued) end
				end
				client.Closed:Connect(dropPlayWs)
				client.Error:Connect(dropPlayWs)
				if plugin then
					plugin.Unloading:Connect(function()
						if playWs then pcall(function() playWs:Close() end); playWs, playWsOpen = nil, false end
					end)
				end
			end
		end
		-- At once: a test an assistant (or Studio itself) started has had no "playstarting" from the editor's plugin,
		-- and the app stayed on the edit screen until the character was there.
		serverSignal("playopened")
		local stop = Instance.new("RemoteEvent")
		stop.Name, stop.Archivable = "StudioDroidStop", false
		stop.OnServerEvent:Connect(function()
			pcall(function() game:GetService("StudioTestService"):EndTest(nil) end)
		end)
		stop.Parent = ReplicatedStorage
		-- Client↔Server relay for Play Client tools, ribbon commands and layouts (works offline too, without MCP).
		local bridge = Instance.new("RemoteEvent")
		bridge.Name, bridge.Archivable = "StudioDroidClientBridge", false
		bridge.OnServerEvent:Connect(function(_player, kind, payload)
			if kind == "layout" and type(payload) == "string" then
				local msg = "layout " .. payload
				if playWs and playWsOpen and pcall(function() playWs:Send(msg) end) then return end
				if playWs and not playWsOpen then
					table.insert(playWsQueue, msg)
					return
				end
				task.spawn(function()
					pcall(function()
						game:GetService("HttpService"):PostAsync("http://127.0.0.1:8791/controls/layout", payload,
							Enum.HttpContentType.ApplicationJson, false)
					end)
				end)
			elseif kind == "signal" and type(payload) == "string" then
				serverSignal(payload)
			elseif kind == "post" and type(payload) == "string"
				and (payload:sub(1, 11) == "/menustate\n" or payload:sub(1, 8) == "/notice\n") then
				sendPlayWs("http 1 " .. payload)
			end
		end)
		bridge.Parent = ReplicatedStorage
		sdClientBridge = bridge
		-- The app keeps its loading cover until "play" arrives. Detect character spawn directly on the Play
		-- Server (no client WaitForChild race) and send it over the persistent WebSocket.
		task.spawn(function()
			local Players = game:GetService("Players")
			local deadline = os.clock() + 20
			while os.clock() < deadline do
				local ready = false
				for _, p in Players:GetPlayers() do
					if p.Character or not Players.CharacterAutoLoads then ready = true; break end
				end
				if ready then break end
				task.wait(0.25)
			end
			task.wait(1)
			serverSignal("play")
		end)
		-- The server datamodel builds the layout too (~0.2 s per Play): the Server view is Studio's editor
		-- camera on the server, and the app's transform tools, tabs and selection strip there reach this
		-- instance (_G.__sdPlay). Returning here (as builds before 2026-11-12 did) left them with nothing
		-- to answer: the tools did nothing and the strips never showed on the Server side.
	elseif RunService:IsClient() then
		-- The app reads the game's own control rectangles over MCP (a play client cannot make
		-- HTTP requests) and drives the stick and jump with keys and the camera with Luau, so
		-- the single finger Wine passes on stays free for the game's buttons.
		-- Observe the actual client input path, rather than assuming that XInput2 contacts
		-- arriving at Wine are necessarily delivered as independent Roblox touches.
		local fingers, peak, traceCount = setmetatable({}, { __mode = "k" }), 0, 0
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
			end
		end)
		UIS.TouchEnded:Connect(function(input)
			fingers[input] = nil
		end)
		-- A play client cannot make HTTP/WebSocket requests directly, so relay keyboard focus through the
		-- play server's StudioDroidClientBridge (which forwards over its persistent WebSocket); fall back
		-- to printing only if the bridge is unavailable.
		local clientBridge = nil
		local function clientSignal(msg)
			local b = clientBridge
			if not (b and b.Parent) then
				b = ReplicatedStorage:FindFirstChild("StudioDroidClientBridge")
					or ReplicatedStorage:WaitForChild("StudioDroidClientBridge", 15)
				if b and b:IsA("RemoteEvent") then clientBridge = b else b = nil end
			end
			if b and pcall(function() b:FireServer("signal", msg) end) then return end
			print("[StudioDroid] " .. msg)
		end
		-- The game's text boxes (the chat bar): the app shows the phone's keyboard while one has focus.
		UIS.TextBoxFocused:Connect(function() task.spawn(clientSignal, "keyboardshow") end)
		UIS.TextBoxFocusReleased:Connect(function() task.spawn(clientSignal, "keyboardhide") end)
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
STUDIO_THEME_SYNC_AT = 0
STUDIO_THEME_SYNC_TARGET = nil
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
	-- Classic colours (borders, grid lines, pressed buttons, markers), dark or light.
	local function k(dark, lightHex) return { Color3.fromHex(light and lightHex or dark), 0 } end
	P.cBorder, P.cGrid, P.cPressed, P.cMarker = k("1A1A1A", "B6B6B6"), k("222222", "D6D6D6"), k("1C1C1C", "DBDBDB"), k("35B5FF", "00A2FF")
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
	box = "Shared/InsertableObjects/Dark/Standard/SelectionBox",
	undo = "Shared/Clipboard/Dark/Standard/Undo", redo = "Shared/Clipboard/Dark/Standard/Redo",
	duplicate = "Shared/Clipboard/Dark/Standard/Duplicate", insert = "Shared/WidgetIcons/Dark/Standard/InsertObject",
	focus = "Shared/Navigation/Dark/Standard/ZoomTo", zoomIn = "Shared/Navigation/Dark/Standard/ZoomIn",
	zoomOut = "Shared/Navigation/Dark/Standard/ZoomOut", close = "Shared/Navigation/Dark/Standard/CloseWidget",
	right = "Shared/Navigation/Dark/Standard/ArrowRight", down = "Shared/Navigation/Dark/Standard/ArrowDown",
	stop = "Shared/GenerativeAI/Dark/Standard/StopGray", pan = "Shared/Cursors/Dark/Standard/PanCamera",
	view = "Shared/InsertableObjects/Dark/Standard/Part",
	search = "Lua/DeveloperFramework/Dark/Standard/Search", more = "Shared/Navigation/Dark/Standard/More",
	delete = "Lua/TagEditor/Dark/Standard/Tag_Delete",
}
-- The classic ribbon icons (2021 Qt resource names), coloured: drawn untinted.
local RIBBON = "rbxasset://studio_droid_classic/RibbonBar/images/RibbonIcons/"
local CLASSIC_ICONS = {
	select = RIBBON .. "Home/Drag.png", move = RIBBON .. "Home/Translate.png", scale = RIBBON .. "Home/Resize.png",
	rotate = RIBBON .. "Home/Rotate.png", box = RIBBON .. "Home/Select.png",
	undo = RIBBON .. "Home/Undo.png", redo = RIBBON .. "Home/Redo.png",
	duplicate = RIBBON .. "Home/Copy-16x16.png", delete = RIBBON .. "Home/Delete.png",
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
	"scrim", "shadow", "overMedia", "pad", "padLine", "play", "playInk", "cBorder", "cGrid", "cPressed", "cMarker" }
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
	if _G.__sdMobile then
		_G.__sdMobile.theme = {
			name = THEME_NAME, classic = CLASSIC == true,
			bg = T.nav[1], bg2 = T.bg2[1], btn = T.btn[1], btnA = T.btn[2],
			emph = T.emph[1], emphText = T.emphText[1], text = T.text[1], text2 = T.text2[1],
			dim = T.dim[1], stroke = T.stroke[1], strokeA = T.stroke[2],
			play = T.play[1], playInk = T.playInk[1], success = T.success[1],
		}
	end
	if _G.__sdAnimatorsApply then task.defer(_G.__sdAnimatorsApply) end
	notifyAddonsState()
	if retheme_hooks then
		for _, fn in retheme_hooks do pcall(fn) end
	end
end

-- An explicit mode flag: viewport area is unreliable at reduced render resolutions and while
-- desktop docks are being resized. Only a tiny loopback request is made, once per second.
local appMobile = false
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
-- The part of this GUI the app shows, as fractions of it (x, y, w, h): all of it, except in a play test's
-- Server view, whose surface fills Studio's window while the app shows its middle ("view" from fill.py).
local visiblePart = { 0, 0, 1, 1 }
-- Ctrl held for StudioDroidAnimators (Eclipse Animator snaps a drag to its increments only while Ctrl is down):
-- :Fire(true|false). Sent from here, the plugin whose requests to fill.py are known to go through, and in order,
-- one request at a time with the latest state last. (Each change used to be its own request; on a short drag "up"
-- could reach fill.py before "down", and Ctrl stayed held until its 15 s watchdog, increments off or not.)
local ctrlEvent = Instance.new("BindableEvent")
do
	local want, sent, busy = false, false, false
	ctrlEvent.Event:Connect(function(down)
		want = down == true
		if busy then return end
		busy = true
		while sent ~= want do
			local state = want
			pcall(function()
				_G.__sdHelper("/key/ctrl/" .. (state and "down" or "up"))
			end)
			sent = state
		end
		busy = false
	end)
end
function rescale()
	local whole = gui.AbsoluteSize
	if whole.X < 1 then return end
	local abs = Vector2.new(whole.X * visiblePart[3], whole.Y * visiblePart[4])
	local corner = UDim2.fromOffset(math.floor(whole.X * visiblePart[1]), math.floor(whole.Y * visiblePart[2]))
	landscape = abs.X > abs.Y * 1.15
	local dpScale = UI_SCALE or 1
	if appMobile and displayArea and displayArea.X > 0 and displayArea.Y > 0 then
		-- Android enlarges the reduced Studio framebuffer. Cancel that magnification so one
		-- layout unit stays a phone dp instead of being scaled a second time by the renderer.
		dpScale *= math.min(abs.X / displayArea.X, abs.Y / displayArea.Y) * ((DPI or 96) / 96)
	end
	local s = dpScale * (appMobile and MOBILE_UI_FACTOR or 1)
	if landscape then s = math.min(s, abs.Y / 280, abs.X / 520) else s = math.min(s, abs.X / 340, abs.Y / 480) end
	s = math.max(s, 0.1)
	scaler.Scale = s
	-- The app's document tab strip is appTopCover Android dp tall; convert to root-scaled units so menus sit flush
	-- below it even when landscape clamps s below dpScale.
	local coverPx = appTopCover * dpScale
	-- For StudioDroidAnimators.lua (Moon/Eclipse Animator laid out for the phone): mobile or not, the top under the
	-- app's document tabs, GUI units per dp, orientation and current theme palette.
	local rawScale = (UI_SCALE or 1) * ((DPI or 96) / 96)
	local fullW = type(DISPLAY) == "table" and tonumber(DISPLAY[1]) or 0
	local fullH = type(DISPLAY) == "table" and tonumber(DISPLAY[2]) or 0
	local isTablet
	if SD_TABLET ~= nil then
		isTablet = SD_TABLET == true
	else
		isTablet = (fullW > 0 and fullH > 0 and (math.min(fullW, fullH) / math.max(0.5, rawScale)) >= 600)
			or (displayArea and displayArea.X > 0 and displayArea.Y > 0
				and (math.min(displayArea.X, displayArea.Y) / math.max(0.5, rawScale)) >= 600)
	end
	_G.__sdMobile = {
		ctrl = ctrlEvent,
		mobile = appMobile,
		tablet = isTablet == true,
		phone = not isTablet,
		formFactor = isTablet and "tablet" or "phone",
		top = corner.Y.Offset + coverPx,
		dp = s,
		coverUnits = coverPx / s,
		landscape = landscape,
		theme = {
			name = THEME_NAME, classic = CLASSIC == true,
			bg = T.nav[1], bg2 = T.bg2[1], btn = T.btn[1], btnA = T.btn[2],
			emph = T.emph[1], emphText = T.emphText[1], text = T.text[1], text2 = T.text2[1],
			dim = T.dim[1], stroke = T.stroke[1], strokeA = T.stroke[2],
			play = T.play[1], playInk = T.playInk[1], success = T.success[1],
		},
	}
	if _G.__sdAnimatorsApply then task.defer(_G.__sdAnimatorsApply) end
	notifyAddonsState()
	-- (UIScale scales a frame's size, not its position: the corner stays in GUI pixels.)
	root.Position = corner
	root.Size = UDim2.fromOffset(abs.X / s, abs.Y / s)
	cameraScaler.Scale = s
	cameraRoot.Position, cameraRoot.Size = root.Position, root.Size
	if relayout then relayout() end
end

function topCover()
	if not appMobile then return TOP or 56 end
	local m = _G.__sdMobile
	return (m and m.coverUnits) or appTopCover or 0
end

---------------------------------------------------------------- toast (WebStudio's: a dot in the message's colour)
local toast = make("Frame", { Name = "Toast", AnchorPoint = Vector2.new(0.5, 1), AutomaticSize = Enum.AutomaticSize.XY,
	Visible = false, ZIndex = 20, Parent = root }, { corner(8), padding(10, 14, 10, 12), row(10) })
bg(toast, "bg3")
stroke("stroke").Parent = toast
local toastDot = make("Frame", { Size = UDim2.fromOffset(8, 8), ZIndex = 21, Parent = toast }, { corner(4) })
local toastText = text({ text = "", color = "text", order = 1 })
-- Its own height (text() makes labels as tall as their parent, and the toast sizes itself to its text: the
-- two together came out as a tall empty box around one line).
toastText.Size, toastText.AutomaticSize = UDim2.fromOffset(0, 20), Enum.AutomaticSize.XY
toastText.ZIndex, toastText.TextWrapped, toastText.Parent = 21, true, toast
make("UISizeConstraint", { MaxSize = Vector2.new(300, 200), Parent = toastText })
local toastSeq = 0
-- On the phone the app draws the toast and the notice itself (overlay/PlaceNotice.java, posted to /notice): in here
-- they are part of the 3D view, blurred with it when the resolution scale is below 100. False: drawn here after all.
function tellApp(what)
	return appMobile and postToApp("/notice", what)
end
-- WHAT posted to fill.py for the app: over the editor's stream, the play server's, or from a play client through the
-- server. False when there is no way there.
function postToApp(path, what)
	local ok, body = pcall(function() return game:GetService("HttpService"):JSONEncode(what) end)
	if not ok then return false end
	if not PLAY_DM then
		if not _G.__sdHelper then return false end
		task.spawn(function() pcall(function() _G.__sdHelper(path, body) end) end)
		return true
	elseif RunService:IsServer() then
		return _G.__sdPlayWsSend ~= nil and _G.__sdPlayWsSend("http 1 " .. path .. "\n" .. body)
	end
	local bridge = game:GetService("ReplicatedStorage"):FindFirstChild("StudioDroidClientBridge")
	return bridge ~= nil and pcall(function() bridge:FireServer("post", path .. "\n" .. body) end)
end
function say(message, kind)
	if hideNotice then hideNotice() end
	toastSeq += 1
	local n = toastSeq
	if tellApp({ text = message, kind = kind or "alert" }) then return end
	-- Wrapped only when long: a wrapped label sized itself to the full 200 px for one line (a tall empty box).
	toastText.TextWrapped = #message > 42
	toastText.Text = message
	toastDot.BackgroundColor3 = T[kind == "ok" and "success" or kind == "info" and "emph" or "alert"][1]
	toast.Visible = true
	task.delay(2.8, function() if toastSeq == n then toast.Visible = false end end)
end

---------------------------------------------------------------- notice (what an action did, with Undo)
-- A small pill in the bottom right corner, level with the thumbstick and clear of the view's centre: the
-- action's icon, what happened, Undo. One per action; a newer one takes its place.
do
	local TS = game:GetService("TweenService")
	local SHOW_FOR = 4
	noticeHolder = make("Frame", { Name = "Notice", BackgroundTransparency = 1, Size = UDim2.fromOffset(0, 0), ZIndex = 20, Parent = root })
	local card = make("Frame", { AnchorPoint = Vector2.new(1, 1), Size = UDim2.fromOffset(0, 40), AutomaticSize = Enum.AutomaticSize.X,
		Visible = false, Active = true, ZIndex = 20, Parent = noticeHolder }, { corner(10), padding(0, 2, 0, 6), row(7) })
	bg(card, "bg2")
	local edgeLine = stroke("stroke")
	edgeLine.Parent = card
	local badge = make("Frame", { Size = UDim2.fromOffset(28, 28), LayoutOrder = 1, ZIndex = 21, Parent = card }, { corner(8) })
	local glyph = make("ImageLabel", { BackgroundTransparency = 1, AnchorPoint = Vector2.new(0.5, 0.5), Position = UDim2.fromScale(0.5, 0.5),
		Size = UDim2.fromOffset(18, 18), ZIndex = 22, Parent = badge })
	local label = text({ color = "text", size = 14, order = 2 })
	label.AutomaticSize, label.ZIndex, label.Parent = Enum.AutomaticSize.None, 21, card
	local divider = make("Frame", { Size = UDim2.fromOffset(1, 22), BorderSizePixel = 0, LayoutOrder = 3, ZIndex = 21, Parent = card })
	bg(divider, "stroke")
	local undo = make("TextButton", { AutoButtonColor = false, BackgroundTransparency = 1, Size = UDim2.new(0, 50, 1, 0), Text = "Undo",
		FontFace = Font.new(FONT, W.Bold), TextSize = 14, TextColor3 = T.link[1], LayoutOrder = 4, ZIndex = 22, Parent = card })
	undo:SetAttribute("sdText", "link")

	local seq, waypoint, made = 0, nil, nil
	local function tween(inst, seconds, goal, style)
		TS:Create(inst, TweenInfo.new(seconds, style or Enum.EasingStyle.Quart, Enum.EasingDirection.Out), goal):Play()
	end
	-- Everything fades together; the shown value of each comes from the theme when the pill opens.
	local function fade(seconds, hidden)
		tween(card, seconds, { BackgroundTransparency = hidden and 1 or T.bg2[2] })
		tween(edgeLine, seconds, { Transparency = hidden and 1 or T.stroke[2] })
		tween(badge, seconds, { BackgroundTransparency = hidden and 1 or 0.8 })
		tween(glyph, seconds, { ImageTransparency = hidden and 1 or 0 })
		tween(divider, seconds, { BackgroundTransparency = hidden and 1 or T.stroke[2] })
		for _, t in { label, undo } do tween(t, seconds, { TextTransparency = hidden and 1 or 0 }) end
	end
	function hideNotice()
		if not card.Visible then return end
		seq += 1
		local n = seq
		fade(0.16, true)
		tween(card, 0.16, { Position = UDim2.fromOffset(10, 0) })
		task.delay(0.18, function() if seq == n then card.Visible = false end end)
	end
	-- accent: a palette key. action: the recording's name, so Undo only ever undoes this action; exact: a
	-- waypoint someone else named (the Toolbox's insert), used as it is; objects: what that step made.
	function notice(iconName, accent, heading, line, action, exact, objects)
		toastSeq += 1
		toast.Visible = false
		seq += 1
		local n = seq
		waypoint = exact or ("Touch: " .. action)
		made = objects
		if tellApp({ text = heading .. " " .. line, kind = accent, icon = iconName, undo = true }) then return end
		label.Text = heading .. " " .. line
		-- Measured: a label sizing itself inside the pill, which also sizes itself, came out 0 wide.
		local measure = Instance.new("GetTextBoundsParams")
		measure.Text, measure.Font, measure.Size, measure.Width = label.Text, label.FontFace, label.TextSize, 1000
		local measured, bounds = pcall(function() return game:GetService("TextService"):GetTextBoundsAsync(measure) end)
		if n ~= seq then return end   -- (measuring can yield) a newer notice took over
		local width = measured and math.ceil(bounds.X) + 2 or #label.Text * 8
		label.Size = UDim2.new(0, math.min(width, 165), 1, 0)
		badge.BackgroundColor3 = T[accent][1]
		glyph.Image = iconUrl(iconName)
		glyph.ImageColor3 = (CLASSIC and CLASSIC_ICONS[iconName]) and Color3.new(1, 1, 1) or T[accent][1]
		if not card.Visible then
			card.Position = UDim2.fromOffset(14, 0)
			fade(0, true)
		end
		card.Visible = true
		fade(0.18, false)
		tween(card, 0.22, { Position = UDim2.fromOffset(0, 0) })
		task.delay(SHOW_FOR, function() if seq == n then hideNotice() end end)
	end
	function undoNotice()   -- (also the app's own Undo: "act:pick undo")
		local can, last = CHS:GetCanUndo()
		if can and last == waypoint then
			CHS:Undo()
			-- The Toolbox's selection of what it inserted is a step of its own under the insert's name: undo
			-- (at most twice more) until what the insert made is gone.
			for _ = 1, 2 do
				task.wait(0.1)
				local still = false
				for _, o in made or {} do if o.Parent then still = true end end
				local more, top = CHS:GetCanUndo()
				if not still or not more or top ~= waypoint then break end
				CHS:Undo()
			end
			-- A tool the Toolbox put in while its questions were open came in before its "Before insert" step, so
			-- the undo leaves it: it goes too, as a step of its own.
			local left = {}
			for _, o in made or {} do if o.Parent then table.insert(left, o) end end
			if #left > 0 then
				record("Remove insert", function() for _, o in left do o.Parent = nil end end)
			end
			hideNotice()
		else
			say("Something else changed since, use the Undo button", "info")
		end
	end
	onTap(undo, undoNotice)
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
	if fullScreen() then signal("places") else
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
local editorDeviceName = nil -- the simulated phone in use (DEVICE or DEVICE .. "2", alternating)
-- The simulated phone is made as many pixels as the edit view's picture on the X screen (fill.py's "view W H"), its
-- resolution scale raised as much, so games still see the same phone in points. Studio scales the mouse by the
-- phone's fit into the view: at 1:1 that is nothing. (At the app's own area size the fit was ~1.43, and a play test's
-- Server view, drawn at full size without the simulator, still divided the mouse by it: clicks and handle drags
-- landed at about 0.7 times the finger's place.) A view of another shape than the area (a panel's) is not used.
sdEditView, sdDeviceK = nil, 1   -- (globals: the top level is at Luau's local limit)
function deviceK(area)
	local v = sdEditView
	if not v or not area or area.X < 1 or area.Y < 1 or v.Y < 1 then return 1 end
	local want = area.X / area.Y
	if math.abs(v.X / v.Y - want) > want * 0.02 then return 1 end
	return math.clamp(v.X / area.X, 0.5, 32)
end
-- The app already scaled area. Match the measured picture with k exactly once,
-- compensating the device density so the logical phone size stays the same.
function renderScale(area)
	if displayArea and displayArea.X > 0 and displayArea.Y > 0 then
		return math.clamp(math.min(area.X / displayArea.X, area.Y / displayArea.Y), 0.05, 1)
	end
	return 1
end
local function isTabletDisplay(rawScale)
	local d = math.max(0.5, rawScale)
	local fullW = type(DISPLAY) == "table" and tonumber(DISPLAY[1]) or 0
	local fullH = type(DISPLAY) == "table" and tonumber(DISPLAY[2]) or 0
	if fullW > 0 and fullH > 0 and math.min(fullW, fullH) / d >= 580 then return true end
	return displayArea ~= nil and displayArea.X > 0 and displayArea.Y > 0
		and math.min(displayArea.X, displayArea.Y) / d >= 580
end
local function setDeviceWithRetry(sim, name)
	-- Studio 0.749 can answer "device not found" for the device it has just made (Pixel emulator,
	-- 2026-12-08): asked again a moment later, not left without a phone until the area changes shape.
	for attempt = 1, 5 do
		local set, setErr = pcall(function() sim:SetDeviceAsync(name) end)
		if set then return end
		if attempt == 5 then error(setErr, 0) end
		task.wait(0.4)
	end
end
-- The last two simulator slots double as a bounded cache. During a turn the view report
-- still describes the previous orientation. Reuse the matching scale until the new view arrives.
sdEditorSlots = {}
-- A scale correction can overwrite the opposite device slot. Remember its scale separately.
sdEditorScales = {}
function editorK(area)
	local v = sdEditView
	if v and v.Y > 0 and math.abs(v.X / v.Y - area.X / area.Y) <= 0.02 * area.X / area.Y then
		return deviceK(area)
	end
	local previous = sdEditorScales[area.X > area.Y]
	return previous and previous.area == area and previous.k or 1
end
function enableEditorTouch()
	if not appMobile or not RunService:IsEdit() or configuringEditorTouch then return end
	local forPlay = testing
	local area = appArea or (not forPlay and workspace.CurrentCamera.ViewportSize or nil)
	if not area or area.X < 1 or area.Y < 1 then return end
	if forPlay or editorTouchAttempted then
		-- Already simulating: only a new shape of the app's area (its bars or Output dock changed) needs a new
		-- device, or Studio letterboxes the old one and the app crops the view's sides off.
		if not editorDeviceArea or editorDeviceArea.Y < 1
			or (math.abs(area.X / area.Y - editorDeviceArea.X / editorDeviceArea.Y) < 0.01
				and math.abs(editorK(area) - sdDeviceK) < 0.01) then return end
	else
		-- Always our own device at the app's current shape, even when touch is already on: Studio keeps
		-- the last simulated device across sessions, and one of another shape is letterboxed (a strip of
		-- the 3D view showed between the app's top bar and the strips).
		editorTouchAttempted = true
	end
	editorDeviceArea = area
	configuringEditorTouch = true
	if sdDiag then sdDiag.dev_switches = sdDiag.dev_switches + 1 end
	task.spawn(function()
		-- Switching devices in Edit resets Studio's camera: keep the view where the user left it.
		local cam = not forPlay and workspace.CurrentCamera or nil
		local view, focus = cam and cam.CFrame, cam and cam.Focus
		local ok, err = pcall(function()
			local sim = game:GetService("StudioDeviceSimulatorService")
			local rawScale = (UI_SCALE or 1) * ((DPI or 96) / 96)
			local scale = rawScale
			local form = isTabletDisplay(rawScale) and Enum.DeviceForm.Tablet or Enum.DeviceForm.Phone
			-- Cancel the app's reduced framebuffer scale (Render resolution) so Roblox's simulated device
			-- sees the true Android dp size instead of oversized UI.
			scale *= renderScale(area)
			local k = editorK(area)
			local old = editorDeviceName
			local name = old == DEVICE and DEVICE .. "2" or DEVICE
			local slot = sdEditorSlots[name]
			-- Switch straight to the inactive device on a return turn. Studio can discard a
			-- device, so a failed switch follows the same create-and-retry path as a new size.
			if not (slot and slot.area == area and slot.scale == scale and slot.form == form
				and math.abs(slot.k - k) < 0.01 and pcall(function() sim:SetDeviceAsync(name) end)) then
				sdEditorSlots[name] = nil
				pcall(function() sim:RemoveDeviceAsync(name) end)
				sim:CreateDeviceAsync({ Name = name, Width = math.round(area.X * k), Height = math.round(area.Y * k),
					PixelDensity = math.max(72, math.round(160 * scale * k)), ResolutionScale = scale * k, DeviceForm = form })
				setDeviceWithRetry(sim, name)
				sdEditorSlots[name] = { area = area, scale = scale, form = form, k = k }
			else
				k = slot.k
			end
			sdEditorScales[area.X > area.Y] = sdEditorSlots[name]
			editorDeviceName, sdDeviceK = name, k
			if not old then sim:SetScalingModeAsync(Enum.DeviceSimulatorScalingMode.FitToWindow) end
		end)
		if cam and view and focus then
			if sdDiag then sdDiag.dev_restores = sdDiag.dev_restores + 1 end
			for _ = 1, 3 do -- the reset can land a frame or two after the switch
				task.wait()
				local c = workspace.CurrentCamera
				c.CFrame, c.Focus = view, focus
			end
		end
		configuringEditorTouch = false
		if forPlay then
			if not ok then warn("[StudioDroid] play device resize: " .. tostring(err)) end
		else
			if not ok then warn("[StudioDroid] editor touch: " .. tostring(err)) end
		end
		-- The app's area can change again while a device is being made (the phone turned, then the landscape
		-- pane took the right side, or Output was dragged again): that call found this one busy and returned.
		-- Checked again now; it does nothing unless the shape differs.
		task.defer(enableEditorTouch)
	end)
end
function play(area)
	if testing then return end
	while configuringEditorTouch do task.wait(0.1) end
	testing = true
	configuringEditorTouch = true
	signal("playstarting")
	drawPlay()
	-- The test runs the game full-screen: the editor's camera controls must not sit on top of it.
	if hideCameraControls then hideCameraControls() end
	if sdAvatars then sdAvatars("") end   -- gone before the test copies anything
	local sim = game:GetService("StudioDeviceSimulatorService")
	local returnArea = appMobile and appArea or nil
	-- The game area the app shows (its mode report): the phone's picture the game fills, so its aspect is the phone's.
	local vs = area or appArea or (workspace.CurrentCamera.ViewportSize * ((DPI or 96) / 96))
	local rawScale = (UI_SCALE or 1) * ((DPI or 96) / 96)   -- device pixels per point (density / 160)
	local scale = rawScale
	local form = isTabletDisplay(rawScale) and Enum.DeviceForm.Tablet or Enum.DeviceForm.Phone
	scale *= renderScale(vs)
	local k = deviceK(vs)
	local old = appMobile and editorDeviceName or nil
	local name = old == DEVICE and DEVICE .. "2" or DEVICE
	editorDeviceArea = vs
	editorDeviceName = name
	if not appMobile then sdEditorSlots = {} end
	local simulated = pcall(function()
		if not appMobile then
			pcall(function() sim:RemoveDeviceAsync(DEVICE) end)
			pcall(function() sim:RemoveDeviceAsync(DEVICE .. "2") end)
		else
			sdEditorSlots[name] = nil
			pcall(function() sim:RemoveDeviceAsync(name) end)
		end
		sim:CreateDeviceAsync({ Name = name, Width = math.round(vs.X * k), Height = math.round(vs.Y * k),
			PixelDensity = math.max(72, math.round(160 * scale * k)), ResolutionScale = scale * k, DeviceForm = form })
		setDeviceWithRetry(sim, name)
		sdDeviceK = k
		if appMobile then
			sdEditorSlots[name] = { area = vs, scale = scale, form = form, k = k }
		end
		if not old then
			sim:SetScalingModeAsync(Enum.DeviceSimulatorScalingMode.FitToWindow)
		end
	end)
	configuringEditorTouch = false
	task.defer(enableEditorTouch)
	local ok, err = pcall(function() (game:GetService("StudioTestService") :: any):ExecutePlayModeAsync({}) end)
	-- Record the return separately: simulator teardown can stall before playend.
	signal(ok and "playreturned" or "playfailed")
	if simulated and not appMobile then
		local stopped = pcall(function() sim:StopSimulationAsync() end)
		if not stopped then signal("playsimstopfailed") end
		pcall(function() sim:RemoveDeviceAsync(DEVICE) end)
		pcall(function() sim:RemoveDeviceAsync(DEVICE .. "2") end)
	end
	testing = false
	signal("playend")
	drawPlay()
	if not appMobile then
		sdEditorSlots = {}
		editorTouchAttempted, editorDeviceName = false, nil
	elseif returnArea and appArea == vs then
		appArea = returnArea
	end
	enableEditorTouch()
	rescale()
	signal(RunService:IsEdit() and "playeditready" or "playeditmissing")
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
	{ "rotate", Enum.RibbonTool.Rotate }, { "box", Enum.RibbonTool.Select } }
local currentTool = nil -- camera navigation is the default; tapping an active tool turns it off
local cameraSurface
local notifyHandles -- forward: rescan 3D handle grips when tools or selection change
-- 3D handles are up (handleGrips): like a transform tool, the camera surface is put away, or it
-- took the mouse press their handles need (and turned the camera with the drag).
handlesUp = false
-- Studio's comment cursor is on (the app's Comments tab, through fill.py's "commentcursor"): the Comments plugin takes the next click
-- in the view, which the camera surface (a full-view button) would swallow, so it is put away until the cursor is off.
commentCursor = false
-- A Terrain Editor brush (Draw, Sculpt, Smooth, Flatten, Paint) is active: Studio shows its brush (CoreGui.BrushVisual,
-- 0.746). One finger is then the brush's (the app routes it as a tool's, two fingers turn and zoom the camera), so the
-- camera surface steps aside: it took the press, and a stroke turned the camera instead of drawing (2026-11-28).
terrainBrush = false
-- The camera surface (one-finger camera drags over the 3D view) is up: camera navigation (no tool picked), and nothing
-- else wants the view's mouse.
function surfaceWanted(tool)
	return appMobile and tool == nil and not testing and not handlesUp and not commentCursor and not terrainBrush
end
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
	dragPartsCache = nil
	if cameraSurface then cameraSurface.Visible = surfaceWanted(name) end
	for n, b in toolButtons do setOn(b, n == name, "padLine") end
	if notifyHandles then notifyHandles() end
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

-- One notice per action, however many objects it touched: "Wall", "3 parts", "5 objects" (mixed kinds).
function summarize(list)
	if #list == 1 then return list[1].Name end
	local parts, models = 0, 0
	for _, i in list do
		if i:IsA("BasePart") then parts += 1 elseif i:IsA("Model") then models += 1 end
	end
	local noun = parts == #list and "parts" or models == #list and "models" or "objects"
	return string.format("%d %s", #list, noun)
end
function deleteSelection()
	local list = selected()
	if #list == 0 then say("Select a part first", "info"); return end
	local gone = {}
	local ok = record("Delete", function()
		for _, i in list do
			if i.Parent and i.Parent ~= game and not i:IsA("Terrain") and not i:IsA("Camera") then
				i.Parent = nil
				table.insert(gone, i)
			end
		end
	end)
	Selection:Set({})
	if ok and #gone > 0 then notice("delete", "alert", "Deleted", summarize(gone), "Delete") end
end
function duplicateSelection()
	if #selected() == 0 then say("Select a part first", "info"); return end
	local out = {}
	local ok = record("Duplicate", function()
		for _, i in selected() do
			if i.Parent and i.Parent ~= game and i.Archivable then
				local c = i:Clone()
				c.Parent = i.Parent
				table.insert(out, c)
			end
		end
	end)
	if #out > 0 then
		Selection:Set(out)
		if ok then notice("duplicate", "success", "Duplicated", summarize(out), "Duplicate") end
	end
end
-- What the Toolbox or the Asset Manager put into the place gets the same notice: "Inserted Sky", with an Undo
-- of that insert. A tap in the Toolbox inserts with its own waypoint ("After insert asset <id>") and selects
-- what it made; a drag carried out of those tabs into the view is dropped by Studio, so the app says when such
-- a drag ends ("carried") and what is selected next, if new since then, is the insert.
do
	-- When each object came into the place (weak: forgotten with the object), so an old part selected later,
	-- while the last undo step is still the insert, is never announced as inserted.
	local addedAt = setmetatable({}, { __mode = "k" })
	local carriedUntil, shown = 0, setmetatable({}, { __mode = "k" })
	-- A Toolbox model insert begins with its ToolboxTemporaryInsertModel and can wait on Studio's questions
	-- ("includes scripts", "put this tool into the StarterPack?") for as long as they stay open: what came in
	-- since it began is new, however long that took.
	local insertBegan = math.huge
	function noteCarried()
		carriedUntil = os.clock() + 8
	end
	if not PLAY_DM then
	on(workspace.DescendantAdded, function(d) addedAt[d] = os.clock() end)
	on(workspace.ChildAdded, function(c)
		if c.Name == "ToolboxTemporaryInsertModel" and RunService:IsEdit() and not testing then
			insertBegan = os.clock() - 1   -- (a Tool came in just before its temporary model)
			-- The app shows the place: the insert's questions, and then what it put in, are there.
			signal("inserting")
		end
	end)
	on(Selection.SelectionChanged, function()
		if testing or not RunService:IsEdit() then return end
		task.spawn(function()
			local list = Selection:Get()
			if #list == 0 or shown[list[1]] then return end
			local now = os.clock()
			for _, o in list do
				local at = addedAt[o]
				if not at or (now - at > 10 and at < insertBegan) then return end
			end
			-- The Toolbox selects what it inserted before it names its last step "After insert asset": a moment
			-- before, or only once its "put this tool into the StarterPack?" question is answered (a minute here).
			local last
			for _ = 1, 240 do
				task.wait(0.25)
				if Selection:Get()[1] ~= list[1] then return end
				local okUndo, can, name = pcall(function() return CHS:GetCanUndo() end)
				last = okUndo and can and type(name) == "string" and name or nil
				if last and (last:sub(1, 18) == "After insert asset" or os.clock() < carriedUntil) then break end
				if last and last:sub(1, 7) == "Touch: " then return end
				last = nil
			end
			if not last or shown[list[1]] then return end
			carriedUntil, insertBegan = 0, math.huge
			for _, o in list do shown[o] = true end
			notice("insert", "success", "Inserted", summarize(list), nil, last, list)
			-- The app shows the place (a Toolbox tap leaves the Toolbox tab up, over the notice and the insert).
			signal("inserted")
		end)
	end)
	end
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
	-- One strip (the selection and Snap to Grid were two, 80 px over the view): the increments are a button
	-- showing them ("1 stud · 45°") that opens Studio's Snap to Grid box as a dropdown under the strip.
	snapButton = smallButton(3, RIBBON .. "View/Show-Grid.png", "Snap", function()
		snapOpen = not snapOpen
		-- (drawSelection is a local declared further down: this code sees it through the global set there)
		if redrawSelection then redrawSelection() end
	end)
	snapButtonText = snapButton:FindFirstChildWhichIsA("TextLabel")
	smallButton(4, "rbxasset://studio_droid_classic/images/c_zoomExtent_old.png", nil, focusSelection)
	-- The Home tab's Color: the BrickColor palette (openPalette, set with the other menus).
	smallButton(5, RIBBON .. "Home/Color.png", nil, function() if openPalette then openPalette() end end)
	smallButton(6, RIBBON .. "Home/Copy-16x16.png", nil, duplicateSelection)
	smallButton(7, RIBBON .. "Home/Delete.png", nil, deleteSelection)
end

function classIcon(img, className)
	-- Classic class icons: the installed ClassImages.PNG's cells (ReflectionMetadata's index).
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
	Size = UDim2.fromOffset(264, 420), CanvasSize = UDim2.fromScale(0, 0), AutomaticCanvasSize = Enum.AutomaticSize.Y,
	ScrollingDirection = Enum.ScrollingDirection.Y, ScrollBarThickness = 3, Parent = root },
	-- Studio's own menu, made for a finger: one flat panel with inset rows. The places screen draws the same
	-- menu natively (ui/StudioMenu.java): keep the two to the same measurements.
	{ corner(8), padding(6, 6, 6, 6), column(0) })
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
		signal(action)
	end
	if message then say(message, "info") end
end
-- Studio's shortcuts beside its File items, as its menu shows them (the helper presses the save and publish
-- ones: fill.py STUDIO_KEYS).
FILE_KEYS = { ["New"] = "Ctrl+N", ["Open from File"] = "Ctrl+O", ["Save to Roblox"] = "Ctrl+S",
	["Save to Roblox As"] = "Ctrl+Shift+S", ["Publish"] = "Alt+P", ["Publish As"] = "Alt+Shift+P",
	["Studio Settings"] = "Alt+S" }
-- Like Studio's menu rows: plain text left of a shortcut, no box around each; lit (rounded) only while pressed.
FILE_ROW, FILE_INDENT = 34, 12
-- The same rows for the app, which draws this menu itself on the phone (MobileOverlay.showFileMenu, posted
-- to /filemenu): native it opens and scrolls at once, whatever Studio's frame rate. Its taps come back as
-- "fileitem:LABEL".
FILE_LIST, FILE_ACTIONS = {}, {}
function fileItem(label, action, message)
	table.insert(FILE_LIST, { item = label })
	FILE_ACTIONS[label] = function() fileAction(action, message) end
	local b = make("TextButton", { AutoButtonColor = false, Text = label, TextSize = 16, TextXAlignment = Enum.TextXAlignment.Left,
		FontFace = Font.new(FONT, W.Regular), TextColor3 = T.text[1], Size = UDim2.new(1, 0, 0, FILE_ROW),
		BackgroundTransparency = 1, ZIndex = 41, Parent = fileMenu }, { corner(6), padding(0, 12, 0, FILE_INDENT) })
	b:SetAttribute("sdText", "text")
	if FILE_KEYS[label] then
		local k = text({ text = FILE_KEYS[label], size = 14, weight = W.Regular, color = "text3",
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
function fileSeparator(caption)
	table.insert(FILE_LIST, { separator = true, caption = caption })
	local holder = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 13), ZIndex = 41, Parent = fileMenu })
	local line = make("Frame", { BorderSizePixel = 0, Position = UDim2.new(0, FILE_INDENT, 0.5, 0),
		Size = UDim2.new(1, -2 * FILE_INDENT, 0, 1), ZIndex = 41, Parent = holder })
	bg(line, "strokeMuted")
	return holder
end
-- File > Theme: Auto (the phone's dark theme setting), Light or Dark. The app keeps the choice (fill.py
-- /theme/...) and the new theme comes back through /mode, which repaints everything (retheme).
THEME_TAPPED = 0
function themeRow()
	table.insert(FILE_LIST, { theme = true })
	-- "Theme", then a segmented switch: a sunken track with the picked segment raised in it.
	local SEG_W, SEG_H = 50, 26
	local trackW = 3 * SEG_W + 4
	local r = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, FILE_ROW + 6), ZIndex = 41, Parent = fileMenu }, { row(0) })
	local label = text({ text = "Theme", size = 16, weight = W.Regular, color = "text", frame = UDim2.new(1, -trackW - 4, 1, 0) })
	label.ZIndex, label.LayoutOrder, label.Parent = 41, 0, r
	make("UIPadding", { PaddingLeft = UDim.new(0, FILE_INDENT), Parent = label })
	local track = make("Frame", { Size = UDim2.fromOffset(trackW, SEG_H + 4), LayoutOrder = 1, ZIndex = 41, Parent = r },
		{ corner(7), padding(2, 2, 2, 2), row(0) })
	bg(track, "bg0")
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
			TextSize = 14, FontFace = Font.new(FONT, W.Regular), Size = UDim2.fromOffset(SEG_W, SEG_H), LayoutOrder = i,
			ZIndex = 42, Parent = track }, { corner(5) })
		buttons[choice] = b
		onTap(b, function() pickTheme(choice) end)
	end
	function pickTheme(choice)
		THEME_CHOICE, THEME_TAPPED = choice, os.clock()
		mark()
		task.spawn(function()
			pcall(function() _G.__sdHelper("/theme/" .. choice) end)
		end)
	end
	mark()
	THEME_MARK = mark
	retheme_hooks = retheme_hooks or {}
	table.insert(retheme_hooks, mark)
end
function fileMenuItems()
	fileItem("Desktop mode", "desktop")
	fileSeparator("Place")
	fileItem("New", "newplace")
	fileItem("Open from File", "openfile")
	fileItem("Open from Roblox", "places")
	fileItem("Recent", "recentplaces")
	fileSeparator()
	-- Local files have PlaceId 0 too; they must be closable with Studio's save prompt.
	fileItem("Close Place", "closeplace")
	fileSeparator("Import and export")
	-- Importing and exporting work on local files too, not only on places saved to Roblox.
	fileItem("Import", "import")
	fileItem("Import Model or Script", "importmodel")
	fileItem("Import into Script", "importscript")
	-- Studio's own commands through its menu (fill.py STUDIO_EXPORTS / STUDIO_MENU): an export is written
	-- to the runtime's /tmp and then saved where the user picks on the phone.
	for _, item in { "Export as .obj", "Export as glTF" } do
		fileItem(item, function()   -- Studio exports the selection
			if #Selection:Get() == 0 then say("Select what to export first", "info")
			else
				if allowPluginWidgets then allowPluginWidgets() end
				signal("export " .. item)
			end
		end)
	end
	if game.PlaceId == 0 then
		fileItem("Save", "save")
		fileItem("Save Copy", "export Download a Copy")
	end
	if game.PlaceId ~= 0 then
		fileSeparator("Roblox")
		fileItem("Save to Roblox", "save")
		fileItem("Save to Roblox with Notes", "menu Save to Roblox with Notes")
		fileItem("Save to Roblox As", "saveas")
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
	end
	-- Studio's own shortcuts, pressed on the X display by the helper (fill.py STUDIO_KEYS):
	-- Ctrl+S, Ctrl+Shift+S, Alt+P and Alt+Shift+P. The dialogs they open are mirrored natively. Publishing is
	-- also how a new or local place first goes to Roblox, so it is there for those too.
	fileSeparator("Publish")
	fileItem("Publish", "publish")
	fileItem("Publish As", "publishas")
	-- Studio's actions by their objectName (fill.py STUDIO_ACTIONS, studiomenu.dll "qaction").
	fileItem("Publish with Notes", "qaction publishToRobloxWithNotesAction")
	-- The selection's own: Studio's right-click items on an Explorer row, which the phone has no menu for.
	local function forSelection(label, action)
		fileItem(label, function()
			if #Selection:Get() == 0 then say("Select what to " .. label:lower() .. " first", "info")
			else signal("qaction " .. action) end
		end)
	end
	forSelection("Save Selection to Roblox", "publishSelectionToRobloxAction")
	forSelection("Publish to Package", "publishPackageAction")
	forSelection("Publish as Plugin", "publishAsPluginAction")
	forSelection("Save as Local Plugin", "selectionSaveAsPluginAction")
	fileSeparator("Studio")
	-- Studio's own Studio Settings window (shown by the app like Studio's other dialogs: taps click, drags scroll).
	fileItem("Studio Settings", "menu Studio Settings")
	themeRow()
	fileItem("Beta Features", "menu Beta Features")
	fileItem("Customize Shortcuts", "menu Customize Shortcuts")
	fileItem("Open Auto Saves", "autosaves")   -- Android's file picker, on the app's auto-saves folder
	fileItem("About Roblox Studio", "menu About Roblox Studio")
	fileItem("Exit", "closeplace")
end
fileMenuItems()
if not PLAY_DM then task.spawn(function()
	local body = game:GetService("HttpService"):JSONEncode(FILE_LIST)
	for _ = 1, 30 do   -- (the helper may still be starting)
		if pcall(function() _G.__sdHelper("/filemenu", body) end) then break end
		task.wait(1)
	end
end) end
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
	if object:IsA("LuaSourceContainer") and object.Parent then
		task.defer(function() pcall(function() plugin:OpenScript(object) end) end)
	end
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
	{ "Corner Wedge", "CornerWedgePart", nil, nil },
	{ "Cylinder", "Part", function(p) p.Shape = Enum.PartType.Cylinder; p.Size = Vector3.new(2, 2, 2) end, "Cylinder.png" },
}
for k, item in PARTS do
	local b = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, 36), LayoutOrder = k,
		ZIndex = 41, Parent = partMenu }, { corner(6), padding(0, 8), row(10) })
	bg(b, "bg3")
	local img = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(24, 24), ZIndex = 42, Parent = b,
		Image = CLASSIC and item[4] and (RIBBON .. "Insert/" .. item[4]) or "" })
	if not (CLASSIC and item[4]) then classIcon(img, item[2]) end
	local l = text({ text = item[1], size = 15, color = "text", order = 2 })
	l.ZIndex, l.Parent = 42, b
	onTap(b, function() insertPart(item[1]) end)
end
function insertPart(name)
	partMenu.Visible = false
	for _, item in PARTS do
		if item[1] == name then
			local part = Instance.new(item[2])
			if item[3] then item[3](part) end
			part.Anchored = true
			placeAhead(part)
			record("Insert " .. name, function() part.Parent = workspace end)
			selectInserted(part)
			return
		end
	end
end

-- Insert Object: every class this plugin may create (ReflectionService Permits.New), filtered by name.
local objectMenu = menuFrame("InsertObject", UDim2.fromOffset(300, 420))
do
	local header = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 36), ZIndex = 41, Parent = objectMenu })
	local title = text({ text = "Insert Object", size = 17, weight = W.Bold, color = "text", frame = UDim2.new(1, -44, 1, 0) })
	title.Position, title.ZIndex, title.Parent = UDim2.fromOffset(4, 0), 41, header
	local close = iconButton("close", { size = UDim2.fromOffset(34, 34), radius = 17, color = "text2", iconSize = 16,
		onTap = function() objectMenu.Visible = false end })
	close.AnchorPoint, close.Position, close.ZIndex, close.Parent = Vector2.new(1, 0.5), UDim2.fromScale(1, 0.5), 42, header
end
local objectFilter = field({ placeholder = "Search all objects", icon = "search", frame = UDim2.new(1, 0, 0, 38), order = 1 })
objectFilter.ZIndex, objectFilter.Parent = 41, objectMenu
local objectList = make("ScrollingFrame", { Active = true, BackgroundTransparency = 1, BorderSizePixel = 0, ZIndex = 41,
	Size = UDim2.new(1, 0, 1, -84), LayoutOrder = 2, CanvasSize = UDim2.new(), AutomaticCanvasSize = Enum.AutomaticSize.Y,
	ScrollingDirection = Enum.ScrollingDirection.Y, ScrollBarThickness = 3, Parent = objectMenu }, { column(0) })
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
	if object.Parent then
		selectInserted(object)
		if object:IsA("LuaSourceContainer") then
			task.defer(function() pcall(function() plugin:OpenScript(object) end) end)
		end
	end
	objectMenu.Visible = false
end
-- The menu's first page: what people insert most as tiles, then the rest of the usual objects by kind. It is
-- built once and kept (reopening draws nothing); searching covers every class.
do
	local COMMON = { "Part", "Model", "Folder", "Script", "LocalScript", "ModuleScript", "RemoteEvent", "ScreenGui" }
	local GROUPS = {
		{ "Parts", { "WedgePart", "CornerWedgePart", "TrussPart", "MeshPart", "SpawnLocation", "Seat", "VehicleSeat" } },
		{ "Interface", { "SurfaceGui", "BillboardGui", "Frame", "ScrollingFrame", "TextLabel", "TextButton", "TextBox",
			"ImageLabel", "ImageButton", "UICorner", "UIListLayout", "UIPadding", "UIStroke" } },
		{ "Scripting", { "RemoteFunction", "UnreliableRemoteEvent", "BindableEvent", "BindableFunction", "Configuration",
			"BoolValue", "IntValue", "NumberValue", "StringValue", "ObjectValue" } },
		{ "Effects", { "ParticleEmitter", "Beam", "Trail", "Fire", "Smoke", "Sparkles", "Highlight", "Decal", "Texture" } },
		{ "Lighting", { "PointLight", "SpotLight", "SurfaceLight", "Atmosphere", "Sky", "BloomEffect", "ColorCorrectionEffect" } },
		{ "Physics", { "Attachment", "WeldConstraint", "HingeConstraint", "RopeConstraint", "SpringConstraint", "AlignPosition",
			"AlignOrientation", "LinearVelocity", "AngularVelocity" } },
		{ "Sound and interaction", { "Sound", "SoundGroup", "ProximityPrompt", "ClickDetector", "Tool", "Humanoid", "Animation" } },
	}
	OBJECT_PAGE = { common = COMMON, groups = GROUPS }   -- (the app's own Insert Object: menuLists)
	local RESULTS = 60
	local home, results
	local function page(order)
		return make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, -6, 0, 0), AutomaticSize = Enum.AutomaticSize.Y,
			LayoutOrder = order, ZIndex = 41, Parent = objectList }, { column(0) })
	end
	local function heading(label, order, parent)
		local t = text({ text = label, size = 13, weight = W.Bold, color = "text3", frame = UDim2.new(1, 0, 0, 32) })
		t.TextYAlignment, t.LayoutOrder, t.ZIndex, t.Parent = Enum.TextYAlignment.Bottom, order, 42, parent
		make("UIPadding", { PaddingLeft = UDim.new(0, 6), PaddingBottom = UDim.new(0, 5), Parent = t })
	end
	local function note(message, order, parent)
		local t = text({ text = message, size = 14, color = "text3", align = Enum.TextXAlignment.Center, frame = UDim2.new(1, 0, 0, 52) })
		t.LayoutOrder, t.ZIndex, t.Parent = order, 42, parent
	end
	local function classImage(name, size, parent)
		local img = make("ImageLabel", { BackgroundTransparency = 1, Size = UDim2.fromOffset(size, size), ZIndex = 43, Parent = parent })
		classIcon(img, name)
		return img
	end
	local function objectRow(name, order, parent)
		local b = make("TextButton", { AutoButtonColor = false, Text = "", Size = UDim2.new(1, 0, 0, 42), LayoutOrder = order,
			BackgroundTransparency = 1, ZIndex = 42, Parent = parent }, { corner(8), padding(0, 8), row(12) })
		classImage(name, 20, b)
		local l = text({ text = name, size = 15.5, color = "text", order = 2 })
		l.ZIndex, l.Parent = 43, b
		b.MouseButton1Down:Connect(function() setOn(b, true, "hover") end)
		b.MouseButton1Up:Connect(function() setOn(b, false, "hover") end)
		b.MouseLeave:Connect(function() setOn(b, false, "hover") end)
		onTap(b, function() insertObject(name) end)
	end
	local function objectTile(name, order, parent)
		local b = make("TextButton", { AutoButtonColor = false, Text = "", LayoutOrder = order, ZIndex = 42, Parent = parent }, { corner(10) })
		bg(b, "bg3")
		local img = classImage(name, 26, b)
		img.AnchorPoint, img.Position = Vector2.new(0.5, 0), UDim2.new(0.5, 0, 0, 13)
		local l = text({ text = name, size = 12.5, color = "text2", align = Enum.TextXAlignment.Center, frame = UDim2.new(1, -6, 0, 18) })
		l.Position, l.ZIndex, l.Parent = UDim2.new(0, 3, 1, -26), 43, b
		b.MouseButton1Down:Connect(function() b.BackgroundColor3 = T.wash[1] end)
		b.MouseButton1Up:Connect(function() b.BackgroundColor3 = T.bg3[1] end)
		b.MouseLeave:Connect(function() b.BackgroundColor3 = T.bg3[1] end)
		onTap(b, function() insertObject(name) end)
	end
	local function buildHome()
		home, results = page(1), page(2)
		local can = {}
		for _, name in creatableClasses() do can[name] = true end
		local order = 0
		local function nextOrder() order += 1; return order end
		heading("Common", nextOrder(), home)
		local tiles = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 0), AutomaticSize = Enum.AutomaticSize.Y,
			LayoutOrder = nextOrder(), ZIndex = 41, Parent = home }, { make("UIGridLayout", { CellSize = UDim2.new(0.25, -5, 0, 78),
			CellPadding = UDim2.fromOffset(6, 6), SortOrder = Enum.SortOrder.LayoutOrder }) })
		for k, name in COMMON do if can[name] then objectTile(name, k, tiles) end end
		for _, group in GROUPS do
			heading(group[1], nextOrder(), home)
			for _, name in group[2] do if can[name] then objectRow(name, nextOrder(), home) end end
		end
		note(string.format("Search to find all %d objects", #creatableClasses()), nextOrder(), home)
	end
	function drawObjects()
		if not home then buildHome() end
		local q = (objectFilter.Text:lower():gsub("^%s+", ""):gsub("%s+$", ""))
		home.Visible, results.Visible = q == "", q ~= ""
		objectList.CanvasPosition = Vector2.zero
		if q == "" then return end
		for _, c in results:GetChildren() do if c:IsA("GuiObject") then c:Destroy() end end
		local shown, more = 0, false
		for _, name in creatableClasses() do
			if name:lower():find(q, 1, true) then
				if shown == RESULTS then more = true; break end
				shown += 1
				objectRow(name, shown, results)
			end
		end
		if shown == 0 then note("No objects match", 1, results)
		elseif more then note("Keep typing to narrow these down", shown + 1, results) end
	end
end
objectFilter:GetPropertyChangedSignal("Text"):Connect(drawObjects)
-- The Color menu: two tabs on top, Studio's classic BrickColor palette (128 swatches, the name of the one
-- under the finger) and a custom colour (a hue/saturation wheel, a value bar, Hex, RGB, Color3 and HSV
-- fields kept in step). Either colours every selected part (one undo step).
-- Built in its own scope: the plugin's top level is close to Luau's 200-local limit.
local paletteMenu, prepareColorMenu
do
paletteMenu = menuFrame("ColorMenu2", UDim2.fromOffset(428, 0))   -- (Studio's hex picker is 412 wide, +padding)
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
-- What the menu colours: the selected parts.
function paint(label, value)   -- value: a BrickColor or a Color3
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
	if paletteMenu.Visible and fitMenu then
		fitMenu(paletteMenu, root.AbsoluteSize / math.max(scaler.Scale, 0.01))
	end
end
for k, tab in { { "palette", "Palette" }, { "custom", "Custom" } } do
	local b = make("TextButton", { AutoButtonColor = false, Text = tab[2], TextSize = 18, FontFace = Font.new(FONT, W.Regular),
		Size = UDim2.new(0.5, 0, 1, 0), LayoutOrder = k, BorderSizePixel = 0, ZIndex = 42, Parent = paletteTabs })
	make("Frame", { Name = "Marker", BorderSizePixel = 0, BackgroundColor3 = T.cMarker[1], Size = UDim2.new(1, 0, 0, 2),
		ZIndex = 43, Parent = b })
	colorTabButtons[tab[1]] = b
	onTap(b, function() showColorTab(tab[1]) end)
end

-- Palette page
local paletteName = text({ text = "Color", size = 18, color = "text2", frame = UDim2.new(1, 0, 0, 22) })
paletteName.TextXAlignment, paletteName.ZIndex, paletteName.Parent = Enum.TextXAlignment.Center, 41, palettePage
-- Studio's BrickColor picker, as it lays it out (Foundation's BrickColorPicker.lua, from the C++ one in
-- RobloxCustomWidgets.cpp, read from Studio 0.746's ExtraContent): its 128 colours in its order on a diamond of
-- hexagons (13 rows; the 128th doesn't fit and is left out, as there), the twelve greys in a pill below, a tap taking
-- the hexagon whose centre is nearest, the part's colour ringed. Its sizes (tokens at scale 1): hexagons 28 x 32 on a
-- 16-unit step, rows round(17 * 1.5) apart, the ring 16 more; scaled down to the menu's width, never up.
local HEX_MAIN = {
	141, 301, 107, 26, 1012, 303, 1011, 304, 28, 1018, 302, 305, 306, 307, 308, 1021, 309, 310, 1019, 135, 102,
	23, 1010, 312, 313, 37, 1022, 1020, 1027, 311, 315, 1023, 1031, 316, 151, 317, 318, 319, 1024, 314, 1013,
	1006, 321, 322, 104, 1008, 119, 323, 324, 325, 320, 11, 1026, 1016, 1032, 1015, 327, 1005, 1009, 29, 328,
	1028, 208, 45, 329, 330, 331, 1004, 21, 332, 333, 24, 334, 226, 1029, 335, 336, 342, 343, 338, 1007, 339,
	133, 106, 340, 341, 1001, 1, 9, 1025, 337, 344, 345, 1014, 105, 346, 347, 348, 349, 1030, 125, 101, 350, 192,
	351, 352, 353, 354, 1002, 5, 18, 217, 355, 356, 153, 357, 358, 359, 360, 38, 361, 362, 199, 194, 363, 364,
	365, 1003
}
local HEX_BOTTOM = { 199, 194, 1002, 325, 348, 26, 302, 311, 320, 335, 1001, 1 }
local HEX_IMAGE, HEX_RECT, HEX_RECT_SIZE = "rbxasset://LuaPackages/Packages/_Index/FoundationImages/FoundationImages/SpriteSheets/img_set_3x_12.png",
	Vector2.new(932, 840), Vector2.new(72, 84)
local HEX_STEP, HEX_W, HEX_H, HEX_RING = 16, 28, 32, 16
local hexes, hexBounds = {}, nil   -- {brick, x, y, image}, and {minX, minY, width, height} in Studio units
do
	local colors = {}
	for _, id in HEX_MAIN do
		local ok, brick = pcall(BrickColor.new, id)
		if ok then table.insert(colors, brick) end
	end
	local radius = 7
	for r = 3, 20, 2 do
		if r * r - math.floor(r / 2) * (math.floor(r / 2) + 1) > #colors then radius = r - 2 break end
	end
	local rowStep, n = math.round((HEX_STEP + 1) * 1.5), 1
	local minX, maxX, minY, maxY = math.huge, -math.huge, math.huge, -math.huge
	for row = 0, radius - 1 do
		for col = 0, 2 * radius - 2 do
			local fromCenter = math.abs(math.floor(radius / 2) - row) + math.abs(math.floor((2 * radius - 1) / 2) - col)
			if fromCenter < radius and row % 2 == col % 2 and n <= #colors then
				local x, y = HEX_STEP * col, rowStep * row
				table.insert(hexes, { brick = colors[n], x = x, y = y })
				n += 1
				minX, maxX = math.min(minX, x - HEX_W / 2), math.max(maxX, x + HEX_W / 2)
				minY, maxY = math.min(minY, y - HEX_H / 2), math.max(maxY, y + HEX_H / 2)
			end
		end
	end
	hexBounds = { minX, minY, maxX - minX, maxY - minY }
end
HEX_PAGE = { hexes = hexes, bottom = HEX_BOTTOM }   -- (the app's own Color menu: menuLists)
local function hexImage(color, z, parent)
	return make("ImageLabel", { BackgroundTransparency = 1, Image = HEX_IMAGE, ImageRectOffset = HEX_RECT,
		ImageRectSize = HEX_RECT_SIZE, ImageColor3 = color, AnchorPoint = Vector2.new(0.5, 0.5), ZIndex = z, Parent = parent })
end
local hexGrid = make("TextButton", { AutoButtonColor = false, Text = "", BackgroundTransparency = 1, LayoutOrder = 1,
	ZIndex = 41, Parent = palettePage })
-- Studio's emphasis blue around the part's colour: over its neighbours (they would hide all but its corners), the
-- ringed hexagon over the ring.
local hexRing = hexImage(Color3.fromHex("3B8DF5"), 44, hexGrid)
hexRing.Visible = false
for _, h in hexes do h.image = hexImage(h.brick.Color, 43, hexGrid) end
local hexPill = make("TextButton", { AutoButtonColor = false, Text = "", LayoutOrder = 2, ZIndex = 41, BorderSizePixel = 0,
	Parent = palettePage }, { make("UICorner", { CornerRadius = UDim.new(1, 0) }) })
bg(hexPill, "bg3")
stroke("stroke").Parent = hexPill
local pillHexes = {}
for _, id in HEX_BOTTOM do
	local ok, brick = pcall(BrickColor.new, id)
	if ok then table.insert(pillHexes, { brick = brick, image = hexImage(brick.Color, 43, hexPill) }) end
end
local hexScale, hexSelected = 1, nil
local function layoutHexes()
	local width = paletteMenu.Size.X.Offset - 16 - HEX_RING   -- (room at the sides for the ring)
	if width <= 0 then return end
	local k = math.min(1, width / hexBounds[3])
	hexScale = k
	hexGrid.Size = UDim2.fromOffset(math.floor(hexBounds[3] * k), math.floor(hexBounds[4] * k))
	for _, h in hexes do
		h.image.Size = UDim2.fromOffset(HEX_W * k, HEX_H * k)
		h.image.Position = UDim2.fromOffset((h.x - hexBounds[1]) * k, (h.y - hexBounds[2]) * k)
	end
	hexGrid.Size = UDim2.fromOffset(math.floor(hexBounds[3] * k + HEX_RING * k), math.floor(hexBounds[4] * k + HEX_RING * k))
	local half = HEX_RING * k / 2
	for _, h in hexes do h.image.Position += UDim2.fromOffset(half, half) end
	-- The pill: as wide as the menu less 32, 40 high; its hexagons evenly spaced on whole units (as Studio).
	local pillW = math.floor(hexBounds[3] * k) - math.floor(32 * k)
	hexPill.Size = UDim2.fromOffset(pillW, math.floor(40 * k))
	local pad = 8 * k
	local stepX = math.floor((pillW - 2 * pad) / #pillHexes)
	local startX = pad + math.floor((pillW - 2 * pad - stepX * (#pillHexes - 1)) / 2)
	for i, h in pillHexes do
		h.image.Size = UDim2.fromOffset(HEX_W * k, HEX_H * k)
		h.image.Position = UDim2.fromOffset(startX + stepX * (i - 1), 20 * k)
	end
	-- Positioned after both grids so a ringed grey in the pill uses its updated position too.
	if hexSelected then
		hexRing.Size = UDim2.fromOffset((HEX_W + HEX_RING / 2) * k, (HEX_H + HEX_RING / 2) * k)
		hexRing.Position = hexSelected.image.Position
	end
end
paletteMenu:GetPropertyChangedSignal("Size"):Connect(layoutHexes)
layoutHexes()
-- Nearest centre (hexagons aren't boxes), within a hexagon's step of it, as Studio's onGridActivated.
local function hexAt(position)
	local k = hexScale * (hexGrid.AbsoluteSize.X / math.max(1, hexGrid.Size.X.Offset))
	local x = (position.X - hexGrid.AbsolutePosition.X) / k + hexBounds[1] - HEX_RING / 2
	local y = (position.Y - hexGrid.AbsolutePosition.Y) / k + hexBounds[2] - HEX_RING / 2
	local best, bestD = nil, math.huge
	for _, h in hexes do
		local d = (x - h.x) ^ 2 + (y - h.y) ^ 2
		if d < bestD then best, bestD = h, d end
	end
	return bestD < HEX_STEP * HEX_STEP and best or nil
end
local function pillAt(position)
	local rel = position.X - hexPill.AbsolutePosition.X
	local w = hexPill.AbsoluteSize.X
	local pad = 8 * (w / math.max(1, hexPill.Size.X.Offset)) * hexScale
	if rel < pad or rel > w - pad then return nil end
	return pillHexes[math.clamp(math.floor((rel - pad) / (w - 2 * pad) * #pillHexes) + 1, 1, #pillHexes)]
end
local hexPending = nil
on(hexGrid.InputBegan, function(input)
	hexPending = hexAt(input.Position)
	if hexPending then paletteName.Text = hexPending.brick.Name end
end)
on(hexPill.InputBegan, function(input)
	hexPending = pillAt(input.Position)
	if hexPending then paletteName.Text = hexPending.brick.Name end
end)
onTap(hexGrid, function() if hexPending then paint("Color " .. hexPending.brick.Name, hexPending.brick) end end)
onTap(hexPill, function() if hexPending then paint("Color " .. hexPending.brick.Name, hexPending.brick) end end)
-- The part's colour ringed (Studio rings the selected colour); nil clears it.
function ringHex(color)
	if hexSelected then hexSelected.image.ZIndex = 43 end
	hexSelected = findHex(color)
	hexRing.Visible = hexSelected ~= nil
	if hexSelected then
		hexRing.Parent = hexSelected.image.Parent
		hexSelected.image.ZIndex = 45
	end
	layoutHexes()
end
function findHex(color)
	if color then
		-- By BrickColor number with small channel tolerance (exact colours drift by a float), the greys in the pill too.
		local number = BrickColor.new(color).Number
		for _, list in { hexes, pillHexes } do
			for _, h in list do
				local c = h.brick.Color
				if h.brick.Number == number and math.abs(c.R - color.R) < 0.006
						and math.abs(c.G - color.G) < 0.006 and math.abs(c.B - color.B) < 0.006 then
					return h
				end
			end
		end
	end
	return nil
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
local valueMark = make("Frame", { AnchorPoint = Vector2.new(0.5, 0.5), Size = UDim2.new(1, 6, 0, 5), BackgroundColor3 = Color3.new(1, 1, 1),
	BorderSizePixel = 0, ZIndex = 43, Parent = valueBar }, { corner(2),
	make("UIStroke", { Color = Color3.fromHex("1A1B1E"), Thickness = 1.5 }) })
local preview = make("Frame", { Size = UDim2.fromOffset(40, WHEEL), BorderSizePixel = 0, LayoutOrder = 3, ZIndex = 42, Parent = pickRow },
	{ make("UIStroke", { Color = T.cGrid[1] }) })

local fields = {}
function fieldRow(order, label, keys)
	local r = make("Frame", { BackgroundTransparency = 1, Size = UDim2.new(1, 0, 0, 28), LayoutOrder = 10 + order, ZIndex = 41,
		Parent = customPage }, { row(4, Enum.HorizontalAlignment.Center) })
	local t = text({ text = label, size = 17, color = "text2", frame = UDim2.fromOffset(64, 28) })
	t.ZIndex, t.Parent = 42, r
	for k, key in keys do
		local f = field({ text = "", size = 17, frame = UDim2.fromOffset(keys[2] and 78 or 242, 26), order = k })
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
local apply = make("TextButton", { AutoButtonColor = false, Text = "Apply", TextSize = 18, FontFace = Font.new(FONT, W.Regular),
	TextColor3 = Color3.new(1, 1, 1), BackgroundColor3 = Color3.fromHex("00A2FF"), Size = UDim2.new(1, 0, 0, 32), LayoutOrder = 20,
	ZIndex = 42, Parent = customPage }, { corner(2) })

-- FitScale shrinks the whole dropdown in landscape. Keep labels readable
-- within their existing rows, without changing the hex grid or its hit targets.
make("UIScale", { Name = "FitScale", Parent = paletteMenu })
on(paletteMenu.FitScale:GetPropertyChangedSignal("Scale"), function()
	local k = math.max(paletteMenu.FitScale.Scale, 0.45)
	local title = math.min(22, math.round(18 / k))
	local body = math.min(21, math.round(17 / k))
	for _, b in colorTabButtons do b.TextSize = title end
	paletteName.TextSize, apply.TextSize = title, title
	for _, child in customPage:GetDescendants() do
		if child:IsA("TextBox") or child:IsA("TextLabel") then child.TextSize = body end
	end
end)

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
prepareColorMenu = function()
	paletteName.Text = "Color"
	local first = selectedParts()[1]
	if first then
		paletteName.Text = first.BrickColor.Name
		setColor(first.Color)   -- Custom starts from the part's colour
	end
	ringHex(first and first.Color or nil)
end
end

-- Menus made later (the Material grid, on first use) join the others: showMenu closes them, a tap outside closes them.
lateMenus = lateMenus or {}
function showMenu(menu)
	for _, m in { partMenu, objectMenu, fileMenu, colorMenu, insertMenu, paletteMenu, table.unpack(lateMenus) } do
		if m and m ~= menu then m.Visible = false end
	end
	menu.Visible = not menu.Visible
	if menu.Visible then
		local size = root.AbsoluteSize / math.max(scaler.Scale, 0.01)
		local w = math.min(menu.Size.X.Offset, size.X - 24)
		menu.Size = UDim2.new(0, w, menu.Size.Y.Scale, menu.Size.Y.Offset)
		-- Drops flush from the top bar like a ribbon dropdown (the app's own bar sits above y = 0), below the app's
		-- document tabs when they lie over the view.
		menu.Position = UDim2.fromOffset(math.max(12, (size.X - w) / 2), topCover())
		if menu == objectMenu then
			-- A wide sheet under the bar; the search box stays above the phone's keyboard.
			local top, wide = topCover(), math.min(size.X - 16, 460)
			objectMenu.Size = UDim2.fromOffset(wide, math.clamp(size.Y - top - 12, 200, 620))
			objectMenu.Position = UDim2.fromOffset((size.X - wide) / 2, top + 4)
			objectFilter.Text = ""
			drawObjects()
		else
			fitMenu(menu, size)
		end
	end
end
_G.__sdMenu = showMenu
-- A dropdown taller than the room under the bar (the phone on its side: ~300 units) is drawn smaller to fit, its
-- layout kept (Studio's hex picker stays a hex picker), centred again; never below 45%. Without it the Color page's
-- lower half, its greys and the Custom page's Apply were off the bottom, and Material lost its last rows.
function fitMenu(menu, size)
	local fit = menu:FindFirstChild("FitScale") or make("UIScale", { Name = "FitScale", Parent = menu })
	fit.Scale = 1
	task.defer(function()
		if not menu.Visible then return end
		local s = math.max(scaler.Scale, 0.01)
		local h = menu.AbsoluteSize.Y / s
		local room = size.Y - menu.Position.Y.Offset - 12
		local k = h > room and room > 0 and math.max(0.45, room / h) or 1
		local w = (menu.AbsoluteSize.X / s) * k   -- scaled width (AbsoluteSize updates on the next layout pass)
		fit.Scale = k
		menu.Position = UDim2.fromOffset(math.max(6, (size.X - w) / 2), menu.Position.Y.Offset)
	end)
end

---------------------------------------------------------------- the app's own menus (overlay/ViewportMenus.java)
-- Part, Insert Object, Material and Color are drawn by the app: drawn in here they are part of the 3D view, so below
-- 100 % resolution scale their text came out blurred. The lists they show are posted once; a pick comes back as
-- "act:pick KIND ARG" (ARG percent-encoded). The menus above stay for whatever cannot reach the app's.
MATERIALS = {
	"CorrodedMetal", "SmoothPlastic", "Plastic", "Snow", "Brick", "Cobblestone",
	"Concrete", "DiamondPlate", "Fabric", "Foil", "Glass", "Granite",
	"Grass", "Ice", "Marble", "Metal", "Neon", "Pebble",
	"Sand", "Slate", "Wood", "WoodPlanks", "ForceField", "Asphalt",
	"Basalt", "CrackedLava", "Glacier", "Ground", "LeafyGrass", "Limestone",
	"Mud", "Rock",
}
function menuLists()
	local lists = { parts = {}, common = OBJECT_PAGE.common, groups = OBJECT_PAGE.groups, classes = creatableClasses(),
		materials = MATERIALS, hexes = {}, greys = {} }
	for _, item in PARTS do table.insert(lists.parts, item[1]) end
	for _, h in HEX_PAGE.hexes do
		table.insert(lists.hexes, { h.brick.Number, h.brick.Name, h.brick.Color:ToHex(), h.x, h.y })
	end
	for _, id in HEX_PAGE.bottom do
		local brick = BrickColor.new(id)
		table.insert(lists.greys, { brick.Number, brick.Name, brick.Color:ToHex() })
	end
	return lists
end
-- What is selected, for a menu as it opens (ID says which one asked).
function menuState(id)
	local list, first = selectedParts(), nil
	for _, p in list do if not p:IsA("Terrain") then first = p; break end end
	local state = { id = id, parts = #list, applied = {}, custom = {} }
	if first then
		local hex = findHex(first.Color)
		state.color, state.name = first.Color:ToHex(), first.BrickColor.Name
		state.brick = hex and hex.brick.Number or nil
		state.material, state.variant = first.Material.Name, first.MaterialVariant
	else
		list = {}
		for _, d in workspace:GetDescendants() do
			if d:IsA("BasePart") then table.insert(list, d) end
			if #list >= 200 then break end
		end
	end
	local seen = {}
	for _, p in list do
		local key = p.Material.Name .. "|" .. p.MaterialVariant
		if not seen[key] and not p:IsA("Terrain") then
			seen[key] = true
			table.insert(state.applied, { p.Material.Name, p.MaterialVariant })
		end
	end
	for _, d in game:GetService("MaterialService"):GetDescendants() do
		if d:IsA("MaterialVariant") then table.insert(state.custom, { d.BaseMaterial.Name, d.Name }) end
	end
	return state
end
function applyMaterial(material, variant)
	local list = {}
	for _, p in selectedParts() do if not p:IsA("Terrain") then table.insert(list, p) end end
	if #list == 0 then say("Select a part first"); return end
	record("Material", function()
		for _, p in list do
			p.Material = (Enum.Material :: any)[material]
			p.MaterialVariant = variant or ""
		end
	end)
end
function menuPick(what)
	local kind, arg = what:match("^(%a+) ?(.*)$")
	arg = (arg or ""):gsub("%%(%x%x)", function(h) return string.char(tonumber(h, 16)) end)
	if kind == "part" then insertPart(arg)
	elseif kind == "insert" then insertObject(arg)
	elseif kind == "brick" then
		local brick = BrickColor.new(tonumber(arg) or 194)
		paint("Color " .. brick.Name, brick)
	elseif kind == "color" then
		local ok, color = pcall(Color3.fromHex, arg)
		if ok then paint("Color #" .. arg, color) end
	elseif kind == "material" then
		local material, variant = arg:match("^(%w+)|(.*)$")
		if material then applyMaterial(material, variant) end
	elseif kind == "manager" then
		Selection:Set({ game:GetService("MaterialService") })
		say("MaterialService selected", "ok")
	elseif kind == "undo" then undoNotice()
	elseif kind == "state" then postToApp("/menustate", menuState(arg))
	end
end
if not PLAY_DM then task.delay(1, function()
	local ok, body = pcall(function() return game:GetService("HttpService"):JSONEncode(menuLists()) end)
	if not ok then return end
	for _ = 1, 30 do   -- (the helper may still be starting)
		if pcall(function() _G.__sdHelper("/menus", body) end) then break end
		task.wait(1)
	end
end) end

---------------------------------------------------------------- ribbon actions (the app's merged Tools tab and bottom actions)
-- "act:NAME" from the app's ribbon. One global function with its own locals: the top level is at Luau's local limit.
function ribbonAct(name)
	if name:sub(1, 5) == "snap " then snapCommand(name:sub(6)); return end
	if name:sub(1, 5) == "pick " then menuPick(name:sub(6)); return end
	-- The phone's Back: an open menu closes; with none open, the selection is let go (as Escape-like as Android
	-- expects). Before, Back brought up the keyboard over the 3D view.
	if name == "dismissmenus" then
		for _, m in touchMenus or {} do
			if m and m.Visible then m.Visible = false end
		end
		return
	end
	if name == "back" then
		local closed = false
		for _, m in { partMenu, objectMenu, fileMenu, colorMenu, insertMenu, paletteMenu, table.unpack(lateMenus or {}) } do
			if m and m.Visible then m.Visible, closed = false, true end
		end
		if not closed then Selection:Set({}) end
		return
	end
	local function parts()
		local out, seen = {}, {}
		local function add(i)
			if i:IsA("BasePart") and not i:IsA("Terrain") and not seen[i] then seen[i] = true; table.insert(out, i) end
		end
		for _, i in selected() do
			add(i)
			for _, d in i:GetDescendants() do add(d) end
		end
		return out
	end
	local function toggle(prop, on, off)
		local list = parts()
		if #list == 0 then say("Select a part first"); return end
		local all = true
		for _, p in list do if not p[prop] then all = false; break end end
		record(all and off or on, function() for _, p in list do p[prop] = not all end end)
		say(all and off or on, "ok")
	end
	if name == "duplicate" then duplicateSelection()
	elseif name == "delete" then deleteSelection()
	elseif name == "zoom" then focusSelection()
	elseif name == "color" then
		if #selected() == 0 then say("Select a part first") elseif openPalette then openPalette() end
	elseif name == "anchor" then toggle("Anchored", "Anchored", "Unanchored")
	elseif name == "lock" then toggle("Locked", "Locked", "Unlocked")
	elseif name == "group" then
		local list = {}
		for _, i in selected() do
			if i.Parent and i.Parent ~= game and not i:IsA("Terrain") and not i:IsA("Camera") then table.insert(list, i) end
		end
		if #list == 0 then say("Select something to group"); return end
		local model = Instance.new("Model")
		if record("Group", function()
			model.Parent = list[1].Parent
			for _, i in list do i.Parent = model end
		end) then Selection:Set({ model }) end
	elseif name == "ungroup" then
		local out = {}
		for _, i in selected() do
			if (i:IsA("Model") or i:IsA("Folder")) and i.Parent and i.Parent ~= game and not i:IsA("Workspace") then
				record("Ungroup", function()
					for _, c in i:GetChildren() do c.Parent = i.Parent; table.insert(out, c) end
					i.Parent = nil
				end)
			end
		end
		if #out == 0 then say("Select a model to ungroup") else Selection:Set(out) end
	elseif name == "union" then
		local list = {}
		for _, i in selected() do if i:IsA("BasePart") and not i:IsA("Terrain") then table.insert(list, i) end end
		if #list < 2 then say("Select two or more parts to union"); return end
		task.spawn(function()
			local ok, result = pcall(function() return plugin:Union(list) end)
			if ok and result then Selection:Set({ result }) else say("Union failed: " .. tostring(result)) end
		end)
	elseif name == "negate" then
		local list = {}
		for _, i in selected() do if i:IsA("BasePart") and not i:IsA("Terrain") then table.insert(list, i) end end
		if #list == 0 then say("Select a part to negate"); return end
		task.spawn(function()
			local ok, result = pcall(function() return plugin:Negate(list) end)
			if ok and result then Selection:Set(result) else say("Negate failed: " .. tostring(result)) end
		end)
	elseif name == "separate" then
		local list = {}
		for _, i in selected() do if i:IsA("UnionOperation") then table.insert(list, i) end end
		if #list == 0 then say("Select a union to separate"); return end
		task.spawn(function()
			local ok, result = pcall(function() return plugin:Separate(list) end)
			if ok and result then Selection:Set(result) else say("Separate failed: " .. tostring(result)) end
		end)
	elseif name == "rig15" or name == "rig6" then
		task.spawn(function()
			local ok, rig = pcall(function()
				local look = Instance.new("HumanoidDescription")   -- Rig Builder's grey block rig (the default is black)
				for _, part in { "Head", "Torso", "LeftArm", "RightArm", "LeftLeg", "RightLeg" } do
					look[part .. "Color"] = Color3.fromRGB(163, 162, 165)
				end
				return game:GetService("Players"):CreateHumanoidModelFromDescription(look,
					name == "rig6" and Enum.HumanoidRigType.R6 or Enum.HumanoidRigType.R15)
			end)
			if not ok or not rig then say("Rig Builder failed: " .. tostring(rig)); return end
			rig.Name = "Rig"
			-- CreateHumanoidModelFromDescription locks every part, and Studio's Select (and the tap) skip locked
			-- parts: the rig could not be tapped, selected or dragged. Rig Builder's rigs are unlocked.
			for _, d in rig:GetDescendants() do
				if d:IsA("BasePart") then d.Locked = false end
			end
			local cam = workspace.CurrentCamera
			local at = cam.CFrame.Position + cam.CFrame.LookVector * 14
			rig:PivotTo(CFrame.new(math.round(at.X), math.max(math.round(at.Y), 3), math.round(at.Z)))
			record("Insert rig", function() rig.Parent = workspace end)
			Selection:Set({ rig })
		end)
	elseif name == "material" or name == "materialprep" then
		-- Studio's Material picker: search bar, grid/list toggle, Recents/Applied/Custom/Default filter chips,
		-- and a 3-column grid of real 3D Roblox ViewportFrame material spheres.
		local menu = root:FindFirstChild("MaterialMenu")
		if not menu then
			local recentMats = {}
			local activeFilter = "Default"
			local listMode = false
			local searchQuery = ""
			local matService = game:GetService("MaterialService")

			-- A blank button, not a Frame: a tap on its padding or between its chips is the menu's. Through a Frame
			-- (even an Active one) it reached the dismiss layer behind and closed the menu.
			menu = make("TextButton", { Name = "MaterialMenu", Visible = false, Text = "", AutoButtonColor = false,
				ZIndex = 40,
				Size = UDim2.fromOffset(440, 560), BackgroundColor3 = Color3.fromRGB(31, 33, 38),
				Parent = root }, { corner(12), padding(14, 14, 14, 14) })
			make("UIStroke", { Color = Color3.fromRGB(58, 62, 72), Thickness = 1.5, Parent = menu })
			make("UIListLayout", { FillDirection = Enum.FillDirection.Vertical, Padding = UDim.new(0, 10),
				SortOrder = Enum.SortOrder.LayoutOrder, Parent = menu })

			-- Row 1: Search bar + Grid/List toggle
			local topRow = make("Frame", { LayoutOrder = 1, Size = UDim2.new(1, 0, 0, 44),
				BackgroundTransparency = 1, ZIndex = 41, Parent = menu })
			local searchWrap = make("Frame", { Size = UDim2.new(1, -52, 1, 0),
				BackgroundColor3 = Color3.fromRGB(22, 24, 28), ZIndex = 42, Parent = topRow }, { corner(8) })
			local searchStroke = make("UIStroke", { Color = Color3.fromRGB(68, 72, 84), Thickness = 1.5, Parent = searchWrap })
			local mag = text({ text = "Q", size = 18, color = "text2", frame = UDim2.fromOffset(36, 44) })
			mag.Text = "\u{1F50D}"
			mag.TextSize = 16
			mag.TextXAlignment, mag.ZIndex, mag.Parent = Enum.TextXAlignment.Center, 43, searchWrap
			local searchBox = make("TextBox", {
				Position = UDim2.fromOffset(36, 0), Size = UDim2.new(1, -44, 1, 0),
				BackgroundTransparency = 1, ClearTextOnFocus = false, Text = "",
				PlaceholderText = "Search Materials", PlaceholderColor3 = Color3.fromRGB(140, 145, 158),
				TextColor3 = Color3.fromRGB(242, 244, 248), TextSize = 18, Font = Enum.Font.SourceSans,
				TextXAlignment = Enum.TextXAlignment.Left, ZIndex = 43, Parent = searchWrap,
			})
			searchBox.Focused:Connect(function()
				searchStroke.Color = Color3.fromRGB(59, 108, 255)
				searchStroke.Thickness = 2
			end)
			searchBox.FocusLost:Connect(function()
				searchStroke.Color = Color3.fromRGB(68, 72, 84)
				searchStroke.Thickness = 1.5
			end)
			local modeBtn = make("TextButton", { AutoButtonColor = false, Text = "≡",
				Position = UDim2.new(1, -44, 0, 0), Size = UDim2.fromOffset(44, 44),
				BackgroundColor3 = Color3.fromRGB(38, 40, 48), TextColor3 = Color3.fromRGB(228, 232, 240),
				TextSize = 24, Font = Enum.Font.SourceSansBold, ZIndex = 42, Parent = topRow }, { corner(8) })

			-- Row 2: Filter chips (Recents, Applied, Custom, Default)
			local chipRow = make("Frame", { LayoutOrder = 2, Size = UDim2.new(1, 0, 0, 36),
				BackgroundTransparency = 1, ZIndex = 41, Parent = menu })
			make("UIListLayout", { FillDirection = Enum.FillDirection.Horizontal, Padding = UDim.new(0, 6),
				SortOrder = Enum.SortOrder.LayoutOrder, Parent = chipRow })
			local chipBtns = {}
			local FILTERS = { "Recents", "Applied", "Custom", "Default" }

			-- Row 3: Scrollable material grid / list
			local scroll = make("ScrollingFrame", { LayoutOrder = 3, Size = UDim2.new(1, 0, 1, -152),
				BackgroundTransparency = 1, BorderSizePixel = 0, CanvasSize = UDim2.new(),
				AutomaticCanvasSize = Enum.AutomaticSize.Y, ScrollBarThickness = 5,
				ScrollBarImageColor3 = Color3.fromRGB(100, 106, 120), ZIndex = 41, Parent = menu })
			scrollers[scroll] = true   -- (a finger reaches Studio as a mouse: lists scroll by our own drag)
			local GRID_CELL = UDim2.new(1 / 3, -6, 0, 132)   -- sphere + its name; three across at any width
			local gridLayout = make("UIGridLayout", { CellSize = GRID_CELL,
				CellPadding = UDim2.fromOffset(8, 8), SortOrder = Enum.SortOrder.LayoutOrder, Parent = scroll })
			local emptyLbl = text({ text = "No matching materials", size = 17, color = "text2",
				frame = UDim2.new(1, 0, 0, 60) })
			emptyLbl.TextXAlignment, emptyLbl.Visible, emptyLbl.ZIndex, emptyLbl.Parent =
				Enum.TextXAlignment.Center, false, 42, scroll

			-- Row 4: Footer action bar (Material Manager)
			local footRow = make("Frame", { LayoutOrder = 4, Size = UDim2.new(1, 0, 0, 42),
				BackgroundTransparency = 1, ZIndex = 41, Parent = menu })
			local mgrBtn = make("TextButton", { AutoButtonColor = false, Text = "Material Manager",
				Size = UDim2.fromScale(1, 1), BackgroundColor3 = Color3.fromRGB(28, 30, 35),
				TextColor3 = Color3.fromRGB(235, 238, 245), TextSize = 17, Font = Enum.Font.SourceSansSemibold,
				ZIndex = 42, Parent = footRow }, { corner(8) })
			make("UIStroke", { Color = Color3.fromRGB(64, 68, 78), Thickness = 1.5, Parent = mgrBtn })
			onTap(mgrBtn, function()
				menu.Visible = false
				Selection:Set({ matService })
				say("MaterialService selected")
			end)

			-- Shared sphere camera + cached card pool keyed by "Material|Variant"
			local sphereCards = {}
			local function makeSphereCard(matName, variantName)
				local key = matName .. "|" .. (variantName or "")
				if sphereCards[key] then return sphereCards[key] end
				local displayName = variantName and variantName ~= "" and variantName
					or (matName:gsub("(%l)(%u)", "%1 %2"))
				local card = make("TextButton", { AutoButtonColor = false, Text = "",
					BackgroundColor3 = Color3.fromRGB(24, 26, 31), ZIndex = 42, Visible = false,
					Parent = scroll }, { corner(8) })
				local cardStroke = make("UIStroke", { Color = Color3.fromRGB(48, 51, 60), Thickness = 1, Parent = card })
				local vp = make("ViewportFrame", { Size = UDim2.new(1, -12, 1, -34),
					AnchorPoint = Vector2.new(0.5, 0), Position = UDim2.new(0.5, 0, 0, 6), BackgroundTransparency = 1,
					Ambient = Color3.fromRGB(168, 172, 182), LightColor = Color3.fromRGB(255, 255, 255),
					LightDirection = Vector3.new(-1, -1.2, -1), ZIndex = 43, Parent = card })
				make("UIAspectRatioConstraint", { AspectRatio = 1, Parent = vp })
				local ball = Instance.new("Part")
				ball.Shape = Enum.PartType.Ball
				ball.Size = Vector3.new(10, 10, 10)
				ball.Position = Vector3.zero
				ball.Color = Color3.fromRGB(220, 222, 228)
				ball.Anchored = true
				pcall(function() ball.Material = Enum.Material[matName] end)
				if variantName and variantName ~= "" then
					pcall(function() ball.MaterialVariant = variantName end)
				end
				ball.Parent = vp
				local cam = Instance.new("Camera")
				cam.FieldOfView = 44
				cam.CFrame = CFrame.lookAt(Vector3.new(0, 0, 13.4), Vector3.zero)
				cam.Parent = vp
				vp.CurrentCamera = cam

				local nameLbl = text({ text = displayName, size = 17, color = "text",
					frame = UDim2.new(1, -68, 1, 0) })
				nameLbl.Position = UDim2.fromOffset(60, 0)
				nameLbl.TextXAlignment = Enum.TextXAlignment.Left
				nameLbl.TextTruncate = Enum.TextTruncate.AtEnd
				nameLbl.ZIndex = 43
				nameLbl.Parent = card

				onTap(card, function()
					menu.Visible = false
					if #parts() == 0 then say("Select a part first"); return end
					applyMaterial(matName, variantName)
					-- Push to front of Recents
					for idx = #recentMats, 1, -1 do
						if recentMats[idx].mat == matName and recentMats[idx].variant == (variantName or "") then
							table.remove(recentMats, idx)
						end
					end
					table.insert(recentMats, 1, { mat = matName, variant = variantName or "" })
					if #recentMats > 18 then table.remove(recentMats) end
				end)

				local entry = { card = card, stroke = cardStroke, vp = vp, lbl = nameLbl,
					mat = matName, variant = variantName or "", display = displayName }
				sphereCards[key] = entry
				return entry
			end

			local function refreshMaterialGrid(resetScroll)
				for _, f in FILTERS do
					local cb = chipBtns[f]
					if cb then
						local on = (f == activeFilter)
						cb.BackgroundColor3 = on and Color3.fromRGB(62, 66, 78) or Color3.fromRGB(38, 40, 48)
						cb.TextColor3 = on and Color3.fromRGB(245, 247, 252) or Color3.fromRGB(178, 182, 194)
					end
				end
				modeBtn.Text = listMode and "⊞" or "≡"
				gridLayout.CellSize = listMode and UDim2.new(1, -10, 0, 54) or GRID_CELL
				gridLayout.CellPadding = listMode and UDim2.fromOffset(0, 6) or UDim2.fromOffset(8, 8)

				-- (No card is hidden and shown again: a ViewportFrame shown again draws its sphere anew, and on each
				-- open the spheres blinked out and came back one by one.)
				local shown = {}

				-- Gather items for the active filter
				local items = {}
				if activeFilter == "Recents" then
					for _, r in recentMats do table.insert(items, r) end
				elseif activeFilter == "Applied" then
					local seen = {}
					local source = parts()
					if #source == 0 then
						for _, d in workspace:GetDescendants() do
							if d:IsA("BasePart") then table.insert(source, d) end
							if #source >= 200 then break end
						end
					end
					for _, p in source do
						local k = p.Material.Name .. "|" .. p.MaterialVariant
						if not seen[k] then
							seen[k] = true
							table.insert(items, { mat = p.Material.Name, variant = p.MaterialVariant })
						end
					end
				elseif activeFilter == "Custom" then
					for _, d in matService:GetDescendants() do
						if d:IsA("MaterialVariant") then
							table.insert(items, { mat = d.BaseMaterial.Name, variant = d.Name })
						end
					end
				else
					for _, m in MATERIALS do
						table.insert(items, { mat = m, variant = "" })
					end
				end

				-- Highlight current selection's material if any
				local selList = parts()
				local selMat = #selList > 0 and selList[1].Material.Name or nil
				local selVar = #selList > 0 and selList[1].MaterialVariant or ""

				local q = string.lower(searchQuery)
				local shownCount = 0
				for idx, it in items do
					local entry = makeSphereCard(it.mat, it.variant)
					local match = (q == "") or (string.find(string.lower(entry.display), q, 1, true) ~= nil)
						or (string.find(string.lower(entry.mat), q, 1, true) ~= nil)
					if match then
						shownCount += 1
						entry.card.LayoutOrder = shownCount
						shown[entry] = true
						local isCurrent = (selMat ~= nil and entry.mat == selMat and entry.variant == selVar)
						entry.stroke.Color = isCurrent and Color3.fromRGB(59, 108, 255) or Color3.fromRGB(48, 51, 60)
						entry.stroke.Thickness = isCurrent and 1.8 or 1
						if listMode then
							entry.vp.AnchorPoint = Vector2.zero
							entry.vp.Size = UDim2.fromOffset(44, 44)
							entry.vp.Position = UDim2.fromOffset(8, 5)
							entry.lbl.Size, entry.lbl.Position = UDim2.new(1, -68, 1, 0), UDim2.fromOffset(60, 0)
							entry.lbl.TextXAlignment, entry.lbl.TextSize = Enum.TextXAlignment.Left, 17
						else
							-- Studio's picker: the sphere, its name centred underneath.
							entry.vp.AnchorPoint = Vector2.new(0.5, 0)
							entry.vp.Size = UDim2.new(1, -12, 1, -34)
							entry.vp.Position = UDim2.new(0.5, 0, 0, 6)
							entry.lbl.Size, entry.lbl.Position = UDim2.new(1, -8, 0, 24), UDim2.new(0, 4, 1, -27)
							entry.lbl.TextXAlignment, entry.lbl.TextSize = Enum.TextXAlignment.Center, 14
						end
					end
				end
				for _, entry in sphereCards do
					local want = shown[entry] == true
					if entry.card.Visible ~= want then entry.card.Visible = want end
				end
				emptyLbl.Visible = (shownCount == 0)
				if resetScroll then scroll.CanvasPosition = Vector2.zero end
			end

			for idx, f in FILTERS do
				local cb = make("TextButton", { AutoButtonColor = false, Text = f, LayoutOrder = idx,
					AutomaticSize = Enum.AutomaticSize.X, Size = UDim2.fromOffset(0, 36),
					TextSize = 16, Font = Enum.Font.SourceSansSemibold, ZIndex = 42, Parent = chipRow },
					{ corner(8), padding(0, 14, 0, 14) })
				chipBtns[f] = cb
				onTap(cb, function()
					activeFilter = f
					refreshMaterialGrid(true)
				end)
			end
			onTap(modeBtn, function()
				listMode = not listMode
				refreshMaterialGrid(true)
			end)
			searchBox:GetPropertyChangedSignal("Text"):Connect(function()
				searchQuery = searchBox.Text
				refreshMaterialGrid(true)
			end)
			menu:GetPropertyChangedSignal("Visible"):Connect(function()
				if menu.Visible then refreshMaterialGrid(false) end
			end)
			if registerMenu then registerMenu(menu) end   -- (outside taps and the other menus close it)
			-- Its 32 spheres made up front (each a ViewportFrame with its own part and camera): made on the first
			-- tap, the menu took long enough to come up that a second tap went in and closed it again.
			refreshMaterialGrid(true)
		end
		if name == "materialprep" then return end
		-- A second tap while it is still coming up (a slow phone) is not a close.
		local openedAt = menu:GetAttribute("sdOpenedAt") or 0
		if menu.Visible and os.clock() - openedAt < 0.6 then return end
		-- Minimum 340 logical height keeps one full 132-unit grid card row + label clear of the 42-unit Material
		-- Manager footer (28 padding + 152 chrome = 180, leaving >= 160 for scroll); fitMenu scales it cleanly on
		-- short landscape screens instead of slicing the card labels in half.
		local room = root.AbsoluteSize.Y / math.max(scaler.Scale, 0.01) - topCover() - 12
		menu.Size = UDim2.fromOffset(440, math.clamp(math.floor(room), 340, 560))
		showMenu(menu)   -- (flush under the bar and the document tabs, like the other ribbon dropdowns)
		if menu.Visible then menu:SetAttribute("sdOpenedAt", os.clock()) end
	end
end
-- The Material menu built a while after the plugin starts (editing only), so its first tap only shows it.
-- On <= 3 GB devices (SD_LOW_MEMORY=2), defer building its 32 3D ViewportFrame spheres until first tap
-- so they do not compile 32 PBR shaders and allocate 32 offscreen render targets during place load.
if not PLAY_DM and SD_LOW_MEM ~= 2 then
	task.delay(15, function()
		if appMobile then return end   -- (the app draws its own, without 32 3D previews kept in memory)
		if not root:FindFirstChild("MaterialMenu") then pcall(ribbonAct, "materialprep") end
	end)
end
openPalette = function()
	prepareColorMenu()
	showMenu(paletteMenu)
	-- Under the selection strip, like a ribbon dropdown, rather than over the top bar. Mobile mode hides the
	-- strip (it still has a position, well down the view): there showMenu's flush drop from the bar stands.
	if paletteMenu.Visible and chip.Visible then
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
	local menus = { partMenu, objectMenu, fileMenu, colorMenu, insertMenu, modeMenu, paletteMenu }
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
	function registerMenu(m)
		table.insert(menus, m)
		lateMenus = lateMenus or {}
		table.insert(lateMenus, m)
		on(m:GetPropertyChangedSignal("Visible"), sync)
		on(m:GetPropertyChangedSignal("Visible"), function() if appMobile and scanMenus then task.defer(scanMenus) end end)
	end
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
	if not ((not testing and RunService:IsEdit()) or (PLAY_DM and gui.Parent and gui.Enabled)) then return end
	if input.UserInputType ~= Enum.UserInputType.MouseButton1 and input.UserInputType ~= Enum.UserInputType.Touch then return end
	local p = pointer(input)
	if dragMovedAt == math.huge then dragMovedAt = os.clock() end   -- a drag whose finger-up was never seen
	if inside(orbitPad, p) then drag = { kind = "orbit", last = p, start = p, pivot = viewPivot() }
	elseif inside(panPad, p) then drag = { kind = "pan", last = p, start = p, pivot = viewPivot() }
	else
		-- The topmost list under the finger: the menus' lists can overlap, and `scrollers` is a hash,
		-- so the one behind used to scroll whenever that came first.
		local hit
		for sf in scrollers do
			if inside(sf, p) and (not hit or sf.ZIndex > hit.ZIndex) then hit = sf end
		end
		-- A touch on an open menu is the menu's, not a drag of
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
	if not ((not testing and RunService:IsEdit()) or (PLAY_DM and gui.Parent and gui.Enabled)) then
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
if not PLAY_DM then
	local function terrainCheck()
		local on = CoreGui:FindFirstChild("BrushVisual") ~= nil
		if on == terrainBrush then return end
		terrainBrush = on
		if on then cameraDrag = nil end
		cameraSurface.Visible = surfaceWanted(currentTool)
		if notifyHandles then notifyHandles(0.03, false) end
	end
	on(CoreGui.ChildAdded, function(c) if c.Name == "BrushVisual" then task.defer(terrainCheck) end end)
	on(CoreGui.ChildRemoved, function(c) if c.Name == "BrushVisual" then task.defer(terrainCheck) end end)
	-- (And now and then: the brush's folder could be named after it was put in CoreGui.)
	task.spawn(function()
		while alive do
			terrainCheck()
			task.wait(SD_LOW_MEM == 2 and 3 or 1)
		end
	end)
end
on(UIS.InputEnded, function(input)
	if cameraDrag and (input == cameraDrag.input or
		(not cameraDrag.input and input.UserInputType == Enum.UserInputType.MouseButton1)) then cameraDrag = nil end
end)
on(cameraSurface:GetPropertyChangedSignal("Visible"), function()
	if not cameraSurface.Visible then cameraDrag = nil end
end)
on(UIS.WindowFocusReleased, function()
	cameraDrag = nil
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
-- (centered: the knob is known to be at rest, so releasing it again writes nothing.)
local appStick = { axis = Vector2.zero, at = 0, centered = true }
function moveStick(p)
	local delta = (p - (stick.AbsolutePosition + stick.AbsoluteSize / 2)) / (stick.AbsoluteSize.X * 0.35)
	if delta.Magnitude > 1 then delta = delta.Unit end
	stickAxis = delta.Magnitude < 0.12 and Vector2.zero or delta
	stickKnob.Position = UDim2.fromScale(0.5 + delta.X * 0.35, 0.5 + delta.Y * 0.35)
	appStick.centered = false
end
-- Also called every frame while the stick is hidden (a play test, desktop mode): when it is already at rest,
-- nothing is allocated or written across to the engine.
function releaseStick()
	if appStick.centered and not stickHeld and stickTouch == nil and stickAxis == Vector2.zero
		and appStick.axis == Vector2.zero then return end
	stickHeld, stickAxis, appStick.axis = false, Vector2.zero, Vector2.zero
	stickTouch = nil
	stickKnob.Position = UDim2.fromScale(0.5, 0.5)
	appStick.centered = true
end
hideCameraControls = function()
	-- (Every frame in a play test: properties are only written when they change.)
	if cameraSurface.Visible then cameraSurface.Visible = false end
	if stick.Visible then stick.Visible = false end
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
	if testing or PLAY_DM then hideCameraControls(); return end
	if cameraZoomPending == 0 and not stickHeld and appStick.centered and stickAxis == Vector2.zero then return end
	if appMobile and gui.Enabled and math.abs(cameraZoomPending) > 0.00001 then
		local amount = cameraZoomPending * (1 - math.exp(-math.min(dt, 0.1) * 18))
		cameraZoomPending -= amount
		if math.abs(cameraZoomPending) <= 0.00001 then cameraZoomPending = 0 end
		local c = cam()
		local distance = math.max((c.Focus.Position - c.CFrame.Position).Magnitude, 10)
		local step = c.CFrame.LookVector * distance * amount
		c.CFrame += step
		c.Focus += step
	elseif not gui.Enabled then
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
	PlayerList = true, HeadsetDisconnectedDialog = true, ThemeProvider = true, PivotHoverHighlight = true }
function foreignWindows(blocks, vs)
	local inset = Vector2.zero
	pcall(function() inset = game:GetService("GuiService"):GetGuiInset() end)
	local whole = vs.X * vs.Y
	-- Something a finger can see or use: a filled box, a control, or a label/image that draws.
	local function drawn(f)
		return f.BackgroundTransparency < 1 or f:IsA("GuiButton") or f:IsA("TextBox") or f:IsA("ScrollingFrame")
			or (f:IsA("ImageLabel") and f.Image ~= "" and f.ImageTransparency < 1)
			or (f:IsA("TextLabel") and f.Text ~= "" and f.TextTransparency < 1)
	end
	local gy, gh = gui.AbsolutePosition.Y, gui.AbsoluteSize.Y
	local sy = (gh > 0 and gy ~= 0) and (vs.Y / gh) or 1
	local function windows(parent, off, depth)
		for _, f in parent:GetChildren() do
			if #blocks >= 120 then return end
			if f:IsA("GuiObject") and f.Visible then
				local size = f.AbsoluteSize
				if size.X * size.Y >= whole * 0.6 then
					-- A container over the whole view (windows inside it): its windows, not it.
					if depth < 6 then windows(f, off, depth + 1) end
				elseif size.X >= 8 and size.Y >= 8 and drawn(f) then
					local y = (f.AbsolutePosition.Y + off.Y - gy) * sy
					table.insert(blocks, { f.AbsolutePosition.X + off.X, y, size.X, size.Y * sy })
				elseif depth < 7 then
					-- An invisible holder (Moon Animator's spans the view's left half, over the stick): what it
					-- holds, not its whole area, or the stick and the camera under it stop answering.
					windows(f, off, depth + 1)
				end
			elseif (f:IsA("Folder") or f:IsA("Configuration")) and depth < 6 then
				-- Eclipse Animator nests its Primary/Animator windows inside Frame > Folder(Tabs) and popups inside
				-- Folder(Components)/Folder(MenuBarDropdowns).
				windows(f, off, depth + 1)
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
-- What a click at viewport X, Y picks, as Studio's Select does: the first part that is not Locked and not invisible.
-- (A rig's HumanoidRootPart, invisible and often Locked, sits exactly over its Torso: the plain first hit was that
-- part, taken for "nothing", so tapping a rig unselected instead of selecting it.) A locked part that is seen (the
-- Baseplate) still ends the search: nothing is picked behind it.
function pickAt(x, y)
	local ray = cam():ViewportPointToRay(x, y)
	local params = RaycastParams.new()
	params.FilterType = Enum.RaycastFilterType.Exclude
	local skip = {}
	for _ = 1, 8 do
		params.FilterDescendantsInstances = skip
		local hit = workspace:Raycast(ray.Origin, ray.Direction * 5000, params)
		if not hit then return nil end
		local part = hit.Instance
		local invisible = part:IsA("BasePart") and part.Transparency >= 1 and not part:IsA("Terrain")
		if not invisible then return hit end
		table.insert(skip, part)
	end
	return nil
end
-- Tools whose freeform drag moves the selected parts (Box Select's drag draws its box instead).
function partDragTool()
	return currentTool == "select" or currentTool == "move" or currentTool == "scale" or currentTool == "rotate"
end
-- The selection's unlocked parts on screen (a model's own parts), at most 48. Kept until the selection or the tool
-- changes (or DRAG_PARTS_KEEP s pass: a part added to a selected model): handlesState and handleGrips ask for it
-- every 0.15 s while the camera moves, and a selected model's GetDescendants each time was most of that.
-- (Globals: the top level is at Luau's local limit.)
dragPartsCache, dragPartsAt, DRAG_PARTS_KEEP = nil, 0, 2
function selectedDragParts()
	if dragPartsCache and os.clock() - dragPartsAt < DRAG_PARTS_KEEP then return dragPartsCache end
	local parts = {}
	local function take(o)
		if #parts < 48 and o:IsA("BasePart") and not o.Locked and not o:IsA("Terrain") and o:IsDescendantOf(workspace) then
			table.insert(parts, o)
		end
	end
	for _, o in Selection:Get() do
		if #parts >= 48 then break end
		take(o)
		if o:IsA("Model") or o:IsA("Folder") then
			for _, d in o:GetDescendants() do
				if #parts >= 48 then break end
				take(d)
			end
		end
	end
	dragPartsCache, dragPartsAt = parts, os.clock()
	return parts
end
on(Selection.SelectionChanged, function() dragPartsCache = nil end)
-- The transform tools' keyboard hint panel (DraggerFramework's HotkeyUsageInfo/HotkeyHelp, and the "summon
-- handles" note, both portalled into CoreGui as SummonHandlesNoteGui) sits in the view's bottom right corner:
-- a phone has no keyboard for it and it covers the place, so it stays hidden in the mobile view.
if not PLAY_DM then
	local function hideHint(g)
		if g.Name ~= "SummonHandlesNoteGui" or not g:IsA("ScreenGui") then return end
		local function apply() if appMobile and g.Enabled then g.Enabled = false end end
		apply()
		on(g:GetPropertyChangedSignal("Enabled"), apply)
	end
	pcall(function()
		for _, g in CoreGui:GetChildren() do hideHint(g) end
		on(CoreGui.ChildAdded, function(g) pcall(hideHint, g) end)
	end)
end
-- 3D handles shown by Studio's transform tools (Move, Scale, Rotate in CoreGui.DraggerUI) and other plugins
-- (Moon Animator, Eclipse: Handles, ArcHandles, HandleAdornments). A finger starting on one works it as the
-- mouse while fingers off the handles stay free to rotate and move the camera: each handle's screen area goes
-- to the app as a "grip".
do
	local handleSet = {}
	local draggerHandles = {}
	sdDraggerHandles = function() return draggerHandles end   -- (global: the Server view's hdrag)
	-- Interactive DraggerFramework handle adornments inside CoreGui.DraggerUI (skip duplicate
	-- Dimmed*/Hidden*/Bright* copies and decorative snap/pivot/grid/tick adornments).
	local DRAGGER_HANDLES = {
		Shaft = "CylinderHandleAdornment",       -- MoveHandleView arrow shaft
		Head = "ConeHandleAdornment",            -- MoveHandleView arrow tip
		Box = "BoxHandleAdornment",              -- MovePlanarHandleView planar handle
		Handle = "SphereHandleAdornment",        -- ScaleHandleView resize ball
		OnTopHandle = "CylinderHandleAdornment", -- RotateHandleView rotation ring
		Ball = "SphereHandleAdornment",          -- RotateBallHandleView trackball
	}
	local function isDraggerHandle(o)
		local class = DRAGGER_HANDLES[o.Name]
		if not class or not o:IsA(class) then return false end
		if o.Name == "Box" then
			return o.Parent ~= nil and o.Parent.Name:sub(1, 5) == "Plane"
		elseif o.Name == "Ball" then
			return o.Parent ~= nil and o.Parent.Name == "Trackball"
		end
		return true
	end
	local handleConns = {}
	local function disconnectHandle(o)
		local list = handleConns[o]
		if list then
			handleConns[o] = nil
			for _, c in list do pcall(function() c:Disconnect() end) end
		end
	end
	local function watchHandle(o)
		if o:IsA("HandlesBase") or (o:IsA("HandleAdornment") and not o:IsA("WireframeHandleAdornment")) then
			if o:FindFirstAncestor("DraggerUI") then
				if isDraggerHandle(o) then
					draggerHandles[o] = true
					if notifyHandles then notifyHandles() end
				end
			else
				handleSet[o] = true
				-- Plugins like SBS/F3X reuse a single Handles/ArcHandles instance and toggle Adornee/Visible
				-- when switching tools: watch property changes so grips publish immediately.
				if not handleConns[o] then
					local list = {}
					for _, prop in { "Visible", "Adornee", "Faces", "Axes" } do
						local ok, sig = pcall(function() return o:GetPropertyChangedSignal(prop) end)
						if ok and sig then
							table.insert(list, on(sig, function()
								if notifyHandles then notifyHandles(0.03, false) end
							end))
						end
					end
					handleConns[o] = list
				end
				if notifyHandles then notifyHandles() end
			end
		end
	end
	-- The editor watches CoreGui and workspace; a play test (Server and Client DMs) watches only CoreGui
	-- (Studio's DraggerUI transform handles), never scanning the running game's workspace.
	for _, where in PLAY_DM and { CoreGui } or { CoreGui, workspace } do
		pcall(function()
			for _, d in where:GetDescendants() do watchHandle(d) end
			on(where.DescendantAdded, watchHandle)
			on(where.DescendantRemoving, function(d)
				if handleSet[d] or draggerHandles[d] then
					handleSet[d] = nil
					draggerHandles[d] = nil
					disconnectHandle(d)
					if notifyHandles then notifyHandles() end
				end
			end)
		end)
	end
	-- Studio draws Handles' arrows a fixed size on screen: about 130 viewport pixels.
	local HANDLE_PX = 140
	function handlesState()
		local c = cam()
		local cf = c.CFrame
		local vs = c.ViewportSize
		local px, py, pz = cf.Position.X, cf.Position.Y, cf.Position.Z
		local lx, ly, lz = cf.LookVector.X, cf.LookVector.Y, cf.LookVector.Z
		local sx, sy, sz, n = 0, 0, 0, 0
		-- Studio's own transform tools, and any other DraggerFramework handles up with another tool: Studio's Select
		-- draws none, so those are a plugin's (the Animation Editor's joint rings and arrows, in CoreGui.DraggerUI as
		-- well): left out, a finger on them turned the camera (2026-11-27).
		if currentTool == "move" or currentTool == "scale" or currentTool == "rotate" or next(draggerHandles) ~= nil then
			for o in draggerHandles do
				local ok, p, l = pcall(function()
					if not o.Parent or not o.Visible then return nil end
					local hcf = o.CFrame
					return hcf.Position, hcf.LookVector
				end)
				if ok and p and l then sx += p.X + l.X; sy += p.Y + l.Y; sz += p.Z + l.Z; n += 1 end
			end
		end
		for o in handleSet do
			local ok, p = pcall(function()
				if not o.Parent or not o.Visible then return nil end
				if o:IsA("HandlesBase") then
					local a = o.Adornee
					return a and a:IsA("BasePart") and a.Position or nil
				end
				return o.CFrame.Position
			end)
			if ok and p then sx += p.X; sy += p.Y; sz += p.Z; n += 1 end
		end
		if partDragTool() then
			for _, part in selectedDragParts() do
				local p = part.Position
				sx += p.X; sy += p.Y; sz += p.Z; n += 1
			end
		end
		return string.format("%.2f,%.2f,%.2f,%.3f,%.3f,%.3f,%.0f,%.0f,%d,%.2f,%.2f,%.2f",
			px, py, pz, lx, ly, lz, vs.X, vs.Y, n, sx, sy, sz)
	end
	function handleGrips(vs)
		local c = cam()
		local tanHalf = math.tan(math.rad(c.FieldOfView) / 2)
		local grips = {}
		local function adornee(a, allowTerrain)
			if not a or not a:IsDescendantOf(game) then return nil end
			if a:IsA("Terrain") then return allowTerrain and CFrame.new() or nil end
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
			if x1 - x0 >= 4 and y1 - y0 >= 4 and (x1 - x0) * (y1 - y0) < vs.X * vs.Y * 0.4 and #grips < 96 then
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
		-- DraggerUI grips match DraggerFramework's 3D hitTest tolerances closely (tight pad so touches
		-- outside a handle rotate the camera rather than missing into Studio's box selection).
		local function addAdornment(o, isDragger)
			local cf = adornee(o.Adornee, true)
			if not cf or o.Transparency >= 1 then return end
			local at = cf * o.CFrame
			if o:IsA("LineHandleAdornment") then
				add({ at.Position, at.Position + at.LookVector * o.Length }, 0, 18 + o.Thickness / 2)   -- (Thickness: pixels)
			elseif o:IsA("ConeHandleAdornment") then
				local r = isDragger and o.Radius * 1.4 or o.Radius
				add({ at.Position, at.Position + at.LookVector * o.Height }, r, isDragger and 2 or 16)
			elseif o:IsA("CylinderHandleAdornment") then
				local inner = o.InnerRadius
				if inner and inner > 0 and o.Radius > inner then
					-- Hollow ring or arc (Rotate handles): small grips along the perimeter so the open
					-- interior stays free for one-finger camera rotation.
					local mid = (o.Radius + inner) / 2
					local thick = isDragger and math.max((o.Radius - inner) * 1.5, mid * 0.06)
						or math.max((o.Radius - inner) / 2, o.Height / 2)
					local deg = math.clamp(o.Angle or 360, 0, 360)
					if deg <= 0 then return end
					local steps = math.max(2, math.ceil(deg / 30))
					local right, up = at.RightVector, at.UpVector
					local pad = isDragger and 2 or 16
					local prev = nil
					for i = 0, steps do
						local a = math.rad(deg * i / steps)
						local pt = at.Position + (right * math.cos(a) + up * math.sin(a)) * mid
						if prev then add({ prev, pt }, thick, pad) end
						prev = pt
					end
				else
					local halfH = o.Height / 2
					local r = isDragger and o.Radius * 3.0 or o.Radius
					local pad = isDragger and 2 or 16
					local p0 = at.Position - at.LookVector * halfH
					local p1 = at.Position + at.LookVector * halfH
					if isDragger and o.Height > o.Radius * 3 then
						add({ p0, at.Position }, r, pad)
						add({ at.Position, p1 }, r, pad)
					else
						add({ p0, p1 }, r, pad)
					end
				end
			elseif o:IsA("BoxHandleAdornment") then
				local h = o.Size / 2
				local rx, uy, lz = at.RightVector * h.X, at.UpVector * h.Y, at.LookVector * h.Z
				local pts = {}
				for _, sx in { -1, 1 } do
					for _, sy in { -1, 1 } do
						for _, sz in { -1, 1 } do
							table.insert(pts, at.Position + rx * sx + uy * sy + lz * sz)
						end
					end
				end
				add(pts, 0, isDragger and 2 or 16)
			elseif o:IsA("SphereHandleAdornment") then
				local r = isDragger and (o.Name == "Ball" and o.Radius or o.Radius * 1.35) or o.Radius
				add({ at.Position }, r, isDragger and (o.Name == "Ball" and 0 or 2) or 16)
			elseif o:IsA("ImageHandleAdornment") then
				add({ at.Position }, o.Size.Magnitude / 2, 16)
			else
				add({ at.Position }, 1, 16)
			end
		end
		-- The selection itself (Select, Move, Scale, Rotate; not Box Select): a finger landing on a selected
		-- part is Studio's mouse, so the tool's own freeform drag moves it; off the parts the finger still turns
		-- the camera. Each part's screen box (a model's parts one by one, so the gaps between them stay camera).
		if partDragTool() then
			for _, part in selectedDragParts() do
				pcall(function()
					local cf, h = part.CFrame, part.Size / 2
					local pts = {}
					for _, sx in { -1, 1 } do
						for _, sy in { -1, 1 } do
							for _, sz in { -1, 1 } do
								table.insert(pts, cf * Vector3.new(h.X * sx, h.Y * sy, h.Z * sz))
							end
						end
					end
					add(pts, 0, 2)
				end)
			end
		end
		-- Studio's own transform tools, and any other DraggerFramework handles up with another tool: Studio's Select
		-- draws none, so those are a plugin's (the Animation Editor's joint rings and arrows, in CoreGui.DraggerUI as
		-- well): left out, a finger on them turned the camera (2026-11-27).
		if currentTool == "move" or currentTool == "scale" or currentTool == "rotate" or next(draggerHandles) ~= nil then
			for o in draggerHandles do
				local ok = pcall(function()
					if not o.Parent or not o.Visible then return end
					addAdornment(o, true)
				end)
				if not ok then draggerHandles[o] = nil end
			end
		end
		for o in handleSet do
			local ok = pcall(function()
				if not o.Parent or not o.Visible then return end
				if o:IsA("HandlesBase") then
					local cf, size = adornee(o.Adornee, false)
					if not cf then return end
					local half = size / 2
					if o:IsA("ArcHandles") then
						-- Sample segments around each active rotation circle so grabbing anywhere along an
						-- ArcHandles ring (SBS Rotate, Moon Animator, etc.) registers as a handle grip.
						local r = half.Magnitude * 1.1 + 1
						local steps = 12
						for _, axis in {
							{ "X", cf.UpVector, cf.LookVector },
							{ "Y", cf.RightVector, cf.LookVector },
							{ "Z", cf.RightVector, cf.UpVector },
						} do
							if o.Axes[axis[1]] then
								local u, v = axis[2], axis[3]
								local prev = nil
								for i = 0, steps do
									local a = (math.pi * 2) * (i / steps)
									local pt = cf.Position + (u * math.cos(a) + v * math.sin(a)) * r
									if prev then add({ prev, pt }, 0, 22) end
									prev = pt
								end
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
					addAdornment(o, false)
				end
			end)
			if not ok then handleSet[o] = nil end
		end
		return grips
	end
end
-- Small controls of other plugins with a larger invisible touch zone (StudioDroidAnimators' _G.__sdTouchTargets:
-- Moon Animator's timeline handles and zoom slider): { cx, cy, cw, ch, zx, zy, zw, zh }, the control and its zone in
-- the layout's viewport pixels (as foreignWindows converts a window). The app presses the control's nearest point
-- for a finger landing in the zone (StudioControls).
local function touchSnaps(vs)
	local list = {}
	local ff = addonReg.currentFormFactor()
	for _, id in addonOrder do
		local spec = addons[id]
		if spec and addonReg.supportsFormFactor(spec, ff) and type(spec.touchTargets) == "function" then
			local ok, items = pcall(spec.touchTargets)
			if ok and type(items) == "table" then
				for _, item in items do table.insert(list, item) end
			end
		end
	end
	if #list == 0 then
		local f = _G.__sdTouchTargets
		if type(f) == "function" then
			local ok, items = pcall(f)
			if ok and type(items) == "table" then list = items end
		end
	end
	if #list == 0 then return {} end
	local inset = Vector2.zero
	pcall(function() inset = game:GetService("GuiService"):GetGuiInset() end)
	local gy, gh = gui.AbsolutePosition.Y, gui.AbsoluteSize.Y
	local sy = (gh > 0 and gy ~= 0) and (vs.Y / gh) or 1
	local out = {}
	for _, t in list do
		local o, clip, pad = t.obj, t.clip, tonumber(t.pad) or 0
		if #out < 24 and typeof(o) == "Instance" and o:IsA("GuiObject") and type(clip) == "table" then
			local sg = o:FindFirstAncestorWhichIsA("ScreenGui")
			local off = (sg and not sg.IgnoreGuiInset) and inset or Vector2.zero
			local p, sz = o.AbsolutePosition, o.AbsoluteSize
			-- The zone: the control grown by PAD, kept inside CLIP (GUI pixels).
			local x0 = math.max(p.X - pad, clip[1])
			local y0 = math.max(p.Y - pad, clip[2])
			local x1 = math.min(p.X + sz.X + pad, clip[1] + clip[3])
			local y1 = math.min(p.Y + sz.Y + pad, clip[2] + clip[4])
			if x1 > x0 and y1 > y0 then
				table.insert(out, { p.X + off.X, (p.Y + off.Y - gy) * sy, sz.X, sz.Y * sy,
					x0 + off.X, (y0 + off.Y - gy) * sy, x1 - x0, (y1 - y0) * sy })
			end
		end
	end
	return out
end

-- Only visible controls can intercept a camera drag. Skip hidden menus and the
-- entire stick subtree before reading geometry. Share the walk across all three
-- layouts so opening a menu has the same hit targets in Edit, Server and Client.
function appendTouchBlocks(blocks, vs, parent)
	for _, o in parent:GetChildren() do
		if #blocks >= 120 then return end
		if o == stick or (o:IsA("GuiObject") and not o.Visible) then continue end
		if o ~= cameraSurface and (o:IsA("GuiButton") or o:IsA("ScrollingFrame")) then
			local size = o.AbsoluteSize
			if size.X >= 8 and size.Y >= 8 and size.X * size.Y < vs.X * vs.Y * 0.5 then
				local pos = o.AbsolutePosition
				table.insert(blocks, { pos.X, pos.Y, size.X, size.Y })
			end
		end
		appendTouchBlocks(blocks, vs, o)
	end
end

-- PREV: the last layout, for a grips-only update (the camera or the handles moved; nothing in the UI did): its blocks
-- are kept instead of walking the whole layout and CoreGui's plugin windows again.
function editLayout(prev)
	local vs = cam().ViewportSize
	-- Also with a transform tool on: the app then gives one finger to the tool and two to the camera.
	local active = appMobile and gui.Enabled and not testing and RunService:IsEdit()
	local function rect(o) return { o.AbsolutePosition.X, o.AbsolutePosition.Y, o.AbsoluteSize.X, o.AbsoluteSize.Y } end
	if prev and prev.camera == active and prev.screen[1] == vs.X and prev.screen[2] == vs.Y then
		local layout = table.clone(prev)
		layout.grips = active and handleGrips(vs) or {}
		layout.snaps = active and touchSnaps(vs) or {}
		layout.terrain = active and terrainBrush
		return layout
	end
	local blocks = {}
	appendTouchBlocks(blocks, vs, root)
	-- Other plugins' windows in the 3D view (ScreenGuis in CoreGui: Moon Animator, Archimedes): touches on them are
	-- theirs, not the camera's (each window as one block, so no gap between its buttons turns the camera).
	if active then foreignWindows(blocks, vs) end
	local grips = active and handleGrips(vs) or {}
	-- No stick while one of these menus is open: the app draws its ring over Studio's picture, so it lay over the
	-- File menu's rows (and a touch there would have flown the camera).
	local menuOpen = fileMenu.Visible or colorMenu.Visible or insertMenu.Visible or modeMenu.Visible
		or partMenu.Visible or objectMenu.Visible or (paletteMenu and paletteMenu.Visible) or false
	if not menuOpen and lateMenus then
		for _, m in lateMenus do if m.Visible then menuOpen = true; break end end
	end
	return { mode = "edit", screen = { vs.X, vs.Y }, camera = active, scale = scaler.Scale,
		stick = stick.Visible and not menuOpen and rect(stick) or { 0, 0, 0, 0 }, jump = { 0, 0, 0, 0 },
		blocks = blocks, grips = grips, snaps = active and touchSnaps(vs) or {},
		menu = menuOpen, sel = #Selection:Get() > 0, terrain = active and terrainBrush }
end
if not PLAY_DM then task.spawn(function()
	local http = game:GetService("HttpService")
	-- Studio's HttpService request cost under Wine is several ms of CPU per call (a 60 Hz editor poll
	-- spent ~40% of a core in HttpClient/handlers/wineserver). Stream the editor camera updates over
	-- one persistent WebSocket instead (CreateWebStreamClient is Studio-plugin-only, 0.750+); the HTTP
	-- long poll below remains as the fallback while connecting, after an error, or on older Studio.
	local ws, wsOpen, wsSupported, wsRetryAt = nil, false, true, 0
	local camMove, camDx, camDy, camZoom, camRedraw, camPending = nil, 0, 0, 0, false, false
	local stream = { open = false, modeText = nil, modeDirty = false, pluginQueue = {} }
	local inputReady = Instance.new("BindableEvent")
	local function waitForInput()
		-- Wake on the first delta. The timer is only for layout and handle
		-- maintenance while the stream is quiet.
		local expired = false
		local timer = task.delay(handlesUp and 0.1 or 0.25, function()
			expired = true
			inputReady:Fire()
		end)
		inputReady.Event:Wait()
		if not expired then task.cancel(timer) end
	end
	_G.__sdStream = stream
	-- Studio refuses HttpService requests to this device's own address ("private/reserved IP addresses"), so the
	-- small ones go over the stream too: sent as "http <id> <path>\n<body>", answered as { t = "http" }.
	local calls, callId = {}, 0
	_G.__sdHelper = function(path, body)
		local deadline = os.clock() + 5
		while not stream.open and wsSupported and os.clock() < deadline do task.wait(0.1) end
		if stream.open then
			callId += 1
			local id, thread, done = callId, coroutine.running(), false
			calls[id] = function(status, text)
				if done then return end
				done, calls[id] = true, nil
				task.spawn(thread, status, text)
			end
			if stream.send("http " .. id .. " " .. path .. "\n" .. (body or "")) then
				task.delay(5, function() if calls[id] then calls[id](0, "no answer") end end)
				local status, text = coroutine.yield()
				if status < 200 or status > 299 then error("helper: " .. tostring(status), 0) end
				return text
			end
			done, calls[id] = true, nil
		end
		if body then
			return http:PostAsync("http://127.0.0.1:8791" .. path, body, Enum.HttpContentType.TextPlain, false)
		end
		return http:GetAsync("http://127.0.0.1:8791" .. path, true)
	end
	local function wsClose()
		wsOpen = false
		stream.open = false
		inputReady:Fire()
		if _G.__sdStream == stream then _G.__sdStream = nil end
		if ws then
			local client = ws
			ws = nil
			pcall(function() client:Close() end)
		end
	end
	_G.__sdCloseStream = wsClose
	local function wsMessage(msg)
		local ok, data = pcall(function() return http:JSONDecode(msg) end)
		if not ok or type(data) ~= "table" then return end
		if data.t == "mode" then
			stream.modeText = tostring(data.text or "")
			stream.modeDirty = true
			return
		elseif data.t == "http" then
			local answer = calls[data.id]
			if answer then answer(tonumber(data.status) or 0, tostring(data.body or "")) end
			return
		elseif data.t == "plugin" then
			-- More than one tap can arrive before the consumer resumes.
			table.insert(stream.pluginQueue, tostring(data.body or ""))
			return
		elseif data.t == "avatars" then
			if sdAvatars then sdAvatars(tostring(data.text or "")) end
			return
		elseif data.t == "view" then
			task.spawn(function()
				local done, text = pcall(sdUserView)
				if ws then pcall(function() ws:Send("view " .. tostring(data.id) .. " " .. (done and text or "")) end) end
			end)
			return
		end
		if type(data.move) == "table" then
			camMove = data.move
			camPending = true
		end
		-- Sent while Studio stood still (controlbridge.py STALE_INPUT): played back now, the camera would turn by itself.
		if tonumber(data.at) and DateTime.now().UnixTimestampMillis - data.at > 1000 then
			data.look, data.zoom = nil, nil
		end
		local look = data.look
		if type(look) == "table" then
			local dx, dy = tonumber(look[1]) or 0, tonumber(look[2]) or 0
			if dx ~= 0 or dy ~= 0 then
				camDx += dx
				camDy += dy
				camPending = true
			end
		end
		local z = tonumber(data.zoom) or 0
		if z ~= 0 then
			camZoom = math.clamp(camZoom + z, -4, 4)
			camPending = true
		end
		if data.redraw then
			camRedraw = true
			camPending = true
		end
		if camPending then
			if sdDiag then sdDiag.ws_msgs = sdDiag.ws_msgs + 1 end
			inputReady:Fire()
		end
	end
	local function takeEditor()
		if not camPending then return nil end
		local result = { move = camMove or { 0, 0 }, look = { camDx, camDy }, zoom = camZoom }
		if camRedraw then result.redraw = true end
		camPending, camDx, camDy, camZoom, camRedraw = false, 0, 0, 0, false
		return result
	end
	local sent, layout, scannedAt, posting, stale = nil, nil, 0, false, false
	sdDiag = sdDiag or {
		dev_switches = 0, dev_restores = 0, cam_jumps = 0, cam_sky_jumps = 0,
		cam_swaps = 0, cam_last_jump_pitch = 0, cam_last_jump_cfg = 0,
		look_applied = 0, stick_applied = 0, ws_msgs = 0, http_polls = 0,
		redraws = 0, hb_ticks = 0,
	}
	local diagSent, diagAt, diagPosting = nil, 0, false
	local lastCam, lastLook = nil, nil
	on(RunService.Heartbeat, function()
		sdDiag.hb_ticks = sdDiag.hb_ticks + 1
		local c = workspace.CurrentCamera
		if c ~= lastCam then
			if lastCam ~= nil then sdDiag.cam_swaps = sdDiag.cam_swaps + 1 end
			lastCam = c
			lastLook = c and c.CFrame.LookVector or nil
		elseif c then
			local curLook = c.CFrame.LookVector
			if lastLook and lastLook:Dot(curLook) < 0.866 then
				sdDiag.cam_jumps = sdDiag.cam_jumps + 1
				local pitchDeg = math.round(math.deg(math.asin(math.clamp(curLook.Y, -1, 1))))
				if pitchDeg >= 30 then sdDiag.cam_sky_jumps = sdDiag.cam_sky_jumps + 1 end
				sdDiag.cam_last_jump_pitch = pitchDeg
				sdDiag.cam_last_jump_cfg = configuringEditorTouch and 1 or 0
			end
			lastLook = curLook
		end
		local now = os.clock()
		if now - diagAt >= 2.0 and not diagPosting then
			diagAt = now
			local key = table.concat({
				sdDiag.dev_switches, sdDiag.dev_restores, sdDiag.cam_jumps, sdDiag.cam_sky_jumps,
				sdDiag.cam_swaps, sdDiag.cam_last_jump_pitch, sdDiag.cam_last_jump_cfg,
				sdDiag.look_applied, sdDiag.stick_applied, sdDiag.ws_msgs, sdDiag.http_polls,
				sdDiag.redraws,
			}, ",")
			if key ~= diagSent then
				local body = http:JSONEncode(sdDiag)
				if ws and wsOpen and pcall(function() ws:Send("diag " .. body) end) then
					diagSent = key
				else
					diagPosting = true
					task.spawn(function()
						if pcall(function() http:PostAsync("http://127.0.0.1:8791/controls/diag", body,
							Enum.HttpContentType.ApplicationJson, false) end) then diagSent = key end
						diagPosting = false
					end)
				end
			end
		end
	end)
	local function tryStream()
		if ws or not wsSupported or os.clock() < wsRetryAt then return end
		wsRetryAt = os.clock() + 2
		local ok, client = pcall(function()
			return http:CreateWebStreamClient(Enum.WebStreamClientType.WebSocket,
				{ Url = "ws://127.0.0.1:8791/ws" })
		end)
		if not ok or not client then
			wsSupported = false
			stream.unsupported = true
			return
		end
		ws = client
		client.Opened:Connect(function()
			if ws == client then
				wsOpen = true
				stream.open = true
				stream.send = function(msg)
					return ws == client and wsOpen and pcall(function() client:Send(msg) end)
				end
				sent = nil
				stale = true
			end
		end)
		client.MessageReceived:Connect(function(msg)
			if ws == client then wsMessage(msg) end
		end)
		client.Closed:Connect(function()
			if ws == client then
				ws, wsOpen = nil, false
				stream.open = false
				wsRetryAt = os.clock() + 1
				inputReady:Fire()
			end
		end)
		client.Error:Connect(function(_, err)
			if ws == client then
				ws, wsOpen = nil, false
				stream.open = false
				wsRetryAt = os.clock() + 2
				inputReady:Fire()
				pcall(function() client:Close() end)
			end
		end)
	end
	-- Scans in a row that found the same layout: a still screen is scanned every 2 s, not every second (each
	-- scan walks all of the layout's descendants). Anything added or removed scans again at the next turn.
	-- uiAt: when the layout's own UI last changed (a grips-only scan keeps the blocks only when none did since).
	local lastScan, same, lastHandleSig, handleScanQueued, uiAt, fullAt = nil, 0, nil, false, 0, 0
	on(root.DescendantAdded, function() same, scannedAt, uiAt = 0, 0, os.clock() end)
	on(root.DescendantRemoving, function() same, scannedAt, uiAt = 0, 0, os.clock() end)
	-- The bridge lost the layout (fill.py restarted, a request failed): the same one is posted again.
	layoutLost = function() sent = nil end
	-- GRIPSONLY: the camera or handles moved; a full scan (blocks too) when the UI changed since the last one.
	local function scan(gripsOnly)
		stale = false
		local keep = gripsOnly and layout and fullAt > uiAt and os.clock() - fullAt < 2 and layout or nil
		layout, scannedAt = editLayout(keep), os.clock()
		if not keep then fullAt = scannedAt end
		lastHandleSig = #layout.grips > 0 and handlesState() or nil
		if (#layout.grips > 0) ~= handlesUp then
			handlesUp = #layout.grips > 0
			cameraSurface.Visible = surfaceWanted(currentTool)
			if handlesUp then cameraDrag = nil end
		end
		local body = http:JSONEncode(layout)
		if body == lastScan then same += 1 else same = 0 end
		lastScan = body
		if posting then
			if body ~= sent then stale = true end   -- posted again once the one in flight is through
		elseif body ~= sent then
			if ws and wsOpen and pcall(function() ws:Send("layout " .. body) end) then
				sent = body
			else
				-- Off the poll's path: posted inline, it held the stick's release up by a round trip. Only a changed
				-- layout (or after the bridge lost it: layoutLost); the same one was posted again every 2 s.
				posting = true
				task.spawn(function()
					if pcall(function() http:PostAsync("http://127.0.0.1:8791/controls/layout", body,
						Enum.HttpContentType.ApplicationJson, false) end) then sent = body end
					posting = false
					if stale then scan() end
				end)
			end
		end
	end
	notifyHandles = function(delaySec, gripsOnly)
		same = 0
		if not appMobile or handleScanQueued then return end
		handleScanQueued = true
		task.delay(delaySec or 0.06, function()
			handleScanQueued = false
			if alive and appMobile then scan(gripsOnly) end
		end)
	end
	_G.__sdNotifyLayout = function()
		same, scannedAt, uiAt = 0, 0, os.clock()
		if relayout then pcall(relayout) end
		if notifyHandles then notifyHandles(0.05, false) end
	end
	-- The camera (or the handles) moving: the grips only matter for the next finger down, so they are worked out
	-- once it has been still for GRIP_SETTLE s, not every 0.15 s of an orbit; and only the grips (gripsOnly).
	local GRIP_SETTLE = 0.15
	local movedAt, settleQueued = 0, false
	local function gripsAfterSettle()
		movedAt = os.clock()
		if settleQueued then return end
		settleQueued = true
		local function check()
			local left = GRIP_SETTLE - (os.clock() - movedAt)
			if left > 0.01 then task.delay(left, check); return end
			settleQueued = false
			if alive and appMobile and handlesUp then scan(true) end
		end
		task.delay(GRIP_SETTLE, check)
	end
	on(Selection.SelectionChanged, function()
		if partDragTool() or handlesUp then
			notifyHandles(0.06)
		end
	end)
	on(UIS.InputEnded, function(input)
		if handlesUp and input.UserInputType == Enum.UserInputType.MouseButton1 then
			notifyHandles(0.06)
		end
	end)
	-- A menu opened or closed (File, Color, Insert...): its rows are the app's blocks at once. Left to the next
	-- second's scan (behind the camera's long poll), the first drag on a freshly opened File menu turned the camera
	-- instead of scrolling it.
	scanMenus = scan   -- (registerMenu: a menu made later is scanned the same way)
	for _, menu in { fileMenu, colorMenu, insertMenu, modeMenu, partMenu, objectMenu, paletteMenu } do
		if menu then
			on(menu:GetPropertyChangedSignal("Visible"), function()
				if appMobile then task.defer(scan) end
			end)
		end
	end
	local movingSig = nil
	while alive do
		tryStream()
		-- Handles moving on screen (camera orbiting/flying or handles dragged): the grips once they settle
		-- (gripsAfterSettle), not every 0.15 s; 1-2 s once still so holding a selection with Move/Scale/Rotate
		-- stays quiet at idle.
		local nowSig = handlesUp and handlesState() or nil
		if nowSig ~= nil and nowSig ~= lastHandleSig and nowSig ~= movingSig then
			movingSig = nowSig
			gripsAfterSettle()
		end
		local every = (SD_LOW_MEM == 2 and same >= 10) and 4.0 or (same >= 5 and 2.0 or 1.0)
		if appMobile and (not layout or os.clock() - scannedAt > every) then
			scan()
		end
		if layout and layout.camera then
			local ok, result
			if wsOpen then
				ok, result = true, takeEditor()
			else
				if sdDiag then sdDiag.http_polls = sdDiag.http_polls + 1 end
				ok, result = pcall(function()
					-- Fallback long poll: answered at once when the app has input or the stick changes,
					-- every 0.25 s while it is held, else after half a second (2 s when idle on
					-- SD_LOW_MEMORY=2).
					local pollWait = (SD_LOW_MEM == 2 and not handlesUp and same >= 3) and "2" or "0.5"
					return http:JSONDecode(http:GetAsync("http://127.0.0.1:8791/controls/editor?wait=" .. pollWait, true))
				end)
			end
			if ok and type(result) == "table" and not testing and RunService:IsEdit() then
				local m, l, z = result.move, result.look, tonumber(result.zoom)
				local movedCam = false
				if type(m) == "table" and not stickHeld then
					local a = Vector2.new(tonumber(m[1]) or 0, tonumber(m[2]) or 0)
					if a.Magnitude > 1 then a = a.Unit end
					appStick.at = os.clock()
					if a ~= appStick.axis then
						movedCam = true
						if sdDiag then sdDiag.stick_applied = sdDiag.stick_applied + 1 end
						appStick.axis = a
						stickKnob.Position = UDim2.fromScale(0.5 + a.X * 0.35, 0.5 + a.Y * 0.35)
						appStick.centered = a == Vector2.zero
					end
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
						movedCam = true
						if sdDiag then sdDiag.look_applied = sdDiag.look_applied + 1 end
					end
				end
				if z and z == z and math.abs(z) <= 4 then
					cameraZoomPending += z
					if z ~= 0 then movedCam = true end
				end
				if movedCam and handlesUp then gripsAfterSettle() end
				if result.redraw then
					if sdDiag then sdDiag.redraws = sdDiag.redraws + 1 end
					redrawView()
				end
			elseif not ok and not stickHeld and appStick.axis.Magnitude > 0 then
				releaseStick()   -- no answer: never keep flying on the last one
			end
			if not ok and layoutLost then layoutLost() end
			-- Coalesce motion to one update per frame while moving. Sleep
			-- between bursts instead of checking an empty buffer every frame.
			if wsOpen then
				if result or camPending then task.wait(0) else waitForInput() end
			else
				task.wait(ok and 0 or 0.1)
			end
		else
			if appStick.axis.Magnitude > 0 and not stickHeld then releaseStick() end
			task.wait(0.5)
		end
	end
	inputReady:Destroy()
end) end

local setTab -- forward
---------------------------------------------------------------- navigation (WebStudio's bottom bar; a rail in landscape)
local TABS = { { "view", "View" } }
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
local drawSelection -- forward
local snapBox -- forward: Studio's Snap to Grid box (set with the selection chip)
local SNAP_H = 40 -- its strip's height
-- The View, the plugin's only tab: Explorer, Properties, Output and Studio Settings are Studio's own
-- windows, shown by the app. Any "tab:<name>" request just brings the View back.
function setTab()
	if drawSelection then drawSelection() end
	drawTabs("view")
	cameraDrag = nil
	cameraSurface.Visible = surfaceWanted(currentTool)
	stick.Visible = appMobile and not testing
	releaseStick()
	camPad.Visible = true
	toolPill.Visible = not appMobile   -- mobile: the app's tool strip replaces it
	drawSelection()
	if relayout then relayout() end
end

-- Places everything for the current size: portrait has the navigation bar along the bottom, landscape a
-- rail on the left.
function relayout()
	local size = root.AbsoluteSize / scaler.Scale   -- (the visible part: rescale)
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
	stick.Visible = appMobile and not testing
	local stickLeftPad = (type(_G.__sdStickLeftOffset) == "number" and _G.__sdStickLeftOffset > 0)
		and (_G.__sdStickLeftOffset / math.max(0.1, scaler.Scale)) or 0
	stick.Position = UDim2.fromOffset(left + 16 + stickLeftPad, bottom - 16 - 88)
	cameraSurface.Position = UDim2.fromOffset(left, top)
	cameraSurface.Size = UDim2.fromOffset(w - left, math.max(0, bottom - top))
	cameraSurface.Visible = surfaceWanted(currentTool)
	-- View controls live in the top bar; keep the remaining overlays limited to selection feedback and toast.
	toolPill.AnchorPoint, toolPill.Position = Vector2.zero, UDim2.fromOffset(0, 0)
	-- Top left, not over the thumbstick: the selection's name and its Duplicate/Delete actions.
	-- Mobile mode: just under the app's own bar, floating a little off it and the edge, as the places
	-- screen's File menu does (ui/StudioMenu.java).
	local fileTop = appMobile and top + topCover() + 4 or top + 16   -- (below the app's document tabs)
	-- No taller than the room under it (landscape), so its last rows can be scrolled to.
	fileMenu.Size = UDim2.fromOffset(264, math.clamp(bottom - fileTop - 8, 120, 460))
	local selectionTop = fileMenu.Visible and fileTop + fileMenu.Size.Y.Offset + 8 or top + 24
	-- Classic: the Snap to Grid strip flush under the bar, the selection strip flush under that, both
	-- the view's full width (the File menu drops over them).
	if CLASSIC then
		chip.Position, chip.Size = UDim2.fromOffset(left, top), UDim2.fromOffset(w - left, 40)
		if snapBox and snapBox.Visible then   -- the snap button's dropdown, under the strip
			snapBox.Position, snapBox.Size = UDim2.fromOffset(left, top + 40), UDim2.fromOffset(w - left, SNAP_H)
		end
	else
		if snapBox and snapBox.Visible then
			snapBox.Position = UDim2.fromOffset(left + 12, selectionTop)
			selectionTop += snapBox.Size.Y.Offset + 8
		end
		chip.Position = UDim2.fromOffset(left + 12, selectionTop)
	end
	camList.FillDirection = Enum.FillDirection.Horizontal
	camPad.AutomaticSize, camPad.AnchorPoint, camPad.Position = Enum.AutomaticSize.X, Vector2.zero, UDim2.fromOffset(0, 0)
	camPad.Visible = not appMobile
	fileMenu.Position = UDim2.fromOffset(left + 4, fileTop)
	colorMenu.Position = UDim2.fromOffset(math.max(left + 8, w - 230), TOP + 8)
	insertMenu.Position = UDim2.fromOffset(math.max(left + 8, w - 236), TOP + 8)
	modeMenu.Position = UDim2.fromOffset(math.max(left + 8, w - 146), TOP + 8)
	-- Above the thumbstick (88 tall, 16 off the bottom), which they used to cover.
	toast.Position = UDim2.new(0, left + (w - left) / 2, 0, bottom - 130)
	noticeHolder.Position = UDim2.fromOffset(w - 12, bottom - 16)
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
		if updateSnapLabel then updateSnapLabel() end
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
-- The app's ribbon (mobile mode) shows the selection's name and the snap settings itself, and changes them with
-- "act:snap move +", "act:snap rotate toggle" and the like: sent to fill.py (/state) whenever they change.
-- (Globals: the top level is at Luau's local limit.)
function reportState()
	local list = selected()
	local sel = #list == 1 and list[1].Name or (#list > 1 and (#list .. " selected") or "")
	local selScript = (#list == 1 and list[1]:IsA("LuaSourceContainer")) and "1" or "0"
	local snap = string.format("%d %s %d %s", Dragger.LinearSnapEnabled and 1 or 0, nice(Dragger.LinearSnapIncrement),
		Dragger.AngleSnapEnabled and 1 or 0, nice(Dragger.AngleSnapIncrement))
	-- Who is in the session: in Team Create each collaborator is a Player of the edit DataModel (none in a place
	-- of one's own). "id name" per person, ";" between them; the local user first.
	local people = {}
	pcall(function()
		local Players = game:GetService("Players")
		if PLAY_DM then return end
		local me = Players.LocalPlayer
		for _, p in Players:GetPlayers() do
			local entry = p.UserId .. " " .. (p.DisplayName ~= "" and p.DisplayName or p.Name):gsub("[;\n]", " ")
			if p == me then table.insert(people, 1, entry) else table.insert(people, entry) end
		end
	end)
	local who = table.concat(people, ";")
	local published = game.PlaceId ~= 0 and "1" or "0"   -- Studio's Comments (the app's button) need a place on Roblox
	local key = sel .. "\n" .. selScript .. "\n" .. snap .. "\n" .. who .. "\n" .. published
	if key == reportedState then return end
	reportedState = key
	task.spawn(pcall, function()
		local http = game:GetService("HttpService")
		_G.__sdHelper("/state?sel=" .. http:UrlEncode(sel) .. "&selscript=" .. selScript
			.. "&snap=" .. http:UrlEncode(snap)
			.. "&people=" .. http:UrlEncode(who) .. "&published=" .. published)
	end)
end
-- Collaborators joining or leaving Team Create: the app's people list follows.
if not PLAY_DM then
	pcall(function()
		local Players = game:GetService("Players")
		on(Players.PlayerAdded, function() task.defer(reportState) end)
		on(Players.PlayerRemoving, function() task.delay(0.1, reportState) end)
	end)
end
function snapCommand(arg)
	local which, op = arg:match("^(%a+) (%S+)$")
	local en, val, steps
	if which == "move" then en, val, steps = "LinearSnapEnabled", "LinearSnapIncrement", MOVE_STEPS
	elseif which == "rotate" then en, val, steps = "AngleSnapEnabled", "AngleSnapIncrement", ROTATE_STEPS
	else return end
	if op == "toggle" then
		pcall(function() Dragger[en] = not Dragger[en] end)
	else
		-- A step is meant to snap: it turns snapping on if it was off.
		if not Dragger[en] then pcall(function() Dragger[en] = true end) end
		local v, pick = Dragger[val], nil
		if op == "+" then
			for _, x in steps do if x > v + 1e-6 then pick = x; break end end
		else
			for k = #steps, 1, -1 do if steps[k] < v - 1e-6 then pick = steps[k]; break end end
		end
		if pick then pcall(function() Dragger[val] = pick end) end
	end
	reportState()
end
-- The selection strip's snap button reads what the box sets: "1 stud · 45°", "Free" for an unchecked one.
function updateSnapLabel()
	reportState()
	if not snapButtonText then return end
	local m = Dragger.LinearSnapEnabled and (nice(Dragger.LinearSnapIncrement) .. (Dragger.LinearSnapIncrement == 1 and " stud" or " studs")) or "Free"
	local a = Dragger.AngleSnapEnabled and (nice(Dragger.AngleSnapIncrement) .. "°") or "Free"
	snapButtonText.Text = m .. " · " .. a
	snapButtonText.TextColor3 = (snapOpen and T.cMarker or T.text)[1]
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
	-- Mobile mode: the app's name bar and ribbon show the selection and Snap (reportState), not strips over the view.
	chip.Visible = #list > 0 and not appMobile
	-- The Color menu belongs to the selection: it goes when the selection does.
	if #list == 0 then paletteMenu.Visible = false end
	-- The increments matter while a part or model is selected on the View tab, as in Studio's Model tab.
	local pv = false
	for _, i in list do if i:IsA("PVInstance") then pv = true; break end end
	local wasSnap = snapBox.Visible
	snapBox.Visible = false   -- (mobile: the app's ribbon has Snap; desktop: Studio's own ribbon)
	if snapButton then snapButton.Visible = pv end
	if updateSnapLabel then updateSnapLabel() end
	if wasSnap ~= snapBox.Visible and relayout then relayout() end
	reportState()
	if #list > 0 then
		local i = list[1]
		chipName.Text = #list == 1 and i.Name or (#list .. " selected")
		classIcon(chipIcon, i.ClassName)
	end
end
redrawSelection = drawSelection
-- Android's keyboard for the layout's text boxes (Snap to Grid): Studio only sees
-- the X display, so the app shows the phone's keyboard when one takes focus and hides it after.
do
	local http = game:GetService("HttpService")
	local function keyboard(show)
		task.spawn(pcall, function()
			_G.__sdHelper("/keyboard/" .. (show and "show" or "hide"))
		end)
	end
	-- Studio's Comments (the PlaceAnnotations plugin, the app's Comments tab): a comment or reply typed into its
	-- box over the place.
	local function commentBox(box)
		local holder = CoreGui:FindFirstChild("PlaceAnnotations")
		return holder ~= nil and box:IsDescendantOf(holder)
	end
	on(UIS.TextBoxFocused, function(box)
		-- Ignore Eclipse Animator's hidden 1x1 clipboard focus sink so taps in Eclipse don't summon the keyboard.
		if box and box.Name == "Sink" and box.Parent and box.Parent.Name == "EclipseFocusSink" then
			return
		end
		if (shownWidget and box:IsDescendantOf(shownWidget)) or commentBox(box) then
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
		if appMobile and (box:IsDescendantOf(gui) or (shownWidget and box:IsDescendantOf(shownWidget)) or commentBox(box)) then
			keyboard(false)
		end
	end)
end
-- Studio's comment boxes over the place (the PlaceAnnotations plugin: a new comment, a thread and its replies) are
-- made for a desktop: 350 GUI pixels wide, their text too small to read or tap on a phone. In the mobile view each
-- gets the layout's own scale, and since that plugin keeps setting its Position (next to the comment's pin) its
-- AnchorPoint, which it leaves alone, is what keeps the larger box inside the part of the view the phone shows.
if not PLAY_DM then
	local function fitComment(el)
		local u = el:FindFirstChild("StudioDroidScale")
		if not appMobile then
			if u then u:Destroy() end
			if el.AnchorPoint ~= Vector2.zero then el.AnchorPoint = Vector2.zero end
			return
		end
		if not u then
			u = Instance.new("UIScale")
			u.Name = "StudioDroidScale"
			u.Parent = el
		end
		if math.abs(u.Scale - scaler.Scale) > 0.001 then u.Scale = scaler.Scale end
		local size = el.AbsoluteSize
		if size.X < 1 or size.Y < 1 or el.Position.X.Scale ~= 0 or el.Position.Y.Scale ~= 0 then return end
		local lo, area = root.AbsolutePosition, root.AbsoluteSize
		local want = Vector2.new(el.Position.X.Offset, el.Position.Y.Offset)
		local left = math.clamp(want.X, lo.X + 8, math.max(lo.X + 8, lo.X + area.X - size.X - 8))
		-- Above the camera stick when beside it (the app draws the stick over the place, and takes touches there).
		local bottom = lo.Y + area.Y - 8
		if stick.Visible and stick.AbsoluteSize.X > 0 and left < stick.AbsolutePosition.X + stick.AbsoluteSize.X then
			bottom = math.min(bottom, stick.AbsolutePosition.Y - 8)
		end
		local top = math.clamp(want.Y, lo.Y + 8, math.max(lo.Y + 8, bottom - size.Y))
		local anchor = Vector2.new((want.X - left) / size.X, (want.Y - top) / size.Y)
		if (anchor - el.AnchorPoint).Magnitude > 0.001 then el.AnchorPoint = anchor end
	end
	local watched = setmetatable({}, { __mode = "k" })
	local function watchComment(el)
		if watched[el] or not el:IsA("GuiObject") or el.Name ~= "Element" or not el.Parent or el.Parent.Name ~= "Manager" then
			return
		end
		watched[el] = true
		local again = function() fitComment(el) end
		local c1 = el:GetPropertyChangedSignal("Position"):Connect(again)
		local c2 = el:GetPropertyChangedSignal("AbsoluteSize"):Connect(again)
		local c3 = on(scaler:GetPropertyChangedSignal("Scale"), again)
		el.AncestryChanged:Connect(function(_, parent)
			if not parent then
				c1:Disconnect()
				c2:Disconnect()
				c3:Disconnect()
			end
		end)
		fitComment(el)
	end
	local function watchHolder(holder)
		if holder.Name ~= "PlaceAnnotations" then return end
		for _, d in holder:GetDescendants() do watchComment(d) end
		on(holder.DescendantAdded, function(d) task.defer(watchComment, d) end)
	end
	for _, c in CoreGui:GetChildren() do watchHolder(c) end
	on(CoreGui.ChildAdded, watchHolder)
end
on(Selection.SelectionChanged, drawSelection)
on(gui:GetPropertyChangedSignal("AbsoluteSize"), rescale)

---------------------------------------------------------------- what the user is looking at, for the AI assistants
-- "Move this forward 2 studs" only means something from where the user stands: what is selected, where the camera looks
-- and which way "forward" is. Asked for by fill.py (/userview) as a message is sent; nothing runs in between.
if not PLAY_DM then (function()
	local AXES = { Vector3.xAxis, -Vector3.xAxis, Vector3.zAxis, -Vector3.zAxis }
	local function num(n)
		local s = string.format("%.2f", n):gsub("%.?0+$", "")
		return s == "-0" and "0" or s
	end
	local function vec(v) return "(" .. num(v.X) .. ", " .. num(v.Y) .. ", " .. num(v.Z) .. ")" end
	-- (Names come from the place: on one line, and never something that looks like the end of this block.)
	local function clean(s, most) return (string.sub(string.gsub(tostring(s), "[%c<>]", " "), 1, most)) end
	local function named(o) return clean(o:GetFullName(), 160) .. " [" .. o.ClassName .. "]" end
	local function flat(v)
		v = Vector3.new(v.X, 0, v.Z)
		return v.Magnitude > 0.05 and v.Unit or nil
	end

	function sdUserView()
		local out, c = {}, workspace.CurrentCamera
		local function line(s) table.insert(out, s) end
		local vs = c.ViewportSize
		-- The part of the 3D view that is not under the app's own bars, in the view's pixels.
		local x0, y0, x1, y1 = 0, 0, vs.X, vs.Y
		pcall(function()
			local scale, whole, origin = cameraScaler.Scale, cameraGui.AbsoluteSize, cameraRoot.Position
			local p, size = cameraSurface.Position, cameraSurface.Size
			local top = p.Y.Offset + (appMobile and topCover() or 0)
			local ax, ay = (p.X.Offset * scale + origin.X.Offset) / whole.X * vs.X, (top * scale + origin.Y.Offset) / whole.Y * vs.Y
			local bx = ((p.X.Offset + size.X.Offset) * scale + origin.X.Offset) / whole.X * vs.X
			local by = ((p.Y.Offset + size.Y.Offset) * scale + origin.Y.Offset) / whole.Y * vs.Y
			if bx - ax > 40 and by - ay > 40 then x0, y0, x1, y1 = math.max(0, ax), math.max(0, ay), math.min(vs.X, bx), math.min(vs.Y, by) end
		end)
		local function zone(x, y)
			local fx, fy = (x - x0) / math.max(1, x1 - x0), (y - y0) / math.max(1, y1 - y0)
			local h = fx < 0.36 and "left" or fx > 0.64 and "right" or "middle"
			local v = fy < 0.33 and "top" or fy > 0.67 and "bottom" or "middle"
			return h == v and "the middle" or v == "middle" and "the " .. h or h == "middle" and "the " .. v or "the " .. v .. " " .. h
		end
		local function where(at)
			local p = c:WorldToViewportPoint(at)
			if p.Z <= 0 or p.X < x0 or p.X > x1 or p.Y < y0 or p.Y > y1 then return "out of view" end
			return "seen at " .. zone(p.X, p.Y)
		end
		local function described(o)
			local s = named(o)
			pcall(function()
				local cf, size
				if o:IsA("BasePart") then cf, size = o.CFrame, o.Size
				elseif o:IsA("Model") then cf, size = o:GetBoundingBox() end
				if not cf then return end
				s ..= " centre " .. vec(cf.Position) .. ", size " .. vec(size)
				local rx, ry, rz = cf:ToOrientation()
				local turned = Vector3.new(math.deg(rx), math.deg(ry), math.deg(rz))
				if turned.Magnitude > 0.5 then s ..= ", rotation " .. vec(turned) .. " degrees" end
				s ..= ", " .. where(cf.Position)
			end)
			return s
		end

		line("Place: " .. clean(game.Name, 80))
		local picked = game:GetService("Selection"):Get()
		if #picked == 0 then
			line("Selected: nothing")
		else
			line("Selected (" .. #picked .. "):")
			for i, o in picked do
				if i > 12 then line("- and " .. (#picked - 12) .. " more (Selection:Get() has them all)"); break end
				line("- " .. described(o))
			end
		end
		pcall(function()
			local s = game:GetService("StudioService").ActiveScript
			if not s then return end
			local at = ""
			pcall(function()
				local doc = game:GetService("ScriptEditorService"):FindScriptDocument(s)
				local a, _, b = doc:GetSelection()
				at = a == b and ", cursor on line " .. a or ", lines " .. math.min(a, b) .. " to " .. math.max(a, b) .. " selected"
			end)
			line("Script open in front: " .. named(s) .. at)
		end)

		local cf = c.CFrame
		local ahead = flat(cf.LookVector) or flat(cf.UpVector) or -Vector3.zAxis   -- (straight down: the top of the screen)
		local near = AXES[1]
		for _, a in AXES do if a:Dot(ahead) > near:Dot(ahead) then near = a end end
		local right = near:Cross(Vector3.yAxis)
		local off = math.deg(math.acos(math.clamp(near:Dot(ahead), -1, 1)))
		line("Camera: at " .. vec(cf.Position) .. ", looking along " .. vec(cf.LookVector))
		line("Directions as the user sees them, along the nearest world axis: forward (away from them, into the screen) = " .. vec(near)
			.. ", back (towards them) = " .. vec(-near) .. ", right = " .. vec(right) .. ", left = " .. vec(-right) .. ", up = (0, 1, 0)")
		if off > 20 then
			line("They look " .. math.round(off) .. " degrees off that axis; exactly forward along the ground is " .. vec(ahead) .. ".")
		end

		local params = RaycastParams.new()
		params.IgnoreWater = false
		local function hit(x, y)
			local ray = c:ViewportPointToRay(x, y)
			return workspace:Raycast(ray.Origin, ray.Direction * 5000, params)
		end
		pcall(function()
			local r = hit((x0 + x1) / 2, (y0 + y1) / 2)
			line(r and "In the middle of the view: " .. named(r.Instance) .. ", the point " .. vec(r.Position) .. ", facing " .. vec(r.Normal)
				.. ", " .. num(r.Distance) .. " studs away" or "In the middle of the view: nothing (sky)")
		end)
		-- What can be seen: a grid of rays, so only what is not hidden, the largest first.
		pcall(function()
			local seen, list = {}, {}
			for gx = 1, 11 do
				for gy = 1, 9 do
					local x, y = x0 + (x1 - x0) * (gx - 0.5) / 11, y0 + (y1 - y0) * (gy - 0.5) / 9
					local r = hit(x, y)
					local o = r and (r.Instance:FindFirstAncestorOfClass("Model") or r.Instance)
					if o == workspace then o = r.Instance end
					if o then
						local e = seen[o]
						if not e then
							e = { o = o, n = 0, x = 0, y = 0 }
							seen[o] = e
							table.insert(list, e)
						end
						e.n += 1; e.x += x; e.y += y
					end
				end
			end
			table.sort(list, function(a, b) return a.n > b.n end)
			if #list > 0 then line("In view, the largest first:") end
			for i = 1, math.min(#list, 10) do
				local e = list[i]
				line("- " .. named(e.o) .. " at " .. zone(e.x / e.n, e.y / e.n))
			end
		end)
		pcall(function() line("Move snapping: " .. num(game:GetService("StudioService").GridSize) .. " studs") end)
		return table.concat(out, "\n")
	end
end)() end

---------------------------------------------------------------- the AI assistants' avatars
-- A small figure for each assistant at work (the app sends who, how it looks and what it does: AiAvatars.java), which
-- goes to what changes in the Workspace while one of its tools runs. Only GUI in the camera's layer in CoreGui: nothing
-- in the place, so nothing to save, undo or copy into a play test, and it is all destroyed when one starts.
-- (A function of its own: the top level is at Luau's local limit.)
if not PLAY_DM then (function()
	local http = game:GetService("HttpService")
	local SIZE, STEP, WAITING = 46, 0.4, 5   -- in GUI units; seconds at each place; places kept for later
	local layer, bots, order, links = nil, {}, {}, {}
	local party, nextFun, funs, parties = nil, 0, 0, 0   -- party: since when all the work is done
	local BESIDE = Vector2.new(26, -34)   -- from what it works on
	local SMALL, HOME = 0.66, 5   -- a helper's size; seconds one that is done waits for its assistant's hands
	local DULL = { part = true, model = true, folder = true, meshpart = true, wedgepart = true, unionoperation = true }
	local scenes, made, props = {}, setmetatable({}, { __mode = "k" }), {}   -- made: who changed what, and when

	local function clear()
		for _, l in links do l:Disconnect() end
		table.clear(links)
		table.clear(bots)
		table.clear(order)
		table.clear(scenes)
		party, nextFun = nil, 0
		table.clear(props)
		table.clear(made)
		if layer then layer:Destroy() end
		layer = nil
	end

	-- Where something is: itself, or the part or model it belongs to.
	local function place(o)
		while o and o ~= workspace and o ~= game do
			if o:IsA("Terrain") or o:IsA("Camera") then return nil end
			if o:IsA("BasePart") then return o.Position end
			if o:IsA("Model") then return o:GetPivot().Position end
			if o:IsA("Attachment") then return o.WorldPosition end
			o = o.Parent
		end
		return nil
	end

	-- Whose code names this, or the closest thing around it. Several at work at once each have their own part that way.
	-- (What a tool set off can go on for a moment after it.)
	local function namer(o)
		local now = os.clock()
		while o and o ~= workspace and o ~= game do
			local best = nil
			for _, b in bots do
				if b.names and b.names[o] and not b.leaving and (b.tool or now - b.toolAt < 3) and (not best or b.toolAt > best.toolAt) then best = b end
			end
			if best then return best end
			o = o.Parent
		end
		return nil
	end

	-- Whose change it is otherwise: the one whose tool began last. Without a tool running it is the user's own. Of subagents that
	-- don't say what they do, the one whose job is called that, else the only one that was told of it (each may be told
	-- what the others make), else the one that began on its model, else whoever has waited longest.
	local owners = {}
	local function letters(text) return (text:lower():gsub("[^%w]", "")) end   -- "Happy Home" is also HappyHome
	local function worker(o)
		local best = nil
		for _, b in bots do
			if b.tool and not b.leaving and (not best or b.toolAt > best.toolAt) then best = b end
		end
		if best then return best end
		local top, most, shared, idle = o, 0, false, nil
		while top.Parent and top.Parent ~= workspace do top = top.Parent end
		for _, b in bots do
			if b.job and not b.leaving then
				local x, n = o, 0
				while x and x ~= workspace do
					local name = letters(x.Name)
					if #name > 2 and not DULL[name] then
						if string.find(b.title, name, 1, true) then n = math.max(n, 1000 + #name)
						elseif string.find(b.job, name, 1, true) then n = math.max(n, #name) end
					end
					x = x.Parent
				end
				if n > most then best, most, shared = b, n, false elseif n > 0 and n == most then shared = true end
				if not idle or (b.busy or 0) < (idle.busy or 0) then idle = b end
			end
		end
		if not best or shared then
			best = owners[top]
			if not best or best.leaving or bots[best.id] ~= best then best = idle end
		end
		if best then owners[top] = best end
		return best
	end
	local function visit(b, o)
		if b.at == o or b.queue[#b.queue] == o then return end
		if #b.queue >= WAITING then b.queue[WAITING] = o else table.insert(b.queue, o) end
	end
	local function touched(o)
		if not (o:IsA("BasePart") or o:IsA("Model") or o:IsA("Attachment") or o:IsA("LuaSourceContainer")) then return end
		local now, last = os.clock(), made[o]
		if last and now - last[2] < 0.2 and bots[last[1].id] == last[1] then last[1].busy = now; return end   -- (it moves)
		local b = namer(o) or worker(o)
		if not b then return end
		if now - (b.busy or -9) > 3 then b.busyFrom = now end
		b.busy = now
		made[o] = { b, now }
		visit(b, o)
	end

	-- "House.Door" in the Workspace, or as much of it as there is.
	local function find(path)
		local o = workspace
		for name in string.gmatch(path, "[^%.]+") do
			local child = o:FindFirstChild(name)
			if not child then break end
			o = child
		end
		return o ~= workspace and o or nil
	end

	------------------------------------------------ how they move while they work
	-- Each gives, for T seconds since it began: x, y (up is less), r (degrees), s (size), where the eyes look (ex, ey) and
	-- how far each is open (l, rr), and small dots: { x, y, radius, behind }. Units are GUI ones from its middle.
	local sin, cos, pi = math.sin, math.cos, math.pi
	local function ease(x) x = math.clamp(x, 0, 1); return x * x * (3 - 2 * x) end
	local function hump(t, a, b) return t > a and t < b and sin(pi * (t - a) / (b - a)) or 0 end
	local MOVES = {}
	function MOVES.sway(t)
		local a = sin(pi * t)
		return { r = 13 * a, x = 3 * a, y = 1.5 * math.abs(a), l = 0.2, rr = 0.2, ey = 0.3 }
	end
	function MOVES.hop(t)
		local n, u = math.floor(t) % 4 + 1, t % 1
		local h, way, from = 4 * u * (1 - u), ({ -1, 1, 1, -1 })[n], ({ 0, -1, 0, 1 })[n]
		return { y = 3 - 12 * h, x = 6 * (from + way * u), r = 5 * way * h, s = 0.94 + 0.06 * math.min(1, h * 3), ex = 0.8 * way, ey = -0.3 }
	end
	local LOOKS = { { 0, 0, 0 }, { 0.5, -1, 0 }, { 1.6, 1, -0.2 }, { 2.7, 0.2, -1.1 }, { 3.8, 0, 0 } }
	function MOVES.look(t)
		t %= 4
		local x, y = 0, 0
		for i = 2, #LOOKS do
			local u = ease((t - LOOKS[i][1] + 0.22) / 0.22)
			x += (LOOKS[i][2] - x) * u
			y += (LOOKS[i][3] - y) * u
		end
		return { ex = 1.5 * x, ey = 1.2 * y, r = 5 * x, x = 2 * x, y = sin(pi * t) }
	end
	function MOVES.orbit(t)
		local a, around = pi * t, {}
		for i = 0, 1 do
			local k = a + pi * i
			around[i + 1] = { 32 * cos(k), 9 * sin(k) - 2 * cos(k), 3 + sin(k), sin(k) <= 0 }
		end
		return { dots = around, ex = 1.2 * cos(a), ey = 0.7 * sin(a), y = sin(a) }
	end
	function MOVES.dots(t)
		local up = {}
		for i = 0, 2 do
			local u = t % 2 - i * 0.28
			up[i + 1] = { -9.5 + 9.5 * i, -33 - 3 * hump(u, 0, 0.4), 3.2 * ease(u / 0.2) * (1 - ease((u - 1.35) / 0.25)) }
		end
		return { dots = up, ey = -1.2, ex = 0.5 * sin(pi * t / 2), y = 3, r = 3 * sin(pi * t / 2) }
	end
	function MOVES.eight(t)
		local a = pi * t / 2
		return { x = 14 * sin(a), y = 6 * sin(2 * a), r = 15 * cos(a), ex = 1.4 * cos(a), ey = 0.8 * cos(2 * a) }
	end
	function MOVES.typing(t)
		local on = t % 2 < 1.5
		local at = on and ({ -1, -0.3, 0.4, 1 })[math.floor(t % 2 / 0.375) + 1] or -1
		local hands = {}
		for i = 0, 1 do hands[i + 1] = { -10.5 + 21 * i, 23.5 - (on and 5 * math.max(0, sin(2 * pi * (t * 4 + i / 2))) or 0), 4.3 } end
		return { hands = hands, ex = 0.8 * at, ey = 0.8, r = 2 * at, y = -2 + (on and 0.6 * sin(8 * pi * t) or 0) }
	end
	function MOVES.doze(t)
		local a = (1 - cos(pi * t / 2)) / 2
		local open = math.max(0.14, 0.5 - 0.36 * a) + 0.5 * hump(t % 4, 3.5, 3.8)
		return { s = 0.95 + 0.09 * a, y = 3 - 3 * a, r = -7 * (1 - a), l = open, rr = open, ey = 0.8 - 0.5 * a }
	end
	function MOVES.wiggle(t)
		local e = hump(t % 2, 0.7, 1.5)
		local open = e > 0.25 and 0.3 or 1
		return { r = 13 * e * sin(12 * pi * t), s = 1 + 0.07 * e, y = sin(pi * t), ey = -0.2, l = open, rr = open }
	end
	-- The two short extras.
	function MOVES.flip(t)
		local u = t / 2
		local down = ease(u / 0.18) * (1 - ease((u - 0.18) / 0.1))
		local open = u > 0.2 and u < 0.6 and 0.2 or 1
		return { r = 360 * ease((u - 0.22) / 0.36) - 12 * down, y = 4 * down - 12 * hump(u, 0.22, 0.58) + 2.5 * hump(u, 0.58, 0.72),
			l = open, rr = open, ey = -0.3 }
	end
	function MOVES.wink(t)
		local e, k = ease((t - 0.3) / 0.2) * (1 - ease((t - 1.4) / 0.25)), (t - 0.45) / 0.6
		return { r = 12 * e, s = 1 + 0.06 * hump(t, 0.3, 0.8), rr = 1 - 0.86 * e, ex = 0.4 * e, ey = -0.2,
			dots = k > 0 and k < 1 and { { 23.5 + 7.5 * k, -22 - 8.5 * k, 2.6 * (1 - k) } } or nil }
	end
	local THINKING, BLIND = { "sway", "look", "dots", "orbit", "eight", "hop" }, { "sway", "dots", "orbit", "eight", "hop" }
	local EACH, SHORT = 8, 2

	-- Which one: typing while a tool runs, dozing (with a wiggle now and then) while it waits for the user, and else one
	-- of THINKING for a while, never the one another is doing, sometimes after a flip or a wink.
	local function move(b, i, now)
		if b.waits then
			local t = (now - b.since) % 10
			if t < 8 then return "doze", t end
			return "wiggle", t - 8
		end
		if b.juggles then return "juggle", now - b.juggles end
		if b.tool then return "typing", now - b.toolAt end
		if b.job and now - (b.busy or -9) < 3 then return "typing", now - b.busyFrom end
		if not b.idle or now - b.idleAt >= EACH then
			local all, used = b.eyes and THINKING or BLIND, {}
			for _, o in order do if o ~= b and o.idle then used[o.idle] = true end end
			b.turn = (b.turn or math.random(0, 5)) + 1
			local pick = b.idle and not used[b.idle] and b.idle or all[b.turn % #all + 1]
			for k = 0, #all - 1 do
				local name = all[(b.turn + k) % #all + 1]
				if not used[name] and name ~= b.idle then pick = name; b.turn += k; break end
			end
			b.idle, b.idleAt = pick, now
			b.extra = b.turn % 3 == 0 and "flip" or b.turn % 3 == 1 and b.eyes and "wink" or nil
		end
		local t = now - b.idleAt
		if b.extra then
			if t < SHORT then return b.extra, t end
			t -= SHORT
		end
		return b.idle, t
	end

	-- Two of them together (or one, with what another made). For T seconds since it began: how each moves (as in MOVES;
	-- `feet`: with hands and feet) and what else is there: { x, y, width, height, degrees, colour, corner, transparency,
	-- edge, z }, from the middle of it. LEN: how long it takes, OFF: where they stand.
	local YELLOW, GREY, WHITE = Color3.fromRGB(255, 212, 94), Color3.fromRGB(127, 138, 160), Color3.new(1, 1, 1)
	local DUO, LEN, OFF = {}, {}, {}
	local function spark(props, x, y, u, far)
		if u <= 0 or u >= 1 then return end
		for k = 0, 6 do
			local a, d, q = 2 * pi * k / 7 - pi / 2, far * (0.4 + 0.8 * u), 5.5 * (1 - u)
			table.insert(props, { x + d * cos(a), y + d * sin(a), q, q, 0, YELLOW, 3 })
		end
	end
	-- Both work on the same thing.
	LEN.tug, OFF.tug = 3.8, { Vector2.new(-54, 0), Vector2.new(54, 0) }
	function DUO.tug(t)
		local snap = ease((t - 2.8) / 0.15) * (1 - ease((t - 3.4) / 0.35))
		local w = (9 * sin(pi * t) + 3 * sin(5 * pi * t)) * (1 - snap) * ease(t / 0.4)
		local two = {}
		for n = 1, 2 do
			local way = n * 2 - 3
			local x = way * 14 * snap + w
			two[n] = { x = x, y = -8 * hump(t, 2.8, 3.2), r = way * (12 + 16 * snap), ex = -way, l = snap < 0.5 and 0.35 or 1, rr = snap < 0.5 and 0.35 or 1,
				feet = true, hands = { { x - way * 33, 2, 4.3 }, { x - way * 25, 6, 4.3 } } }
		end
		return two[1], two[2], { { w, 3 - 22 * hump(t, 2.8, 3.5), 40, 16, 360 * ease((t - 2.8) / 0.6), YELLOW, 4 } }
	end
	-- One looks closely at what another has just made: good.
	LEN.check, OFF.check = 3.4, { Vector2.new(-52, -14) }
	function DUO.check(t)
		local good = ease((t - 2.2) / 0.25) * (1 - ease((t - 3.1) / 0.3))
		local x, y = -20 + 40 * ease((t - 0.2) / 1.7), 4 * sin(4 * pi * t)
		local props = {}
		if t < 2.15 then
			props[1] = { x - 13, y + 13, 16, 4.5, -45, YELLOW, 2 }
			props[2] = { x, y, 24, 24, 0, WHITE, 12, 0.75, YELLOW }
		else
			props[1] = { 0, -30, 32 * good, 32 * good, 0, Color3.fromRGB(47, 182, 115), 16 }
			props[2] = { -4.5 * good, -27.5 * good - 1, 10 * good, 4 * good, 45, WHITE, 2 }
			props[3] = { 3 * good, -29.5 * good - 1, 17 * good, 4 * good, -50, WHITE, 2 }
		end
		return { ex = 1.2, ey = 0.4, l = t < 2.15 and 0.5 or 1, r = 6 - 10 * good, y = -5 * hump(t, 2.2, 2.7), feet = true,
			hands = { { -24, 5, 4.3 }, t < 2.15 and { 52 + x - 19, 14 + y + 19, 4.3 } or { 25, 5 - 22 * good, 4.3 } } }, nil, props
	end
	-- What the first tried went wrong; the second cheers it up.
	LEN.cheer, OFF.cheer = 3.8, { Vector2.new(0, 0), Vector2.new(-58, -4) }
	function DUO.cheer(t, alone)
		local sad = ease(t / 0.3) * (1 - ease((t - 2.3) / 0.4))
		local pat = t > 0.8 and t < 2.4 and math.abs(sin(2.5 * pi * t)) or 0
		local props = {}
		if t < 2.4 then
			local grown = ease(t / 0.3)
			for _, c in { { 0, -36, 36, 14 }, { -6, -42, 19, 15 }, { 6, -40, 14, 12 } } do
				table.insert(props, { c[1], c[2], c[3] * grown, c[4] * grown, 0, GREY, 7 })
			end
			for k = 0, 2 do
				local u = (t * 1.4 + k / 3) % 1
				table.insert(props, { 11 * k - 11, -26 + 14 * u, 2, 5, 0, Color3.fromRGB(127, 181, 255), 1, u })
			end
		elseif not alone then
			spark(props, 0, -34, (t - 2.4) / 0.9, 18)
		end
		local open = 1 - 0.6 * sad
		return { ey = 0.9 * sad - 0.3, ex = alone and 0 or -0.7 * (1 - sad), r = 8 * sad, l = open, rr = open, y = 5 * sad - 9 * hump(t, 2.4, 2.9), feet = true },
			{ ex = 1, r = 4, feet = true, hands = { { -25, 5, 4.3 }, t < 2.7 and { 40, -16 + 5 * pat, 4.3 } or { 25, 5, 4.3 } } }, props
	end
	-- A helper has finished and comes down into the first one's hands.
	LEN.catch, OFF.catch = 1.7, { Vector2.new(0, 0), Vector2.new(0, -86) }
	function DUO.catch(t)
		local held = t >= 0.6
		local dip = 7 * hump(t, 0.6, 1)
		local props = {}
		spark(props, 0, -44, (t - 0.62) / 0.7, 24)
		return { y = dip, ey = -1.1, feet = true, hands = { { -15, -24 + dip, 4.3 }, { 15, -24 + dip, 4.3 } } },
			{ y = held and 46 + dip or 46 * (t / 0.6) ^ 2, r = held and 0 or -300 * (1 - t / 0.6), ey = held and 0 or 0.9, feet = true,
				hands = not held and { { -24, -14, 4.3 }, { 24, -14, 4.3 } } or nil }, props
	end
	-- For fun, when both have nothing to do: the first seeks, the second hides.
	LEN.hide, OFF.hide = 4.2, { Vector2.new(-52, 0), Vector2.new(34, 0) }
	function DUO.hide(t)
		local right, left = hump(t, 0.4, 1.5), hump(t, 1.8, 2.9)
		local found = ease((t - 3) / 0.25)
		local box = 1 - ease((t - 3) / 0.3)
		return { x = 5 * sin(pi * t / 2), y = -9 * hump(t, 3.1, 3.7), ex = (left > 0.3 or found > 0.5) and 1.2 or -0.6, ey = right > 0.3 and 0.9 or -0.2, feet = true,
				dots = t < 2.6 and { { 14, -32 - 2 * sin(2 * pi * t), 2.5 }, { 21, -38 - 2 * sin(2 * pi * t), 3.5 } } or nil },
			{ x = 27 * right - 27 * left, r = 12 * right - 12 * left, y = 2 - 9 * hump(t, 3.3, 3.9), ex = -1.2, feet = true },
			{ { 34, 2, 52 * box, 54 * box, 0, GREY, 7, 0, nil, 5 }, { 34, 2, 40 * box, 42 * box, 0, Color3.fromRGB(150, 160, 180), 5, 0, nil, 5 } }
	end
	LEN.seesaw, OFF.seesaw = 5, { Vector2.new(-48, 0), Vector2.new(48, 0) }
	function DUO.seesaw(t)
		local on = ease(t / 0.4) * (1 - ease((t - 4.6) / 0.4))
		local c = cos(pi * t)
		local tilt = 11 * math.clamp(1.7 * c, -1, 1) * on
		local two = {}
		for n = 1, 2 do
			local way = n * 2 - 3
			local up = math.max(0, -way * c) ^ 2 * on
			two[n] = { y = way * 48 * sin(math.rad(tilt)) - 20 * up, r = way * 6 * up, ey = up > 0.3 and 0.8 or -0.3, ex = -way * 0.6, l = up > 0.8 and 0.4 or 1, rr = up > 0.8 and 0.4 or 1, feet = true }
		end
		return two[1], two[2], { { 0, 38, 15 * on, 15 * on, 45, GREY, 2 }, { 0, 30, 146 * on, 7, tilt, Color3.fromRGB(163, 173, 191), 3 } }
	end
	-- They throw a paper plane to and fro.
	LEN.plane, OFF.plane = 4.2, { Vector2.new(-56, 0), Vector2.new(56, 0) }
	function DUO.plane(t)
		local props, two = {}, {}
		for n = 1, 2 do
			local way, from = n * 2 - 3, (n - 1) * 2
			local throw, catch = hump(t, from + 0.05, from + 0.6), hump(t, 3.4 - from, 4 - from)
			two[n] = { ex = -way, ey = -0.8, r = way * 8 * throw, feet = true,
				hands = { { way * 25, 5, 4.3 }, { -way * (25 + 5 * throw), 4 - 20 * math.max(throw, catch), 4.3 } } }
			local u = (t - from - 0.35) / 1.4
			if u > 0 and u < 1 then
				local x, y = way * (30 - 60 * u), -18 - 36 * sin(pi * u)
				local angle = math.deg(math.atan2(-36 * pi * cos(pi * u), -way * 60))
				for side = -1, 1, 2 do
					local a = math.rad(angle + side * 16)
					table.insert(props, { x - 7 * cos(a), y - 7 * sin(a), 17, 5, angle + side * 16, side < 0 and WHITE or Color3.fromRGB(205, 211, 222), 1 })
				end
			end
		end
		return two[1], two[2], props
	end
	-- When all the work is done, with a third if there is one.
	LEN.dance, OFF.dance = 4, { Vector2.new(0, 0), Vector2.new(-60, 6), Vector2.new(60, 6) }
	function DUO.dance(t)
		local on = ease(t / 0.3) * (1 - ease((t - 3.7) / 0.3))
		local beat, arm = sin(2 * pi * t) * on, math.floor(t * 2) % 4
		local all, props = {}, {}
		for n = 1, 3 do
			local way = n == 1 and -beat or beat
			local x, y = 8 * way, -9 * math.abs(beat)
			local shut = arm == 2 and 0.3 or 1
			local function up(which) return y + 5 - 27 * on * math.abs(sin(2 * pi * t)) * (which and 1 or 0) end
			all[n] = { x = x, y = y, r = 11 * way, ex = 0.8 * way, l = shut, rr = shut, feet = true,
				hands = { { x - 25, up(arm == 0 or arm == 2), 4.3 }, { x + 25, up(arm == 1 or arm == 2), 4.3 } } }
		end
		for k = 0, 11 do
			local u = (t * 0.6 + k * 0.37) % 1
			table.insert(props, { -78 + 14 * k + 5 * sin(7 * u + k), -58 + 88 * u, 5, 6, 360 * u + 40 * k,
				({ YELLOW, Color3.fromRGB(240, 50, 110), Color3.fromRGB(31, 155, 209), Color3.fromRGB(47, 182, 115) })[k % 4 + 1], 1, math.max(1 - on, u * u) })
		end
		return all[1], all[2], props, all[3]
	end
	-- (Its flash is soft, and only around them.)
	LEN.photo, OFF.photo = 3.8, { Vector2.new(0, 8), Vector2.new(-46, 0), Vector2.new(46, 0) }
	function DUO.photo(t)
		local pose = ease((t - 0.8) / 0.3) * (1 - ease((t - 3.3) / 0.4))
		local all, props = {}, {}
		for n = 1, 3 do
			local way = n == 1 and 0 or n * 2 - 5
			local y = -5 * math.abs(sin(3 * pi * t)) * (1 - pose)
			all[n] = { y = y, r = -8 * way * pose, rr = n == 1 and 1 - 0.85 * pose or 1, ey = -0.1, feet = true,
				hands = { { -25, y + 5 - (way <= 0 and 24 or 0) * pose, 4.3 }, { 25, y + 5 - (way >= 0 and 24 or 0) * pose, 4.3 } } }
		end
		for k = 1, 3 do
			if t > 0.8 and t < 0.8 + 0.4 * k then table.insert(props, { 28 - 14 * k, -46, 7, 7, 0, YELLOW, 4 }) end
		end
		local u = (t - 2) / 0.7
		if u > 0 and u < 1 then table.insert(props, { 0, -4, 170, 96, 0, WHITE, 24, 1 - 0.4 * sin(pi * u) }) end
		return all[1], all[2], props, all[3]
	end
	-- Several helpers with nothing to go to yet: where number N of ALL is.
	local function juggled(t, n, all)
		local u = (t * 0.4 + n / all) % 1
		local f = u * 2 % 1
		return Vector2.new((u < 0.5 and 1 or -1) * (68 * f - 34), -30 - 220 * f * (1 - f)), 360 * f
	end
	function MOVES.juggle(t)
		local a = sin(2 * pi * t * 0.8)
		return { ey = -1.2, ex = 0.8 * a, r = 4 * a, feet = true,
			hands = { { -34, -6 - 6 * math.max(0, a), 4.3 }, { 34, -6 - 6 * math.max(0, -a), 4.3 } } }
	end

	-- Where something shows that is X, Y (down) and DEPTH from the camera, with FOCUS units to a depth of 1: AWAY from the
	-- middle of the view, and whether that is out of the box (LOW, HIGH: also from there). It goes out of view with the
	-- thing, up to three boxes away in the direction to turn to: also for what is behind the camera.
	local function edge(x, y, depth, focus, awayX, awayY, lowX, lowY, highX, highY)
		local far = math.max(math.abs(x), math.abs(y), 0.001)
		local k = depth > far * 0.02 and focus / depth or focus * 50 / far
		local px, py = x * k + awayX, y * k + awayY
		local over = math.max(px > 0 and px / highX or px / lowX, py > 0 and py / highY or py / lowY, 1)
		local back = math.max(over / 3, 1)
		return px / back, py / back, over > 1
	end

	local KEYS = { x = 0, y = 0, r = 0, s = 1, ex = 0, ey = 0, l = 1, rr = 1 }
	-- That, going over from what it did before instead of jumping.
	local function pose(b, i, now)
		local s = b.scene and b.scene.began and b.scene or nil
		local name, t
		if s then name, t = s.kind .. table.find(s, b), now - s.began else name, t = move(b, i, now) end
		-- (Also when it begins the same one again.)
		if name ~= b.move or t < (b.moveT or 0) and name ~= "doze" and name ~= "wiggle" then
			b.move, b.moveAt, b.from = name, now, b.pose
		end
		b.moveT = t
		local p = s and s.poses[table.find(s, b)] or MOVES[name](t)
		local u = b.from and ease((now - b.moveAt) / 0.35) or 1
		for k, rest in KEYS do
			local v = p[k] or rest
			if u < 1 then
				local was = b.from[k]
				if k == "r" then was = v + (was - v + 180) % 360 - 180 end
				v = was + (v - was) * u
			end
			p[k] = v
		end
		b.pose = p
		return p
	end

	-- A dot with a white edge, by its number: made once and kept.
	local function dot(b, n, d, front)
		local f = b.dots[n]
		if not f then
			f = make("Frame", { Name = "Dot", AnchorPoint = Vector2.new(0.5, 0.5), BorderSizePixel = 0, Parent = b.holder },
				{ make("UICorner", { CornerRadius = UDim.new(0.5, 0) }), make("UIStroke", { Color = Color3.new(1, 1, 1), Thickness = 1.6 }) })
			b.dots[n] = f
		end
		f.Visible = d ~= nil and d[3] > 0.3
		if not f.Visible then return end
		f.BackgroundColor3 = b.color
		f.ZIndex = (d[4] or not front) and 0 or 4
		f.Position = UDim2.new(0.5, d[1], 0.5, d[2])
		f.Size = UDim2.fromOffset(2 * d[3], 2 * d[3])
	end
	-- Dots 1 to 3 are what a move brings along, 4 and 5 the hands, 6 and 7 the feet.
	local function limbs(b, p, now)
		local all = b.limbs or p.feet and b.figure
		for n = 1, 3 do dot(b, n, p.dots and p.dots[n], true) end
		local swing = 2 * sin(now * 4)
		for side = 0, 1 do
			local way = side * 2 - 1
			local hand = p.hands and p.hands[side + 1]
				or all and { p.x + way * 25, p.y + 4 + way * swing + way * p.r * 0.4, 4 } or nil
			dot(b, 4 + side, hand, true)
			dot(b, 6 + side, all and { p.x * 0.6 + way * 8, 23 + math.min(0, p.y) - math.max(0, way * swing), 4 } or nil, false)
		end
	end

	local function build(b)
		b.dots = {}
		local holder = make("Frame", { Name = b.id, BackgroundTransparency = 1, AnchorPoint = Vector2.new(0.5, 0.5),
			Size = UDim2.fromOffset(SIZE, SIZE), Parent = layer })
		b.scale = make("UIScale", { Scale = 0, Parent = holder })
		b.body = make("Frame", { Name = "Body", BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Parent = holder })
		b.holder = holder
		-- (In a frame of its own size: a label that fits its text moves one frame late.)
		b.tag = make("Frame", { Name = "Tag", BackgroundTransparency = 1, Size = UDim2.fromOffset(0, 0), Parent = layer })
		b.label = make("TextLabel", { Name = "Doing", AutomaticSize = Enum.AutomaticSize.X, AnchorPoint = Vector2.new(0.5, 0),
			Size = UDim2.fromOffset(0, 20), ZIndex = 6, BackgroundColor3 = Color3.fromRGB(24, 25, 28),
			BackgroundTransparency = 0.12, TextColor3 = Color3.new(1, 1, 1), TextSize = 12, FontFace = Font.new(FONT, W.Medium),
			Parent = b.tag }, { corner(7), padding(0, 8, 0, 8) })
		b.labelScale = make("UIScale", { Scale = 0.001, Parent = b.tag })
	end
	-- FACE: its logo gets eyes, hands and feet.
	local function dress(b, shape, color, icon, face)
		b.body:ClearAllChildren()
		b.color, b.eyes, b.limbs, b.idle, b.figure = color, nil, face, nil, not icon   -- (logos have no scenes)
		local k = SIZE / 100
		if icon then   -- (its logo, as it is)
			make("ImageLabel", { Name = "Logo", BackgroundTransparency = 1, Size = UDim2.fromScale(1, 1), Image = icon,
				ScaleType = Enum.ScaleType.Fit, Parent = b.body })
			if not face then return end
		end
		-- White behind it all, so that it stands out on any colour.
		for pass = 1, icon and 0 or 2 do
			local grow = pass == 1 and 5 or 0
			for _, s in shape do
				make("Frame", { AnchorPoint = Vector2.new(0.5, 0.5), BorderSizePixel = 0, ZIndex = pass, Rotation = s[6],
					Position = UDim2.fromScale(s[1] / 100, s[2] / 100), Size = UDim2.fromOffset((s[3] + 2 * grow) * k, (s[4] + 2 * grow) * k),
					BackgroundColor3 = pass == 1 and Color3.new(1, 1, 1) or color, Parent = b.body },
					{ make("UICorner", { CornerRadius = UDim.new(0, (s[5] + grow) * k) }) })
			end
		end
		b.eyes = make("Frame", { Name = "Eyes", BackgroundTransparency = 1, ZIndex = 3, AnchorPoint = Vector2.new(0.5, 0.5),
			Position = UDim2.fromScale(0.5, 0.52), Size = UDim2.fromOffset(32 * k, 25 * k), Parent = b.body })
		for side = 0, 1 do
			local eye = make("Frame", { Name = side == 0 and "Left" or "Right", AnchorPoint = Vector2.new(side, 0.5), Position = UDim2.fromScale(side, 0.5), BorderSizePixel = 0,
				ZIndex = 3, Size = UDim2.new(0, 10 * k, 1, 0), BackgroundColor3 = Color3.new(1, 1, 1), Parent = b.eyes },
				{ make("UICorner", { CornerRadius = UDim.new(0.5, 0) }) })
			-- (A logo can be white itself.)
			if icon then make("UIStroke", { Color = Color3.fromRGB(24, 25, 28), Thickness = 1.8, Parent = eye }) end
		end
	end
	-- A ring where it has just changed something.
	local function pulse(b, at)
		local ring = make("Frame", { AnchorPoint = Vector2.new(0.5, 0.5), Position = UDim2.fromOffset(at.X, at.Y),
			Size = UDim2.fromOffset(10, 10), BackgroundTransparency = 1, ZIndex = 0, Parent = layer },
			{ make("UICorner", { CornerRadius = UDim.new(0.5, 0) }) })
		local line = make("UIStroke", { Color = b.color, Thickness = 2.5, Parent = ring })
		local how = TweenInfo.new(0.55, Enum.EasingStyle.Quad, Enum.EasingDirection.Out)
		local tween = game:GetService("TweenService")
		tween:Create(ring, how, { Size = UDim2.fromOffset(64, 64) }):Play()
		tween:Create(line, how, { Transparency = 1 }):Play()
		task.delay(0.6, function() ring:Destroy() end)
	end

	------------------------------------------------ what they do together
	local AGAIN, last = 25, {}   -- seconds before the same two do the same again
	local function free(b) return b and not b.scene and not b.leaving and b.figure and b.grown > 0.8 end
	local FUN = { "hide", "seesaw", "plane" }
	local function isFun(kind) return table.find(FUN, kind) ~= nil end
	-- Nothing to do for a while.
	local function quiet(b, now)
		local still = free(b) and not (b.tool or b.waits or b.home or b.done or b.juggles or b.checks or b.job and b.at) and #b.queue == 0
		b.still = still and (b.still or now) or nil
		return still and now - b.still > 5
	end
	-- KIND for A and B (nil: alone), at the thing O or else where A is.
	local function meet(kind, now, a, b, o, third)
		local s = { a, b, third, kind = kind, o = o, asked = now }
		a.scene = s
		if b then b.scene = s end
		if third then third.scene = s end
		table.insert(scenes, s)
		return s
	end
	local function rarely(kind, now, a, b)
		local key = kind .. (a.id < b.id and a.id .. " " .. b.id or b.id .. " " .. a.id)
		if last[key] and now - last[key] < AGAIN then return false end
		last[key] = now
		return true
	end
	local function plan(now, spot)
		for i, b in order do
			local home = b.parent and bots[b.parent] or nil
			if b.home and (not home or home.leaving or not b.figure or now - b.home > HOME) and not b.scene then
				b.home, b.leaving = nil, true
			elseif b.home and b.lost and free(b) then
				meet("cheer", now, b, free(home) and home or nil)
			elseif b.home and free(b) and free(home) then
				meet("catch", now, home, b)
			elseif b.failed and free(b) then
				b.failed = nil
				local other = free(home) and home or nil
				for _, o in order do if not other and o ~= b and free(o) and not o.home then other = o end end
				if not other or rarely("cheer", now, b, other) then meet("cheer", now, b, other) end
			elseif b.checks and free(b) then
				local by = made[b.checks]
				local o = b.checks
				b.checks = nil
				local _, out, there = spot(o, Vector2.zero)
				if by and by[1] ~= b and there and not out and rarely("check", now, b, by[1]) then meet("check", now, b, nil, o) end
			elseif b.at and b.arrived and (b.tool or b.job) and free(b) and not b.home then
				for k = i + 1, #order do
					local o = order[k]
					if o.at == b.at and o.arrived and (o.tool or o.job) and free(o) and not o.home and rarely("tug", now, b, o) then
						meet("tug", now, b, o, b.at)
						break
					end
				end
			end
		end
	end
	-- Everything is finished: those who worked, and helpers who had left already, celebrate.
	local function celebrate(now)
		local all, ready = {}, true
		for _, b in order do
			if b.done and not b.leaving then
				table.insert(all, b)
				ready = ready and free(b) and not b.checks
			end
		end
		if #all == 0 then party = nil; return end
		if not ready and now - party < 7 then return end
		party = nil
		local first = all[1]
		for _, e in ready and first.crew or {} do
			if #all < 3 then
				local b = { id = e.id .. "/done", parent = first.id, fails = 0, queue = {}, nextAt = 0, toolAt = 0, grown = 0, color = Color3.new(1, 1, 1), done = true }
				if bots[b.id] then continue end
				bots[b.id] = b
				table.insert(order, b)
				build(b)
				b.look = first.look
				dress(b, e.shape, Color3.fromHex(e.color))
				b.label.Text = e.name
				table.insert(all, b)
			end
		end
		if not ready or #all < 2 then
			for _, b in all do b.leaving = true end
			return
		end
		for n = 4, #all do all[n].leaving = true end
		parties += 1
		meet(parties % 2 == 1 and "dance" or "photo", now, first, all[2], nil, all[3]).top = true
	end
	local function play4fun(now)
		local a = nil
		for _, b in order do
			if quiet(b, now) and now > nextFun then
				if a then
					nextFun = now + math.random(20, 40)
					funs += 1
					meet(FUN[funs % #FUN + 1], now, a, b)
					return
				end
				a = b
			end
		end
	end
	-- Something of a scene, by its number: made once and kept.
	local function prop(n, d, middle)
		local f = props[n]
		if not f and not d then return end
		if not f then
			f = make("Frame", { Name = "Prop", AnchorPoint = Vector2.new(0.5, 0.5), BorderSizePixel = 0, ZIndex = 3, Parent = layer },
				{ make("UICorner", { Name = "Corner" }), make("UIStroke", { Name = "Edge", Thickness = 3.5 }) })
			props[n] = f
		end
		f.Visible = d ~= nil and d[3] > 0.5
		if not f.Visible then return end
		f.Position = UDim2.fromOffset(middle.X + d[1], middle.Y + d[2])
		f.Size = UDim2.fromOffset(d[3], d[4])
		f.Rotation, f.BackgroundColor3, f.BackgroundTransparency = d[5], d[6], d[8] or 0
		f.Corner.CornerRadius = UDim.new(0, d[7])
		f.Edge.Enabled = d[9] ~= nil
		f.ZIndex = d[10] or 3
		if d[9] then f.Edge.Color = d[9] end
	end
	-- SPOT: where something is in the layer, or nil.
	local function play(now, spot, left, top, right, bottom)
		local used = 0
		for i = #scenes, 1, -1 do
			local s = scenes[i]
			local a, b, third = s[1], s[2], s[3]
			local stop = isFun(s.kind) and (a.tool or b.tool or a.waits or b.waits or a.done or b.done or #a.queue + #b.queue > 0)
			if stop or a.leaving or b and b.leaving or third and third.leaving or s.began and now - s.began >= LEN[s.kind] then
				a.scene = nil
				if b then b.scene = nil end
				table.remove(scenes, i)
				if third then third.scene = nil end
				if s.top then for _, o in { a, b, third } do o.leaving = o.done end end
				if s.kind == "catch" and b then b.leaving = true end
				if s.kind == "cheer" and a.home then a.leaving = true end
			else
				-- (It stays where they work, also out of view.)
				local on, m, gone = s.o or not s.top and (a.at or b and b.at) or nil, nil, nil
				if on then m, gone = spot(on, s.o and Vector2.zero or BESIDE) end
				s.gone = gone
				m = m or s.top and Vector2.new((left + right) / 2, top + 100) or s.middle or a.pos
				local up = s.kind == "catch" and 126 or (s.kind == "seesaw" or s.kind == "plane") and 84 or s.kind == "cheer" and 64 or 50
				if not gone then
					s.shift = Vector2.new(math.clamp(m.X, left + (b and 90 or 80), right - 90), math.clamp(m.Y - (s.o and s.kind == "tug" and 34 or 0), top + up, bottom - 62)) - m
				end
				s.middle = m + (s.shift or Vector2.zero)
				if not s.began then
					local near = (a.pos - s.middle - OFF[s.kind][1]).Magnitude < 14 and (not b or (b.pos - s.middle - OFF[s.kind][2]).Magnitude < 14)
					if near or now - s.asked > 1.6 then s.began = now end
				end
				if s.began then
					local pa, pb, more, pc = DUO[s.kind](now - s.began, b == nil)
					s.poses = { pa, pb, pc }
					for _, d in more do
						used += 1
						prop(used, d, s.middle)
					end
				end
			end
		end
		for n = used + 1, #props do prop(n, nil, nil) end
	end

	local function step(dt)
		if not alive or testing then clear(); return end
		local now, c = os.clock(), workspace.CurrentCamera
		if not c or not layer then return end
		local vs, scale = c.ViewportSize, math.max(0.01, cameraScaler.Scale)
		local left, top = cameraSurface.Position.X.Offset, cameraSurface.Position.Y.Offset
		local right, bottom = left + cameraSurface.Size.X.Offset, top + cameraSurface.Size.Y.Offset
		if appMobile then top += topCover() end   -- (under the app's document tabs)
		if vs.X < 1 or right - left < 150 or bottom - top < 150 then return end
		local whole, origin = cameraGui.AbsoluteSize, cameraRoot.Position
		local middle = Vector2.new(whole.X / 2 - origin.X.Offset, whole.Y / 2 - origin.Y.Offset) / scale
		local focus = whole.Y / scale / 2 / math.tan(math.rad(c.FieldOfView) / 2)
		local low, high = Vector2.new(left + 40, top + 40) - middle, Vector2.new(right - 40, bottom - 62) - middle
		-- Where a figure AWAY from it goes, whether that is out of view, and where the thing itself is.
		local function spotOf(o, away)
			local at = o:IsDescendantOf(workspace) and place(o) or nil
			if not at then return nil end
			local d = c.CFrame:PointToObjectSpace(at)
			local x, y, out = edge(d.X, -d.Y, -d.Z, focus, away.X, away.Y, low.X, low.Y, high.X, high.Y)
			return middle + Vector2.new(x, y), out, at
		end
		plan(now, spotOf)
		if party then celebrate(now) end
		play4fun(now)
		play(now, spotOf, left, top, right, bottom)
		-- Helpers that have nothing to go to yet are with their assistant: in its hands when there are more.
		local waiting, rest = {}, 0
		for _, b in order do
			b.rest = b.parent and 0 or rest
			if not b.parent then rest += 1 end
			local home = b.parent and bots[b.parent] or nil
			if home and home.figure and not b.at and not b.scene and not b.home and not b.leaving and #b.queue == 0 then
				waiting[home] = waiting[home] or {}
				table.insert(waiting[home], b)
			end
		end
		for _, b in order do
			local juggles = waiting[b] and #waiting[b] > 1 and not b.scene and not b.tool and not b.waits
			b.juggles = juggles and (b.juggles or now) or nil
		end
		local labels, taken = {}, {}
		for i = #order, 1, -1 do
			local b = order[i]
			if not b.leaving and not b.scene and now >= b.nextAt and #b.queue > 0 then
				b.at, b.nextAt, b.arrived = table.remove(b.queue, 1), now + STEP, false
			end
			-- It rests in the corner until there is something to go to.
			local home = b.parent and bots[b.parent] or nil
			local goal, turn = Vector2.new(right - 48 - b.rest * 70, top + 40), 0
			local spot, out, at
			if b.at then spot, out, at = spotOf(b.at, BESIDE) end
			local why: any = "rest"   -- what it follows: another one is somewhere new to go to
			local quick = 7
			if b.scene then
				local s = b.scene
				why, out = s, s.gone
				if s.middle then goal = s.middle + OFF[s.kind][table.find(s, b)] end
				if s.kind == "seesaw" and b.parent then goal += Vector2.new(0, SIZE / 2 * (1 - SMALL)) end
			elseif b.juggles and not spot then
				why = "juggles"
				goal = Vector2.new(math.min(goal.X, right - 90), top + 125)
			elseif spot and not b.home then
				goal, why = spot, at
			elseif home and home.pos then
				out = home.out
				local n = home.juggles and table.find(waiting[home] or {}, b)
				if n then
					local off
					off, turn = juggled(now, n, #waiting[home])
					why = "juggled"
					goal, quick = home.pos + off, 16
				else
					goal = home.pos + Vector2.new(-58, 12)
				end
			end
			-- Next to another, not over it.
			local alone = goal
			if not b.scene and quick == 7 then
				local way = goal.X > (left + right) / 2 and -1 or 1
				for _ = 1, #taken do
					for _, g in taken do
						if math.abs(goal.X - g.X) < 44 and math.abs(goal.Y - g.Y) < 40 then goal = Vector2.new(g.X + way * 50, goal.Y) end
					end
				end
				if goal ~= alone and not out then goal = Vector2.new(math.clamp(goal.X, left + 40, right - 40), goal.Y) end
			end
			table.insert(taken, goal)
			b.aside = (b.aside or Vector2.zero):Lerp(goal - alone, 1 - math.exp(-7 * dt))
			goal = alone + b.aside
			-- (A helper comes out of its assistant.)
			-- With the camera it moves at once; to somewhere new it takes its time: BEHIND is how far it still has to go.
			-- (Behind the camera it can change to the other side: at once, not across the view.)
			local was = b.pos or home and home.pos or goal + Vector2.new(0, -40)
			if why ~= b.why or not b.behind or b.goal and (goal - b.goal).Magnitude > (right - left) * 0.45 then
				b.why, b.behind = why, out and b.out and Vector2.zero or was - goal
			end
			b.out = out
			local before = b.behind
			b.behind *= math.exp(-quick * dt)
			b.goal, b.pos = goal, goal + b.behind
			local v = (b.behind - before) / math.max(dt, 0.001)
			if spot and not b.scene and not b.arrived and b.behind.Magnitude < 14 then
				b.arrived = true
				if (b.tool or b.job) and not out then pulse(b, goal - BESIDE) end
			end
			b.grown += ((b.leaving and 0 or 1) - b.grown) * (1 - math.exp(-11 * dt))
			local p = pose(b, i, now)
			b.scale.Scale = math.max(0.001, b.grown * p.s * (b.parent and SMALL or 1))
			b.holder.Position = UDim2.fromOffset(b.pos.X, b.pos.Y)
			-- (How far it is out at a side: its label leaves with it.)
			local past = b.pos.X - math.clamp(b.pos.X, left, right)
			b.body.Position = UDim2.fromOffset(p.x, p.y)
			limbs(b, p, now)
			-- What it does stays readable at the sides, below another's when both are in one place, and as large for a helper.
			local wide, x = b.label.AbsoluteSize.X / scale, b.pos.X
			local half = wide / 2 + 6
			x = math.clamp(x, left + half, math.max(left + half, right - half)) + past
			local y = b.pos.Y + SIZE / 2 * (b.parent and SMALL or 1) + 6 + (b.scene and b.scene.kind == "seesaw" and 26 or 0)
			b.label.Visible = not (home and home.juggles and not spot) and not b.home
			if b.label.Visible then
				for _ = 1, #labels do
					for _, l in labels do
						if math.abs(x - l[1]) < (wide + l[3]) / 2 + 4 and math.abs(y - l[2]) < 22 then y = l[2] + 22 end
					end
				end
				if y > bottom - 22 then   -- (no room below: above it)
					y = b.pos.Y - SIZE / 2 - 24
					for _ = 1, #labels do
						for _, l in labels do
							if math.abs(x - l[1]) < (wide + l[3]) / 2 + 4 and math.abs(y - l[2]) < 22 then y = l[2] - 22 end
						end
					end
				end
				table.insert(labels, { x, y, wide })
				b.labelY = (b.labelY or y - b.pos.Y) + (y - b.pos.Y - (b.labelY or y - b.pos.Y)) * (1 - math.exp(-14 * dt))
				b.tag.Position = UDim2.fromOffset(x, b.pos.Y + b.labelY)
				b.labelScale.Scale = math.max(0.001, b.grown)
			end
			b.body.Rotation = (turn == 0 and math.clamp(v.X * 0.03, -16, 16) or turn) + p.r
			-- Eyes on where it goes or what it does, else where its move has them. They blink.
			if b.eyes then
				local look = not b.scene and (b.tool or b.job) and spot and (out and spot - middle or -BESIDE) or Vector2.zero
				look = look.Magnitude > 1 and look.Unit * 3 or Vector2.new(0, p.ey * 3)
				b.eyes.Position = UDim2.new(0.5, look.X + p.ex * 3, 0.52, look.Y)
				local open = (now + i * 1.3) % 3.4 < 0.12 and 0.16 or 1
				b.eyes.Left.Size = UDim2.new(0, 10 * SIZE / 100, math.clamp(p.l * open, 0.16, 1), 0)
				b.eyes.Right.Size = UDim2.new(0, 10 * SIZE / 100, math.clamp(p.rr * open, 0.16, 1), 0)
			end
			if b.leaving and b.grown < 0.03 then
				b.holder:Destroy()
				b.tag:Destroy()
				table.remove(order, i)
				if bots[b.id] == b then bots[b.id] = nil end
			end
		end
		if #order == 0 then clear() end
	end

	local function begin()
		layer = make("Frame", { Name = "Avatars", BackgroundTransparency = 1, Active = false, Archivable = false, ZIndex = 5,
			Size = UDim2.fromScale(1, 1), Parent = cameraRoot })
		-- (Deferred: after what turns the camera in this same step, or they would be a frame behind it.)
		table.insert(links, RunService.RenderStepped:Connect(function(dt) task.defer(step, dt) end))
		table.insert(links, workspace.DescendantAdded:Connect(touched))
		-- (Every property that changes anywhere, these figures' own too: the cheap questions first.)
		pcall(function()
			table.insert(links, (game :: any).ItemChanged:Connect(function(o)
				if typeof(o) == "Instance" and (o:IsA("BasePart") or o:IsA("Model")) and o:IsDescendantOf(workspace) then touched(o) end
			end))
		end)
	end

	function sdAvatars(text)
		if text == "play" then clear(); return end   -- a play test, whoever started it
		local ok, list = pcall(function() return http:JSONDecode(text) end)
		if not alive or testing or text == "" or not ok or type(list) ~= "table" then
			-- A test or an error: at once. Done with the work: they leave by themselves.
			if not alive or testing or not layer then clear(); return end
			list = {}
		end
		if #list > 0 and not layer then begin() end
		local here, lost = {}, {}
		local finished = text == "done"
		for _, e in list do
			here[e.id] = true
			for _, id in e.lost or {} do lost[id] = true end
			local b = bots[e.id]
			if not b or b.leaving then
				if b then   -- (back before it was gone)
					b.leaving, b.home = false, nil
				else
					b = { id = e.id, parent = e.parent, fails = e.fails or 0, queue = {}, nextAt = 0, toolAt = 0, grown = 0, color = Color3.new(1, 1, 1) }
					bots[e.id] = b
					table.insert(order, b)
					build(b)
				end
			end
			local look = e.color .. (e.icon or http:JSONEncode(e.shape)) .. (e.face and " face" or "")
			if look ~= b.look then
				b.look = look
				dress(b, e.shape, Color3.fromHex(e.color), e.icon, e.face)
			end
			if (e.waits or false) ~= (b.waits or false) then b.waits, b.since = e.waits, os.clock() end
			b.home, b.done = nil, nil
			local boss = e.parent and not e.icon and bots[e.parent]
			if boss then
				boss.crew = boss.crew or {}
				if #boss.crew < 2 and not b.counted then table.insert(boss.crew, e); b.counted = true end
			end
			b.job, b.title = e.job and letters(e.job) or nil, letters(e.name or "")
			if (e.fails or 0) > b.fails then b.failed = true end
			b.fails = e.fails or 0
			if e.tool ~= b.tool then
				b.tool, b.toolAt = e.tool, os.clock()
			end
			-- What its code names, as far as it exists: also when it only reads it.
			local key = e.at and table.concat(e.at, " ") or ""
			if key ~= b.key then
				b.key = key
				if key ~= "" then b.names = {} end
				for _, path in e.at or {} do
					local o = find(path)
					if o then
						b.names[o] = true
						visit(b, o)
						if made[o] and made[o][1] ~= b and os.clock() - made[o][2] < 300 then b.checks = o end
					end
				end
			end
			b.label.Text = e.doing == "" and e.name or e.name .. " · " .. e.doing
		end
		for id, b in bots do
			if not here[id] and finished and not b.home and not b.leaving and b.figure and not b.parent then
				b.label.Text = (string.match(b.label.Text, "^(.-) · ") or b.label.Text) .. " · Done"
				b.tool, b.waits, b.done, party = nil, nil, true, party or os.clock()
			elseif not here[id] and not b.done then
				b.tool, b.job = nil, nil
				-- A helper that is done goes back to its assistant first.
				if b.parent and here[b.parent] then b.home, b.lost = b.home or os.clock(), lost[id] else b.leaving = true end
			end
		end
	end
end)() end

---------------------------------------------------------------- mount / unmount
function unmount()
	alive = false
	if _G.__sdCloseStream then
		local close = _G.__sdCloseStream
		_G.__sdCloseStream = nil
		pcall(close)
	end
	for _, c in conns do c:Disconnect() end
	table.clear(conns)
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
		-- Scan each tree once. During the startup window only revisit ScreenGuis:
		-- a plugin can add, rename or re-enable one after it was first seen.
		local screens, watchers = {}, {}
		local function track(obj)
			if obj ~= gui and obj:IsA("ScreenGui") then screens[obj] = true end
		end
		for _, container in {CoreGui, game:GetService("ReplicatedFirst"), game:GetService("StarterGui")} do
			table.insert(watchers, container.DescendantAdded:Connect(track))
			table.insert(watchers, container.DescendantRemoving:Connect(function(obj) screens[obj] = nil end))
			for _, obj in container:GetDescendants() do track(obj) end
		end
		for _ = 1, 20 do
			if not alive or not gui.Parent or testing then break end
			for obj in screens do
				local n = obj.Name:lower()
				if obj.Enabled and (n:find("load") or n:find("splash") or n:find("intro")) then
					obj.Enabled = false
				end
			end
			task.wait(0.5)
		end
		for _, watcher in watchers do watcher:Disconnect() end
	end) end
	rescale()
	setTab("view")
	drawPlay()
	for n, b in toolButtons do setOn(b, n == currentTool, "padLine") end
	-- The app keeps its loading cover until this reaches the screen: the 3D view exists a few seconds
	-- before the touch layout is drawn, and Studio's desktop UI must not flash in between.
	-- (Not from a test's DMs: the helper reads "ui" as the editor being back.)
	task.delay(0.3, function()
		if gui.Parent and not PLAY_DM then signal("ui") end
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
	local serverScan, serverTapAt, serverAddSelectAt, serverHandleDrag
	_G.__sdPlay = function(cmd)
		cmd = tostring(cmd)
		local w, h = cmd:match("^mobile (%d+) (%d+)")
		if w then
			local dw, dh = cmd:match("^mobile %d+ %d+ (%d+) (%d+)")
			appMobile, appArea = true, Vector2.new(tonumber(w), tonumber(h))
			displayArea = dw and Vector2.new(tonumber(dw), tonumber(dh)) or nil
			if gui.Parent then rescale() end
			if serverScan then task.defer(serverScan) end
			return "ok"
		end
		local fx, fy, fw, fh = cmd:match("^view ([%d%.]+) ([%d%.]+) ([%d%.]+) ([%d%.]+)$")
		if fx then
			visiblePart = { tonumber(fx), tonumber(fy), tonumber(fw), tonumber(fh) }
			if gui.Parent then rescale() end
			if serverScan then task.defer(serverScan) end
			return "ok"
		end
		if cmd == "hideui" then
			gui.Enabled = false
			if currentTool then selectTool("none") end
			pcall(function() plugin:SelectRibbonTool(Enum.RibbonTool.None, UDim2.new()) end)
			if touchMenus then for _, m in touchMenus do m.Visible = false end end
			if serverScan then task.defer(serverScan) end
			return "ok"
		end
		if cmd:sub(1, 6) == "tapat " then
			local tx, ty = cmd:match("^tapat ([%d%.]+) ([%d%.]+)$")
			if tx and serverTapAt then task.spawn(serverTapAt, tonumber(tx), tonumber(ty)) end
			return "ok"
		end
		if cmd:sub(1, 6) == "hdrag " then
			local x0, y0, x, y, phase = cmd:match("^hdrag ([%d%.]+) ([%d%.]+) ([%-%d%.]+) ([%-%d%.]+) (%a+)$")
			if x0 and serverHandleDrag then
				serverHandleDrag(tonumber(x0), tonumber(y0), tonumber(x), tonumber(y), phase)
			end
			return "ok"
		end
		if cmd:sub(1, 10) == "addselect " then
			local tx, ty = cmd:match("^addselect ([%d%.]+) ([%d%.]+)$")
			if tx and serverAddSelectAt then task.spawn(serverAddSelectAt, tonumber(tx), tonumber(ty)) end
			return "ok"
		end
		appMobile = true
		if not gui.Parent then mount() end
		gui.Enabled = true
		topBarFrame.Visible, nav.Visible = false, false
		if cmd:sub(1, 4) == "tab:" then setTab(cmd:sub(5))
		elseif cmd:sub(1, 5) == "tool:" then selectTool(cmd:sub(6), true)
		-- The app's Home ribbon in a test acts on this side's DataModel, as Studio's own does on the side in front.
		elseif cmd:sub(1, 4) == "act:" then ribbonAct(cmd:sub(5))
		elseif cmd == "parts" then showMenu(partMenu)
		elseif cmd == "insertobject" then showMenu(objectMenu)
		elseif cmd ~= "showui" then return "unknown" end
		if serverScan then task.defer(serverScan) end
		return "ok"
	end
	-- Shared tap-to-select, multi-select and handle-drag handlers for BOTH Server and Client play DMs.
	-- The server talks to fill.py over loopback HTTP (/playcmd, /controls/layout, /controls/server) and relays
	-- client commands & layouts through ReplicatedStorage.StudioDroidClientBridge so both sides work offline too.
	local polling = true
	plugin.Unloading:Connect(function() polling = false end)
	if RunService:IsServer() or RunService:IsClient() then
		-- Tap-to-select and long-press multi-select on the play 3D view (same rules as edit mode).
		do
			local before, beforeAt, curSel, tapToken = {}, 0, Selection:Get(), 0
			on(Selection.SelectionChanged, function()
				before, beforeAt, curSel = curSel, os.clock(), Selection:Get()
			end)
			local function targetAt(x, y)
				local hit = pickAt(x, y)
				local target = hit and hit.Instance
				if target and (not target:IsA("BasePart") or target.Locked or target:IsA("Terrain")) then return nil end
				if target then
					local up = target.Parent
					while up and up ~= workspace do
						if up:IsA("Model") then target = up end
						up = up.Parent
					end
				end
				return target
			end
			serverAddSelectAt = function(x, y)
				if currentTool == "box" or not gui.Parent or not gui.Enabled then return end
				if touchMenus then for _, m in touchMenus do if m.Visible then return end end end
				tapToken += 1
				local target = targetAt(x, y)
				if not target then return end
				local list, found = Selection:Get(), nil
				for i, o in list do if o == target then found = i; break end end
				if found then table.remove(list, found) else table.insert(list, target) end
				Selection:Set(list)
			end
			serverTapAt = function(x, y)
				if not gui.Parent or not gui.Enabled then return end
				if os.clock() - math.max(uiTappedAt, _G.__sdUiTappedAt or 0) < 0.8 then return end
				if touchMenus then for _, m in touchMenus do if m.Visible then return end end end
				if currentTool == "box" then return end
				local at = os.clock()
				tapToken += 1
				local mine = tapToken
				task.wait(0.15)
				if not polling or not gui.Parent or not gui.Enabled then return end
				if os.clock() - math.max(uiTappedAt, _G.__sdUiTappedAt or 0) < 0.8 then return end
				local target = targetAt(x, y)
				if mine ~= tapToken then return end
				if target == nil and currentTool == nil then return end
				local list = beforeAt > at - 1 and before or Selection:Get()
				local want = (target == nil or (#list == 1 and list[1] == target)) and {} or { target }
				local function apply()
					local now = Selection:Get()
					if #now ~= #want or (want[1] and now[1] ~= want[1]) then Selection:Set(want) end
				end
				apply()
				local watch = Selection.SelectionChanged:Connect(function()
					if mine == tapToken then task.defer(apply) end
				end)
				task.delay(1, function() watch:Disconnect() end)
			end
		end
		-- "hdrag X0 Y0 X Y PHASE" (begin/move/end): a finger on a transform handle (or on the selection) in the Server
		-- view, dragged here. Studio's own dragger reads the mouse through the device simulator's scale there (the
		-- Server view itself is not simulated), so its handles were grabbed and moved away from the finger, and a press
		-- on one deselected. X0 Y0 (where the finger landed) names the drag: a begin or a move lost to the app's one
		-- command file changes nothing. Move: arrows (along the axis), planes (in the plane); Scale: the face balls (the
		-- far side stays put); Rotate: the rings; any of them, or Select: the selection itself (along the ground).
		do
			local drag, doneKey = nil, nil
			-- Where on the line O + D t the ray passes closest (D and the ray's direction are unit vectors).
			local function along(ray, o, d)
				local u = ray.Direction.Unit
				local w, b = o - ray.Origin, d:Dot(u)
				local den = 1 - b * b
				if den < 1e-4 then return nil end
				return (b * u:Dot(w) - d:Dot(w)) / den
			end
			-- Where the ray meets the plane through O with normal N (nil when edge on or behind).
			local function onPlane(ray, o, n)
				local u = ray.Direction.Unit
				local den = u:Dot(n)
				if math.abs(den) < 0.02 then return nil end
				local t = (o - ray.Origin):Dot(n) / den
				return t > 0 and ray.Origin + u * t or nil
			end
			local function frame(a)
				if not a then return nil end
				if a:IsA("Terrain") then return CFrame.new() end
				if a:IsA("BasePart") then return a.CFrame end
				if a:IsA("Model") then return (a:GetBoundingBox()) end
				return nil
			end
			local function snapLinear(v)
				local ok, inc = pcall(function() return Dragger.LinearSnapEnabled and Dragger.LinearSnapIncrement or 0 end)
				return (ok and inc > 0) and math.round(v / inc) * inc or v
			end
			local function snapAngle(a)
				local ok, inc = pcall(function() return Dragger.AngleSnapEnabled and Dragger.AngleSnapIncrement or 0 end)
				local r = ok and math.rad(inc) or 0
				return r > 0 and math.round(a / r) * r or a
			end
			local function segDist(p, a, b)
				local ab = b - a
				local t = ab.Magnitude > 0 and math.clamp((p - a):Dot(ab) / ab:Dot(ab), 0, 1) or 0
				return (a + ab * t - p).Magnitude
			end
			-- The handle of the current tool nearest the point on screen (within 48 px), as what dragging it does.
			local function handleAt(x, y)
				local c = cam()
				local vs, tanHalf = c.ViewportSize, math.tan(math.rad(c.FieldOfView) / 2)
				local p, best, bestD = Vector2.new(x, y), nil, 48
				local function screen(w)
					local s = c:WorldToViewportPoint(w)
					return Vector2.new(s.X, s.Y), s.Z
				end
				local function px(z, studs) return studs * vs.Y / (2 * z * tanHalf) end
				local function offer(d, h) if d < bestD then best, bestD = h, d end end
				for o in sdDraggerHandles() do
					pcall(function()
						if not o.Parent or not o.Visible or o.Transparency >= 1 then return end
						local cf = frame(o.Adornee)
						if not cf then return end
						local at, n = cf * o.CFrame, o.Name
						if currentTool == "move" and (n == "Shaft" or n == "Head") then
							local a3 = n == "Shaft" and at.Position - at.LookVector * o.Height / 2 or at.Position
							local sa, za = screen(a3)
							local sb, zb = screen(a3 + at.LookVector * o.Height)
							if za > 0 and zb > 0 then
								offer(segDist(p, sa, sb), { kind = "axis", axis = at.LookVector.Unit, origin = at.Position })
							end
						elseif currentTool == "move" and n == "Box" then
							local s = o.Size
							local axes = { { s.X, at.RightVector }, { s.Y, at.UpVector }, { s.Z, at.LookVector } }
							table.sort(axes, function(a, b) return a[1] < b[1] end)
							local sc, z = screen(at.Position)
							if z > 0 then
								offer(math.max(0, (sc - p).Magnitude - px(z, s.Magnitude / 2)), { kind = "plane",
									normal = axes[1][2].Unit, u = axes[2][2].Unit, v = axes[3][2].Unit, origin = at.Position })
							end
						elseif currentTool == "scale" and n == "Handle" then
							local sc, z = screen(at.Position)
							if z > 0 then
								offer(math.max(0, (sc - p).Magnitude - px(z, o.Radius * 1.35)), { kind = "scale", at = at.Position })
							end
						elseif currentTool == "rotate" and n == "OnTopHandle" and (o.InnerRadius or 0) > 0 then
							local mid = (o.Radius + o.InnerRadius) / 2
							local deg = math.clamp(o.Angle or 360, 0, 360)
							local steps = math.max(2, math.ceil(deg / 15))
							local right, up, d, prev = at.RightVector, at.UpVector, math.huge, nil
							for i = 0, steps do
								local a = math.rad(deg * i / steps)
								local sp, z = screen(at.Position + (right * math.cos(a) + up * math.sin(a)) * mid)
								if prev and z > 0 then d = math.min(d, segDist(p, prev, sp)) end
								prev = z > 0 and sp or nil
							end
							offer(d, { kind = "rotate", axis = at.LookVector.Unit, center = at.Position })
						end
					end)
				end
				return best
			end
			local function isSelected(inst)
				for _, s in Selection:Get() do
					if inst == s or inst:IsDescendantOf(s) then return true end
				end
				return false
			end
			-- The selection's parts' corners (a model's parts, at most 200) and their middle.
			local function corners(items)
				local pts = {}
				local function box(cf, size)
					local h = size / 2
					for _, sx in { -1, 1 } do
						for _, sy in { -1, 1 } do
							for _, sz in { -1, 1 } do table.insert(pts, cf * Vector3.new(h.X * sx, h.Y * sy, h.Z * sz)) end
						end
					end
				end
				for _, it in items do
					local o = it.o
					if o:IsA("BasePart") then box(o.CFrame, o.Size)
					elseif o:IsA("Model") then box(o:GetBoundingBox()) end
					if #pts > 1600 then break end
				end
				local lo, hi = Vector3.one * math.huge, -Vector3.one * math.huge
				for _, q in pts do lo, hi = lo:Min(q), hi:Max(q) end
				return pts, (lo + hi) / 2
			end
			-- The scale handle's axis: of the 12 local and world directions, the one from the selection's middle
			-- toward the ball.
			local function scaleAxis(items, at, mid)
				local f = items[1].o:IsA("BasePart") and items[1].o.CFrame or (items[1].o:IsA("Model") and items[1].o:GetPivot())
				local cands = { Vector3.xAxis, Vector3.yAxis, Vector3.zAxis }
				if f then table.insert(cands, f.RightVector); table.insert(cands, f.UpVector); table.insert(cands, f.LookVector) end
				local mid1 = #items == 1 and items[1].o:IsA("BasePart") and items[1].o.Position or mid
				local dir, best, bestDot = (at - mid1), nil, -math.huge
				if dir.Magnitude < 1e-3 then return nil end
				dir = dir.Unit
				for _, a in cands do
					for _, s in { 1, -1 } do
						local d = (a * s):Dot(dir)
						if d > bestDot then best, bestDot = a * s, d end
					end
				end
				return best
			end
			local function begin(x0, y0)
				local items = {}
				for _, o in Selection:Get() do
					if o:IsA("PVInstance") and not (o:IsA("BasePart") and o.Locked) and o:IsDescendantOf(workspace) then
						local it = { o = o, pivot = o:GetPivot() }
						if o:IsA("BasePart") then it.size = o.Size end
						if o:IsA("Model") then it.scale = o:GetScale() end
						table.insert(items, it)
					end
				end
				if #items == 0 then return nil end
				local ray0 = cam():ViewportPointToRay(x0, y0)
				local h = currentTool ~= "select" and handleAt(x0, y0) or nil
				if not h then
					-- Not on a handle: the selection itself, moved along the ground through the point pressed.
					local hit = pickAt(x0, y0)
					if not hit or not isSelected(hit.Instance) then return nil end
					h = { kind = "plane", normal = Vector3.yAxis, u = Vector3.xAxis, v = Vector3.zAxis, origin = hit.Position, free = true }
				end
				local d = { kind = h.kind, items = items }
				if h.kind == "axis" then
					d.axis, d.origin = h.axis, h.origin
					d.t0 = along(ray0, h.origin, h.axis)
					if not d.t0 then return nil end
				elseif h.kind == "plane" then
					d.normal, d.u, d.v, d.origin = h.normal, h.u, h.v, h.origin
					d.p0 = onPlane(ray0, h.origin, h.normal)
					if not d.p0 then return nil end
				elseif h.kind == "scale" then
					local pts, mid = corners(items)
					d.axis = scaleAxis(items, h.at, mid)
					if not d.axis then return nil end
					local lo, hi = math.huge, -math.huge
					for _, q in pts do
						local t = q:Dot(d.axis)
						lo, hi = math.min(lo, t), math.max(hi, t)
					end
					d.anchor, d.length = lo, hi - lo
					if d.length < 1e-3 then return nil end
					d.t0 = along(ray0, h.at, d.axis)
					if not d.t0 then return nil end
					d.origin = h.at
				elseif h.kind == "rotate" then
					d.axis, d.center = h.axis, h.center
					local q = onPlane(ray0, h.center, h.axis)
					d.edgeOn = q == nil
					if q then d.r0 = (q - h.center).Unit else d.s0 = Vector2.new(x0, y0) end
				end
				d.last = nil
				return d
			end
			-- Each item placed for the finger at X, Y (from where it was when the drag began).
			local function apply(x, y)
				local ray = cam():ViewportPointToRay(x, y)
				local items = drag.items
				if drag.kind == "axis" then
					local t = along(ray, drag.origin, drag.axis)
					if not t then return end
					local delta = snapLinear(t - drag.t0)
					if delta == drag.last then return end
					drag.last = delta
					for _, it in items do pcall(function() it.o:PivotTo(it.pivot + drag.axis * delta) end) end
				elseif drag.kind == "plane" then
					local q = onPlane(ray, drag.origin, drag.normal)
					if not q then return end
					local w = q - drag.p0
					local du, dv = snapLinear(w:Dot(drag.u)), snapLinear(w:Dot(drag.v))
					local key = du .. " " .. dv
					if key == drag.last then return end
					drag.last = key
					local off = drag.u * du + drag.v * dv
					for _, it in items do pcall(function() it.o:PivotTo(it.pivot + off) end) end
				elseif drag.kind == "scale" then
					local t = along(ray, drag.origin, drag.axis)
					if not t then return end
					local newLen = math.max(drag.length + snapLinear(t - drag.t0), 0.001)
					if newLen == drag.last then return end
					drag.last = newLen
					local f, a, anchor = newLen / drag.length, drag.axis, drag.anchor
					for _, it in items do
						pcall(function()
							local pv = it.pivot
							local shift = a * ((pv.Position:Dot(a) - anchor) * (f - 1))
							if it.size then
								-- Only the part's side lying along the axis grows (a part turned to it only moves).
								local s, cf = it.size, pv
								local function k(v) return math.abs(v:Dot(a)) > 0.999 and f or 1 end
								it.o.Size = Vector3.new(s.X * k(cf.RightVector), s.Y * k(cf.UpVector), s.Z * k(cf.LookVector))
								it.o:PivotTo(pv + shift)
							elseif it.scale then
								it.o:ScaleTo(math.max(it.scale * f, 0.001))
								it.o:PivotTo(pv + shift)
							end
						end)
					end
				elseif drag.kind == "rotate" then
					local ang
					if not drag.edgeOn then
						local q = onPlane(ray, drag.center, drag.axis)
						if not q then return end
						local r1 = (q - drag.center)
						if r1.Magnitude < 1e-3 then return end
						r1 = r1.Unit
						ang = math.atan2(drag.r0:Cross(r1):Dot(drag.axis), drag.r0:Dot(r1))
					else
						-- Seen edge on: the finger's travel across the screen turns it (a view height a half turn).
						local m = Vector2.new(x, y) - drag.s0
						ang = (m.X + m.Y) / cam().ViewportSize.Y * math.pi
					end
					ang = snapAngle(ang)
					if ang == drag.last then return end
					drag.last = ang
					local turn = CFrame.new(drag.center) * CFrame.fromAxisAngle(drag.axis, ang) * CFrame.new(-drag.center)
					for _, it in items do pcall(function() it.o:PivotTo(turn * it.pivot) end) end
				end
			end
			local WAYPOINT = { axis = "Move", plane = "Move", scale = "Scale", rotate = "Rotate" }
			serverHandleDrag = function(x0, y0, x, y, phase)
				if not partDragTool() then drag = nil; return end
				local key = x0 .. " " .. y0
				if key == doneKey then return end   -- (that drag already ended)
				if not drag or drag.key ~= key then
					drag = begin(x0, y0)
					if not drag then return end
					drag.key = key
				end
				apply(x, y)
				if phase == "end" then
					local kind = drag.kind
					drag, doneKey = nil, key
					pcall(function() CHS:SetWaypoint(WAYPOINT[kind] or "Move") end)
					if notifyHandles then notifyHandles() end
				end
			end
		end
	end
	if RunService:IsServer() then
		-- Server layout publishing + HTTP camera loop (/controls/layout & /controls/server).
		do
			local http = game:GetService("HttpService")
			local sent, layout, scannedAt, posting, stale = nil, nil, 0, false, false
			local lastScan, same, lastHandleSig, handleScanQueued, uiAt, fullAt = nil, 0, nil, false, 0, 0
			local lastVisKey = ""
			local srvAxis, srvAxisAt, srvZoom, lastStepAt = Vector2.zero, 0, 0, os.clock()
			local function buildServerLayout(prev, visKey)
				local c = cam()
				local vs = c and c.ViewportSize or Vector2.zero
				if vs.X < 1 or vs.Y < 1 then return nil end
				local active = appMobile and gui.Parent ~= nil and gui.Enabled
				local vx, vy, vw, vh = vs.X * visiblePart[1], vs.Y * visiblePart[2], vs.X * visiblePart[3], vs.Y * visiblePart[4]
				if vw < 1 or vh < 1 then vx, vy, vw, vh = 0, 0, vs.X, vs.Y end
				if prev and prev.camera == active and prev.screen[1] == vs.X and prev.screen[2] == vs.Y and visKey == lastVisKey then
					local copy = table.clone(prev)
					copy.grips = active and handleGrips(vs) or {}
					copy.tool = currentTool or ""
					return copy
				end
				local blocks = {}
				if gui.Parent then appendTouchBlocks(blocks, vs, root) end
				local menuOpen = fileMenu.Visible or colorMenu.Visible or insertMenu.Visible or modeMenu.Visible
					or partMenu.Visible or objectMenu.Visible or (paletteMenu and paletteMenu.Visible) or false
				if not menuOpen and lateMenus then
					for _, m in lateMenus do if m.Visible then menuOpen = true; break end end
				end
				local u = math.min(vs.X, vs.Y) > 500 and 2 or 1
				local stickRect = (active and not menuOpen) and { vx, vy + vh * 0.65, vw * 0.4, vh * 0.35 } or { 0, 0, 0, 0 }
				local restRect = nil
				if active and not menuOpen then
					local cx = vx + math.min(66 * u, vw * 0.3)
					local cy = vy + vh - math.min(56 * u, vh * 0.35)
					restRect = { cx, cy, 74 * u, 74 * u }
				end
				return {
					mode = "server", screen = { vs.X, vs.Y }, camera = active, scale = scaler.Scale,
					stick = stickRect, rest = restRect, jump = { 0, 0, 0, 0 },
					blocks = blocks, grips = active and handleGrips(vs) or {}, tool = currentTool or "",
					menu = menuOpen, sel = #Selection:Get() > 0,
				}
			end
			serverScan = function(gripsOnly)
				if not polling then return end
				stale = false
				local visKey = string.format("%.4f,%.4f,%.4f,%.4f", visiblePart[1], visiblePart[2], visiblePart[3], visiblePart[4])
				local keep = gripsOnly and layout and visKey == lastVisKey and fullAt > uiAt and os.clock() - fullAt < 2 and layout or nil
				local nextLayout = buildServerLayout(keep, visKey)
				if not nextLayout then return end
				layout, scannedAt, lastVisKey = nextLayout, os.clock(), visKey
				if not keep then fullAt = scannedAt end
				handlesUp = #layout.grips > 0
				lastHandleSig = handlesUp and handlesState() or nil
				local body = http:JSONEncode(layout)
				if body == lastScan then same += 1 else same = 0 end
				lastScan = body
				if posting then
					if body ~= sent then stale = true end
				elseif body ~= sent then
					if _G.__sdPlayWsSend and _G.__sdPlayWsSend("layout " .. body) then
						sent = body
					else
						posting = true
						task.spawn(function()
							if pcall(function() http:PostAsync("http://127.0.0.1:8791/controls/layout", body,
								Enum.HttpContentType.ApplicationJson, false) end) then sent = body end
							posting = false
							if stale and polling then serverScan() end
						end)
					end
				end
			end
			notifyHandles = function(delaySec, gripsOnly)
				same = 0
				if not polling or handleScanQueued then return end
				handleScanQueued = true
				task.delay(delaySec or 0.06, function()
					handleScanQueued = false
					if polling and appMobile and gui.Parent and gui.Enabled then serverScan(gripsOnly) end
				end)
			end
			scanMenus = serverScan
			on(root.DescendantAdded, function() same, scannedAt, uiAt = 0, 0, os.clock() end)
			on(root.DescendantRemoving, function() same, scannedAt, uiAt = 0, 0, os.clock() end)
			on(Selection.SelectionChanged, function()
				if gui.Parent and gui.Enabled and (partDragTool() or handlesUp) then notifyHandles(0.06) end
			end)
			on(UIS.InputEnded, function(input)
				if gui.Parent and gui.Enabled and handlesUp and input.UserInputType == Enum.UserInputType.MouseButton1 then
					notifyHandles(0.06)
				end
			end)
			if cam() then on(cam():GetPropertyChangedSignal("ViewportSize"), function() task.defer(serverScan) end) end
			for _, menu in { fileMenu, colorMenu, insertMenu, modeMenu, partMenu, objectMenu, paletteMenu } do
				if menu then
					on(menu:GetPropertyChangedSignal("Visible"), function()
						if polling and gui.Parent and gui.Enabled then task.defer(serverScan) end
					end)
				end
			end
			local GRIP_SETTLE = 0.15
			local movedAt, settleQueued = 0, false
			local function gripsAfterSettle()
				movedAt = os.clock()
				if settleQueued then return end
				settleQueued = true
				local function check()
					local left = GRIP_SETTLE - (os.clock() - movedAt)
					if left > 0.01 then task.delay(left, check); return end
					settleQueued = false
					if polling and appMobile and gui.Parent and gui.Enabled and handlesUp then serverScan(true) end
				end
				task.delay(GRIP_SETTLE, check)
			end
			local function stepServerCam()
				local now = os.clock()
				local dt = math.min(now - lastStepAt, 0.1)
				if dt <= 0 then return end
				lastStepAt = now
				if not (gui.Parent and gui.Enabled) then
					srvAxis, srvZoom = Vector2.zero, 0
					return
				end
				if srvAxis.Magnitude > 0 and now - srvAxisAt > 0.75 then srvAxis = Vector2.zero end
				local c = cam()
				if not c then return end
				if math.abs(srvZoom) > 0.00001 then
					local amount = srvZoom * (1 - math.exp(-dt * 18))
					srvZoom -= amount
					local distance = math.max((c.Focus.Position - c.CFrame.Position).Magnitude, 10)
					local step = c.CFrame.LookVector * distance * amount
					c.CFrame += step
					c.Focus += step
				end
				if srvAxis.Magnitude > 0 then
					local step = (c.CFrame.RightVector * srvAxis.X - c.CFrame.LookVector * srvAxis.Y) * 32 * dt
					c.CFrame += step
					c.Focus += step
				end
			end
			on(RunService.Heartbeat, stepServerCam)
			pcall(function() on(RunService.RenderStepped, stepServerCam) end)
			task.spawn(function()
				local movingSig = nil
				while polling do
					local active = appMobile and gui.Parent ~= nil and gui.Enabled
					if active then
						local nowSig = handlesUp and handlesState() or nil
						if nowSig ~= nil and nowSig ~= lastHandleSig and nowSig ~= movingSig then
							movingSig = nowSig
							gripsAfterSettle()
						end
						local every = same >= 5 and 2.0 or 1.0
						if not layout or os.clock() - scannedAt > every then serverScan() end
						local ok, result = pcall(function()
							return http:JSONDecode(http:GetAsync("http://127.0.0.1:8791/controls/server?wait=0.5", true))
						end)
						if not polling then break end
						if ok and type(result) == "table" and gui.Parent and gui.Enabled then
							local m, l, z = result.move, result.look, tonumber(result.zoom)
							local movedCam = false
							if type(m) == "table" then
								local a = Vector2.new(tonumber(m[1]) or 0, tonumber(m[2]) or 0)
								if a.Magnitude > 1 then a = a.Unit end
								if a ~= srvAxis then movedCam = true end
								srvAxis, srvAxisAt = a, os.clock()
							end
							if type(l) == "table" then
								local dx, dy = tonumber(l[1]) or 0, tonumber(l[2]) or 0
								if dx == dx and dy == dy and math.abs(dx) + math.abs(dy) > 0 then
									local c = cam()
									if c then
										local look = c.CFrame.LookVector
										local yaw = math.atan2(-look.X, -look.Z) - math.rad(dx * 0.25)
										local pitch = math.clamp(math.asin(look.Y) - math.rad(dy * 0.25), math.rad(-85), math.rad(85))
										c.CFrame = CFrame.new(c.CFrame.Position) * CFrame.fromOrientation(pitch, yaw, 0)
										c.Focus = c.CFrame * CFrame.new(0, 0, -20)
										movedCam = true
									end
								end
							end
							if z and z == z and math.abs(z) <= 4 then
								srvZoom += z
								if z ~= 0 then movedCam = true end
							end
							-- If Play is paused and Heartbeat/RenderStepped aren't firing, step zoom/fly directly.
							if os.clock() - lastStepAt > 0.08 then stepServerCam() end
							if movedCam and handlesUp then gripsAfterSettle() end
							if result.redraw then
					if sdDiag then sdDiag.redraws = sdDiag.redraws + 1 end
					redrawView()
				end
						elseif not ok then
							srvAxis, sent = Vector2.zero, nil
						end
						task.wait(ok and 0 or 0.2)
					else
						srvAxis, srvZoom = Vector2.zero, 0
						task.wait(0.25)
					end
				end
			end)
		end
		task.spawn(function()
			local http = game:GetService("HttpService")
			local lastClientMode = ""
			local function pushClientMode()
				if not sdClientBridge then return end
				local msg = string.format("mode %d %d %d", appTopCover,
					displayArea and math.floor(displayArea.X) or 0,
					displayArea and math.floor(displayArea.Y) or 0)
				if msg ~= lastClientMode then
					lastClientMode = msg
					sdClientBridge:FireAllClients(msg)
				end
			end
			while polling do
				-- The app's document tabs over the view's top (the mode line's last field), as the editor's copy reads it:
				-- left at 0, this side's menus opened under the tabs (Block half hidden, a tap on Sphere made a Block).
				local okMode, mode = pcall(function() return http:GetAsync("http://127.0.0.1:8791/mode", true) end)
				if okMode then
					if string.match(mode, "^mobile %d+ %d+") then appMobile = true end
					local prevCover, dw, dh = appTopCover, string.match(mode, "^mobile %d+ %d+ (%d+) (%d+)")
					if dw and dh and not displayArea then displayArea = Vector2.new(tonumber(dw), tonumber(dh)) end
					appTopCover = tonumber(string.match(mode, "^mobile %d+ %d+ %d+ %d+ %d+ (%d+)")) or appTopCover
					if appTopCover ~= prevCover and gui.Parent then rescale(); if serverScan then task.defer(serverScan) end end
					pushClientMode()
				end
				local ok, body = pcall(function() return http:GetAsync("http://127.0.0.1:8791/playcmd?wait=5", true) end)
				if not polling then break end
				if ok then
					for line in string.gmatch(body, "[^\n]+") do
						if line:sub(1, 7) == "client:" then
							if sdClientBridge then
								if lastClientMode ~= "" then sdClientBridge:FireAllClients(lastClientMode) end
								sdClientBridge:FireAllClients(line:sub(8))
							end
						else
							local done, err = pcall(_G.__sdPlay, line)
							if not done then warn("[StudioDroid] server command " .. line .. ": " .. tostring(err)) end
						end
					end
				else
					task.wait(2)
				end
			end
		end)
	elseif RunService:IsClient() then
		-- Client relay: receives play commands from the Server plugin (offline-friendly, no MCP needed) and
		-- publishes the Client touch layout (game controls + open StudioDroidTouch menus + active tool grips).
		task.spawn(function()
			local http = game:GetService("HttpService")
			local ReplicatedStorage = game:GetService("ReplicatedStorage")
			local Players = game:GetService("Players")
			local bridge = ReplicatedStorage:WaitForChild("StudioDroidClientBridge", 15)
			if not (bridge and bridge:IsA("RemoteEvent") and polling) then return end
			local sent, queued = nil, false
			local function buildClientLayout()
				local c = cam()
				local vs = c and c.ViewportSize or Vector2.zero
				if vs.X < 1 or vs.Y < 1 then return nil end
				local stickRect = { 0, vs.Y * 0.55, vs.X * 0.5, vs.Y * 0.45 }
				local small = math.min(vs.X, vs.Y) <= 500
				local jsz = small and 70 or 120
				local jumpRect = { vs.X - (jsz * 1.5 - 10), vs.Y - (small and jsz + 20 or jsz * 1.75), jsz, jsz }
				local restRect = nil
				local lp = Players.LocalPlayer
				local playerGui = lp and lp:FindFirstChild("PlayerGui")
				local touch = (playerGui and playerGui:FindFirstChild("TouchGui")) or CoreGui:FindFirstChild("TouchGui")
				local frame = touch and touch:FindFirstChild("TouchControlFrame")
				if frame then
					local s = frame:FindFirstChild("ThumbstickFrame")
					if s and s.Visible then stickRect = { s.AbsolutePosition.X, s.AbsolutePosition.Y, s.AbsoluteSize.X, s.AbsoluteSize.Y } end
					local d = frame:FindFirstChild("DynamicThumbstickFrame")
					local start = d and d.Visible and d:FindFirstChild("ThumbstickStart")
					if start then
						restRect = { start.AbsolutePosition.X + start.AbsoluteSize.X / 2,
							start.AbsolutePosition.Y + start.AbsoluteSize.Y / 2, start.AbsoluteSize.X, start.AbsoluteSize.Y }
					end
					local j = frame:FindFirstChild("JumpButton")
					if j and j.Visible then jumpRect = { j.AbsolutePosition.X, j.AbsolutePosition.Y, j.AbsoluteSize.X, j.AbsoluteSize.Y } end
				end
				local blocks = {}
				local function addBlock(o)
					if #blocks < 128 and o.AbsoluteSize.X >= 8 and o.AbsoluteSize.Y >= 8 then
						table.insert(blocks, { o.AbsolutePosition.X, o.AbsolutePosition.Y, o.AbsoluteSize.X, o.AbsoluteSize.Y })
					end
				end
				local robloxGui = CoreGui:FindFirstChild("TopBarApp") or CoreGui:FindFirstChild("RobloxGui")
				if robloxGui then
					for _, o in robloxGui:GetDescendants() do
						if o:IsA("GuiButton") and o.Visible then addBlock(o) end
					end
				end
				local uiOn = gui.Parent ~= nil and gui.Enabled
				if uiOn then appendTouchBlocks(blocks, vs, root) end
				if playerGui then
					for _, o in playerGui:GetDescendants() do
						if #blocks >= 128 then break end
						if o:IsA("GuiButton") and o.Visible then addBlock(o) end
					end
				end
				local menuOpen = uiOn and (fileMenu.Visible or colorMenu.Visible or insertMenu.Visible
					or modeMenu.Visible or partMenu.Visible or objectMenu.Visible
					or (paletteMenu and paletteMenu.Visible) or false) or false
				if uiOn and not menuOpen and lateMenus then
					for _, m in lateMenus do if m.Visible then menuOpen = true; break end end
				end
				return {
					mode = "play", screen = { vs.X, vs.Y }, camera = true, scale = scaler.Scale,
					stick = stickRect, jump = jumpRect, rest = restRect,
					blocks = blocks, grips = (uiOn and currentTool ~= nil) and handleGrips(vs) or {},
					tool = currentTool or "", menu = menuOpen, sel = #Selection:Get() > 0,
				}
			end
			local function publishClient()
				if not polling then return end
				local data = buildClientLayout()
				if not data then return end
				local ok, body = pcall(function() return http:JSONEncode(data) end)
				if ok and body and body ~= sent then
					sent = body
					pcall(function() bridge:FireServer("layout", body) end)
				end
			end
			local function queuePublish(delaySec)
				if not polling or queued then return end
				queued = true
				task.delay(delaySec or 0.08, function()
					queued = false
					publishClient()
				end)
			end
			serverScan = function() queuePublish(0.05) end
			notifyHandles = function(delaySec) queuePublish(delaySec or 0.08) end
			scanMenus = serverScan
			on(bridge.OnClientEvent, function(cmd)
				if type(cmd) ~= "string" then return end
				local cov, dw, dh = cmd:match("^mode (%d+) (%d+) (%d+)$")
				if cov then
					appMobile = true
					appTopCover = tonumber(cov) or appTopCover
					if tonumber(dw) and tonumber(dw) > 0 and tonumber(dh) and tonumber(dh) > 0 then
						displayArea = Vector2.new(tonumber(dw), tonumber(dh))
					end
					if gui.Parent then rescale() end
					queuePublish(0.05)
					return
				end
				local done, err = pcall(_G.__sdPlay, cmd)
				if not done then warn("[StudioDroid] client command " .. cmd .. ": " .. tostring(err)) end
				queuePublish(0.05)
			end)
			on(Selection.SelectionChanged, function() queuePublish(0.06) end)
			if cam() then on(cam():GetPropertyChangedSignal("ViewportSize"), function() queuePublish(0.05) end) end
			for _, menu in { fileMenu, colorMenu, insertMenu, modeMenu, partMenu, objectMenu, paletteMenu } do
				if menu then
					on(menu:GetPropertyChangedSignal("Visible"), function() queuePublish(0.04) end)
				end
			end
			while polling do
				publishClient()
				task.wait((gui.Parent and gui.Enabled) and 0.8 or 2.0)
			end
		end)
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
	-- Under a UIScale (S > 1), a plugin that sets ScrollingFrame.CanvasSize from UIListLayout/UIGridLayout's
	-- AbsoluteContentSize writes scaled pixels back into unscaled CanvasSize.Offset. When children use Scale width
	-- (e.g. Reclass's ListItem Size.X = 1, 0), CanvasSize.X multiplies by S every layout pass until int32 overflow
	-- wraps it back to 0 (causing list items to clip on the right and shift left/right every ~10s).
	-- Once detected on a vertical ScrollingFrame, pin its Scale-width children to the unscaled window width
	-- (so AbsoluteContentSize no longer depends on CanvasSize.X and never ping-pongs), then normalize CanvasSize.
	local function guardScrollCanvas(g, u)
		local RunService = game:GetService("RunService")
		local conns = {}
		local watched = {}
		local savedX = {}
		local function watchScroll(sf)
			if watched[sf] or not sf:IsA("ScrollingFrame") then return end
			watched[sf] = true
			local queued = false
			local pinned = false
			local function pinChild(c)
				if not c:IsA("GuiObject") or u.Parent ~= g then return end
				local S = u.Scale
				if S <= 1.001 then return end
				local orig = savedX[c]
				if not orig then
					if c.Size.X.Scale == 0 then return end
					orig = c.Size.X
					savedX[c] = orig
				end
				local winW = sf.AbsoluteWindowSize.X / S
				if winW < 16 then return end
				local padX = 0
				local pad = sf:FindFirstChildOfClass("UIPadding")
				if pad then
					padX = pad.PaddingLeft.Offset + pad.PaddingRight.Offset
						+ (pad.PaddingLeft.Scale + pad.PaddingRight.Scale) * winW
				end
				local innerW = math.max(16, math.floor(winW - padX))
				local targetW = math.max(8, math.floor(innerW * orig.Scale + orig.Offset))
				if c.Size.X.Scale ~= 0 or c.Size.X.Offset ~= targetW then
					pcall(function()
						c.Size = UDim2.new(0, targetW, c.Size.Y.Scale, c.Size.Y.Offset)
					end)
				end
			end
			local function pinAll()
				for _, c in sf:GetChildren() do pinChild(c) end
			end
			local function enablePin()
				if pinned then return end
				pinned = true
				pinAll()
				table.insert(conns, sf.ChildAdded:Connect(function(c)
					if u.Parent == g then pinChild(c) end
				end))
			end
			local function hasScaleY()
				for _, c in sf:GetChildren() do
					if c:IsA("GuiObject") and c.Size.Y.Scale ~= 0 then return true end
				end
				return false
			end
			local function fix()
				queued = false
				if u.Parent ~= g or not sf.Parent then return end
				local S = u.Scale
				if S <= 1.001 then return end
				local winW = sf.AbsoluteWindowSize.X / S
				if winW < 16 then return end
				local layout = sf:FindFirstChildWhichIsA("UIGridStyleLayout")
				if not layout then return end
				local acs = layout.AbsoluteContentSize
				local cs = sf.CanvasSize
				local newX, newY = cs.X, cs.Y
				local needPin = false
				if cs.X.Scale == 0 and cs.X.Offset > 0 then
					local nearX = acs.X > 0 and math.abs(cs.X.Offset - acs.X) <= math.max(3, acs.X * 0.05)
					if sf.ScrollingDirection == Enum.ScrollingDirection.Y then
						if nearX or cs.X.Offset * S > math.max(16, sf.AbsoluteWindowSize.X) then
							needPin = true
							newX = UDim.new(0, 0)
						end
					elseif nearX then
						newX = UDim.new(0, math.ceil(acs.X / S))
					end
				end
				if cs.Y.Scale == 0 and cs.Y.Offset > 0 and acs.Y > 0
					and math.abs(cs.Y.Offset - acs.Y) <= math.max(2, acs.Y * 0.04)
					and not hasScaleY() then
					newY = UDim.new(0, math.ceil(acs.Y / S))
				end
				if needPin then enablePin() end
				if newX ~= cs.X or newY ~= cs.Y then
					pcall(function() sf.CanvasSize = UDim2.new(newX, newY) end)
				end
			end
			local function scheduleFix()
				if queued or u.Parent ~= g then return end
				queued = true
				RunService.Heartbeat:Once(fix)
			end
			table.insert(conns, sf:GetPropertyChangedSignal("CanvasSize"):Connect(scheduleFix))
			table.insert(conns, sf:GetPropertyChangedSignal("AbsoluteWindowSize"):Connect(function()
				if u.Parent ~= g then return end
				if pinned then pinAll() end
				scheduleFix()
			end))
			scheduleFix()
		end
		for _, d in g:GetDescendants() do
			if d:IsA("ScrollingFrame") then watchScroll(d) end
		end
		table.insert(conns, g.DescendantAdded:Connect(function(d)
			if d:IsA("ScrollingFrame") then watchScroll(d) end
		end))
		local cleanup
		cleanup = u.AncestryChanged:Connect(function()
			if u.Parent ~= g then
				cleanup:Disconnect()
				for _, c in conns do pcall(function() c:Disconnect() end) end
				for obj, origX in savedX do
					pcall(function()
						if obj.Parent then obj.Size = UDim2.new(origX, obj.Size.Y) end
					end)
				end
				table.clear(conns)
				table.clear(watched)
				table.clear(savedX)
			end
		end)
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
			if g:IsA("DockWidgetPluginGui") and addonReg.widgetScaleExcluded(g) then
				if mine then mine:Destroy() end
				return finish()
			end
			if mine or unscalable[g.Name] then return finish() end
			for _, c in g:GetChildren() do
				if c:IsA("UIScale") then return finish() end
			end
			local tablet = _G.__sdMobile ~= nil and _G.__sdMobile.tablet == true
			local u = Instance.new("UIScale")
			u.Name = "StudioDroidScale"
			u.Scale = tablet and 1.4 or PLUGIN_UI_SCALE
			u.Archivable = false
			u.Parent = g
			guardScrollCanvas(g, u)
			if tablet then
				-- On tablets, apply a 1.4x scale directly without the phone remove/re-add probe
				-- (which visibly shrank/grew plugin panels like Reclass and falsely stripped UIScale on CanvasSize).
				return finish()
			end
			task.delay(0.35, function()
				if u.Parent ~= g then return finish() end
				u.Parent = nil
				task.wait(0.2)
				local unscaled = offsets(g)
				u.Parent = g
				-- Re-attach after the temporary unparent (which triggered guardScrollCanvas's AncestryChanged cleanup).
				guardScrollCanvas(g, u)
				task.wait(0.25)
				if u.Parent == g and grewByScale(unscaled) then
					unscalable[g.Name] = true
					u:Destroy()
				end
				finish()
			end)
		end)
		if not ok then finish() end
	end
	local function showWidget(g, ownerId)
		if shownWidget and shownWidget ~= g then
			-- Keep sibling DockWidgetPluginGuis belonging to the same addon open (e.g. Rojo's sync
			-- confirmation modal over its main panel); close unrelated previous plugin widgets.
			if not (ownerId and shownWidgetOwner == ownerId) then
				local old = shownWidget
				pcall(function() old.Enabled = false end)
			end
		end
		shownWidget = g
		shownWidgetOwner = ownerId
		if not ownerId then allowWidgetsUntil = 0 end
		-- Where Studio showed it for a moment before it was taken off screen: the 3D view drawn again there.
		redrawView()
		scaleWidget(g, true, function()
			if shownWidget ~= g then return end
			local title = g.Title ~= "" and g.Title or g.Name
			signal("pluginui " .. title:gsub("[\r\n]", " "))
		end)
	end
	showWidgetFn = showWidget
	local function hideWidget(g)
		if appMobile and g:IsA("DockWidgetPluginGui") and g.Enabled and g ~= shownWidget then
			local rule, ownerId = addonWidgetRule(g)
			if rule == "ignore" then return end
			if rule == "allow" then showWidget(g, ownerId) return end
			if os.clock() < allowWidgetsUntil then showWidget(g, nil) return end
			hiddenWidgets[g] = true
			pcall(function() g.Enabled = false end)
		end
	end
	local function watchWidget(g)
		if not g:IsA("DockWidgetPluginGui") then return end
		on(g:GetPropertyChangedSignal("Enabled"), function()
			if g == shownWidget and not g.Enabled then
				shownWidget = nil
				shownWidgetOwner = nil
				signal("pluginui0")
			end
			hideWidget(g)
		end)
		hideWidget(g)
	end
	-- (30 s: a big plugin, Moon Animator, builds its window for longer than that under FEX on a phone; with 8 its
	-- window was hidden the moment it came.)
	allowPluginWidgets = function(seconds) allowWidgetsUntil = os.clock() + (tonumber(seconds) or 30) end
	-- Flush any addons that loaded before StudioDroidTouch.lua and queued into _G.__sdPendingAddons.
	if type(_G.__sdPendingAddons) == "table" then
		local pending = _G.__sdPendingAddons
		_G.__sdPendingAddons = nil
		for _, spec in pending do registerAddon(spec) end
	end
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
			if appMobile and os.clock() < allowWidgetsUntil and g:IsA("ScreenGui") and g ~= gui
				and g.Name ~= "StudioDroidAnimatorBar"
				and not string.find(g.Name, "MoonAnimator", 1, true)
				and not string.find(g.Name, "Eclipse", 1, true)
				and not addonCoreGuiExcluded(g.Name) then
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
			signal("ui0")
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
		local modeSeen: string? = nil
		local modeStart = os.clock()
		while alive do
			local ok, result, streamClosed
			local streamRef = _G.__sdStream
			if not (streamRef and streamRef.open) and os.clock() - modeStart < 3.0 then
				task.wait(0.05)
				continue
			end
			if streamRef and streamRef.open then
				while alive and streamRef.open and not streamRef.modeDirty do task.wait(0.05) end
				if not alive then break end
				if streamRef.open then
					streamRef.modeDirty = false
					ok, result = true, streamRef.modeText
				else
					ok, result, streamClosed = false, "", true
				end
			else
				-- The bridge holds the answer (a second at most) until it differs from the last one: a new area is
				-- here at once, so the simulated phone is resized while Studio's window is, not a second after.
				ok, result = pcall(function()
					return http:GetAsync("http://127.0.0.1:8791/mode" .. (modeSeen and "?" .. http:UrlEncode(modeSeen) or ""), true)
				end)
			end
			if not alive then break end
			if ok then
				modeSeen = result
				local mobile = string.match(result, "^mobile %d+ %d+") ~= nil
				local w, h = string.match(result, "^mobile (%d+) (%d+)")
				local dw, dh = string.match(result, "^mobile %d+ %d+ (%d+) (%d+)")
				local display = dw and Vector2.new(tonumber(dw), tonumber(dh)) or nil
				local cover = tonumber(string.match(result, "^mobile %d+ %d+ %d+ %d+ %d+ (%d+)")) or 0
				local coverChanged = cover ~= appTopCover
				appTopCover = cover
				local themeName, themeChoice = string.match(result, "\ntheme (%a+) (%a+)")
				if themeName == STUDIO_THEME_SYNC_TARGET then
					STUDIO_THEME_SYNC_AT = 0
					STUDIO_THEME_SYNC_TARGET = nil
				end
				local waitingStudioSync = STUDIO_THEME_SYNC_TARGET and themeName ~= STUDIO_THEME_SYNC_TARGET
					and os.clock() - STUDIO_THEME_SYNC_AT < 3
				-- A choice made on the places screen; just after a tap here the app may not have stored it yet.
				if not waitingStudioSync and themeChoice and themeChoice ~= THEME_CHOICE and os.clock() - THEME_TAPPED > 3 then
					THEME_CHOICE = themeChoice
					if THEME_MARK then THEME_MARK() end
				end
				if not waitingStudioSync and (themeName == "light" or themeName == "dark") then retheme(themeName) end
				local area = w and Vector2.new(tonumber(w), tonumber(h)) or nil
				local vw, vh = string.match(result, "\nview (%d+) (%d+)")
				local view = vw and Vector2.new(tonumber(vw), tonumber(vh)) or nil
				local viewChanged = view ~= sdEditView
				sdEditView = view
				local addonsLine = string.match(result, "\naddons ([^\n]+)") or "{}"
				if addonsLine ~= addonReg.optionsRaw then
					addonReg.optionsRaw = addonsLine
					local okDec, dec = pcall(function() return http:JSONDecode(addonsLine) end)
					if okDec and type(dec) == "table" then
						addonReg.options = dec
						notifyAddonsState()
						if _G.__sdAnimatorsApply then task.defer(_G.__sdAnimatorsApply) end
					end
				end
				if mobile ~= appMobile or area ~= appArea or display ~= displayArea or coverChanged then
					displayArea = display
					appArea, appMobile = area, mobile
					if testing then
						if area then enableEditorTouch() end
					else
						update()
					end
				elseif viewChanged and area and mobile then
					enableEditorTouch()
				end
				warned = false
			elseif not streamClosed and not warned then
				warned = true
			end
			if streamClosed then
				task.wait(0.1)
			elseif not (streamRef and streamRef.open) then
				task.wait(ok and 0.05 or 1)
			end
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
		-- Temporary native text sizing: 1 = Largest, 2 = Larger, 3 = Large, 0 = restore. Keep the
		-- original preference across transitions and restarts; Explorer's
		-- fixed-height rows need it restored. (Large for Lua-drawn prompts such as Auto Recovery, fill.py DIALOG_TEXT_LEVEL: the app
		-- zooms them to the phone's width already, and at Largest their fixed-height buttons were filled
		-- edge to edge by the text.)
		local TEXT_LEVELS = {
			[1] = Enum.PreferredTextSize.Largest,
			[2] = Enum.PreferredTextSize.Larger,
			[3] = Enum.PreferredTextSize.Large,
		}
		-- The preference is global. Keep one baseline across prompt -> Settings transitions.
		-- A local plugin's GetSetting may lose its last write when Studio is killed.
		local originalSize, applied, requested, cleanupPending
		local legacy = plugin:GetSetting("textSizeBefore")
		if legacy then
			pcall(function() originalSize = Enum.PreferredTextSize[legacy] end)
		end
		local function recordSize(change)
			return _G.__sdHelper("/plugin/textsize", change)
		end
		local function setTextSize(mode)
			local studio = settings().Studio
			local target = TEXT_LEVELS[mode]
			if target then
				originalSize = originalSize or studio.PreferredTextSize
				-- Only apply the override once its backup is on disk.
				if recordSize(originalSize.Value .. " " .. target.Value) ~= "ok" then return false end
				if not alive or requested ~= mode then return false end
				studio.PreferredTextSize = target
				return studio.PreferredTextSize == target
			elseif originalSize then
				studio.PreferredTextSize = originalSize
				if studio.PreferredTextSize ~= originalSize then return false end
				if legacy then
					plugin:SetSetting("textSizeBefore", nil)
					legacy = nil
				end
				originalSize, cleanupPending = nil, true
			end
			if not target and cleanupPending then
				-- Retry the backup cleanup without rewriting a preference the user
				-- may have changed while Studio was flushing its settings file.
				if recordSize("restored") ~= "ok" then return false end
				cleanupPending = false
			end
			return true
		end
		plugin.Unloading:Connect(function()
			if originalSize then settings().Studio.PreferredTextSize = originalSize end
		end)
		-- Serialize writes without blocking camera or tap events. A stream sends only changes,
		-- so a failed restore must retry even if there is no further input.
		local busy = false
		local function requestTextSize(mode)
			requested = mode
			if busy or applied == mode then return end
			busy = true
			task.spawn(function()
				local tries = 0
				while alive and requested ~= applied do
					local nextMode = requested
					applied = nil
					local ok, done = pcall(setTextSize, nextMode)
					if ok and done then
						applied, tries = nextMode, 0
					elseif nextMode == requested then
						tries = tries + 1
						if tries >= 3 then
							-- No further pushes are guaranteed. Retry at low frequency
							-- without holding up a new request or reviving a closed tab.
							task.delay(2, function()
								if alive and requested == nextMode then requestTextSize(nextMode) end
							end)
							break
						end
						task.wait(0.2)
					end
				end
				busy = false
			end)
		end
		local tapToken = 0
		-- What a tap at X, Y picks: the part, or the top-level Model it is in, as Studio picks; nil for nothing,
		-- a locked part (the Baseplate) or terrain.
		local function targetAt(x, y)
			local hit = pickAt(x, y)
			local target = hit and hit.Instance
			if target and (not target:IsA("BasePart") or target.Locked or target:IsA("Terrain")) then return nil end
			if target then
				local up = target.Parent
				while up and up ~= workspace do
					if up:IsA("Model") then target = up end
					up = up.Parent
				end
			end
			return target
		end
		-- "addselect X Y": a finger held on a part (the app's long press), Studio's shift-click: the part joins
		-- the selection, or leaves it if it was in it already, so several parts are picked one hold at a time.
		local function addSelectAt(x, y)
			if _G.__sdAnimatorOwns3DTap then return end
			if currentTool == "box" or testing or not RunService:IsEdit() then return end
			for _, m in touchMenus do if m.Visible then return end end
			tapToken += 1   -- an earlier tap still settling must not put its own selection back
			local target = targetAt(x, y)
			if not target then return end
			local list, found = Selection:Get(), nil
			for i, o in list do if o == target then found = i break end end
			if found then table.remove(list, found) else table.insert(list, target) end
			Selection:Set(list)
		end
		local function tapAt(x, y)
			if _G.__sdAnimatorOwns3DTap then return end
			if os.clock() - math.max(uiTappedAt, _G.__sdUiTappedAt or 0) < 0.8 then return end
			-- A tap on an open menu is the menu's: this command can arrive before the row's own tap does, and
			-- the part behind the row was selected as the menu closed.
			for _, m in touchMenus do if m.Visible then return end end
			-- With Select, Move, Scale, Rotate, or no tool on, off-handle touches use camera drag and a tap
			-- selects/unselects here (Box Select uses Studio's own pointer drag).
			if currentTool ~= "box" and not testing and RunService:IsEdit() then
				-- The tap decides the selection: the tapped part, or the top-level Model it is in, as Studio picks;
				-- nothing, or a locked part (the Baseplate), unselects; the selected object tapped again unselects
				-- too. Studio's own Select tool also takes the tap's click and usually selects the part first
				-- (POCO F1, 2026-11-14): judged from the selection at that moment, every tap on an unselected part
				-- was "tapped again" and unselected it 0.8 s later, so Move/Scale/Rotate then had nothing to show
				-- handles on. "Before" is the selection from before Studio's click, as in the branch below.
				local at = os.clock()
				tapToken += 1
				local mine = tapToken
				-- A moment later, so a button of the layout under the finger is pressed first (uiTappedAt).
				task.wait(0.15)
				if _G.__sdAnimatorOwns3DTap then return end
				if os.clock() - math.max(uiTappedAt, _G.__sdUiTappedAt or 0) < 0.8 then return end
				local target = targetAt(x, y)
				if mine ~= tapToken then return end   -- a newer tap decides
				if target == nil and currentTool == nil then return end   -- looking around keeps the selection
				local list = beforeAt > at - 1 and before or Selection:Get()
				local want = (target == nil or (#list == 1 and list[1] == target)) and {} or { target }
				local function apply()
					local now = Selection:Get()
					if #now ~= #want or (want[1] and now[1] ~= want[1]) then Selection:Set(want) end
				end
				apply()
				-- Studio's click can also land after this (Studio resting is slow to take it): for a moment, its
				-- change is put back to what the tap meant. A newer tap, or the Explorer later on, wins.
				local watch = Selection.SelectionChanged:Connect(function()
					if mine == tapToken then task.defer(apply) end
				end)
				task.delay(1, function() watch:Disconnect() end)
				return
			end
			local at = os.clock()
			task.delay(0.35, function()
				if testing or not RunService:IsEdit() or os.clock() - uiTappedAt < 1 then return end
				-- The selection this tap started from: the one replaced by a change around the tap, else the current one.
				local list = beforeAt > at - 0.6 and before or Selection:Get()
				if #list == 0 then return end
				local hit = pickAt(x, y)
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
		-- Long poll: fill.py answers at once with a command, a camera zoom, or a text size or comment cursor other
		-- than the last one it sent (have), else after 5 s. (It was asked four times a second, forever.) The first
		-- ask, and the one after a failure, is answered at once.
		local have = nil
		while alive do
			local ok, body, streamClosed
			local streamRef = _G.__sdStream
			if streamRef and (streamRef.open or #streamRef.pluginQueue > 0) then
				while alive and streamRef.open and #streamRef.pluginQueue == 0 do task.wait(0.05) end
				if not alive then break end
				if #streamRef.pluginQueue > 0 then
					ok, body = true, table.remove(streamRef.pluginQueue, 1)
				else
					ok, body, streamClosed = false, "", true
				end
			else
				local url = "http://127.0.0.1:8791/plugincmd" .. (have and "?wait=5&have=" .. have or "")
				ok, body = pcall(function() return http:GetAsync(url, true) end)
			end
			if not alive then break end
			if ok then
				have = (body:match("\ntextsize (%d)") or "0") .. "," .. (body:match("\ncommentcursor (%d)") or "0")
			else
				have = nil
				if not streamClosed and layoutLost then layoutLost() end
			end
			local cmd = ok and (string.match(body, "^[^\r\n]*") or "") or ""
			local zoomInput = ok and tonumber(body:match("\nzoom ([^\r\n]+)")) or nil
			if zoomInput and zoomInput == zoomInput and math.abs(zoomInput) <= 4
				and not testing and RunService:IsEdit() and cameraSurface.Visible then
				cameraZoomPending += zoomInput
			end
			-- Studio's comment cursor (fill.py comment_cursor): the camera surface steps aside for the tap that pins.
			local cursorOn = ok and body:match("\ncommentcursor 1") ~= nil
			if ok and cursorOn ~= commentCursor then
				commentCursor = cursorOn
				if cameraSurface then
					cameraSurface.Visible = surfaceWanted(currentTool)
				end
			end
			local textMode = ok and tonumber(body:match("\ntextsize (%d)")) or nil
			if textMode then requestTextSize(appMobile and textMode or 0) end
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
					elseif cmd == "carried" then
						noteCarried()
					elseif cmd:sub(1, 10) == "addselect " then
						local x, y = cmd:match("^addselect ([%d%.]+) ([%d%.]+)$")
						if x then task.spawn(addSelectAt, tonumber(x), tonumber(y)) end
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
					elseif cmd == "openselscript" then
						-- Reopen a closed script selected in Explorer (mobile disables double-click so tapping a script
						-- in Explorer selects or renames it instead of opening it).
						local list = Selection:Get()
						if #list == 1 and list[1]:IsA("LuaSourceContainer") then
							plugin:OpenScript(list[1])
						end
					elseif cmd == "closescript" then
						-- Back to the 3D view: close the open script tabs (Studio keeps unsaved edits in the place).
						for _, doc in game:GetService("ScriptEditorService"):GetScriptDocuments() do
							if not doc:IsCommandBar() then doc:CloseAsync() end
						end
					elseif cmd == "pluginpress" then
						allowPluginWidgets()
					elseif cmd == "closepluginui" or cmd:sub(1, 14) == "closepluginui " then
						if shownWidget then
							local g = shownWidget
							pcall(function() g.Enabled = false end)
						end
						-- "closepluginui TITLE": the app's x over a plugin's window (Plugins > Manage Plugins, another
						-- plugin's panel), closed as its own close button does: its DockWidgetPluginGui switched off.
						-- (Closed through Qtitan instead, studiomenu.dll's "tool close", Manage Plugins hung Studio's
						-- main thread for good: Studio restored the widget to its main window as it went.)
						local want = cmd:sub(15):lower():gsub("%s", "")
						if want ~= "" then
							for _, g in game:GetService("PluginGuiService"):GetChildren() do
								pcall(function()
									if g:IsA("DockWidgetPluginGui") and (g.Title:lower():gsub("%s", "") == want
										or g.Name:lower():gsub("%s", "") == want) then
										g.Enabled = false
									end
								end)
							end
						end
					elseif cmd == "pluginui" then
						-- The app switches to the whole Studio window for these (its mobile crop only shows
						-- the 3D view); enable every docked panel so one the user asked for is not left hidden.
						for _, g in game:GetService("PluginGuiService"):GetChildren() do
							if g:IsA("DockWidgetPluginGui") then pcall(function() g.Enabled = true end) end
						end
					elseif cmd:sub(1, 9) == "fileitem:" then
						local item = cmd:sub(10)
						if item == "open" then   -- the app's File menu opened over the touch layout's own menus
							for _, m in touchMenus do m.Visible = false end
						elseif item:sub(1, 6) == "theme " then pickTheme(item:sub(7))
						elseif FILE_ACTIONS[item] then FILE_ACTIONS[item]() end
					elseif cmd == "file" then
						fileMenu.Visible = not fileMenu.Visible
						if fileMenu.Visible then fileMenu.CanvasPosition = Vector2.zero end   -- from its first item
						colorMenu.Visible, insertMenu.Visible, modeMenu.Visible = false, false, false
					elseif cmd:sub(1, 4) == "act:" then
						-- Zoom To is on the bottom bar, including over a panel: close the panel and focus in one
						-- command. setTab is local to this later part of the plugin, not in ribbonAct's scope.
						if cmd == "act:zoom" then setTab("view") end
						ribbonAct(cmd:sub(5))
					elseif cmd == "play" then task.spawn(play)
					elseif cmd:sub(1, 5) == "play:" then
						local w, h = cmd:match("^play:(%d+):(%d+)$")
						if w and h and tonumber(w) > 0 and tonumber(h) > 0 then
							task.spawn(play, Vector2.new(tonumber(w), tonumber(h)))
						end
					elseif cmd == "cmdbar" then
						task.spawn(function()
							local http = game:GetService("HttpService")
							local helper = _G.__sdHelper
							local okGet, code = pcall(function()
								if helper then return helper("/cmdbar") end
								return http:GetAsync("http://127.0.0.1:8791/cmdbar", true)
							end)
							if not okGet or type(code) ~= "string" or code == "" then return end
							local function postResult(payload)
								pcall(function()
									local encoded = http:JSONEncode(payload)
									if helper then helper("/cmdbar/result", encoded)
									else http:PostAsync("http://127.0.0.1:8791/cmdbar/result",
										encoded, Enum.HttpContentType.ApplicationJson) end
								end)
							end
							local fn, compileErr = loadstring(code, "=CommandBar")
							if not fn then
								warn("[CommandBar] " .. tostring(compileErr))
								postResult({ ok = false, error = tostring(compileErr) })
								return
							end
							local rec = nil
							if not testing then
								pcall(function() rec = CHS:TryBeginRecording("Command Bar") end)
							end
							local okRun, ret = pcall(fn)
							if rec then
								pcall(function()
									CHS:FinishRecording(rec, okRun and Enum.FinishRecordingOperation.Commit or Enum.FinishRecordingOperation.Cancel)
								end)
							end
							if not okRun then
								warn("[CommandBar] " .. tostring(ret))
								postResult({ ok = false, error = tostring(ret) })
							else
								local out = ret ~= nil and tostring(ret) or ""
								if out ~= "" then print(out) end
								postResult({ ok = true, output = out })
							end
						end)
					elseif cmd == "pastescript" then
						task.spawn(function()
							local http = game:GetService("HttpService")
							local helper = _G.__sdHelper
							local okGet, text = pcall(function()
								if helper then return helper("/pastescript") end
								return http:GetAsync("http://127.0.0.1:8791/pastescript", true)
							end)
							if not okGet or type(text) ~= "string" or text == "" then
								say("Couldn't read imported script", "error")
								return
							end
							local target = StudioService.ActiveScript
							if not target then
								local sel = Selection:Get()
								if #sel == 1 and sel[1]:IsA("LuaSourceContainer") then
									target = sel[1]
								end
							end
							if not target then
								say("Open or select a script first", "info")
								return
							end
							local SES = game:GetService("ScriptEditorService")
							local pasted = false
							local doc = SES:FindScriptDocument(target)
							if doc and StudioService.ActiveScript == target then
								local okSel, sl, sc, el, ec = pcall(function() return doc:GetSelection() end)
								if okSel and sl and sc and el and ec then
									if sl > el or (sl == el and sc > ec) then
										sl, sc, el, ec = el, ec, sl, sc
									end
									local okEdit = pcall(function()
										doc:EditTextAsync(text, sl, sc, el, ec)
									end)
									pasted = okEdit
								end
							end
							if not pasted then
								local okUpd = pcall(function()
									SES:UpdateSourceAsync(target, function() return text end)
								end)
								if okUpd then
									pasted = true
									if StudioService.ActiveScript ~= target then
										pcall(function() SES:OpenScriptDocumentAsync(target) end)
									end
								end
							end
							if pasted then
								say("Pasted into " .. target.Name, "info")
							else
								say("Couldn't paste into " .. target.Name, "error")
							end
						end)
					elseif cmd:sub(1, 5) == "tool:" then
						selectTool(cmd:sub(6), true)
					elseif cmd:sub(1, 4) == "tab:" then gui.Enabled = true; setTab(cmd:sub(5))
					end
				end)
				if not handled then
					warn("[StudioDroid] command failed (" .. cmd .. "): " .. tostring(problem))
				end
			end
			if streamClosed then
				task.wait(0.1)
			elseif not (streamRef and streamRef.open) then
				-- (The HTTP long poll waits at fill.py; a short pause only after a failure.)
				task.wait(ok and 0 or 0.5)
			end
		end
	end)
	-- A script open in Studio's editor: the app shows the editor instead of the 3D view (fill.py follows
	-- these lines in Studio's log).
	local function reportScript()
		signal((StudioService.ActiveScript and "script" or "noscript"))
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
		local openUntil = 0   -- the app's edits are asked for while a script is open, and a little after
		local known = setmetatable({}, { __mode = "v" })   -- scripts by id: an edit can arrive after its script closed
		local function push()
			if not APP_SCRIPT_EDITOR or queued then return end
			queued = true
			task.delay(0.1, function()
				queued = false
				if not APP_SCRIPT_EDITOR then return end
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
			-- (an edit made just before the script closed can still be on its way: kept asking for 10 s)
			openUntil = os.clock() + 10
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
				signal("tabs " .. text)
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
		-- The app's own script editor is off (MobileOverlay.APP_SCRIPT_EDITOR): nothing ever sends an edit, so no
		-- /scriptedit poll either (it asked once a second while a script was open, and fill.py looked for the edit
		-- file four times each). (A global: the top level is at Luau's local limit.)
		APP_SCRIPT_EDITOR = false
		if APP_SCRIPT_EDITOR then task.spawn(function()
			while alive do
				-- No script open: the app's editor has nothing to send, so no request (each one had fill.py look
				-- for its edit file four times through PRoot).
				while alive and not editing and os.clock() > openUntil do task.wait(0.5) end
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
		end) end
	end
	-- Studio -> Mobile UI (live): when the user changes Theme inside Studio's own Studio Settings,
	-- repaint the touch layout at once and tell fill.py -> MobileOverlay so the phone UI matches.
	do
		local http = game:GetService("HttpService")
		local function studioThemeName()
			local okTheme, themeObj = pcall(function() return settings().Studio.Theme end)
			if not okTheme or not themeObj then return nil end
			local n = string.lower(tostring(themeObj.Name or ""))
			return (n == "light" or n == "dark") and n or nil
		end
		pcall(function()
			local studio = settings().Studio
			local lastStudioTheme = studioThemeName()
			on(studio.ThemeChanged, function()
				local nextTheme = studioThemeName()
				if not nextTheme or nextTheme == lastStudioTheme then return end
				lastStudioTheme = nextTheme
				if nextTheme == THEME_NAME then return end
				STUDIO_THEME_SYNC_TARGET = nextTheme
				STUDIO_THEME_SYNC_AT = os.clock()
				THEME_CHOICE = nextTheme
				THEME_TAPPED = os.clock()
				if THEME_MARK then THEME_MARK() end
				retheme(nextTheme)
				task.spawn(function()
					pcall(function()
						_G.__sdHelper("/studiotheme/" .. nextTheme)
					end)
				end)
			end)
		end)
	end
	update()
else
	mount()
	return "mounted " .. tostring(gui.AbsoluteSize) .. " scale " .. scaler.Scale
end
