--!nocheck
-- Void-Studio: Rojo mobile add-on (built on _G.VoidStudioAddons v1).
--
-- Rojo v7 creates multiple DockWidgetPluginGuis:
--   1. Its main "Rojo <ver>" DockWidgetPluginGui.
--   2. Secondary modal DockWidgetPluginGuis (e.g. initializing sync Accept/Abort confirmation).
--   3. Transient Roact helper/tooltip DockWidgetPluginGuis with UUID names.
--
-- In mobile mode this add-on:
--   - Ignores Rojo's empty/tooltip UUID helper DockWidgetPluginGuis so they never close the main
--     Rojo panel or consume the Plugins-ribbon allow window.
--   - Allows Rojo's main panel and sync-confirmation modals to open and stay open together
--     (including when triggered from Rojo's in-viewport "Connect" toast rather than the ribbon).
if game:GetService("RunService"):IsRunning() then
	return
end

local CoreGui = game:GetService("CoreGui")
local PluginGuiService = game:GetService("PluginGuiService")

local plugin = plugin -- may be nil when live-tested via execute_luau

if _G.__sdRojoCleanup then
	pcall(_G.__sdRojoCleanup)
end

local alive = true
local conns = {}

local UUID_PAT = "^%x%x%x%x%x%x%x%x%-%x%x%x%x%-%x%x%x%x%-%x%x%x%x%-%x%x%x%x%x%x%x%x%x%x%x%x$"

local function getApi()
	return _G.VoidStudioAddons
end

local function isUuidName(name)
	return type(name) == "string" and string.match(name, UUID_PAT) ~= nil
end

local function hasRojoMainWidget()
	local ok, kids = pcall(function() return PluginGuiService:GetChildren() end)
	if not ok then return false end
	for _, g in kids do
		if g:IsA("DockWidgetPluginGui") then
			local title = tostring(g.Title or "")
			local name = tostring(g.Name or "")
			if string.sub(title, 1, 4) == "Rojo" or string.sub(name, 1, 4) == "Rojo" then
				return true
			end
		end
	end
	return false
end

local function hasVisibleButtons(widget)
	local ok, desc = pcall(function() return widget:GetDescendants() end)
	if not ok then return false end
	for _, d in desc do
		if (d:IsA("TextButton") or d:IsA("ImageButton")) and d.Visible then
			return true
		end
	end
	return false
end

local function matchRojoWidget(widget)
	if not widget or not widget:IsA("DockWidgetPluginGui") then
		return nil
	end
	local title = tostring(widget.Title or "")
	local name = tostring(widget.Name or "")
	local tl = string.lower(title)
	-- Main Rojo panel ("Rojo 7.7.1", etc.) or any explicitly titled Rojo/Sync confirmation widget.
	if string.sub(title, 1, 4) == "Rojo" or string.sub(name, 1, 4) == "Rojo"
		or string.find(tl, "rojo", 1, true)
		or (hasRojoMainWidget() and (string.find(tl, "sync", 1, true) or string.find(tl, "patch", 1, true) or string.find(tl, "confirm", 1, true))) then
		return "allow"
	end
	-- Rojo's Roact helper/tooltip/modal widgets use random UUID names.
	if isUuidName(name) and hasRojoMainWidget() then
		local api = getApi()
		local ignoreHelpers = not (api and api.getOption and tostring(api.getOption("rojo", "ignoreHelpers", "on")) == "off")
		if title ~= "" or hasVisibleButtons(widget) then
			return "allow"
		end
		if ignoreHelpers then
			return "ignore"
		end
		return nil
	end
	return nil
end

-- Hook Rojo's in-viewport notification toast ("Project '...' is serving at localhost:34872. Would you like to connect?")
-- so tapping Connect allows Rojo's sync-confirmation DockWidgetPluginGui to open cleanly.
local watchedToasts = setmetatable({}, { __mode = "k" })
local function watchToastButton(btn)
	if watchedToasts[btn] or not (btn:IsA("TextButton") or btn:IsA("ImageButton")) then
		return
	end
	watchedToasts[btn] = true
	table.insert(conns, btn.MouseButton1Down:Connect(function()
		local api = getApi()
		if api then
			if api.getOption and tostring(api.getOption("rojo", "connectToast", "on")) == "off" then
				return
			end
			api.markUiTap()
			api.allowWidgets(15)
		end
	end))
end

local function isRojoToastGui(g)
	if not g:IsA("ScreenGui") then return false end
	if string.find(string.lower(g.Name), "rojo", 1, true) then return true end
	local ok, desc = pcall(function() return g:GetDescendants() end)
	if not ok then return false end
	for _, d in desc do
		if d:IsA("TextLabel") and string.find(tostring(d.Text or ""), "serving at ", 1, true) then
			return true
		end
	end
	return false
end

local function watchToastGui(g)
	if not isRojoToastGui(g) then return end
	local ok, desc = pcall(function() return g:GetDescendants() end)
	if ok then
		for _, d in desc do watchToastButton(d) end
	end
	table.insert(conns, g.DescendantAdded:Connect(watchToastButton))
end

pcall(function()
	for _, g in CoreGui:GetChildren() do
		watchToastGui(g)
	end
	table.insert(conns, CoreGui.ChildAdded:Connect(function(g)
		if alive and g:IsA("ScreenGui") then
			task.delay(0.1, function()
				if alive and g.Parent then watchToastGui(g) end
			end)
		end
	end))
end)

local function cleanup()
	if not alive then return end
	alive = false
	for _, c in conns do
		pcall(function() c:Disconnect() end)
	end
	table.clear(conns)
	_G.__sdRojoCleanup = nil
end
_G.__sdRojoCleanup = cleanup

local addonSpec = {
	id = "rojo",
	name = "Rojo",
	version = "1.0",
	formFactors = { phone = true, tablet = true },
	excludeCoreGuis = { "Rojo" },
	matchWidget = matchRojoWidget,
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
