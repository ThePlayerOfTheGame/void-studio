--!nocheck
-- Void-Studio: Studio Build Suite (SBS) mobile layout and touch controls.
--
-- In the app's mobile mode:
--   - Watches CoreGui.sbs / Panel (Studio Build Suite, asset 260276858) without modifying the plugin.
--   - Scales SBS's buttons, textboxes, headers, and text sizes directly so gloo's StackingFrame
--     re-stacks them tightly with crisp mobile-sized targets (no UIScale feedback loop).
--   - Anchors MenuContainer below the app's document tab strip (_G.__sdMobile.top) so top tools
--     (MoveAxis) are never clipped.
--   - Adds a compact theme-matched collapse/expand pill tab ("SBS ›" / "‹") plus Up/Down scroll
--     buttons when the scaled toolbar is taller than a short viewport (landscape or docked Output).
--   - Leaving mobile mode or closing SBS restores every modified Size, TextSize, and Position cleanly.
if game:GetService("RunService"):IsRunning() then
	return
end

local CoreGui = game:GetService("CoreGui")
local RunService = game:GetService("RunService")

if _G.__sdSBSCleanup then
	pcall(_G.__sdSBSCleanup)
end
local staleGui = CoreGui:FindFirstChild("StudioDroidSBSBar")
if staleGui then
	staleGui:Destroy()
end

local alive = true
local collapsed = false
local scrollOffset = 0

local DEFAULT_THEME = {
	bg = Color3.fromRGB(22, 23, 27),
	bg2 = Color3.fromRGB(32, 34, 39),
	btn = Color3.fromRGB(54, 57, 66),
	emph = Color3.fromRGB(51, 95, 255),
	text = Color3.fromRGB(245, 246, 248),
	stroke = Color3.fromRGB(160, 170, 195),
}

local function getMobile()
	local m = _G.__sdMobile
	if type(m) == "table" then
		return m
	end
	return nil
end

local function isMobile()
	local m = getMobile()
	return m ~= nil and m.mobile == true
end

local function getTheme()
	local m = getMobile()
	if m and type(m.theme) == "table" then
		return m.theme
	end
	return DEFAULT_THEME
end

local function markUiTap()
	_G.__sdUiTappedAt = os.clock()
end

local function viewportSize()
	local cam = workspace.CurrentCamera
	if cam and cam.ViewportSize.X > 0 and cam.ViewportSize.Y > 0 then
		return cam.ViewportSize
	end
	return Vector2.new(800, 800)
end

-- Locate SBS's ScreenGui ("Panel") and its main MenuContainer (an ImageButton) inside CoreGui.sbs or CoreGui.
local function findSBS()
	local root = CoreGui:FindFirstChild("sbs")
	local screen = nil
	if root then
		for _, child in ipairs(root:GetChildren()) do
			if child:IsA("ScreenGui") then
				screen = child
				break
			end
		end
	end
	if not screen then
		for _, child in ipairs(CoreGui:GetChildren()) do
			if child:IsA("ScreenGui") and child.Name == "Panel" and child:FindFirstChild("MenuContainer") then
				screen = child
				break
			end
		end
	end
	if not screen or not screen.Enabled then
		return root, screen, nil
	end
	local menuFrame = screen:FindFirstChild("MenuContainer")
	if menuFrame and menuFrame:IsA("GuiObject") and menuFrame.Visible then
		return root, screen, menuFrame
	end
	return root, screen, nil
end

local trackedFrame = nil
local origPos = nil
local appliedScale = 0
local origSizes = setmetatable({}, { __mode = "k" })      -- [GuiObject] = UDim2
local origTextSizes = setmetatable({}, { __mode = "k" })  -- [TextButton|TextBox|TextLabel] = number
local scaledObjs = {}

-- Overlay ScreenGui for the collapse/expand pill + scroll controls.
local barGui = Instance.new("ScreenGui")
barGui.Name = "StudioDroidSBSBar"
barGui.DisplayOrder = 50
barGui.IgnoreGuiInset = true
barGui.ResetOnSpawn = false
barGui.Enabled = false
barGui.Parent = CoreGui

local pillBtn = Instance.new("TextButton")
pillBtn.Name = "TogglePill"
pillBtn.AutoButtonColor = true
pillBtn.BorderSizePixel = 0
pillBtn.Font = Enum.Font.GothamBold
pillBtn.Text = "‹"
pillBtn.Parent = barGui

local pillCorner = Instance.new("UICorner")
pillCorner.CornerRadius = UDim.new(0, 8)
pillCorner.Parent = pillBtn

