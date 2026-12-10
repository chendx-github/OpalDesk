package io.github.lengsukq.opaldesk.prefs

import android.content.Context
import io.github.lengsukq.opaldesk.external.CustomResolutionPolicy
import io.github.lengsukq.opaldesk.external.CustomResolutionSpec
import io.github.lengsukq.opaldesk.protocol.BridgeProtocol
import io.github.lengsukq.opaldesk.protocol.CompositorScene
import io.github.lengsukq.opaldesk.widgets.DesktopWidgetStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.LinkedHashSet
import java.util.Locale

/**
 * User-pinned display dimensions for one application. The two dimensions are independent: [width] x
 * [height] is the VirtualDisplay pixel size the user typed (only pinned while that app's "lock
 * resolution" switch is on) and [dpi] is its density, which applies whether the window is locked or
 * not. {@code 0} means "follow the window/profile" for that dimension only, so setting one never
 * rewrites the other.
 */
data class AppDisplayOverride(
    val width: Int = 0,
    val height: Int = 0,
    val dpi: Int = 0,
) {
    val hasPixels: Boolean get() = width > 0 && height > 0
    val hasDpi: Boolean get() = dpi > 0
    val isEmpty: Boolean get() = !hasPixels && !hasDpi

    /** {@code W,H,DPI} for the daemon, with an empty field for an absent dimension ({@code ,,480}). */
    fun toDaemonValue(): String =
        "${if (hasPixels) width else ""},${if (hasPixels) height else ""},${if (hasDpi) dpi else ""}"

    companion object {
        /** Parses [toDaemonValue]; returns {@code null} for an empty or malformed record. */
        fun parse(raw: String?): AppDisplayOverride? {
            val parts = raw?.trim()?.split(',') ?: return null
            if (parts.size != 3) return null
            fun part(i: Int) = parts[i].trim().toIntOrNull() ?: 0
            val parsed = AppDisplayOverride(part(0), part(1), part(2))
            return if (parsed.isEmpty) null else parsed
        }
    }
}

/**
 * Normalized last-closed window bounds for an application (adapts cleanly across display sizes).
 */
data class SavedAppWindowBounds(
    val leftRatio: Float,
    val topRatio: Float,
    val rightRatio: Float,
    val bottomRatio: Float,
    val presentation: String = BridgeProtocol.Presentation.FLOATING,
) {
    fun toDaemonLine(pkg: String): String =
        "$pkg=${String.format(Locale.US, "%.4f,%.4f,%.4f,%.4f,%s", leftRatio, topRatio, rightRatio, bottomRatio, presentation)}"
}

/**
 * Single window entry in a persisted workspace layout snapshot.
 */
data class SavedLayoutWindow(
    val pkg: String,
    val activityClass: String = "",
    val profileCode: Int = BridgeProtocol.Profile.AUTO,
    val leftRatio: Float = 0.1f,
    val topRatio: Float = 0.1f,
    val rightRatio: Float = 0.7f,
    val bottomRatio: Float = 0.8f,
    val presentation: String = BridgeProtocol.Presentation.FLOATING,
    val minimized: Boolean = false,
    val zOrder: Int = 0,
    val userId: Int = 0,
)

/**
 * One of the 5 persistent Android-side workspace configuration slots (targeting different
 * local / external monitor / casting / receiving device setups).
 */
/**
 * Stable identity of the active display target (local DeX, physical USB-C/HDMI monitor,
 * or remote cast receiver) used to auto-select and remember a matching profile slot.
 */
data class DisplayTargetIdentity(
    val key: String,
    val label: String,
    val defaultSlotId: Int,
)

