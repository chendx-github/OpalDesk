package io.github.lengsukq.opaldesk.prefs

import android.content.Context
import android.content.SharedPreferences
import io.github.lengsukq.opaldesk.compositor.DockAppearancePolicy
import io.github.lengsukq.opaldesk.external.CustomResolutionPolicy
import io.github.lengsukq.opaldesk.external.CustomResolutionSpec
import io.github.lengsukq.opaldesk.input.InputBindingCodec
import io.github.lengsukq.opaldesk.input.InputBindingRule
import io.github.lengsukq.opaldesk.input.SwitcherChord
import io.github.lengsukq.opaldesk.input.SwitcherChordCodec
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutCatalog
import io.github.lengsukq.opaldesk.ui.WorkstationShortcutId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Display, appearance, dock, trackpad/mouse input, keyboard shortcuts,
 * custom resolution, DeX IME, and Spotlight recents preference backing store.
 */
internal object DisplayAndInputPrefs {
    private const val KEY_AUTO_ENTER_DEX = "auto_enter_dex_on_launch_v1"
    private const val KEY_AUTO_EXT_DISPLAY = "auto_project_ext_display"
    private const val KEY_AUTO_SHOW_PHONE_TRACKPAD = "auto_show_phone_trackpad_on_external"
    private const val KEY_EXTERNAL_PROJECTION_MODE = "external_projection_mode_v1"
    private const val KEY_EXTERNAL_ROTATION_DEGREES = "external_wired_rotation_degrees_v1"
    private const val KEY_EXTERNAL_OVERSCAN_PCT = "external_overscan_pct_v1"
    private const val KEY_DESKTOP_SHORTCUTS = "desktop_shortcut_pkgs"
    private const val KEY_DOCK_PINNED = "dock_pinned_pkgs_v2"
    private const val KEY_WALLPAPER_PRESET = "desktop_wallpaper_preset"
    private const val KEY_CUSTOM_WALLPAPER_PATH = "custom_wallpaper_path"
    private const val KEY_EXTERNAL_UI_SCALE = "external_ui_scale"
    private const val KEY_TRACKPAD_SENSITIVITY = "trackpad_sensitivity"
    private const val KEY_THEME_MODE = "appearance_theme_mode"
    private const val KEY_MOUSE_TARGET = "physical_mouse_target"
    private const val KEY_WIRED_STABILITY_COMPAT = "wired_stability_compat_v1"
    private const val KEY_DOCK_VISIBLE = "dock_visible_v1"
    private const val KEY_TOP_BAR_VISIBLE = "top_bar_visible_v1"
    private const val KEY_DOCK_OPACITY = "dock_opacity_v1"
    private const val KEY_DOCK_SCALE = "dock_scale_v1"
    private const val KEY_GLOBAL_SHORTCUTS_ENABLED = "global_shortcuts_enabled_v1"
    private const val KEY_DISABLED_SHORTCUT_IDS = "disabled_shortcut_ids_v1"
    private const val KEY_KEY_MAPPING_TO_APP = "key_mapping_to_app_v1"
    private const val KEY_KEY_MAPPING_DOUBLE_TAP_MS = "key_mapping_double_tap_ms_v1"

    // Two Esc presses further apart than this are unrelated; the default comes from the hatch itself.
    private val KEY_MAPPING_DOUBLE_TAP_DEFAULT_MS =
        io.github.lengsukq.opaldesk.input.KeyMappingEscapeHatch.DEFAULT_DOUBLE_TAP_MS.toInt()
    private const val KEY_MAPPING_DOUBLE_TAP_MIN_MS = 200
    private const val KEY_MAPPING_DOUBLE_TAP_MAX_MS = 1500
    private const val KEY_SHOW_DESKTOP_GUIDE_ICON = "show_desktop_guide_icon_v1"
    private const val KEY_SWAP_WINDOW_HEADER_BUTTONS = "swap_window_header_buttons_v1"
    private const val KEY_CTRL_WHEEL_PINCH_ENABLED = "ctrl_wheel_pinch_enabled_v1"
    private const val KEY_EVDEV_GLOBAL_HOTKEY = "evdev_global_hotkey_enabled_v1"
    /** The recorded window-switcher chord, `"<modsMask>|<evdevKeyCode>"`; absent = shipped default. */
    private const val KEY_SWITCHER_CHORD = "switcher_chord_v1"
    /** "Keep windows in the background" (default on): see [io.github.lengsukq.opaldesk.service.DesktopKeepAlivePolicy]. */
    private const val KEY_DESKTOP_KEEP_ALIVE = "desktop_keep_alive_enabled_v1"
    /** "Suspend windows while the desktop is hidden" (default off): see [io.github.lengsukq.opaldesk.compositor.HostBackgroundPolicy]. */
    private const val KEY_SUSPEND_WHEN_HIDDEN = "suspend_windows_when_hidden_v1"
    private const val KEY_CUSTOM_RES_PRESETS = "custom_resolution_presets_v1"
    private const val KEY_DEX_IME_DISPLAY_MODE = "dex_ime_display_mode_v1"
    private const val KEY_DEX_LOCKED_IME_ID = "dex_locked_ime_id_v1"
    private const val KEY_MUTE_HOST_IME_ON_CAST = "mute_host_ime_on_cast_v1"
    private const val KEY_HARD_KBD_SOFT_IME_MODE = "hard_kbd_soft_ime_mode_v1"
    private const val KEY_AUTO_BRIDGE_IME_ON_CAST = "auto_bridge_ime_on_cast_v1"
    private const val KEY_SPOTLIGHT_RECENTS = "spotlight_recent_ids_v1"
    private const val KEY_MOUSE_SCHEME_DEFAULT = "mouse_scheme_default_v1"
    private const val KEY_MOUSE_SCHEMES_BY_APP = "mouse_schemes_by_app_v1"
    /**
     * The helper's durable copy of the unified input-binding rules (global *and* per-app), as the
     * same JSON the daemon stores. Absent = this device never had one, so a fresh connect adopts the
     * daemon's rules instead of pushing an empty list over them.
     */
    private const val KEY_INPUT_BINDINGS = "input_bindings_v2"

    private val DEFAULT_PINNED = listOf(
        "com.android.chrome",
        "com.android.vending",
        "com.android.settings",
        "com.google.android.youtube",
        "com.tencent.mm",
        "tv.danmaku.bili",
    )

    private val _themeModeFlow = MutableStateFlow(AppPrefs.THEME_LIGHT)
    val themeModeFlow: StateFlow<Int> = _themeModeFlow.asStateFlow()