local pillStroke = Instance.new("UIStroke")
pillStroke.Thickness = 1
pillStroke.Transparency = 0.55
pillStroke.Parent = pillBtn

local upBtn = Instance.new("TextButton")
upBtn.Name = "ScrollUp"
upBtn.AutoButtonColor = true
upBtn.BorderSizePixel = 0
upBtn.Font = Enum.Font.GothamBold
upBtn.Text = "▲"
upBtn.Visible = false
upBtn.Parent = barGui
local upCorner = Instance.new("UICorner")
upCorner.CornerRadius = UDim.new(0, 8)
upCorner.Parent = upBtn

local downBtn = Instance.new("TextButton")
downBtn.Name = "ScrollDown"
downBtn.AutoButtonColor = true
downBtn.BorderSizePixel = 0
downBtn.Font = Enum.Font.GothamBold
downBtn.Text = "▼"
downBtn.Visible = false
downBtn.Parent = barGui
local downCorner = Instance.new("UICorner")
downCorner.CornerRadius = UDim.new(0, 8)
downCorner.Parent = downBtn

-- Scale only the leaf controls (buttons, textboxes, group color bars) directly; gloo's StackingFrame
-- automatically recalculates MenuFrame and MenuContainer sizes cleanly around them.
local function applyScaleToChildren(frame, s)
	if math.abs(appliedScale - s) < 0.03 then
		return
	end
	appliedScale = s
	for _, group in ipairs(frame:GetChildren()) do
		if group:IsA("GuiObject") then
			for _, item in ipairs(group:GetChildren()) do
				if item:IsA("TextButton") or item:IsA("TextBox") or item:IsA("ImageButton") then
					local osz = origSizes[item]
					if not osz then
						osz = item.Size
						origSizes[item] = osz
						table.insert(scaledObjs, item)
					end
					if osz.X.Scale == 0 and osz.Y.Scale == 0 and osz.X.Offset > 0 and osz.Y.Offset > 0 then
						item.Size = UDim2.new(0, math.round(osz.X.Offset * s), 0, math.round(osz.Y.Offset * s))
					end
					if item:IsA("TextButton") or item:IsA("TextBox") then
						local ots = origTextSizes[item]
						if not ots then
							ots = item.TextSize
							origTextSizes[item] = ots
						end
						item.TextSize = math.clamp(math.round(ots * s), 14, 28)
					end
				end
			end
		end
	end
end

local function restoreFrame()
	for _, item in ipairs(scaledObjs) do
		if item and item.Parent then
			local osz = origSizes[item]
			if osz then
				pcall(function() item.Size = osz end)
			end
			local ots = origTextSizes[item]
			if ots then
				pcall(function() item.TextSize = ots end)
			end
		end
	end
	table.clear(scaledObjs)
	appliedScale = 0
	if trackedFrame and trackedFrame.Parent then
		-- Remove any stale UIScale from older versions.
		local oldScale = trackedFrame:FindFirstChild("StudioDroidSBSScale")
		if oldScale then pcall(function() oldScale:Destroy() end) end
		if origPos then
			pcall(function() trackedFrame.Position = origPos end)
		end
	end
	trackedFrame = nil
	origPos = nil
	scrollOffset = 0
	barGui.Enabled = false
end

local function styleControls(dp)
	local t = getTheme()
	local bg = t.bg2 or DEFAULT_THEME.bg2
	local fg = t.text or DEFAULT_THEME.text
	local accent = t.emph or DEFAULT_THEME.emph
	local stroke = t.stroke or DEFAULT_THEME.stroke

	pillBtn.BackgroundColor3 = collapsed and accent or bg
	pillBtn.BackgroundTransparency = 0.08
	pillBtn.TextColor3 = fg
	pillBtn.TextSize = math.clamp(math.round(14 * dp), 14, 26)
	pillStroke.Color = stroke

	for _, b in ipairs({ upBtn, downBtn }) do
		b.BackgroundColor3 = bg
		b.BackgroundTransparency = 0.12
		b.TextColor3 = fg
		b.TextSize = math.clamp(math.round(13 * dp), 12, 22)
	end
end