data class WorkspaceProfileConfig(
    val id: Int,
    val name: String,
    val globalCustomDpi: Int = 0, // 0 = auto, 120..560 = fixed global custom DPI (default DPI of new windows)
    // Default VirtualDisplay pixels of a new window; 0x0 = follow the profile tier (the legacy behavior).
    val defaultWindowWidth: Int = 0,
    val defaultWindowHeight: Int = 0,
    val windowDpiScalePct: Int = 100, // 50..200 when globalCustomDpi == 0
    val targetFps: Int = 0, // 0 = auto, 60/90/100/120
    // Retained for v1 JSON compatibility; live UI scale is persisted globally in AppPrefs.
    val externalUiScale: Float = 1.25f,
    val maxVdCount: Int = 6,
    val inputBackendMode: Int = BridgeProtocol.InputBackend.AUTO,
    val keepLayoutOnExit: Boolean = true,
    val autoRestoreLayout: Boolean = false,
    val autoCustomResolutionEnabled: Boolean = false,
    val customResolution: CustomResolutionSpec? = null,
    val externalNative1To1: Boolean = false,
    val boundTargets: List<String> = emptyList(),
    val appCustomDpis: Map<String, Int> = emptyMap(),
    val appResolutionLocks: Set<String> = emptySet(),
    val appOrientationModes: Map<String, Int> = emptyMap(),
    /** Per-app user-pinned pixels and/or density; see [AppDisplayOverride]. */
    val appDisplayOverrides: Map<String, AppDisplayOverride> = emptyMap(),
    val appTopCropDps: Map<String, Int> = emptyMap(),
    val appWindowBounds: Map<String, SavedAppWindowBounds> = emptyMap(),
    val savedLayout: List<SavedLayoutWindow> = emptyList(),
    val stageWorkspace: SavedStageWorkspace? = null,
) {
    val isLocalOnlySlot: Boolean
        get() = id == 0

    val effectiveCustomResolution: CustomResolutionSpec
        get() = customResolution ?: CustomResolutionPolicy.DEFAULT_CUSTOM_SPEC

    fun formatAppDpisForDaemon(): String =
        appCustomDpis.entries
            .filter { it.key.isNotBlank() && ProfileConfigStore.normalizeAppDisplayPreference(it.value) > 0 }
            .joinToString("\n") { "${it.key}=${it.value}" }

    fun formatAppBoundsForDaemon(): String =
        appWindowBounds.entries
            .filter { it.key.isNotBlank() }
            .joinToString("\n") { (pkg, b) -> b.toDaemonLine(pkg) }

    /** {@code pkg=mode} lines for the daemon's orientation sync (IGNORE entries are omitted). */
    fun formatAppOrientationModesForDaemon(): String =
        appOrientationModes.entries
            .filter { it.key.isNotBlank() && BridgeProtocol.Orientation.normalize(it.value) != BridgeProtocol.Orientation.IGNORE }
            .joinToString("\n") { (pkg, mode) -> "$pkg=${BridgeProtocol.Orientation.normalize(mode)}" }

    /** {@code pkg=1} lines for the daemon's replace-all locked-resolution sync. */
    fun formatAppResolutionLocksForDaemon(): String =
        appResolutionLocks
            .filter { it.isNotBlank() }
            .joinToString("\n") { "$it=1" }

    /** {@code pkg=W,H,DPI} lines for the daemon's replace-all display-override sync. */
    fun formatAppDisplayOverridesForDaemon(): String =
        appDisplayOverrides.entries
            .filter { it.key.isNotBlank() && !it.value.isEmpty }
            .joinToString("\n") { (pkg, override) -> "$pkg=${override.toDaemonValue()}" }
}

data class ProfileStoreState(
    val activeSlotId: Int = 0,
    val slots: List<WorkspaceProfileConfig> = ProfileConfigStore.defaultSlots(),
    val workingConfig: WorkspaceProfileConfig = ProfileConfigStore.defaultSlots().first(),
    val hasUnsavedChanges: Boolean = false,
    val autoMatchTargetSlot: Boolean = true,
    val migratedLegacyResolution: Boolean = false,
    val loadRevision: Long = 0L, // in-memory load event; saving is not a load
    val stageRestoreRequested: Boolean = false,
    val pendingStageTemplate: SavedStageWorkspace? = null,
) {
    val activeSavedSlot: WorkspaceProfileConfig
        get() = slots.firstOrNull { it.id == activeSlotId } ?: slots.first()
}

/**
 * Android-side authoritative persistent configuration store supporting 5 switchable slots.
 *
 * Runtime edits mutate [ProfileStoreState.workingConfig] in memory so tweaks take effect
 * immediately without overwriting any saved slot on every tiny adjustment. When the user
 * actively exits (or explicitly chooses a slot to save), [saveWorkingToSlot] writes the
 * current working settings, per-app DPIs, remembered per-app window bounds, and optional
 * desktop layout into the user-selected slot (`0..4`) atomically under app-private storage
 * (`filesDir/opaldesk_profiles_v1.json`) so everything survives device reboots.
 */
object ProfileConfigStore {
    const val SLOT_COUNT = 5
    const val MIN_DPI = 120
    const val MAX_DPI = 560
    const val DEFAULT_TOP_CROP_DP = 28
    const val MIN_TOP_CROP_DP = 0
    const val MAX_TOP_CROP_DP = 48
    private const val STORE_FILE_NAME = "opaldesk_profiles_v1.json"

    private val lock = Any()

    @Volatile
    private var hydrated = false

    private val _stateFlow = MutableStateFlow(ProfileStoreState())
    val stateFlow: StateFlow<ProfileStoreState> = _stateFlow.asStateFlow()

    val workingConfig: WorkspaceProfileConfig
        get() = _stateFlow.value.workingConfig

    fun defaultSlots(): List<WorkspaceProfileConfig> = listOf(
        WorkspaceProfileConfig(id = 0, name = "本机桌面"),
        WorkspaceProfileConfig(id = 1, name = "外接显示器"),
        WorkspaceProfileConfig(id = 2, name = "投屏电脑 / Mac"),
        WorkspaceProfileConfig(id = 3, name = "投屏平板 / 手机"),
        WorkspaceProfileConfig(id = 4, name = "自定义方案 5"),
    )

    fun clampDpiOrAuto(dpi: Int): Int =
        if (dpi <= 0) 0 else dpi.coerceIn(MIN_DPI, MAX_DPI)

    const val MIN_DEFAULT_WINDOW_EDGE = 260
    const val MAX_DEFAULT_WINDOW_EDGE = 4096

