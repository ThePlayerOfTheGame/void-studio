-- Explorer owns the search row. Install the touch toggle alongside its settings button
-- whenever Studio mounts or rebuilds the row, including after a place or theme change.
local main = script:FindFirstAncestor("ExplorerPlugin")
if require(main.Packages.TestLoader).isCli() then return end
local kind = require(main.Bin.Common.pluginType)
if kind.get() ~= kind.Standalone then return end
local setup = require(main.Bin.Common.setup)
setup(plugin, require(main.Bin.Common.setupMain))

task.spawn(function()
    local http = game:GetService("HttpService")
    local base = "http://127.0.0.1:8791/multiselect"
    local function get(path)
        local done, result = false, nil
        local ok = pcall(function()
            http:RequestInternal({Url = path, Method = "GET"}):Start(function(success, response)
                if success and response then result = response.Body end
                done = true
            end)
        end)
        if not ok then
            local success, body = pcall(http.GetAsync, http, path, true)
            return success and body or nil
        end
        local start = os.clock()
        while not done and os.clock() - start < 8 do task.wait(0.05) end
        return result
    end

    while true do
        local mode = get("http://127.0.0.1:8791/mode")
        if mode then
            if not mode:match("^mobile ") then return end
            break
        end
        task.wait(2)
    end
    local probe = plugin:CreateDockWidgetPluginGui("VoidExplorerHost",
        DockWidgetPluginGuiInfo.new(Enum.InitialDockState.Float, false, false, 40, 40, 20, 20))
    local host = probe.Parent
    probe:Destroy()
    if not host then return end
    local alive = true
    local buttons = {}
    local active = false
    local generation = 0
    local pending = false
    local function render()
        for button, settings in pairs(buttons) do
            button.BackgroundColor3 = active and Color3.fromRGB(51, 95, 255) or Color3.fromRGB(44, 45, 51)
            button.BackgroundTransparency = active and 0 or 0.15
            button.TextColor3 = active and Color3.new(1, 1, 1) or (settings:IsA("ImageButton") and settings.ImageColor3 or Color3.fromRGB(204, 204, 204))
        end
    end

    local function attach(row)
        if not alive or not row.Parent or row:FindFirstChild("VoidMultiSelectButton") then return end
        local search = row:FindFirstChild("SearchBar")
        local settings = row:FindFirstChild("SettingsButton")
        if not search or not settings or not settings:IsA("GuiObject") then return end
        local button = Instance.new("TextButton")
        button.Name = "VoidMultiSelectButton"
        button.LayoutOrder = search.LayoutOrder + 1
        settings.LayoutOrder = math.max(settings.LayoutOrder, button.LayoutOrder + 1)
        button.Size = settings.Size
        button.BorderSizePixel = 0
        button.AutoButtonColor = false
        button.Text = "✓="
        button.TextSize = 13
        button.Font = Enum.Font.SourceSansBold
        Instance.new("UICorner", button).CornerRadius = UDim.new(0, 4)
        buttons[button] = settings
        button.Destroying:Connect(function() buttons[button] = nil end)
        button.Activated:Connect(function()
            if pending then return end
            generation += 1
            pending = true
            active = not active
            render()
            local result = get(base .. (active and "/on" or "/off"))
            if not result then active = not active end
            pending = false
            render()
        end)
        button.Parent = row
        render()
    end

    -- The overlay underestimates longer labels more than short ones. Reserve
    -- space in its layout so the native + moves together with its hit target.
    -- Explorer reuses rows while scrolling, so follow the placeholder width.
    local function spaceInsert(container)
        local row = container.Parent
        if not alive or not row or row:FindFirstChild("VoidInsertGap") then return end
        local placeholder = row:FindFirstChild("NodeDetailsPlaceholder")
        if not placeholder then return end
        local gap = Instance.new("Frame")
        gap.Name = "VoidInsertGap"
        gap.BackgroundTransparency = 1
        gap.LayoutOrder = placeholder.LayoutOrder
        local function resize()
            local width = math.max(placeholder.Size.X.Offset, placeholder.AbsoluteSize.X)
            gap.Size = UDim2.fromOffset(math.clamp(math.round(width * 0.22), 18, 64), 1)
        end
        resize()
        gap.Parent = row
        local changed = placeholder:GetPropertyChangedSignal("AbsoluteSize"):Connect(resize)
        gap.Destroying:Connect(function() changed:Disconnect() end)
    end

    local function watch(item)
        if item.Name == "InsertObjectContainer" then
            task.defer(spaceInsert, item)
        elseif item.Name == "SearchBarRow" then
            task.defer(attach, item)
        elseif (item.Name == "SettingsButton" or item.Name == "SearchBar") and item.Parent
                and item.Parent.Name == "SearchBarRow" then
            task.defer(attach, item.Parent)
        end
    end

    local connection
    plugin.Unloading:Connect(function()
        alive = false
        if connection then connection:Disconnect() end
        for button in pairs(buttons) do button:Destroy() end
    end)
    connection = host.DescendantAdded:Connect(watch)
    for _, item in ipairs(host:GetDescendants()) do watch(item) end
    while alive do
        -- Short periodic poll instead of a 5 s long poll: pending GetAsync requests keep Studio's
        -- HttpClient busy-polling under Wine. The toggle changes rarely, so half a second is plenty.
        task.wait(0.5)
        if pending or not next(buttons) then continue end
        local before = generation
        local body = get(base)
        if body and before == generation and not pending then
            local nextActive = body:match("^on") ~= nil
            if nextActive ~= active then
                active = nextActive
                render()
            end
        end
    end
end)
