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

local disabledScreen = nil

-- Locate SBS's ScreenGui ("Panel") and its main MenuContainer (an ImageButton) inside CoreGui.sbs or CoreGui.
-- Note: SBS's DeactivateGUI() leaves Screen.Enabled = true and MenuContainer.Visible = true, and instead
-- disables Screen.MouseOver (SetHoverAreaEnabled(false)) while tweening MenuContainer off-screen. Checking
-- MouseOver.Visible detects when SBS is toggled off so we stop pinning MenuContainer on-screen.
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
	if not screen then
		return root, nil, nil
	end
	local mouseOver = screen:FindFirstChild("MouseOver")
	if mouseOver and mouseOver:IsA("GuiObject") and not mouseOver.Visible then
		return root, screen, nil
	end
	if not screen.Enabled then
		-- If we disabled Panel when SBS deactivated (since DeactivateGUI leaves Screen.Enabled true),
		-- re-enable it when MouseOver becomes visible again on reactivation.
		if screen == disabledScreen and mouseOver and mouseOver:IsA("GuiObject") and mouseOver.Visible then
			disabledScreen = nil
			pcall(function() screen.Enabled = true end)
		else
			return root, screen, nil
		end
	end
	local menuFrame = screen:FindFirstChild("MenuContainer")
	if menuFrame and menuFrame:IsA("GuiObject") and menuFrame.Visible then
		return root, screen, menuFrame
	end
	return root, screen, nil
end

local trackedScreen = nil
local trackedFrame = nil
local origPos = nil
local preCollapsePos = nil
local floatBasePos = nil
local lastFloatScroll = 0
local wantedPos = nil
local positioning = false
local appliedScale = 0
local origSizes = setmetatable({}, { __mode = "k" })      -- [GuiObject] = UDim2
local origTextSizes = setmetatable({}, { __mode = "k" })  -- [TextButton|TextBox|TextLabel] = number
local scaledObjs = {}
local scaledSet = setmetatable({}, { __mode = "k" })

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

local function notifyTouchLayout()
	if _G.VoidStudioAddons and type(_G.VoidStudioAddons.notifyLayout) == "function" then
		pcall(_G.VoidStudioAddons.notifyLayout)
	elseif type(_G.__sdNotifyLayout) == "function" then
		pcall(_G.__sdNotifyLayout)
	end
end

local watchedHandles = setmetatable({}, { __mode = "k" })
local watchedButtons = setmetatable({}, { __mode = "k" })
local handleConns = {}
local function clearHandleConns()
	for _, c in ipairs(handleConns) do
		pcall(function() c:Disconnect() end)
	end
	table.clear(handleConns)
	table.clear(watchedHandles)
	table.clear(watchedButtons)
end

local function watchSBSHandle(inst)
	if watchedHandles[inst] then return end
	if not (inst:IsA("HandlesBase") or (inst:IsA("HandleAdornment") and not inst:IsA("WireframeHandleAdornment"))) then
		return
	end
	watchedHandles[inst] = true
	for _, prop in ipairs({ "Visible", "Adornee", "Faces", "Axes" }) do
		local ok, sig = pcall(function() return inst:GetPropertyChangedSignal(prop) end)
		if ok and sig then
			table.insert(handleConns, sig:Connect(notifyTouchLayout))
		end
	end
	notifyTouchLayout()
end

local function hookSBSButtons(frame)
	for _, d in ipairs(frame:GetDescendants()) do
		if (d:IsA("TextButton") or d:IsA("ImageButton")) and not watchedButtons[d] then
			watchedButtons[d] = true
			table.insert(handleConns, d.Activated:Connect(function()
				markUiTap()
				task.delay(0.05, notifyTouchLayout)
			end))
		end
	end
end

-- Scale only the leaf controls (buttons, textboxes, group color bars) directly; gloo's StackingFrame
-- automatically recalculates MenuFrame and MenuContainer sizes cleanly around them.
local function applyScaleToChildren(frame, s)
	if math.abs(appliedScale - s) < 0.03 then
		return
	end
	appliedScale = s
	local m = getMobile()
	local isTablet = m ~= nil and m.tablet == true
	local minTs = isTablet and 11 or 14
	local maxTs = isTablet and 18 or 28
	for _, group in ipairs(frame:GetChildren()) do
		if group:IsA("GuiObject") then
			for _, item in ipairs(group:GetChildren()) do
				if item:IsA("TextButton") or item:IsA("TextBox") or item:IsA("ImageButton") then
					local osz = origSizes[item]
					if not osz then
						osz = item.Size
						origSizes[item] = osz
					end
					if not scaledSet[item] then
						scaledSet[item] = true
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
						item.TextSize = math.clamp(math.round(ots * s), minTs, maxTs)
					end
				end
			end
		end
	end