    private val _wallpaperPresetFlow = MutableStateFlow(0)
    val wallpaperPresetFlow: StateFlow<Int> = _wallpaperPresetFlow.asStateFlow()

    private val _trackpadSensitivityFlow = MutableStateFlow(AppPrefs.DEFAULT_TRACKPAD_SENSITIVITY)
    val trackpadSensitivityFlow: StateFlow<Float> = _trackpadSensitivityFlow.asStateFlow()

    private val _externalUiScaleFlow = MutableStateFlow(1.25f)
    val externalUiScaleFlow: StateFlow<Float> = _externalUiScaleFlow.asStateFlow()

    private val _mouseTargetFlow = MutableStateFlow(AppPrefs.MOUSE_TARGET_EXTERNAL)
    val mouseTargetFlow: StateFlow<Int> = _mouseTargetFlow.asStateFlow()
    private val _wiredStabilityCompatibilityFlow = MutableStateFlow(false)
    val wiredStabilityCompatibilityFlow: StateFlow<Boolean> = _wiredStabilityCompatibilityFlow.asStateFlow()

    fun setWiredStabilityCompatibility(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_WIRED_STABILITY_COMPAT, enabled)?.apply()
        _wiredStabilityCompatibilityFlow.value = enabled
    }

    private val _desktopShortcutsFlow = MutableStateFlow(DEFAULT_PINNED)
    val desktopShortcutsFlow: StateFlow<List<String>> = _desktopShortcutsFlow.asStateFlow()

    private val _dockPinnedFlow = MutableStateFlow(DEFAULT_PINNED.distinct())
    val dockPinnedFlow: StateFlow<List<String>> = _dockPinnedFlow.asStateFlow()

    private val _customWallpaperPathFlow = MutableStateFlow("")
    val customWallpaperPathFlow: StateFlow<String> = _customWallpaperPathFlow.asStateFlow()

    private val _autoShowPhoneTrackpadFlow = MutableStateFlow(true)
    val autoShowPhoneTrackpadFlow: StateFlow<Boolean> = _autoShowPhoneTrackpadFlow.asStateFlow()

    private val _autoEnterDexFlow = MutableStateFlow(false)
    val autoEnterDexFlow: StateFlow<Boolean> = _autoEnterDexFlow.asStateFlow()

    private val _externalProjectionModeFlow = MutableStateFlow(AppPrefs.PROJECTION_MODE_AUTO)
    val externalProjectionModeFlow: StateFlow<Int> = _externalProjectionModeFlow.asStateFlow()
    private val _externalRotationDegreesFlow = MutableStateFlow(0)
    val externalRotationDegreesFlow: StateFlow<Int> = _externalRotationDegreesFlow.asStateFlow()

    private val _externalOverscanPctFlow = MutableStateFlow(AppPrefs.DEFAULT_OVERSCAN_PCT)
    val externalOverscanPctFlow: StateFlow<Float> = _externalOverscanPctFlow.asStateFlow()

    private val _dockVisibleFlow = MutableStateFlow(true)
    val dockVisibleFlow: StateFlow<Boolean> = _dockVisibleFlow.asStateFlow()

    private val _topBarVisibleFlow = MutableStateFlow(false)
    val topBarVisibleFlow: StateFlow<Boolean> = _topBarVisibleFlow.asStateFlow()

    private val _dockOpacityFlow = MutableStateFlow(DockAppearancePolicy.DEFAULT_OPACITY)
    val dockOpacityFlow: StateFlow<Float> = _dockOpacityFlow.asStateFlow()

    private val _dockScaleFlow = MutableStateFlow(DockAppearancePolicy.DEFAULT_SCALE)
    val dockScaleFlow: StateFlow<Float> = _dockScaleFlow.asStateFlow()

    private val _globalShortcutsEnabledFlow = MutableStateFlow(true)
    val globalShortcutsEnabledFlow: StateFlow<Boolean> = _globalShortcutsEnabledFlow.asStateFlow()

    private val _disabledShortcutIdsFlow = MutableStateFlow<Set<String>>(emptySet())
    val disabledShortcutIdsFlow: StateFlow<Set<String>> = _disabledShortcutIdsFlow.asStateFlow()

    // Off by default: the keyboard keeps the shipped desktop shortcut behaviour until the user opts
    // into "keys belong to the app". Mapping on makes Win/Alt+Tab unreachable from the desktop, so
    // it must never be a silent upgrade-time change. See AppPrefs.setKeyMappingToAppEnabled.
    private val _keyMappingToAppEnabledFlow = MutableStateFlow(false)
    val keyMappingToAppEnabledFlow: StateFlow<Boolean> = _keyMappingToAppEnabledFlow.asStateFlow()

    // Two Esc presses further apart than this are unrelated; see KeyMappingEscapeHatch.
    private val _keyMappingDoubleTapMsFlow = MutableStateFlow(KEY_MAPPING_DOUBLE_TAP_DEFAULT_MS.toLong())
    val keyMappingDoubleTapMsFlow: StateFlow<Long> = _keyMappingDoubleTapMsFlow.asStateFlow()

    private val _showDesktopGuideIconFlow = MutableStateFlow(true)
    val showDesktopGuideIconFlow: StateFlow<Boolean> = _showDesktopGuideIconFlow.asStateFlow()

    private val _swapWindowHeaderButtonsFlow = MutableStateFlow(false)
    val swapWindowHeaderButtonsFlow: StateFlow<Boolean> = _swapWindowHeaderButtonsFlow.asStateFlow()

    // Off by default: Ctrl + wheel keeps scrolling every window exactly as before until the user
    // opts into translating it into a synthesized two-finger pinch.
    private val _ctrlWheelPinchEnabledFlow = MutableStateFlow(false)
    val ctrlWheelPinchEnabledFlow: StateFlow<Boolean> = _ctrlWheelPinchEnabledFlow.asStateFlow()

    // On by default: the daemon already reads evdev as uid=2000 for the Display 0 wake monitor, and
    // without this side-channel Ctrl+Alt+Q is blind whenever a guest window owns keyboard focus.
    // The settings switch turns it off; "off" then behaves exactly like the builds without it.
    private val _desktopKeepAliveEnabledFlow = MutableStateFlow(true)
    val desktopKeepAliveEnabledFlow: StateFlow<Boolean> = _desktopKeepAliveEnabledFlow.asStateFlow()

    fun setDesktopKeepAliveEnabled(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_DESKTOP_KEEP_ALIVE, enabled)?.apply()
        _desktopKeepAliveEnabledFlow.value = enabled
    }

    // Off by default, i.e. macdesk semantics: hiding the desktop changes no window state, releases no
    // VirtualDisplay and holds the pool's soft reclaim, so a hosted video or game keeps running. Turning it
    // on restores the pre-fix behavior (minimize + 45s minimized-display release + pressure hibernation),
    // which is a real cost saving and a real pause.
    private val _suspendWhenHiddenFlow = MutableStateFlow(false)
    val suspendWhenHiddenFlow: StateFlow<Boolean> = _suspendWhenHiddenFlow.asStateFlow()

    fun setSuspendWhenHidden(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_SUSPEND_WHEN_HIDDEN, enabled)?.apply()
        _suspendWhenHiddenFlow.value = enabled
    }

    private val _evdevGlobalHotkeyEnabledFlow = MutableStateFlow(true)
    val evdevGlobalHotkeyEnabledFlow: StateFlow<Boolean> = _evdevGlobalHotkeyEnabledFlow.asStateFlow()

    // The window-switcher chord the user recorded, stored as `"<modsMask>|<evdevKeyCode>"`. The flow
    // holds the same string so the settings page and the host key gate read one value; the default is
    // the shipped `Win + ` `, which is also the daemon's `win_grave` alias.
    private val _switcherChordFlow =
        MutableStateFlow(SwitcherChordCodec.format(SwitcherChord.DEFAULT))
    val switcherChordFlow: StateFlow<String> = _switcherChordFlow.asStateFlow()

    private val _customResolutionPresetsFlow = MutableStateFlow<List<CustomResolutionSpec>>(emptyList())
    val customResolutionPresetsFlow: StateFlow<List<CustomResolutionSpec>> = _customResolutionPresetsFlow.asStateFlow()

    private val _dexImeDisplayModeFlow = MutableStateFlow(BridgeProtocol.DexImeDisplayMode.AUTO)
    val dexImeDisplayModeFlow: StateFlow<Int> = _dexImeDisplayModeFlow.asStateFlow()

    private val _dexLockedImeIdFlow = MutableStateFlow("")
    val dexLockedImeIdFlow: StateFlow<String> = _dexLockedImeIdFlow.asStateFlow()

    private val _muteHostImeOnCastFlow = MutableStateFlow(false)
    val muteHostImeOnCastFlow: StateFlow<Boolean> = _muteHostImeOnCastFlow.asStateFlow()

    private val _hardKbdSoftImeModeFlow = MutableStateFlow(BridgeProtocol.HardKbdSoftIme.SYSTEM)
    val hardKbdSoftImeModeFlow: StateFlow<Int> = _hardKbdSoftImeModeFlow.asStateFlow()

    private val _autoBridgeImeOnCastFlow = MutableStateFlow(true)
    val autoBridgeImeOnCastFlow: StateFlow<Boolean> = _autoBridgeImeOnCastFlow.asStateFlow()

    private val _spotlightRecentsFlow = MutableStateFlow<List<String>>(emptyList())
    val spotlightRecentsFlow: StateFlow<List<String>> = _spotlightRecentsFlow.asStateFlow()

    // Real mouse by default, matching the reference implementation: a physical mouse drag must reach
    // the app as a mouse drag. Apps that need finger semantics override it per app (scrcpy touch) or
    // globally from the input settings page.
    private val _mouseSchemeDefaultFlow = MutableStateFlow(BridgeProtocol.MouseScheme.REAL_MOUSE)
    val mouseSchemeDefaultFlow: StateFlow<Int> = _mouseSchemeDefaultFlow.asStateFlow()

    private val _appMouseSchemesFlow = MutableStateFlow<Map<String, Int>>(emptyMap())
    val appMouseSchemesFlow: StateFlow<Map<String, Int>> = _appMouseSchemesFlow.asStateFlow()

    private val _inputBindingsLocalFlow = MutableStateFlow<List<InputBindingRule>?>(null)
    /** The helper's durable rule copy; `null` until this device has ever saved (or adopted) one. */
    val inputBindingsLocalFlow: StateFlow<List<InputBindingRule>?> = _inputBindingsLocalFlow.asStateFlow()

    fun hydrate(p: SharedPreferences) {
        _wiredStabilityCompatibilityFlow.value = p.getBoolean(KEY_WIRED_STABILITY_COMPAT, false)
        _themeModeFlow.value = p.getInt(KEY_THEME_MODE, AppPrefs.THEME_LIGHT)
            .coerceIn(AppPrefs.THEME_LIGHT, AppPrefs.THEME_DARK)
        _wallpaperPresetFlow.value = p.getInt(KEY_WALLPAPER_PRESET, 0).coerceIn(0, 3)
        _customWallpaperPathFlow.value = p.getString(KEY_CUSTOM_WALLPAPER_PATH, "").orEmpty()
        _trackpadSensitivityFlow.value = p.getFloat(KEY_TRACKPAD_SENSITIVITY, AppPrefs.DEFAULT_TRACKPAD_SENSITIVITY)
            .coerceIn(AppPrefs.MIN_TRACKPAD_SENSITIVITY, AppPrefs.MAX_TRACKPAD_SENSITIVITY)
        _externalUiScaleFlow.value = DesktopScalePolicy.sanitize(p.getFloat(KEY_EXTERNAL_UI_SCALE, 1.25f), external = true)
        _mouseTargetFlow.value = p.getInt(KEY_MOUSE_TARGET, AppPrefs.MOUSE_TARGET_EXTERNAL)
            .coerceIn(AppPrefs.MOUSE_TARGET_LOCAL, AppPrefs.MOUSE_TARGET_EXTERNAL)
        _desktopShortcutsFlow.value = loadPkgList(p, KEY_DESKTOP_SHORTCUTS)
        _dockPinnedFlow.value = loadPkgList(p, KEY_DOCK_PINNED)
        _autoShowPhoneTrackpadFlow.value = p.getBoolean(KEY_AUTO_SHOW_PHONE_TRACKPAD, true)
        _autoEnterDexFlow.value = p.getBoolean(KEY_AUTO_ENTER_DEX, false)
        _externalProjectionModeFlow.value = p.getInt(KEY_EXTERNAL_PROJECTION_MODE, AppPrefs.PROJECTION_MODE_AUTO)
            .coerceIn(AppPrefs.PROJECTION_MODE_AUTO, AppPrefs.PROJECTION_MODE_PRESENTATION)
        _externalRotationDegreesFlow.value = io.github.lengsukq.opaldesk.external.WiredRotationPolicy.sanitize(
            p.getInt(KEY_EXTERNAL_ROTATION_DEGREES, 0),
        )
        _externalOverscanPctFlow.value = p.getFloat(KEY_EXTERNAL_OVERSCAN_PCT, AppPrefs.DEFAULT_OVERSCAN_PCT)
            .coerceIn(AppPrefs.MIN_OVERSCAN_PCT, AppPrefs.MAX_OVERSCAN_PCT)
        _dockVisibleFlow.value = p.getBoolean(KEY_DOCK_VISIBLE, true)
        _topBarVisibleFlow.value = p.getBoolean(KEY_TOP_BAR_VISIBLE, false)
        _dockOpacityFlow.value = DockAppearancePolicy.clampOpacity(
            p.getFloat(KEY_DOCK_OPACITY, DockAppearancePolicy.DEFAULT_OPACITY),
        )
        _dockScaleFlow.value = DockAppearancePolicy.clampScale(
            p.getFloat(KEY_DOCK_SCALE, DockAppearancePolicy.DEFAULT_SCALE),
        )
        _globalShortcutsEnabledFlow.value = p.getBoolean(KEY_GLOBAL_SHORTCUTS_ENABLED, true)
        _disabledShortcutIdsFlow.value = WorkstationShortcutCatalog.parseDisabledIds(
            p.getString(KEY_DISABLED_SHORTCUT_IDS, null),
        )
        _keyMappingToAppEnabledFlow.value = p.getBoolean(KEY_KEY_MAPPING_TO_APP, false)
        _keyMappingDoubleTapMsFlow.value = clampEscapeDoubleTapMs(
            p.getInt(KEY_KEY_MAPPING_DOUBLE_TAP_MS, KEY_MAPPING_DOUBLE_TAP_DEFAULT_MS),
        )
        _showDesktopGuideIconFlow.value = p.getBoolean(KEY_SHOW_DESKTOP_GUIDE_ICON, true)
        _swapWindowHeaderButtonsFlow.value = p.getBoolean(KEY_SWAP_WINDOW_HEADER_BUTTONS, false)
        _ctrlWheelPinchEnabledFlow.value = p.getBoolean(KEY_CTRL_WHEEL_PINCH_ENABLED, false)
        _evdevGlobalHotkeyEnabledFlow.value = p.getBoolean(KEY_EVDEV_GLOBAL_HOTKEY, true)
        _switcherChordFlow.value = SwitcherChordCodec.format(
            SwitcherChordCodec.parse(p.getString(KEY_SWITCHER_CHORD, null)),
        )
        _desktopKeepAliveEnabledFlow.value = p.getBoolean(KEY_DESKTOP_KEEP_ALIVE, true)
        _suspendWhenHiddenFlow.value = p.getBoolean(KEY_SUSPEND_WHEN_HIDDEN, false)
        _customResolutionPresetsFlow.value = CustomResolutionPolicy.parsePresets(
            p.getString(KEY_CUSTOM_RES_PRESETS, null),
        )
        _mouseSchemeDefaultFlow.value = BridgeProtocol.MouseScheme.normalize(
            p.getInt(KEY_MOUSE_SCHEME_DEFAULT, BridgeProtocol.MouseScheme.REAL_MOUSE),
        )
        _appMouseSchemesFlow.value = parseAppMouseSchemes(p.getString(KEY_MOUSE_SCHEMES_BY_APP, null))
        _inputBindingsLocalFlow.value = parseInputBindingsStore(p.getString(KEY_INPUT_BINDINGS, null))
        // Preserve user-selected IME display location (AUTO / ALWAYS_LOCAL / FALLBACK_HOST); drop stale bridge locks.
        _dexImeDisplayModeFlow.value = p.getInt(KEY_DEX_IME_DISPLAY_MODE, BridgeProtocol.DexImeDisplayMode.AUTO)
            .coerceIn(BridgeProtocol.DexImeDisplayMode.AUTO, BridgeProtocol.DexImeDisplayMode.FALLBACK_HOST)
        val rawLocked = p.getString(KEY_DEX_LOCKED_IME_ID, "").orEmpty().trim()
        _dexLockedImeIdFlow.value =
            if (BridgeProtocol.isManagedOpalImeId(rawLocked)) "" else rawLocked
        _muteHostImeOnCastFlow.value = p.getBoolean(KEY_MUTE_HOST_IME_ON_CAST, false)
        val rawHardKbd = p.getInt(KEY_HARD_KBD_SOFT_IME_MODE, BridgeProtocol.HardKbdSoftIme.SYSTEM)
        _hardKbdSoftImeModeFlow.value = when (rawHardKbd) {
            BridgeProtocol.HardKbdSoftIme.HIDE,
            BridgeProtocol.HardKbdSoftIme.SHOW,
            -> rawHardKbd
            else -> BridgeProtocol.HardKbdSoftIme.SYSTEM
        }
        _autoBridgeImeOnCastFlow.value = p.getBoolean(KEY_AUTO_BRIDGE_IME_ON_CAST, true)
        _spotlightRecentsFlow.value = parseSpotlightRecents(p.getString(KEY_SPOTLIGHT_RECENTS, null))
    }

    private fun loadPkgList(p: SharedPreferences, key: String): List<String> {
        val raw = p.getString(key, null)
        if (raw == null) return DEFAULT_PINNED
        if (raw.isBlank()) return emptyList()
        return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    fun isAutoExternalDisplayEnabled(ctx: Context?): Boolean =
        AppPrefs.sharedPrefs(ctx)?.getBoolean(KEY_AUTO_EXT_DISPLAY, true) ?: true

    fun setAutoExternalDisplayEnabled(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_AUTO_EXT_DISPLAY, enabled)?.apply()
    }

    fun isAutoShowPhoneTrackpadEnabled(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _autoShowPhoneTrackpadFlow.value
    }

    fun setAutoShowPhoneTrackpadEnabled(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_AUTO_SHOW_PHONE_TRACKPAD, enabled)?.apply()
        _autoShowPhoneTrackpadFlow.value = enabled
    }

    fun isAutoEnterDexEnabled(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _autoEnterDexFlow.value
    }

    fun setAutoEnterDexEnabled(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_AUTO_ENTER_DEX, enabled)?.apply()
        _autoEnterDexFlow.value = enabled
    }

    fun getExternalProjectionMode(ctx: Context?): Int {
        AppPrefs.hydrateFlows(ctx)
        return (AppPrefs.sharedPrefs(ctx)?.getInt(KEY_EXTERNAL_PROJECTION_MODE, AppPrefs.PROJECTION_MODE_AUTO)
            ?: AppPrefs.PROJECTION_MODE_AUTO)
            .coerceIn(AppPrefs.PROJECTION_MODE_AUTO, AppPrefs.PROJECTION_MODE_PRESENTATION)
    }

    fun setExternalProjectionMode(ctx: Context?, mode: Int) {
        val clamped = mode.coerceIn(AppPrefs.PROJECTION_MODE_AUTO, AppPrefs.PROJECTION_MODE_PRESENTATION)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putInt(KEY_EXTERNAL_PROJECTION_MODE, clamped)?.apply()
        _externalProjectionModeFlow.value = clamped
    }

    fun setExternalRotationDegrees(ctx: Context?, degrees: Int) {
        val safe = io.github.lengsukq.opaldesk.external.WiredRotationPolicy.sanitize(degrees)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putInt(KEY_EXTERNAL_ROTATION_DEGREES, safe)?.apply()
        _externalRotationDegreesFlow.value = safe
    }

    fun getExternalOverscanPct(ctx: Context?): Float {
        AppPrefs.hydrateFlows(ctx)
        return (AppPrefs.sharedPrefs(ctx)?.getFloat(KEY_EXTERNAL_OVERSCAN_PCT, AppPrefs.DEFAULT_OVERSCAN_PCT)
            ?: AppPrefs.DEFAULT_OVERSCAN_PCT)
            .coerceIn(AppPrefs.MIN_OVERSCAN_PCT, AppPrefs.MAX_OVERSCAN_PCT)
    }

    fun setExternalOverscanPct(ctx: Context?, pct: Float) {
        val clamped = pct.coerceIn(AppPrefs.MIN_OVERSCAN_PCT, AppPrefs.MAX_OVERSCAN_PCT)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putFloat(KEY_EXTERNAL_OVERSCAN_PCT, clamped)?.apply()
        _externalOverscanPctFlow.value = clamped
    }

    fun getDesktopShortcuts(ctx: Context?): List<String> {
        AppPrefs.hydrateFlows(ctx)
        return _desktopShortcutsFlow.value
    }

    fun toggleDesktopShortcut(ctx: Context?, pkg: String): Boolean {
        AppPrefs.hydrateFlows(ctx)
        val current = _desktopShortcutsFlow.value.toMutableList()
        val added = if (current.contains(pkg)) {
            current.remove(pkg)
            false
        } else {
            current.add(pkg)
            true
        }
        AppPrefs.sharedPrefs(ctx)?.edit()?.putString(KEY_DESKTOP_SHORTCUTS, current.joinToString(","))?.apply()
        _desktopShortcutsFlow.value = current
        return added
    }

    fun removeDesktopShortcut(ctx: Context?, pkg: String): Boolean {
        AppPrefs.hydrateFlows(ctx)
        val current = _desktopShortcutsFlow.value
        if (!current.contains(pkg)) return false
        val next = current.filterNot { it == pkg }
        AppPrefs.sharedPrefs(ctx)?.edit()?.putString(KEY_DESKTOP_SHORTCUTS, next.joinToString(","))?.apply()
        _desktopShortcutsFlow.value = next
        return true
    }

    fun getDockPinnedPackages(ctx: Context?): List<String> {
        AppPrefs.hydrateFlows(ctx)
        return _dockPinnedFlow.value
    }

    fun isDockVisible(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _dockVisibleFlow.value
    }

    fun setDockVisible(ctx: Context?, visible: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_DOCK_VISIBLE, visible)?.apply()
        _dockVisibleFlow.value = visible
    }

    fun isTopBarVisible(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _topBarVisibleFlow.value
    }

    fun setTopBarVisible(ctx: Context?, visible: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_TOP_BAR_VISIBLE, visible)?.apply()
        _topBarVisibleFlow.value = visible
    }

    fun getDockOpacity(ctx: Context?): Float {
        AppPrefs.hydrateFlows(ctx)
        return _dockOpacityFlow.value
    }

    fun setDockOpacity(ctx: Context?, opacity: Float) {
        val clamped = DockAppearancePolicy.clampOpacity(opacity)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putFloat(KEY_DOCK_OPACITY, clamped)?.apply()
        _dockOpacityFlow.value = clamped
    }

    fun getDockScale(ctx: Context?): Float {
        AppPrefs.hydrateFlows(ctx)
        return _dockScaleFlow.value
    }

    fun setDockScale(ctx: Context?, scale: Float) {
        val clamped = DockAppearancePolicy.clampScale(scale)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putFloat(KEY_DOCK_SCALE, clamped)?.apply()
        _dockScaleFlow.value = clamped
    }

    fun resetDockAppearance(ctx: Context?) {
        AppPrefs.sharedPrefs(ctx)?.edit()
            ?.putBoolean(KEY_DOCK_VISIBLE, true)
            ?.putFloat(KEY_DOCK_OPACITY, DockAppearancePolicy.DEFAULT_OPACITY)
            ?.putFloat(KEY_DOCK_SCALE, DockAppearancePolicy.DEFAULT_SCALE)
            ?.apply()
        _dockVisibleFlow.value = true
        _dockOpacityFlow.value = DockAppearancePolicy.DEFAULT_OPACITY
        _dockScaleFlow.value = DockAppearancePolicy.DEFAULT_SCALE
    }

    fun toggleDockPin(ctx: Context?, pkg: String): AppPrefs.DockPinResult {
        AppPrefs.hydrateFlows(ctx)
        val current = _dockPinnedFlow.value.toMutableList()
        if (current.contains(pkg)) {
            current.remove(pkg)
            AppPrefs.sharedPrefs(ctx)?.edit()?.putString(KEY_DOCK_PINNED, current.joinToString(","))?.apply()
            _dockPinnedFlow.value = current
            return AppPrefs.DockPinResult.REMOVED
        }
        current.add(pkg)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putString(KEY_DOCK_PINNED, current.joinToString(","))?.apply()
        _dockPinnedFlow.value = current
        return AppPrefs.DockPinResult.ADDED
    }

    fun removeDockPin(ctx: Context?, pkg: String): Boolean {
        AppPrefs.hydrateFlows(ctx)
        val current = _dockPinnedFlow.value
        if (!current.contains(pkg)) return false
        val next = current.filterNot { it == pkg }
        AppPrefs.sharedPrefs(ctx)?.edit()?.putString(KEY_DOCK_PINNED, next.joinToString(","))?.apply()
        _dockPinnedFlow.value = next
        return true
    }

    fun setCustomWallpaperPath(ctx: Context?, path: String) {
        val clean = path.trim()
        AppPrefs.sharedPrefs(ctx)?.edit()?.putString(KEY_CUSTOM_WALLPAPER_PATH, clean)?.apply()
        _customWallpaperPathFlow.value = clean
    }

    fun clearCustomWallpaper(ctx: Context?) {
        setCustomWallpaperPath(ctx, "")
    }

    fun getThemeMode(ctx: Context?): Int {
        AppPrefs.hydrateFlows(ctx)
        return (AppPrefs.sharedPrefs(ctx)?.getInt(KEY_THEME_MODE, AppPrefs.THEME_LIGHT) ?: AppPrefs.THEME_LIGHT)
            .coerceIn(AppPrefs.THEME_LIGHT, AppPrefs.THEME_DARK)
    }

    fun setThemeMode(ctx: Context?, mode: Int) {
        val clamped = mode.coerceIn(AppPrefs.THEME_LIGHT, AppPrefs.THEME_DARK)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putInt(KEY_THEME_MODE, clamped)?.apply()
        _themeModeFlow.value = clamped
    }

    fun getWallpaperPreset(ctx: Context?): Int {
        AppPrefs.hydrateFlows(ctx)
        return (AppPrefs.sharedPrefs(ctx)?.getInt(KEY_WALLPAPER_PRESET, 0) ?: 0).coerceIn(0, 3)
    }

    fun setWallpaperPreset(ctx: Context?, preset: Int) {
        val clamped = preset.coerceIn(0, 3)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putInt(KEY_WALLPAPER_PRESET, clamped)?.apply()
        _wallpaperPresetFlow.value = clamped
    }

    fun getExternalUiScale(ctx: Context?): Float {
        AppPrefs.hydrateFlows(ctx)
        return DesktopScalePolicy.sanitize(AppPrefs.sharedPrefs(ctx)?.getFloat(KEY_EXTERNAL_UI_SCALE, 1.25f) ?: 1.25f, external = true)
    }

    fun setExternalUiScale(ctx: Context?, scale: Float) {
        val clamped = DesktopScalePolicy.sanitize(scale, external = true)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putFloat(KEY_EXTERNAL_UI_SCALE, clamped)?.apply()
        _externalUiScaleFlow.value = clamped
    }

    fun getTrackpadSensitivity(ctx: Context?): Float {
        AppPrefs.hydrateFlows(ctx)
        return (AppPrefs.sharedPrefs(ctx)?.getFloat(KEY_TRACKPAD_SENSITIVITY, AppPrefs.DEFAULT_TRACKPAD_SENSITIVITY)
            ?: AppPrefs.DEFAULT_TRACKPAD_SENSITIVITY)
            .coerceIn(AppPrefs.MIN_TRACKPAD_SENSITIVITY, AppPrefs.MAX_TRACKPAD_SENSITIVITY)
    }

    fun setTrackpadSensitivity(ctx: Context?, sensitivity: Float) {
        val clamped = sensitivity.takeIf { it.isFinite() }?.coerceIn(AppPrefs.MIN_TRACKPAD_SENSITIVITY, AppPrefs.MAX_TRACKPAD_SENSITIVITY) ?: AppPrefs.DEFAULT_TRACKPAD_SENSITIVITY
        AppPrefs.sharedPrefs(ctx)?.edit()?.putFloat(KEY_TRACKPAD_SENSITIVITY, clamped)?.apply()
        _trackpadSensitivityFlow.value = clamped
    }

    fun getMouseTarget(ctx: Context?): Int {
        AppPrefs.hydrateFlows(ctx)
        return (AppPrefs.sharedPrefs(ctx)?.getInt(KEY_MOUSE_TARGET, AppPrefs.MOUSE_TARGET_EXTERNAL)
            ?: AppPrefs.MOUSE_TARGET_EXTERNAL)
            .coerceIn(AppPrefs.MOUSE_TARGET_LOCAL, AppPrefs.MOUSE_TARGET_EXTERNAL)
    }

    fun setMouseTarget(ctx: Context?, mode: Int) {
        val clamped = mode.coerceIn(AppPrefs.MOUSE_TARGET_LOCAL, AppPrefs.MOUSE_TARGET_EXTERNAL)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putInt(KEY_MOUSE_TARGET, clamped)?.apply()
        _mouseTargetFlow.value = clamped
    }

    fun isGlobalShortcutsEnabled(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _globalShortcutsEnabledFlow.value
    }

    fun setGlobalShortcutsEnabled(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_GLOBAL_SHORTCUTS_ENABLED, enabled)?.apply()
        _globalShortcutsEnabledFlow.value = enabled
    }

    fun getDisabledShortcutIds(ctx: Context?): Set<String> {
        AppPrefs.hydrateFlows(ctx)
        return _disabledShortcutIdsFlow.value
    }

    /**
     * "按键完全映射到应用": the whole keystream (chords and bare keys) belongs to the focused app, so
     * the desktop resolves no shortcut at all. The temporary `Esc`×2 desktop override lives in
     * [io.github.lengsukq.opaldesk.input.KeyMappingEscapeHatch], never in this pref.
     */
    fun isKeyMappingToAppEnabled(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _keyMappingToAppEnabledFlow.value
    }

    fun setKeyMappingToAppEnabled(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_KEY_MAPPING_TO_APP, enabled)?.apply()
        _keyMappingToAppEnabledFlow.value = enabled
    }

    fun getKeyMappingDoubleTapMs(ctx: Context?): Long {
        AppPrefs.hydrateFlows(ctx)
        return _keyMappingDoubleTapMsFlow.value
    }

    fun setKeyMappingDoubleTapMs(ctx: Context?, ms: Int) {
        val clamped = clampEscapeDoubleTapMs(ms)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putInt(KEY_KEY_MAPPING_DOUBLE_TAP_MS, clamped.toInt())?.apply()
        _keyMappingDoubleTapMsFlow.value = clamped
    }

    private fun clampEscapeDoubleTapMs(ms: Int): Long =
        ms.coerceIn(KEY_MAPPING_DOUBLE_TAP_MIN_MS, KEY_MAPPING_DOUBLE_TAP_MAX_MS).toLong()

    fun setShortcutEnabled(ctx: Context?, shortcutId: WorkstationShortcutId, enabled: Boolean) {
        AppPrefs.hydrateFlows(ctx)
        val next = _disabledShortcutIdsFlow.value.toMutableSet()
        if (enabled) {
            next.remove(shortcutId.prefKey)
        } else {
            next.add(shortcutId.prefKey)
        }
        val serialized = WorkstationShortcutCatalog.serializeDisabledIds(next)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putString(KEY_DISABLED_SHORTCUT_IDS, serialized)?.apply()
        _disabledShortcutIdsFlow.value = next
    }

    fun resetKeyboardShortcuts(ctx: Context?) {
        AppPrefs.sharedPrefs(ctx)?.edit()
            ?.putBoolean(KEY_GLOBAL_SHORTCUTS_ENABLED, true)
            ?.remove(KEY_DISABLED_SHORTCUT_IDS)
            ?.apply()
        _globalShortcutsEnabledFlow.value = true
        _disabledShortcutIdsFlow.value = emptySet()
    }

    fun isDesktopGuideIconVisible(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _showDesktopGuideIconFlow.value
    }

    fun setDesktopGuideIconVisible(ctx: Context?, visible: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_SHOW_DESKTOP_GUIDE_ICON, visible)?.apply()
        _showDesktopGuideIconFlow.value = visible
    }

    fun isSwapWindowHeaderButtonsEnabled(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _swapWindowHeaderButtonsFlow.value
    }

    fun setSwapWindowHeaderButtons(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_SWAP_WINDOW_HEADER_BUTTONS, enabled)?.apply()
        _swapWindowHeaderButtonsFlow.value = enabled
    }

    fun isCtrlWheelPinchEnabled(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _ctrlWheelPinchEnabledFlow.value
    }

    fun setCtrlWheelPinchEnabled(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_CTRL_WHEEL_PINCH_ENABLED, enabled)?.apply()
        _ctrlWheelPinchEnabledFlow.value = enabled
    }

    fun isEvdevGlobalHotkeyEnabled(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _evdevGlobalHotkeyEnabledFlow.value
    }

    fun setEvdevGlobalHotkeyEnabled(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_EVDEV_GLOBAL_HOTKEY, enabled)?.apply()
        _evdevGlobalHotkeyEnabledFlow.value = enabled
    }

    fun getSwitcherChord(ctx: Context?): SwitcherChord {
        AppPrefs.hydrateFlows(ctx)
        return SwitcherChordCodec.parse(_switcherChordFlow.value)
    }

    /**
     * Stores one recorded chord. An unrunnable chord is refused by [SwitcherChordCodec.parse] and
     * reads back as the shipped default, so a bad write can never leave the switcher without a chord.
     */
    fun setSwitcherChord(ctx: Context?, chord: SwitcherChord) {
        val encoded = SwitcherChordCodec.format(if (chord.isRunnable) chord else SwitcherChord.DEFAULT)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putString(KEY_SWITCHER_CHORD, encoded)?.apply()
        _switcherChordFlow.value = encoded
    }

    /** Back to `Win + ` ` while keeping every built-in alias usable. */
    fun resetSwitcherChord(ctx: Context?) = setSwitcherChord(ctx, SwitcherChord.DEFAULT)

    fun getCustomResolutionPresets(ctx: Context?): List<CustomResolutionSpec> {
        AppPrefs.hydrateFlows(ctx)
        return _customResolutionPresetsFlow.value
    }

    fun addCustomResolutionPreset(ctx: Context?, spec: CustomResolutionSpec) {
        AppPrefs.hydrateFlows(ctx)
        val updated = CustomResolutionPolicy.upsertPreset(_customResolutionPresetsFlow.value, spec)
        AppPrefs.sharedPrefs(ctx)?.edit()
            ?.putString(KEY_CUSTOM_RES_PRESETS, CustomResolutionPolicy.serializePresets(updated))
            ?.apply()
        _customResolutionPresetsFlow.value = updated
    }

    fun removeCustomResolutionPreset(ctx: Context?, key: String) {
        AppPrefs.hydrateFlows(ctx)
        val updated = CustomResolutionPolicy.removePreset(_customResolutionPresetsFlow.value, key)
        AppPrefs.sharedPrefs(ctx)?.edit()
            ?.putString(KEY_CUSTOM_RES_PRESETS, CustomResolutionPolicy.serializePresets(updated))
            ?.apply()
        _customResolutionPresetsFlow.value = updated
    }

    fun getDexImeDisplayMode(ctx: Context?): Int {
        AppPrefs.hydrateFlows(ctx)
        return _dexImeDisplayModeFlow.value
    }

    fun setDexImeDisplayMode(ctx: Context?, mode: Int) {
        val clamped = mode.coerceIn(
            BridgeProtocol.DexImeDisplayMode.AUTO,
            BridgeProtocol.DexImeDisplayMode.FALLBACK_HOST,
        )
        AppPrefs.sharedPrefs(ctx)?.edit()?.putInt(KEY_DEX_IME_DISPLAY_MODE, clamped)?.apply()
        _dexImeDisplayModeFlow.value = clamped
    }

    fun getDexLockedImeId(ctx: Context?): String {
        AppPrefs.hydrateFlows(ctx)
        return _dexLockedImeIdFlow.value
    }

    fun setDexLockedImeId(ctx: Context?, imeId: String) {
        val raw = imeId.trim()
        val clean = if (BridgeProtocol.isManagedOpalImeId(raw)) "" else raw
        AppPrefs.sharedPrefs(ctx)?.edit()?.putString(KEY_DEX_LOCKED_IME_ID, clean)?.apply()
        _dexLockedImeIdFlow.value = clean
    }

    fun isMuteHostImeOnCastEnabled(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _muteHostImeOnCastFlow.value
    }

    fun setMuteHostImeOnCastEnabled(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_MUTE_HOST_IME_ON_CAST, enabled)?.apply()
        _muteHostImeOnCastFlow.value = enabled
    }

    fun getHardKbdSoftImeMode(ctx: Context?): Int {
        AppPrefs.hydrateFlows(ctx)
        return _hardKbdSoftImeModeFlow.value
    }

    fun setHardKbdSoftImeMode(ctx: Context?, mode: Int) {
        val clamped = when (mode) {
            BridgeProtocol.HardKbdSoftIme.HIDE,
            BridgeProtocol.HardKbdSoftIme.SHOW,
            -> mode
            else -> BridgeProtocol.HardKbdSoftIme.SYSTEM
        }
        AppPrefs.sharedPrefs(ctx)?.edit()?.putInt(KEY_HARD_KBD_SOFT_IME_MODE, clamped)?.apply()
        _hardKbdSoftImeModeFlow.value = clamped
    }

    fun isAutoBridgeImeOnCastEnabled(ctx: Context?): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _autoBridgeImeOnCastFlow.value
    }

    fun setAutoBridgeImeOnCastEnabled(ctx: Context?, enabled: Boolean) {
        AppPrefs.sharedPrefs(ctx)?.edit()?.putBoolean(KEY_AUTO_BRIDGE_IME_ON_CAST, enabled)?.apply()
        _autoBridgeImeOnCastFlow.value = enabled
    }

    /**
     * Global default mouse semantics. `REAL_MOUSE` unless the user changed it on the input page.
     */
    fun getMouseSchemeDefault(ctx: Context?): Int {
        AppPrefs.hydrateFlows(ctx)
        return _mouseSchemeDefaultFlow.value
    }

    fun setMouseSchemeDefault(ctx: Context?, scheme: Int) {
        val normalized = BridgeProtocol.MouseScheme.normalize(scheme)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putInt(KEY_MOUSE_SCHEME_DEFAULT, normalized)?.apply()
        _mouseSchemeDefaultFlow.value = normalized
    }

    /**
     * Mouse semantics of one app: the per-app override, else the global default.
     *
     * <p>Only what the user explicitly set is stored, so changing the global default keeps dragging
     * every app that never got an override along with it.
     */
    fun mouseSchemeForApp(ctx: Context?, pkg: String): Int {
        AppPrefs.hydrateFlows(ctx)
        return _appMouseSchemesFlow.value[pkg] ?: _mouseSchemeDefaultFlow.value
    }

    fun hasAppMouseScheme(ctx: Context?, pkg: String): Boolean {
        AppPrefs.hydrateFlows(ctx)
        return _appMouseSchemesFlow.value.containsKey(pkg)
    }

    fun setAppMouseScheme(ctx: Context?, pkg: String, scheme: Int) {
        if (pkg.isBlank()) return
        // Hydrate first: writing back an unhydrated (empty) map would drop every other override.
        AppPrefs.hydrateFlows(ctx)
        val normalized = BridgeProtocol.MouseScheme.normalize(scheme)
        val updated = _appMouseSchemesFlow.value.toMutableMap().apply { put(pkg, normalized) }
        AppPrefs.sharedPrefs(ctx)?.edit()
            ?.putString(KEY_MOUSE_SCHEMES_BY_APP, formatAppMouseSchemes(updated))
            ?.apply()
        _appMouseSchemesFlow.value = updated
    }

    /** Drops one app's override so it follows the global default again. */
    fun clearAppMouseScheme(ctx: Context?, pkg: String) {
        if (pkg.isBlank()) return
        AppPrefs.hydrateFlows(ctx)
        val updated = _appMouseSchemesFlow.value.toMutableMap().apply { remove(pkg) }
        AppPrefs.sharedPrefs(ctx)?.edit()
            ?.putString(KEY_MOUSE_SCHEMES_BY_APP, formatAppMouseSchemes(updated))
            ?.apply()
        _appMouseSchemesFlow.value = updated
    }

    /** Wire payload for [BridgeProtocol.Tx.SET_MOUSE_SCHEME] `REPLACE_ALL` (`pkg=wire` lines). */
    fun formatAppMouseSchemesForDaemon(ctx: Context?): String {
        AppPrefs.hydrateFlows(ctx)
        return formatAppMouseSchemes(_appMouseSchemesFlow.value)
    }

    fun formatAppMouseSchemes(schemes: Map<String, Int>): String =
        schemes.entries
            .filter { it.key.isNotBlank() }
            .sortedBy { it.key }
            .joinToString("\n") { "${it.key}=${BridgeProtocol.MouseScheme.normalize(it.value)}" }

    /**
     * The helper's durable copy of the unified input-binding rules, or `null` when this device has
     * none yet. A copy survives APK reinstall because `SharedPreferences` outlives the install.
     */
    fun inputBindingsLocal(ctx: Context?): List<InputBindingRule>? {
        AppPrefs.hydrateFlows(ctx)
        return _inputBindingsLocalFlow.value
    }

    /** Stores the full rule list locally; the daemon copy is only ever a push target. */
    fun setInputBindingsLocal(ctx: Context?, rules: List<InputBindingRule>) {
        val encoded = formatInputBindingsStore(rules)
        AppPrefs.sharedPrefs(ctx)?.edit()?.putString(KEY_INPUT_BINDINGS, encoded)?.apply()
        _inputBindingsLocalFlow.value = parseInputBindingsStore(encoded)
    }

    fun formatInputBindingsStore(rules: List<InputBindingRule>): String = InputBindingCodec.encodeRules(rules)

    fun parseInputBindingsStore(raw: String?): List<InputBindingRule>? {
        if (raw.isNullOrBlank()) return null
        return InputBindingCodec.decodeRules(raw)
    }

    fun parseAppMouseSchemes(raw: String?): Map<String, Int> {
        if (raw.isNullOrBlank()) return emptyMap()
        val parsed = LinkedHashMap<String, Int>()
        for (line in raw.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val sep = trimmed.indexOf('=')
            if (sep <= 0 || sep == trimmed.length - 1) continue
            val pkg = trimmed.substring(0, sep).trim()
            val wire = trimmed.substring(sep + 1).trim().toIntOrNull() ?: continue
            if (pkg.isEmpty()) continue
            parsed[pkg] = BridgeProtocol.MouseScheme.normalize(wire)
        }
        return parsed
    }

    fun getSpotlightRecents(ctx: Context?): List<String> {
        AppPrefs.hydrateFlows(ctx)
        return _spotlightRecentsFlow.value
    }

    fun recordSpotlightRecent(ctx: Context?, itemId: String): List<String> {
        AppPrefs.hydrateFlows(ctx)
        val updated = updateSpotlightRecents(_spotlightRecentsFlow.value, itemId, AppPrefs.MAX_SPOTLIGHT_RECENTS)
        _spotlightRecentsFlow.value = updated
        AppPrefs.sharedPrefs(ctx)?.edit()?.putString(KEY_SPOTLIGHT_RECENTS, updated.joinToString(","))?.apply()
        return updated
    }

    fun parseSpotlightRecents(raw: String?, maxSize: Int = AppPrefs.MAX_SPOTLIGHT_RECENTS): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',')
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(maxSize.coerceAtLeast(1))
            .toList()
    }

    fun updateSpotlightRecents(
        existing: List<String>,
        itemId: String,
        maxSize: Int = AppPrefs.MAX_SPOTLIGHT_RECENTS,
    ): List<String> {
        val clean = itemId.trim()
        if (clean.isEmpty()) return existing.take(maxSize.coerceAtLeast(1))
        val out = ArrayList<String>(maxSize.coerceAtLeast(1))
        out.add(clean)
        for (id in existing) {
            val t = id.trim()
            if (t.isNotEmpty() && t != clean && out.size < maxSize) {
                out.add(t)
            }
        }
        return out
    }
}