    /** Even-aligned `(width, height)`, or `(0, 0)` when either edge is missing (= follow the profile). */
    fun clampDefaultWindowSpec(width: Int, height: Int): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return 0 to 0
        fun edge(v: Int) = v.coerceIn(MIN_DEFAULT_WINDOW_EDGE, MAX_DEFAULT_WINDOW_EDGE) and 0x7FFFFFFE
        val w = edge(width)
        val h = edge(height)
        return if (w > 0 && h > 0) w to h else 0 to 0
    }

    fun normalizeAppDisplayPreference(value: Int): Int =
        io.github.lengsukq.opaldesk.input.DisplayTuningBounds.normalizeAppDisplayPreference(value)

    fun encodeAppScalePercent(percent: Int): Int =
        io.github.lengsukq.opaldesk.input.DisplayTuningBounds.encodeAppScalePercent(percent)

    fun appScalePercent(value: Int, baseDpi: Int, defaultPercent: Int = 100): Int =
        when {
            io.github.lengsukq.opaldesk.input.DisplayTuningBounds.isAppScalePercent(value) ->
                io.github.lengsukq.opaldesk.input.DisplayTuningBounds.decodeAppScalePercent(value)
            value in MIN_DPI..MAX_DPI ->
                io.github.lengsukq.opaldesk.input.DisplayTuningBounds.clampDpiScalePercent((value * 100f / baseDpi.coerceAtLeast(MIN_DPI)).toInt())
            else -> defaultPercent
        }

    fun appDisplayPreferenceLabel(value: Int): String =
        if (io.github.lengsukq.opaldesk.input.DisplayTuningBounds.isAppScalePercent(value))
            "${io.github.lengsukq.opaldesk.input.DisplayTuningBounds.decodeAppScalePercent(value)}%"
        else "$value DPI"

    /**
     * Builds a deterministic target key from the active output channel (Local DeX,
     * physical USB-C/HDMI external monitor, or remote cast receiver).
     */
    fun resolveDisplayTarget(
        isExternalMonitor: Boolean,
        remoteConnected: Boolean,
        remotePeerName: String = "",
        externalDisplayName: String = "",
        externalWidth: Int = 0,
        externalHeight: Int = 0,
        externalNativeWidth: Int = 0,
        externalNativeHeight: Int = 0,
    ): DisplayTargetIdentity {
        if (remoteConnected) {
            val cleanPeer = remotePeerName.trim()
            val lower = cleanPeer.lowercase(Locale.ROOT)
            val isDesktopPeer = lower.contains("mac") ||
                lower.contains("pc") ||
                lower.contains("win") ||
                lower.contains("linux") ||
                lower.contains("desktop") ||
                lower.contains("chrome") ||
                lower.contains("edge") ||
                lower.contains("safari") ||
                lower.contains("firefox") ||
                lower.contains("web") ||
                lower.contains("browser")
            val key = "cast:${lower.ifEmpty { "remote" }}"
            val label = cleanPeer.ifEmpty { if (isDesktopPeer) "投屏电脑" else "投屏设备" }
            return DisplayTargetIdentity(
                key = key,
                label = label,
                defaultSlotId = if (isDesktopPeer) 2 else 3,
            )
        }
        if (isExternalMonitor || externalDisplayName.isNotBlank()) {
            val cleanName = externalDisplayName.trim().ifEmpty { "external" }
            val stableW = if (externalNativeWidth > 0 && externalNativeHeight > 0) externalNativeWidth else externalWidth
            val stableH = if (externalNativeWidth > 0 && externalNativeHeight > 0) externalNativeHeight else externalHeight
            val sizeTag = if (stableW > 0 && stableH > 0) "@${stableW}x${stableH}" else ""
            val key = "ext:${cleanName.lowercase(Locale.ROOT)}$sizeTag"
            return DisplayTargetIdentity(
                key = key,
                label = if (sizeTag.isNotEmpty()) "$cleanName ($sizeTag)" else cleanName,
                defaultSlotId = 1,
            )
        }
        return DisplayTargetIdentity(key = "local", label = "本机桌面", defaultSlotId = 0)
    }

    /** Persist only this display preference, not unrelated unsaved workspace changes. */
    fun persistWorkingAppDisplayPreference(ctx: Context?, pkg: String, preference: Int): WorkspaceProfileConfig {
        hydrate(ctx)
        val key = pkg.trim()
        if (key.isEmpty()) return workingConfig
        val value = normalizeAppDisplayPreference(preference)
        fun updated(profile: WorkspaceProfileConfig): WorkspaceProfileConfig {
            val map = LinkedHashMap(profile.appCustomDpis)
            if (value == 0) map.remove(key) else map[key] = value
            return profile.copy(appCustomDpis = map)
        }
        return synchronized(lock) {
            val cur = _stateFlow.value
            val working = updated(cur.workingConfig)
            val slots = cur.slots.map { if (it.id == cur.activeSlotId) updated(it) else it }
            persistSlotsLocked(ctx, cur.copy(slots = slots, workingConfig = working))
            working
        }
    }

    /**
     * Persists a per-app display override (pinned pixels and/or density) into the working config and the
     * active slot immediately, so a compact-mode process death cannot lose the user's typed value.
     */
    fun persistWorkingAppDisplayOverride(
        ctx: Context?,
        pkg: String,
        override: AppDisplayOverride,
    ): WorkspaceProfileConfig {
        hydrate(ctx)
        val key = pkg.trim()
        if (key.isEmpty()) return workingConfig
        fun updated(profile: WorkspaceProfileConfig): WorkspaceProfileConfig {
            val map = LinkedHashMap(profile.appDisplayOverrides)
            if (override.isEmpty) map.remove(key) else map[key] = override
            return profile.copy(appDisplayOverrides = map)
        }
        return synchronized(lock) {
            val cur = _stateFlow.value
            val working = updated(cur.workingConfig)
            val slots = cur.slots.map { if (it.id == cur.activeSlotId) updated(it) else it }
            persistSlotsLocked(ctx, cur.copy(slots = slots, workingConfig = working))
            working
        }
    }

    /**
     * Resolves which slot (`0..4`) matches [target]: prefers any slot explicitly bound to
     * [DisplayTargetIdentity.key], falls back to same-monitor prefix match for legacy
     * logical-dimension bindings, and finally falls back to [DisplayTargetIdentity.defaultSlotId].
     */
    fun resolveSlotIdForTarget(target: DisplayTargetIdentity, state: ProfileStoreState = _stateFlow.value): Int {
        val exact = state.slots.firstOrNull { slot -> slot.boundTargets.contains(target.key) }
        if (exact != null) return exact.id.coerceIn(0, SLOT_COUNT - 1)
        if (target.key.startsWith("ext:")) {
            val namePart = target.key.substringBefore('@')
            if (namePart != "ext:external" && namePart.length > "ext:".length) {
                val prefix = "$namePart@"
                val legacyMatched = state.slots.firstOrNull { slot ->
                    slot.boundTargets.any { it == namePart || it.startsWith(prefix) }
                }
                if (legacyMatched != null) return legacyMatched.id.coerceIn(0, SLOT_COUNT - 1)
            }
        }
        return target.defaultSlotId.coerceIn(0, SLOT_COUNT - 1)
    }

    fun setAutoMatchTargetSlot(ctx: Context?, enabled: Boolean) {
        hydrate(ctx)
        synchronized(lock) {
            val next = _stateFlow.value.copy(autoMatchTargetSlot = enabled)
            persistSlotsLocked(ctx, next)
        }
    }

    /**
     * Automatically loads the best matching slot for [target] if [ProfileStoreState.autoMatchTargetSlot]
     * is enabled. Returns the active config and whether the active slot changed.
     */
    fun autoSelectSlotForTarget(ctx: Context?, target: DisplayTargetIdentity): Pair<WorkspaceProfileConfig, Boolean> {
        hydrate(ctx)
        val cur = _stateFlow.value
        if (!cur.autoMatchTargetSlot) return cur.workingConfig to false
        val targetSlotId = resolveSlotIdForTarget(target, cur)
        if (targetSlotId == cur.activeSlotId) {
            return cur.workingConfig to false
        }
        val loaded = loadSlot(ctx, targetSlotId)
        return loaded to true
    }

    fun hydrate(ctx: Context?) {
        if (hydrated || ctx == null) return
        synchronized(lock) {
            if (hydrated) return
            val file = File(ctx.applicationContext.filesDir, STORE_FILE_NAME)
            val loaded = if (file.isFile) {
                try {
                    fromJson(file.readText(StandardCharsets.UTF_8))
                } catch (_: Throwable) {
                    null
                }
            } else {
                null
            }
            if (loaded != null) {
                _stateFlow.value = loaded
            }
            if (!_stateFlow.value.migratedLegacyResolution) {
                val legacy = DisplayAndInputPrefs.readLegacyResolutionSnapshot(ctx)
                val migratedState = migrateLegacyResolutionState(
                    state = _stateFlow.value,
                    autoCustomEnabled = legacy?.autoCustomEnabled == true,
                    native1To1Enabled = legacy?.native1To1Enabled == true,
                    spec = legacy?.spec,
                    hasCustomizedSpec = legacy?.hasCustomizedSpec == true,
                )
                persistSlotsLocked(ctx, migratedState)
            }
            _stateFlow.value = _stateFlow.value.copy(loadRevision = _stateFlow.value.loadRevision + 1)
            hydrated = true
            DesktopWidgetStore.switchSlot(ctx, _stateFlow.value.activeSlotId)
        }
    }

    internal fun migrateLegacyResolutionState(
        state: ProfileStoreState,
        autoCustomEnabled: Boolean,
        native1To1Enabled: Boolean,
        spec: CustomResolutionSpec?,
        hasCustomizedSpec: Boolean,
    ): ProfileStoreState {
        if (state.migratedLegacyResolution) return state
        val shouldMigrate = autoCustomEnabled || native1To1Enabled || hasCustomizedSpec
        if (!shouldMigrate) {
            return state.copy(migratedLegacyResolution = true)
        }
        val targetSlotId = if (state.activeSlotId in 1 until SLOT_COUNT) state.activeSlotId else 1
        val sanitizedSpec = spec?.let {
            CustomResolutionPolicy.sanitize(it.width, it.height, it.fps, it.label)
        }
        val nextSlots = state.slots.map { slot ->
            if (slot.id != targetSlotId) {
                slot
            } else {
                slot.copy(
                    autoCustomResolutionEnabled = slot.autoCustomResolutionEnabled || autoCustomEnabled,
                    externalNative1To1 = slot.externalNative1To1 || native1To1Enabled,
                    customResolution = slot.customResolution
                        ?: if (autoCustomEnabled || hasCustomizedSpec) sanitizedSpec else null,
                )
            }
        }
        val nextWorking = if (state.activeSlotId == targetSlotId) {
            state.workingConfig.copy(
                autoCustomResolutionEnabled = state.workingConfig.autoCustomResolutionEnabled || autoCustomEnabled,
                externalNative1To1 = state.workingConfig.externalNative1To1 || native1To1Enabled,
                customResolution = state.workingConfig.customResolution
                    ?: if (autoCustomEnabled || hasCustomizedSpec) sanitizedSpec else null,
            )
        } else {
            state.workingConfig
        }
        return state.copy(
            slots = nextSlots,
            workingConfig = nextWorking,
            migratedLegacyResolution = true,
        )
    }

    private fun persistSlotsLocked(ctx: Context?, next: ProfileStoreState) {
        _stateFlow.value = next
        if (ctx == null) return
        try {
            val dir = ctx.applicationContext.filesDir
            val target = File(dir, STORE_FILE_NAME)
            val tmp = File(dir, "$STORE_FILE_NAME.tmp")
            tmp.writeText(toJson(next), StandardCharsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(toJson(next), StandardCharsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Loads a saved slot (`0..4`) into [workingConfig] and remembers it as the active slot.
     * Note: [AppPrefs.externalUiScaleFlow] is intentionally NOT overwritten here so desktop UI scale
     * persists across exits, slot switches, and display target changes.
     */
    fun loadSlot(ctx: Context?, slotId: Int): WorkspaceProfileConfig {
        hydrate(ctx)
        val clamped = slotId.coerceIn(0, SLOT_COUNT - 1)
        return synchronized(lock) {
            val cur = _stateFlow.value
            val target = cur.slots.firstOrNull { it.id == clamped } ?: cur.slots.first()
            val next = cur.copy(
                activeSlotId = clamped,
                workingConfig = target,
                hasUnsavedChanges = false,
                loadRevision = cur.loadRevision + 1,
                stageRestoreRequested = false,
                pendingStageTemplate = null,
            )
            persistSlotsLocked(ctx, next)
            if (ctx != null) DesktopWidgetStore.switchSlot(ctx, clamped)
            target
        }
    }

    /**
     * Mutates only the live in-memory [workingConfig] without overwriting any persisted slot.
     */
    fun updateWorkingConfig(
        transform: (WorkspaceProfileConfig) -> WorkspaceProfileConfig,
    ): WorkspaceProfileConfig {
        return synchronized(lock) {
            val cur = _stateFlow.value
            val updated = transform(cur.workingConfig).copy(id = cur.activeSlotId)
            val next = cur.copy(workingConfig = updated, hasUnsavedChanges = true)
            _stateFlow.value = next
            updated
        }
    }

    /** Publish a settled workspace without writing disk or replacing a different loaded slot. */
    fun updateWorkingStageWorkspace(revision: Long, snapshot: SavedStageWorkspace) = synchronized(lock) {
        val cur = _stateFlow.value
        if (cur.loadRevision != revision || cur.stageRestoreRequested || cur.workingConfig.stageWorkspace == snapshot) return@synchronized
        _stateFlow.value = cur.copy(workingConfig = cur.workingConfig.copy(stageWorkspace = snapshot), hasUnsavedChanges = true)
    }

    fun requestStageRestore(slotId: Int): Boolean = synchronized(lock) {
        val cur = _stateFlow.value
        if (cur.activeSlotId != slotId || cur.activeSavedSlot.stageWorkspace?.groups.isNullOrEmpty()) return@synchronized false
        _stateFlow.value = cur.copy(loadRevision = cur.loadRevision + 1, stageRestoreRequested = true, pendingStageTemplate = null)
        true
    }

    /** An imported layout is an unsaved working revision, never a saved-slot overwrite. */
    fun requestStageTemplateRestore(snapshot: SavedStageWorkspace): Boolean = synchronized(lock) {
        val layout = StageWorkspaceCodec.sanitize(snapshot).copy(enabled = true)
        if (layout.groups.isEmpty()) return@synchronized false
        val cur = _stateFlow.value
        _stateFlow.value = cur.copy(loadRevision = cur.loadRevision + 1,
            stageRestoreRequested = true, pendingStageTemplate = layout)
        true
    }

    fun finishStageTemplateRestore(revision: Long?, success: Boolean) = synchronized(lock) {
        val cur = _stateFlow.value
        val template = cur.pendingStageTemplate ?: return@synchronized
        if (revision != cur.loadRevision) return@synchronized
        _stateFlow.value = cur.copy(pendingStageTemplate = null, stageRestoreRequested = false,
            workingConfig = if (success) cur.workingConfig.copy(stageWorkspace = template) else cur.workingConfig,
            hasUnsavedChanges = cur.hasUnsavedChanges || success)
    }

    fun consumeStageRestore(revision: Long) = synchronized(lock) {
        val cur = _stateFlow.value
        if (cur.loadRevision == revision && cur.stageRestoreRequested)
            _stateFlow.value = cur.copy(stageRestoreRequested = false)
    }

    fun renameSlot(ctx: Context?, slotId: Int, newName: String): WorkspaceProfileConfig {
        hydrate(ctx)
        val clamped = slotId.coerceIn(0, SLOT_COUNT - 1)
        val clean = newName.trim().take(24).ifEmpty { defaultSlots()[clamped].name }
        return synchronized(lock) {
            val cur = _stateFlow.value
            val nextSlots = cur.slots.map { p ->
                if (p.id == clamped) p.copy(name = clean) else p
            }
            val nextWorking = if (cur.activeSlotId == clamped) cur.workingConfig.copy(name = clean) else cur.workingConfig
            val next = cur.copy(slots = nextSlots, workingConfig = nextWorking)
            persistSlotsLocked(ctx, next)
            next.slots[clamped]
        }
    }

    fun setWorkingGlobalCustomDpi(dpi: Int): WorkspaceProfileConfig =
        updateWorkingConfig { it.copy(globalCustomDpi = clampDpiOrAuto(dpi)) }

    /**
     * Default resolution of new windows (`0, 0` = follow the profile tier). Mirrors the daemon's
     * `DaemonConfig.setDefaultWindowSpec` clamping so the UI badge and the daemon agree.
     */
    fun setWorkingDefaultWindowSpec(width: Int, height: Int): WorkspaceProfileConfig {
        val spec = clampDefaultWindowSpec(width, height)
        return updateWorkingConfig { it.copy(defaultWindowWidth = spec.first, defaultWindowHeight = spec.second) }
    }

    fun setWorkingWindowDpiScalePct(pct: Int): WorkspaceProfileConfig =
        updateWorkingConfig { it.copy(windowDpiScalePct = io.github.lengsukq.opaldesk.input.DisplayTuningBounds.clampDpiScalePercent(pct)) }

    fun setWorkingTargetFps(fps: Int): WorkspaceProfileConfig =
        updateWorkingConfig {
            val valid = if (fps == 0 || fps in 30..165) fps else 0
            it.copy(targetFps = valid)
        }

    /**
     * Immediately persists display FPS / DPI scale preferences into both [workingConfig] and the
     * active saved slot so Helper restarts or Binder reconnects never overwrite the user's chosen
     * refresh rate back to 0 (Auto).
     */
    fun persistWorkingDisplayPrefs(
        ctx: Context?,
        targetFps: Int,
        windowDpiScalePct: Int,
    ): WorkspaceProfileConfig {
        hydrate(ctx)
        val validFps = if (targetFps == 0 || targetFps in 30..165) targetFps else 0
        val validDpiPct = io.github.lengsukq.opaldesk.input.DisplayTuningBounds.clampDpiScalePercent(windowDpiScalePct)
        return synchronized(lock) {
            val cur = _stateFlow.value
            val updatedWorking = cur.workingConfig.copy(
                id = cur.activeSlotId,
                targetFps = validFps,
                windowDpiScalePct = validDpiPct,
            )
            val nextSlots = cur.slots.map { slot ->
                if (slot.id == cur.activeSlotId) {
                    slot.copy(targetFps = validFps, windowDpiScalePct = validDpiPct)
                } else {
                    slot
                }
            }
            val next = cur.copy(slots = nextSlots, workingConfig = updatedWorking)
            persistSlotsLocked(ctx, next)
            updatedWorking
        }
    }

    /**
     * Immediately persists custom output resolution, auto-apply flag, and 1:1 native scaling
     * into the targeted slot (`1..4`) and mirrors into [workingConfig] if that slot is active.
     * Slot `0` (Local DeX) is intentionally guarded against overriding Display 0's physical screen.
     */
    fun persistSlotResolutionConfig(
        ctx: Context?,
        slotId: Int = _stateFlow.value.activeSlotId,
        customResolution: CustomResolutionSpec? = null,
        clearCustomResolution: Boolean = false,
        autoCustomResolutionEnabled: Boolean? = null,
        externalNative1To1: Boolean? = null,
    ): WorkspaceProfileConfig {
        hydrate(ctx)
        val clamped = slotId.coerceIn(0, SLOT_COUNT - 1)
        return synchronized(lock) {
            val cur = _stateFlow.value
            val existing = cur.slots.firstOrNull { it.id == clamped } ?: cur.slots.first()
            if (clamped == 0) {
                val guarded = existing.copy(
                    autoCustomResolutionEnabled = false,
                    customResolution = null,
                    externalNative1To1 = false,
                )
                val nextSlots = cur.slots.map { if (it.id == 0) guarded else it }
                val nextWorking = if (cur.activeSlotId == 0) {
                    cur.workingConfig.copy(
                        autoCustomResolutionEnabled = false,
                        customResolution = null,
                        externalNative1To1 = false,
                    )
                } else {
                    cur.workingConfig
                }
                val next = cur.copy(slots = nextSlots, workingConfig = nextWorking)
                persistSlotsLocked(ctx, next)
                return@synchronized guarded
            }
            val nextSpec = when {
                clearCustomResolution -> null
                customResolution != null -> CustomResolutionPolicy.sanitize(
                    customResolution.width,
                    customResolution.height,
                    customResolution.fps,
                    customResolution.label,
                ) ?: existing.customResolution
                else -> existing.customResolution
            }
            val nextAuto = autoCustomResolutionEnabled ?: existing.autoCustomResolutionEnabled
            val nextNative1To1 = externalNative1To1 ?: existing.externalNative1To1
            val updatedSlot = existing.copy(
                autoCustomResolutionEnabled = nextAuto,
                customResolution = nextSpec,
                externalNative1To1 = nextNative1To1,
            )
            val nextSlots = cur.slots.map { if (it.id == clamped) updatedSlot else it }
            val nextWorking = if (cur.activeSlotId == clamped) {
                cur.workingConfig.copy(
                    autoCustomResolutionEnabled = nextAuto,
                    customResolution = nextSpec,
                    externalNative1To1 = nextNative1To1,
                )
            } else {
                cur.workingConfig
            }
            val next = cur.copy(slots = nextSlots, workingConfig = nextWorking)
            persistSlotsLocked(ctx, next)
            updatedSlot
        }
    }

    fun resetSlotResolutionToAuto(
        ctx: Context?,
        slotId: Int = _stateFlow.value.activeSlotId,
    ): WorkspaceProfileConfig = persistSlotResolutionConfig(
        ctx = ctx,
        slotId = slotId,
        autoCustomResolutionEnabled = false,
        externalNative1To1 = false,
    )

    fun setWorkingMaxVdCount(maxVd: Int): WorkspaceProfileConfig =
        updateWorkingConfig { it.copy(maxVdCount = maxVd.coerceIn(2, 12)) }

    fun setWorkingInputBackendMode(mode: Int): WorkspaceProfileConfig =
        updateWorkingConfig {
            it.copy(inputBackendMode = mode.coerceIn(BridgeProtocol.InputBackend.AUTO, BridgeProtocol.InputBackend.UHID))
        }

    fun setWorkingKeepLayoutOnExit(enabled: Boolean): WorkspaceProfileConfig =
        updateWorkingConfig { it.copy(keepLayoutOnExit = enabled) }

    fun setWorkingAutoRestoreLayout(enabled: Boolean): WorkspaceProfileConfig =
        updateWorkingConfig { it.copy(autoRestoreLayout = enabled) }

    fun setWorkingAppCustomDpi(pkg: String, dpi: Int): WorkspaceProfileConfig {
        val cleanPkg = pkg.trim()
        if (cleanPkg.isEmpty()) return workingConfig
        val cleanDpi = normalizeAppDisplayPreference(dpi)
        return updateWorkingConfig { prof ->
            val nextMap = LinkedHashMap(prof.appCustomDpis)
            if (cleanDpi <= 0) nextMap.remove(cleanPkg) else nextMap[cleanPkg] = cleanDpi
            prof.copy(appCustomDpis = nextMap)
        }
    }

    /** Locked resolution: the app's VirtualDisplay stays at the profile preset while the window resizes. */
    fun isWorkingAppResolutionLocked(pkg: String): Boolean =
        workingConfig.appResolutionLocks.contains(pkg.trim())

    fun setWorkingAppResolutionLock(pkg: String, locked: Boolean): WorkspaceProfileConfig {
        val cleanPkg = pkg.trim()
        if (cleanPkg.isEmpty()) return workingConfig
        return updateWorkingConfig { prof ->
            val next = LinkedHashSet(prof.appResolutionLocks)
            if (locked) next.add(cleanPkg) else next.remove(cleanPkg)
            prof.copy(appResolutionLocks = next)
        }
    }

    fun toggleWorkingAppResolutionLock(pkg: String): Boolean {
        val enable = !isWorkingAppResolutionLocked(pkg)
        setWorkingAppResolutionLock(pkg, enable)
        return enable
    }

    /** The per-app pinned pixels/density, or an empty record when both follow the window/profile. */
    fun appDisplayOverride(pkg: String): AppDisplayOverride {
        val cleanPkg = pkg.trim()
        if (cleanPkg.isEmpty()) return AppDisplayOverride()
        return workingConfig.appDisplayOverrides[cleanPkg] ?: AppDisplayOverride()
    }

    fun setWorkingAppDisplayOverride(pkg: String, override: AppDisplayOverride): WorkspaceProfileConfig {
        val cleanPkg = pkg.trim()
        if (cleanPkg.isEmpty()) return workingConfig
        return updateWorkingConfig { prof ->
            val nextMap = LinkedHashMap(prof.appDisplayOverrides)
            if (override.isEmpty) nextMap.remove(cleanPkg) else nextMap[cleanPkg] = override
            prof.copy(appDisplayOverrides = nextMap)
        }
    }

    /** Per-app orientation semantics; [BridgeProtocol.Orientation.IGNORE] keeps the legacy behavior. */
    fun appOrientationMode(pkg: String): Int =
        BridgeProtocol.Orientation.normalize(workingConfig.appOrientationModes[pkg.trim()] ?: BridgeProtocol.Orientation.IGNORE)

    fun setWorkingAppOrientationMode(pkg: String, mode: Int): WorkspaceProfileConfig {
        val cleanPkg = pkg.trim()
        if (cleanPkg.isEmpty()) return workingConfig
        val normalized = BridgeProtocol.Orientation.normalize(mode)
        return updateWorkingConfig { prof ->
            val nextMap = LinkedHashMap(prof.appOrientationModes)
            if (normalized == BridgeProtocol.Orientation.IGNORE) nextMap.remove(cleanPkg)
            else nextMap[cleanPkg] = normalized
            prof.copy(appOrientationModes = nextMap)
        }
    }

    fun setWorkingAppTopCropDp(pkg: String, dp: Int): WorkspaceProfileConfig {
        val cleanPkg = pkg.trim()
        if (cleanPkg.isEmpty()) return workingConfig
        val cleanDp = dp.coerceIn(MIN_TOP_CROP_DP, MAX_TOP_CROP_DP)
        return updateWorkingConfig { prof ->
            val nextMap = LinkedHashMap(prof.appTopCropDps)
            if (cleanDp <= 0) nextMap.remove(cleanPkg) else nextMap[cleanPkg] = cleanDp
            prof.copy(appTopCropDps = nextMap)
        }
    }

    fun toggleWorkingAppTopCrop(pkg: String): Boolean {
        val cur = workingConfig.appTopCropDps[pkg.trim()] ?: 0
        val enable = cur <= 0
        setWorkingAppTopCropDp(pkg, if (enable) DEFAULT_TOP_CROP_DP else 0)
        return enable
    }

    fun mergeDaemonBoundsIntoWorking(advancedStateJson: String?): WorkspaceProfileConfig {
        if (advancedStateJson.isNullOrBlank()) return workingConfig
        return try {
            val parsed = ProfileConfigCodec.parseDaemonBounds(advancedStateJson)
            if (parsed.isEmpty()) return workingConfig
            synchronized(lock) {
                val cur = _stateFlow.value
                val merged = LinkedHashMap(cur.workingConfig.appWindowBounds)
                merged.putAll(parsed)
                val updated = cur.workingConfig.copy(appWindowBounds = merged)
                _stateFlow.value = cur.copy(workingConfig = updated)
                updated
            }
        } catch (_: Throwable) {
            workingConfig
        }
    }

    /**
     * Explicitly commits the live [workingConfig] (including per-app custom DPIs, remembered
     * per-app window bounds, and optionally the current desktop window layout) into the chosen
     * slot (`0..4`) and persists atomically to disk.
     */
    fun saveWorkingToSlot(
        ctx: Context?,
        targetSlotId: Int,
        scene: CompositorScene? = null,
        saveCurrentLayout: Boolean = true,
        customSlotName: String? = null,
        bindTargetKey: String? = null,
        stageSnapshot: SavedStageWorkspace? = null,
    ): WorkspaceProfileConfig {
        hydrate(ctx)
        val clamped = targetSlotId.coerceIn(0, SLOT_COUNT - 1)
        val cleanBindKey = bindTargetKey?.trim().orEmpty()
        return synchronized(lock) {
            val cur = _stateFlow.value
            val existingTarget = cur.slots.firstOrNull { it.id == clamped } ?: defaultSlots()[clamped]
            val resolvedName = customSlotName?.trim()?.take(24)?.takeIf { it.isNotEmpty() } ?: existingTarget.name

            val stage = stageSnapshot ?: cur.workingConfig.stageWorkspace
            val nextStage = StageWorkspaceCodec.forSave(stage, existingTarget.stageWorkspace, saveCurrentLayout)
            val mergedBounds = LinkedHashMap(cur.workingConfig.appWindowBounds)
            val nextLayout: List<SavedLayoutWindow> = if (stage?.enabled == true) {
                // Stage frames must not overwrite ordinary saved bounds.
                existingTarget.savedLayout
            } else if (saveCurrentLayout && scene != null && scene.windows.isNotEmpty()) {
                ProfileConfigCodec.captureSceneLayoutWindows(scene).onEach { entry ->
                    mergedBounds[entry.pkg] = SavedAppWindowBounds(
                        leftRatio = entry.leftRatio,
                        topRatio = entry.topRatio,
                        rightRatio = entry.rightRatio,
                        bottomRatio = entry.bottomRatio,
                        presentation = entry.presentation,
                    )
                }
            } else if (!saveCurrentLayout) {
                existingTarget.savedLayout
            } else {
                cur.workingConfig.savedLayout
            }

            val nextTargetBindings = LinkedHashSet(existingTarget.boundTargets)
            if (cleanBindKey.isNotEmpty()) {
                nextTargetBindings.add(cleanBindKey)
            }

            val committed = cur.workingConfig.copy(
                id = clamped,
                name = resolvedName,
                autoCustomResolutionEnabled = if (clamped == 0) false else cur.workingConfig.autoCustomResolutionEnabled,
                customResolution = if (clamped == 0) null else cur.workingConfig.customResolution,
                externalNative1To1 = if (clamped == 0) false else cur.workingConfig.externalNative1To1,
                boundTargets = nextTargetBindings.toList(),
                appWindowBounds = mergedBounds,
                savedLayout = nextLayout,
                stageWorkspace = nextStage,
            )
            val nextSlots = cur.slots.map { p ->
                when {
                    p.id == clamped -> committed
                    cleanBindKey.isNotEmpty() && p.boundTargets.contains(cleanBindKey) ->
                        p.copy(boundTargets = p.boundTargets.filterNot { it == cleanBindKey })
                    else -> p
                }
            }
            val next = cur.copy(
                activeSlotId = clamped,
                slots = nextSlots,
                workingConfig = committed,
                hasUnsavedChanges = false,
            )
            persistSlotsLocked(ctx, next)
            if (ctx != null) DesktopWidgetStore.saveToSlot(ctx, clamped)
            committed
        }
    }

    fun toJson(state: ProfileStoreState): String = ProfileConfigCodec.toJson(state)

    fun fromJson(raw: String?): ProfileStoreState? = ProfileConfigCodec.fromJson(raw)
}