end

local function restoreFrame(sbsDeactivated)
	clearHandleConns()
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
	table.clear(scaledSet)
	appliedScale = 0
	if trackedFrame and trackedFrame.Parent then
		-- Remove any stale UIScale from older versions.
		local oldScale = trackedFrame:FindFirstChild("StudioDroidSBSScale")
		if oldScale then pcall(function() oldScale:Destroy() end) end
		if not sbsDeactivated and origPos then
			pcall(function() trackedFrame.Position = origPos end)
		end
	end
	if sbsDeactivated then
		if trackedScreen and trackedScreen.Parent then
			disabledScreen = trackedScreen
			pcall(function() trackedScreen.Enabled = false end)
		end
		collapsed = false
	end
	trackedScreen = nil
	trackedFrame = nil
	origPos = nil
	preCollapsePos = nil
	floatBasePos = nil
	lastFloatScroll = 0
	wantedPos = nil
	scrollOffset = 0
	if _G.__sdStickLeftOffset ~= 0 then
		_G.__sdStickLeftOffset = 0
		notifyTouchLayout()
	end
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

	local root, screen, frame = findSBS()
	if not screen or not frame then
		if trackedFrame then
			restoreFrame(true)
		elseif screen and screen.Enabled then
			-- SBS was already deactivated (MouseOver.Visible == false) before we started tracking it.
			disabledScreen = screen
			pcall(function() screen.Enabled = false end)
		end
		return
	end

	if frame ~= trackedFrame then
		restoreFrame(false)
		trackedScreen = screen
		trackedFrame = frame
		local fp = frame.Position
		origPos = (fp.X.Offset >= 0) and fp or UDim2.new(0, 0, fp.Y.Scale, math.max(0, fp.Y.Offset))
		local oldScale = frame:FindFirstChild("StudioDroidSBSScale")
		if oldScale then pcall(function() oldScale:Destroy() end) end
		hookSBSButtons(frame)
		local mouseOver = screen:FindFirstChild("MouseOver")
		if mouseOver and mouseOver:IsA("GuiObject") then
			table.insert(handleConns, mouseOver:GetPropertyChangedSignal("Visible"):Connect(function()
				if alive then pcall(updateLayout) end
			end))
		end
		table.insert(handleConns, screen:GetPropertyChangedSignal("Enabled"):Connect(function()
			if alive then pcall(updateLayout) end
		end))
		-- Prevent SBS's own spring tween (ExpandPanel/CollapsePanel on MouseEnter/Leave) from
		-- sliding MenuContainer off-screen or behind the tab strip while SBS is active.
		table.insert(handleConns, frame:GetPropertyChangedSignal("Position"):Connect(function()
			if not positioning and trackedFrame == frame and wantedPos and frame.Position ~= wantedPos then
				positioning = true
				frame.Position = wantedPos
				positioning = false
			end
		end))
		if root then
			for _, d in ipairs(root:GetDescendants()) do watchSBSHandle(d) end
			table.insert(handleConns, root.DescendantAdded:Connect(watchSBSHandle))
		end
		notifyTouchLayout()
	end

	local m = getMobile()
	local dp = (m and tonumber(m.dp)) or 1
	local isTablet = m ~= nil and m.tablet == true
	local topInset = (m and tonumber(m.top)) or 0
	local vp = viewportSize()
	local availH = math.max(120, vp.Y - topInset - math.round(8 * dp))

	-- Native SBS buttons are 100x20 px (TextSize 14). On tablets, keep a compact ~0.85x-1.15x scale that fits
	-- vertically without scroll buttons; on phones, keep ~1.45x-2.05x touch targets (width <= 28% of viewport).
	local s
	if isTablet then
		local targetScale = math.clamp((dp * 22) / 20, 0.90, 1.15)
		local maxWScale = (vp.X * 0.22) / 108
		local estNativeH = (appliedScale > 0 and frame.AbsoluteSize.Y > 80)
			and (frame.AbsoluteSize.Y / appliedScale) or 440
		local maxHScale = availH / math.max(240, estNativeH)
		s = math.clamp(math.min(targetScale, maxWScale, maxHScale), 0.78, 1.15)
	else
		local targetScale = math.clamp((dp * 28) / 20, 1.55, 2.05)
		local maxWScale = (vp.X * 0.28) / 108
		s = math.clamp(math.min(targetScale, maxWScale), 1.45, 2.05)
	end
	applyScaleToChildren(frame, s)

	-- Keep MenuContainer width snug around the scaled buttons (and ensure pill hugs its right edge).
	local wantW = math.round(108 * s)
	if frame.AbsoluteSize.X > wantW + 12 then
		frame.Size = UDim2.new(0, wantW, frame.Size.Y.Scale, frame.Size.Y.Offset)
	end
	local scaledW = math.min(wantW + 8, math.max(wantW, frame.AbsoluteSize.X))
	local scaledH = math.max(120, frame.AbsoluteSize.Y)
	local overflow = isTablet and 0 or math.max(0, scaledH - availH)
	scrollOffset = math.clamp(scrollOffset, 0, overflow)

	local snapEdge = not (_G.VoidStudioAddons and _G.VoidStudioAddons.isEdgeSnapEnabled)
		or _G.VoidStudioAddons.isEdgeSnapEnabled("sbs", "edgeSnap")
	local targetX = collapsed and (-math.ceil(scaledW) - 8) or math.round(4 * dp)
	local targetY = math.round(topInset + 4 * dp - scrollOffset)
	if collapsed then
		if not snapEdge and not preCollapsePos and frame.AbsolutePosition.X >= 0 then
			preCollapsePos = frame.Position
		end
		wantedPos = UDim2.new(0, targetX, 0, targetY)
		if frame.Position ~= wantedPos then
			positioning = true
			frame.Position = wantedPos
			positioning = false
		end
	elseif snapEdge then
		preCollapsePos = nil
		floatBasePos = nil
		lastFloatScroll = 0
		wantedPos = UDim2.new(0, targetX, 0, targetY)
		if frame.Position ~= wantedPos then
			positioning = true
			frame.Position = wantedPos
			positioning = false
		end
	else
		wantedPos = nil
		if preCollapsePos then
			positioning = true
			frame.Position = preCollapsePos
			positioning = false
			preCollapsePos = nil
			floatBasePos = frame.Position
			lastFloatScroll = 0
		elseif frame.AbsolutePosition.X < -scaledW * 0.5 and origPos then
			positioning = true
			frame.Position = origPos
			positioning = false
			floatBasePos = frame.Position
			lastFloatScroll = 0
		end
		if scrollOffset ~= lastFloatScroll then
			if not floatBasePos then
				floatBasePos = frame.Position
			end
			positioning = true
			frame.Position = UDim2.new(
				floatBasePos.X.Scale, floatBasePos.X.Offset,
				floatBasePos.Y.Scale, floatBasePos.Y.Offset - scrollOffset
			)
			positioning = false
			lastFloatScroll = scrollOffset
		elseif scrollOffset == 0 then
			floatBasePos = frame.Position
		end
	end

	local visX = (not collapsed and not snapEdge) and math.max(0, math.round(frame.AbsolutePosition.X)) or targetX
	local visY = (not collapsed and not snapEdge) and math.max(topInset, math.round(frame.AbsolutePosition.Y)) or math.round(topInset + 6 * dp)
	local wantStickOff = (not collapsed and snapEdge) and math.max(0, math.round(targetX + scaledW + 8 * dp)) or 0
	if math.abs((_G.__sdStickLeftOffset or 0) - wantStickOff) > 4 then
		_G.__sdStickLeftOffset = wantStickOff
		notifyTouchLayout()
	end

	styleControls(dp)
	local pillW = math.clamp(math.round((collapsed and 56 or 30) * dp), collapsed and 48 or 28, 108)
	local pillH = math.clamp(math.round(36 * dp), 34, 68)
	local pillX = collapsed and math.round(4 * dp) or math.clamp(math.round(visX + scaledW + 6 * dp), 4, math.max(4, vp.X - pillW - 4))
	local pillY = collapsed and math.round(topInset + 6 * dp) or math.clamp(visY, math.round(topInset + 4 * dp), math.max(math.round(topInset + 4 * dp), vp.Y - pillH - 4))

	pillBtn.Text = collapsed and "SBS ›" or "‹"
	pillBtn.Size = UDim2.new(0, pillW, 0, pillH)
	pillBtn.Position = UDim2.new(0, pillX, 0, pillY)

	local needScroll = (not isTablet) and (not collapsed) and overflow > 16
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
	formFactors = { phone = true, tablet = true },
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
