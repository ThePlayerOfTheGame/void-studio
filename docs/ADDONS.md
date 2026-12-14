# Void Studio Mobile Plugin Add-ons (`_G.VoidStudioAddons` v1)

Void Studio lets built-in and community add-ons adapt third-party Roblox Studio plugins (Moon Animator, Eclipse Animator, Studio Build Suite, Rojo, etc.) to the mobile form factor **without modifying the original plugin or `StudioDroidTouch.luau`**.

## Where add-ons live

- **Built-in add-ons:** `studio/src/main/assets/scripts/StudioDroid*.luau` (automatically copied into Studio's `Plugins/` folder as `.lua` by `install_addons()` in `studio.sh`).
- **Community / user add-ons:** drop any `.lua` or `.luau` file into either:
  - Studio's `Plugins/` folder directly (via **Plugins → Plugins Folder**), or
  - `AppData/Local/Roblox/Void/Addons/` (automatically synced into `Plugins/` on launch).

## Registration API (`_G.VoidStudioAddons`, version `1`)

Because Roblox Studio loads local plugins in arbitrary order, always queue into `_G.__sdPendingAddons` if `_G.VoidStudioAddons` has not initialized yet:

```lua
--!nocheck
if game:GetService("RunService"):IsRunning() then return end

local function cleanup()
	-- Restore any modified plugin GUIs and disconnect events here.
end

local spec = {
	id = "my-plugin-addon",          -- unique id (re-registering cleans up previous instance)
	name = "My Plugin Mobile Add-on",
	version = "1.0",

	-- Standard form-factor targeting ("phone", "tablet", "all", or { phone = true, tablet = false }).
	-- Omit (or set both true) to run on both phones and tablets.
	formFactors = { phone = true, tablet = true },

	-- CoreGui ScreenGui names (exact or substring) managed by this add-on;
	-- excluded from StudioDroidTouch's automatic UIScale.
	excludeCoreGuis = { "MyPluginGui" },

	-- Optional DockWidgetPluginGui titles/names whose scale is managed by this add-on
	-- (prevents StudioDroidTouch from applying its automatic 1.4x tablet / phone UIScale).
	excludeWidgetScale = { "MyPlugin" },

	-- Optional DockWidgetPluginGui policy:
	--   "allow"         -> allow opening even without a Plugins-ribbon tap, and keep sibling
	--                      widgets from the same add-on open together (e.g. modal over panel).
	--   "allow-noscale" -> like "allow", and also exclude the widget from StudioDroidTouch UIScale.
	--   "ignore"        -> never hide, auto-scale, or treat as the active plugin panel
	--                      (useful for empty/tooltip helper DockWidgetPluginGuis).
	--   nil             -> fall back to StudioDroidTouch's default handling.
	matchWidget = function(widget)
		if string.sub(widget.Title, 1, 8) == "MyPlugin" then
			return "allow"
		end
		return nil
	end,

	-- Called whenever mobile mode, theme, orientation, form factor, or safe insets change.
	onStateChange = function(state)
		-- state = { mobile, formFactor = "phone"|"tablet", phone, tablet, top, dp, coverUnits, landscape, theme = { ... } }
	end,

	-- Optional form-factor-specific hooks (invoked automatically for matching devices):
	onPhoneChange = function(state) end,
	onTabletChange = function(state) end,

	-- Optional enlarged invisible touch zones for tiny plugin controls:
	-- returns { { obj = GuiObject, clip = { x, y, w, h }, pad = px }, ... }
	touchTargets = function()
		return {}
	end,

	cleanup = cleanup,
}

if _G.VoidStudioAddons and _G.VoidStudioAddons.register then
	_G.VoidStudioAddons.register(spec)
else
	_G.__sdPendingAddons = _G.__sdPendingAddons or {}
	table.insert(_G.__sdPendingAddons, spec)
end
if plugin then
	plugin.Unloading:Connect(cleanup)
end
```

## Helper methods on `_G.VoidStudioAddons`

| Method | Description |
|---|---|
| `register(spec)` | Registers (or hot-replaces) an add-on; returns an `unregister()` function. |
| `unregister(id)` | Unregisters an add-on and invokes its `cleanup()`. |
| `list()` | Returns `{ { id, name, version, formFactors, active }, ... }` for all registered add-ons. |
| `getState()` | Returns the current mobile state table (`_G.__sdMobile`). |
| `getFormFactor()` | Returns `"tablet"` or `"phone"`. |
| `isTablet()` | Returns `true` when running on a tablet form factor. |
| `isPhone()` | Returns `true` when running on a phone form factor. |
| `matchesFormFactor(target)` | Returns `true` if `"phone"`, `"tablet"`, `"all"`, or a spec table matches the current device. |
| `markUiTap()` | Marks a touch as consumed by plugin UI so the 3D camera/selection ignores it. |
| `notifyLayout()` | Notifies Void Studio that plugin overlay bounds changed. |
| `allowWidgets(seconds?)` | Opens a temporary window (default 30 s) allowing `DockWidgetPluginGui`s to appear. |
| `showWidget(widget, ownerId?)` | Floats and presents a `DockWidgetPluginGui` over the 3D viewport. |
| `closeWidget(widget)` | Cleanly disables a `DockWidgetPluginGui`. |
| `showMenu(...)` | Opens Void Studio's native mobile popup menu. |

## Shipped add-ons

- `StudioDroidAnimators.luau` (`id = "animators"`) — Moon Animator 2 & Eclipse Animator docked timeline and right-edge transport bar.
- `StudioDroidSBS.luau` (`id = "sbs"`) — Studio Build Suite scaled toolbar, collapse pill, and scroll buttons.
- `StudioDroidRojo.luau` (`id = "rojo"`) — Rojo v7 multi-widget `DockWidgetPluginGui` handling (ignores Roact UUID helper widgets, keeps the sync-confirmation modal alive alongside `Rojo <ver>`, and allows opening from Rojo's in-viewport Connect toast).