local function updateLayout()
	if not alive then
		return
	end
	if not isMobile() then
		if trackedFrame then
			restoreFrame()
		end
		return
	end

	local _, screen, frame = findSBS()
	if not screen or not frame then
		if trackedFrame then
			restoreFrame()
		end
		return
	end

	if frame ~= trackedFrame then
		restoreFrame()
		trackedFrame = frame
		origPos = frame.Position
		local oldScale = frame:FindFirstChild("StudioDroidSBSScale")
		if oldScale then pcall(function() oldScale:Destroy() end) end
	end

	local m = getMobile()
	local dp = (m and tonumber(m.dp)) or 1
	local topInset = (m and tonumber(m.top)) or 0
	local vp = viewportSize()

	-- Native SBS buttons are 100x20 px (TextSize 14). Aim for ~1.6x–2.0x on phones (keeping width <= 30% of viewport).
	local targetScale = math.clamp((dp * 28) / 20, 1.55, 2.05)
	local maxWScale = (vp.X * 0.28) / 108
	local s = math.clamp(math.min(targetScale, maxWScale), 1.45, 2.05)
	applyScaleToChildren(frame, s)

	-- Keep MenuContainer width snug around the scaled buttons (and ensure pill hugs its right edge).
	local wantW = math.round(108 * s)
	if frame.AbsoluteSize.X > wantW + 12 then
		frame.Size = UDim2.new(0, wantW, frame.Size.Y.Scale, frame.Size.Y.Offset)
	end
	local scaledW = math.min(wantW + 8, math.max(wantW, frame.AbsoluteSize.X))
	local scaledH = math.max(120, frame.AbsoluteSize.Y)
	local availH = math.max(120, vp.Y - topInset - math.round(8 * dp))
	local overflow = math.max(0, scaledH - availH)
	scrollOffset = math.clamp(scrollOffset, 0, overflow)

	local targetX = collapsed and (-math.ceil(scaledW) - 8) or math.round(4 * dp)
	local targetY = math.round(topInset + 4 * dp - scrollOffset)
	frame.Position = UDim2.new(0, targetX, 0, targetY)

	styleControls(dp)
	local pillW = math.clamp(math.round((collapsed and 56 or 30) * dp), collapsed and 48 or 28, 108)
	local pillH = math.clamp(math.round(36 * dp), 34, 68)
	local pillX = collapsed and math.round(4 * dp) or math.round(targetX + scaledW + 6 * dp)
	local pillY = math.round(topInset + 6 * dp)

	pillBtn.Text = collapsed and "SBS ›" or "‹"
	pillBtn.Size = UDim2.new(0, pillW, 0, pillH)
	pillBtn.Position = UDim2.new(0, pillX, 0, pillY)

	local needScroll = (not collapsed) and overflow > 16
	upBtn.Visible = needScroll and scrollOffset > 4
	downBtn.Visible = needScroll and scrollOffset < overflow - 4
	if needScroll then
		local stepH = math.clamp(math.round(34 * dp), 30, 60)
		upBtn.Size = UDim2.new(0, pillW, 0, stepH)
		upBtn.Position = UDim2.new(0, pillX, 0, pillY + pillH + math.round(6 * dp))
		downBtn.Size = UDim2.new(0, pillW, 0, stepH)
		downBtn.Position = UDim2.new(0, pillX, 0, pillY + pillH + stepH + math.round(12 * dp))
	end

	barGui.Enabled = true
end

pillBtn.Activated:Connect(function()
	markUiTap()
	collapsed = not collapsed
	updateLayout()
end)

upBtn.Activated:Connect(function()
	markUiTap()
	local m = getMobile()
	local dp = (m and tonumber(m.dp)) or 1
	scrollOffset = math.max(0, scrollOffset - math.round(140 * dp))
	updateLayout()
end)

downBtn.Activated:Connect(function()
	markUiTap()
	local m = getMobile()
	local dp = (m and tonumber(m.dp)) or 1
	scrollOffset = scrollOffset + math.round(140 * dp)
	updateLayout()
end)

local elapsed = 0
local conn = RunService.Heartbeat:Connect(function(dt)
	elapsed += dt
	if elapsed < 0.25 then
		return
	end
	elapsed = 0
	pcall(updateLayout)
end)

local function cleanup()
	if not alive then
		return
	end
	alive = false
	if conn then
		conn:Disconnect()
		conn = nil
	end
	restoreFrame()
	if barGui then
		pcall(function()
			barGui:Destroy()
		end)
	end
	_G.__sdSBSCleanup = nil
end
_G.__sdSBSCleanup = cleanup

local addonSpec = {
	id = "sbs",
	name = "Studio Build Suite",
	version = "1.0",
	excludeCoreGuis = { "StudioDroidSBSBar", "Panel" },
	onStateChange = function()
		if alive then
			pcall(updateLayout)
		end
	end,
	cleanup = cleanup,
}
if _G.VoidStudioAddons and _G.VoidStudioAddons.register then
	_G.VoidStudioAddons.register(addonSpec)
else
	_G.__sdPendingAddons = _G.__sdPendingAddons or {}
	table.insert(_G.__sdPendingAddons, addonSpec)
end
