package io.github.lengsukq.opaldesk.ui

import android.content.Context
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.BridgeClient
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.applyKeyMappingToApp
import io.github.lengsukq.opaldesk.input.SwitcherChord
import io.github.lengsukq.opaldesk.input.SwitcherChordCapture
import io.github.lengsukq.opaldesk.input.SwitcherChordCodec
import io.github.lengsukq.opaldesk.input.SwitcherChordRejection
import io.github.lengsukq.opaldesk.input.isModifierOnlyKeyCode
import io.github.lengsukq.opaldesk.prefs.AppPrefs
import io.github.lengsukq.opaldesk.protocol.WindowTilingLayout

/**
 * Stable identifiers for toggleable OpalDesk desktop global shortcuts.
 * Persisted as comma-separated [prefKey] values in [AppPrefs].
 */
enum class WorkstationShortcutId(val prefKey: String) {
    /** Bare Win (Meta) tap: open/close the software search, Windows-style. */
    WIN_KEY_SEARCH("win_key_search"),
    OPEN_SPOTLIGHT("open_spotlight"),
    /**
     * Hold Alt, tap Tab: the Windows-style window switcher row. The pref key stays `alt_tab` so
     * existing users' per-shortcut disable state survives the rename from `SWITCH_WINDOW`.
     */
    WINDOW_SWITCHER("alt_tab"),
    CLOSE_WINDOW("ctrl_w"),
    TOGGLE_FULLSCREEN("alt_enter"),
    EXIT_FULLSCREEN_ESC("esc_exit_fullscreen"),
    WINDOW_TILING("alt_tiling"),
    REGION_SCREENSHOT("region_screenshot"),
    ;

    companion object {
        val ALL_PREF_KEYS: Set<String> = entries.map { it.prefKey }.toSet()
    }
}

typealias GlobalShortcutId = WorkstationShortcutId

data class ShortcutCheatItem(
    val keys: List<String>,
    val title: String,
    val subtitle: String,
    val toggleId: WorkstationShortcutId? = null,
    /** Localized overrides: when set, the cheatsheet renders the resource instead of [title]. */
    val titleRes: Int? = null,
    val subtitleRes: Int? = null,
)

sealed interface GlobalShortcutAction {
    data object OpenSpotlight : GlobalShortcutAction
    data object SwitchNextWindow : GlobalShortcutAction
    data object CloseFocusedWindow : GlobalShortcutAction
    data object ToggleFullscreen : GlobalShortcutAction
    data object ExitFullscreen : GlobalShortcutAction
    data class ApplyTiling(val layout: WindowTilingLayout) : GlobalShortcutAction

    /** Ctrl+Alt+Q: freeze the composited desktop and start the region snipping marquee (issue #14). */
    data object CaptureRegion : GlobalShortcutAction
}

/**
 * Single Source of Truth for OpalDesk workstation keyboard shortcuts, shared by
 * [WorkstationKeyDispatcher], [DexKeyboardShortcutsPopover], [ConsoleKeyboardShortcutsCard],
 * and JVM unit tests.
 */
object WorkstationShortcutCatalog {
    val windowShortcuts: List<ShortcutCheatItem> = listOf(
        ShortcutCheatItem(
            keys = listOf("Win"),
            title = "单键 Win 调出搜索",
            subtitle = "轻按 Win（Meta/Super）键开关软件搜索 · Win+L / Win+E 等组合键保持系统原义",
            toggleId = WorkstationShortcutId.WIN_KEY_SEARCH,
            titleRes = R.string.shortcut_winkey_search_title,
            subtitleRes = R.string.shortcut_winkey_search_subtitle,
        ),
        ShortcutCheatItem(
            keys = listOf("Alt", "Space"),
            title = "全局搜索 Spotlight",
            subtitle = "亦支持 Ctrl+K · 秒搜窗口、应用、桌面指令与设置",
            toggleId = WorkstationShortcutId.OPEN_SPOTLIGHT,
        ),
        ShortcutCheatItem(
            keys = listOf("Alt", "Tab"),
            title = "窗口切换器",
            subtitle = "按住 Alt 连按 Tab 在最近使用的窗口间循环 · 松开 Alt 切换 · Esc 取消",
            toggleId = WorkstationShortcutId.WINDOW_SWITCHER,
            titleRes = R.string.shortcut_window_switcher_title,
            subtitleRes = R.string.shortcut_window_switcher_subtitle,
        ),
        ShortcutCheatItem(
            keys = listOf("Ctrl", "W"),
            title = "关闭当前窗口",
            subtitle = "与浏览器标签或终端冲突时可单独关闭",
            toggleId = WorkstationShortcutId.CLOSE_WINDOW,
        ),
        ShortcutCheatItem(
            keys = listOf("Alt", "Enter"),
            title = "全屏 / 还原窗口",
            subtitle = "切换当前聚焦窗口的真全屏状态",
            toggleId = WorkstationShortcutId.TOGGLE_FULLSCREEN,
        ),
        ShortcutCheatItem(
            keys = listOf("Esc"),
            title = "退出窗口全屏",
            subtitle = "仅在窗口全屏时生效，非全屏直接透传应用",
            toggleId = WorkstationShortcutId.EXIT_FULLSCREEN_ESC,
        ),
        ShortcutCheatItem(
            keys = listOf("Ctrl", "Alt", "Q"),
            title = "区域截图（类 Windows 截图工具）",
            subtitle = "冻结画面 + 拖动选区 · 单击截整屏 · Esc / 右键取消",
            toggleId = WorkstationShortcutId.REGION_SCREENSHOT,
        ),
    )

    val tilingShortcuts: List<ShortcutCheatItem> = listOf(
        ShortcutCheatItem(listOf("Alt", "2"), "左右双分屏", "两列等宽", WorkstationShortcutId.WINDOW_TILING),
        ShortcutCheatItem(listOf("Alt", "3"), "三列并排", "三列等宽", WorkstationShortcutId.WINDOW_TILING),
        ShortcutCheatItem(listOf("Alt", "4"), "四列并排", "四列等宽", WorkstationShortcutId.WINDOW_TILING),
        ShortcutCheatItem(listOf("Alt", "5"), "五列并排", "五列等宽", WorkstationShortcutId.WINDOW_TILING),
        ShortcutCheatItem(listOf("Alt", "G"), "2×2 四宫格", "四窗网格", WorkstationShortcutId.WINDOW_TILING),
        ShortcutCheatItem(listOf("Alt", "6"), "3×2 六宫格", "六窗网格", WorkstationShortcutId.WINDOW_TILING),
        ShortcutCheatItem(listOf("Alt", "8"), "4×2 八宫格", "八窗网格", WorkstationShortcutId.WINDOW_TILING),
    )

    val passthroughShortcuts: List<ShortcutCheatItem> = listOf(
        ShortcutCheatItem(
            keys = listOf("Shift", "Space"),
            title = "切换中英文 / 输入法",
            subtitle = "亦支持 Ctrl+Space 与键盘地球键，直达当前窗口",
        ),
        ShortcutCheatItem(
            keys = listOf("Ctrl", "C / V / A"),
            title = "复制 / 粘贴 / 全选",
            subtitle = "始终直接透传给当前应用，不受快捷键开关影响",
        ),
        ShortcutCheatItem(
            keys = listOf("Esc", "Esc"),
            title = "抢回桌面（逃生）",
            subtitle = "「按键完全映射到应用」开启时，半秒内连按两下 Esc 立即把快捷键交回桌面；" +
                "鼠标入口与 adb 广播在任何模式下都可用",
        ),
    )

    val allShortcuts: List<ShortcutCheatItem> = windowShortcuts + tilingShortcuts + passthroughShortcuts

    val totalGlobalShortcutCount: Int = windowShortcuts.size + tilingShortcuts.size

    fun countActiveGlobalShortcuts(globalEnabled: Boolean, disabledIds: Set<String>): Int {
        if (!globalEnabled) return 0
        var active = 0
        for (item in windowShortcuts) {
            val id = item.toggleId?.prefKey ?: continue
            if (id !in disabledIds) active++
        }
        if (WorkstationShortcutId.WINDOW_TILING.prefKey !in disabledIds) {
            active += tilingShortcuts.size
        }
        return active
    }

    fun hasCustomizations(globalEnabled: Boolean, disabledIds: Set<String>): Boolean =
        !globalEnabled || disabledIds.any { it in WorkstationShortcutId.ALL_PREF_KEYS }

    fun formatCompactStatus(globalEnabled: Boolean, disabledIds: Set<String>): String {
        val active = countActiveGlobalShortcuts(globalEnabled, disabledIds)
        return when {
            !globalEnabled || active == 0 -> "已关闭"
            active == totalGlobalShortcutCount -> "已开启 · ${totalGlobalShortcutCount}项"
            else -> "已开启 · $active/${totalGlobalShortcutCount}项"
        }
    }

    fun formatDetailSubtitle(globalEnabled: Boolean, disabledIds: Set<String>): String {
        val active = countActiveGlobalShortcuts(globalEnabled, disabledIds)
        return when {
            !globalEnabled || active == 0 -> "已关闭 · 组合键直接透传给当前应用"
            active == totalGlobalShortcutCount -> "全部 $totalGlobalShortcutCount 项生效 · 查看列表或按需关闭"
            else -> "已启用 $active/$totalGlobalShortcutCount 项 · 点击查看与调整"
        }
    }

    fun serializeDisabledIds(disabledIds: Set<String>): String =
        disabledIds
            .asSequence()
            .map { it.trim() }
            .filter { it in WorkstationShortcutId.ALL_PREF_KEYS }
            .distinct()
            .sorted()
            .joinToString(",")

    fun parseDisabledIds(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split(',')
            .asSequence()
            .map { it.trim() }
            .filter { it in WorkstationShortcutId.ALL_PREF_KEYS }
            .toSet()
    }

    /**
     * Gate for the bare Win tap, shared by the host dispatcher, the daemon evdev side-channel and the
     * cheatsheet row: answers "is the switch on", never "is this a tap". The gesture decision needs
     * the release timestamp, so it lives in [WinKeySearchPolicy].
     *
     * The resolved action is [GlobalShortcutAction.OpenSpotlight] because the dispatcher already
     * toggles: a second tap closes the search again.
     */
    fun resolveWinKeyTapAction(
        globalEnabled: Boolean,
        disabledIds: Set<String>,
        keyMappingToApp: Boolean = false,
    ): GlobalShortcutAction? =
        if (globalEnabled && !keyMappingToApp && WorkstationShortcutId.WIN_KEY_SEARCH.prefKey !in disabledIds) {
            GlobalShortcutAction.OpenSpotlight
        } else {
            null
        }

    /** Master switch plus the per-shortcut toggle for the Alt+Tab window switcher. */
    fun isWindowSwitcherEnabled(globalEnabled: Boolean, disabledIds: Set<String>): Boolean =
        globalEnabled && WorkstationShortcutId.WINDOW_SWITCHER.prefKey !in disabledIds

    /**
     * Pure JVM-testable resolver mapping a physical/remote `ACTION_DOWN` key event onto a
     * [GlobalShortcutAction], respecting both the master switch and per-shortcut disables.
     *
     * Deliberately chord-only: a bare Meta `ACTION_DOWN` resolves to null here, because the Win tap
     * depends on the release (`WinKeySearchPolicy`). Keeping the two apart is what stops `Win+L`
     * from being hijacked.
     *
     * [keyMappingToApp] is a hard pre-check for non-host callers: app-mapped keys belong to the app,
     * so no catalogue chord may resolve. The host dispatcher already gates earlier and therefore
     * leaves this false whenever it legitimately continues with the desktop pipeline.
     */
    fun resolveGlobalShortcutAction(
        keyCode: Int,
        metaState: Int,
        hasFocusedWindow: Boolean,
        focusedIsFullscreen: Boolean,
        globalEnabled: Boolean,
        disabledIds: Set<String>,
        keyMappingToApp: Boolean = false,
    ): GlobalShortcutAction? {
        // App-mapped keys are the app's: no catalogue chord may resolve, whichever caller asks.
        if (!globalEnabled || keyMappingToApp) return null
        val altPressed = (metaState and (KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON or KeyEvent.META_ALT_RIGHT_ON)) != 0
        val ctrlPressed = (metaState and (KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_CTRL_RIGHT_ON)) != 0

        if ((altPressed && keyCode == KeyEvent.KEYCODE_SPACE) ||
            (ctrlPressed && keyCode == KeyEvent.KEYCODE_K)
        ) {
            return if (WorkstationShortcutId.OPEN_SPOTLIGHT.prefKey !in disabledIds) {
                GlobalShortcutAction.OpenSpotlight
            } else {
                null
            }
        }
        // Ctrl+Alt+Q is resolved before the bare-Alt chords so an extra Ctrl never changes its meaning.
        if (ctrlPressed && altPressed && keyCode == KeyEvent.KEYCODE_Q) {
            return if (WorkstationShortcutId.REGION_SCREENSHOT.prefKey !in disabledIds) {
                GlobalShortcutAction.CaptureRegion
            } else {
                null
            }
        }
        if (altPressed && keyCode == KeyEvent.KEYCODE_TAB) {
            // The dispatcher opens the window switcher first; this stays as the < 2-window no-op
            // fallback and makes the chord resolve identically in the regression tests.
            return if (isWindowSwitcherEnabled(globalEnabled, disabledIds)) {
                GlobalShortcutAction.SwitchNextWindow
            } else {
                null
            }
        }
        if (altPressed && keyCode == KeyEvent.KEYCODE_ENTER && hasFocusedWindow) {
            return if (WorkstationShortcutId.TOGGLE_FULLSCREEN.prefKey !in disabledIds) {
                GlobalShortcutAction.ToggleFullscreen
            } else {
                null
            }
        }
        if (altPressed) {
            val layout = when (keyCode) {
                KeyEvent.KEYCODE_2 -> WindowTilingLayout.SPLIT_2_COLS
                KeyEvent.KEYCODE_3 -> WindowTilingLayout.SPLIT_3_COLS
                KeyEvent.KEYCODE_4 -> WindowTilingLayout.SPLIT_4_COLS
                KeyEvent.KEYCODE_5 -> WindowTilingLayout.SPLIT_5_COLS
                KeyEvent.KEYCODE_6 -> WindowTilingLayout.SPLIT_6_GRID
                KeyEvent.KEYCODE_8 -> WindowTilingLayout.SPLIT_8_GRID
                KeyEvent.KEYCODE_G -> WindowTilingLayout.SPLIT_4_GRID
                else -> null
            }
            if (layout != null) {
                return if (WorkstationShortcutId.WINDOW_TILING.prefKey !in disabledIds) {
                    GlobalShortcutAction.ApplyTiling(layout)
                } else {
                    null
                }
            }
        }
        if (ctrlPressed && keyCode == KeyEvent.KEYCODE_W && hasFocusedWindow) {
            return if (WorkstationShortcutId.CLOSE_WINDOW.prefKey !in disabledIds) {
                GlobalShortcutAction.CloseFocusedWindow
            } else {
                null
            }
        }
        if (keyCode == KeyEvent.KEYCODE_ESCAPE && hasFocusedWindow && focusedIsFullscreen) {
            return if (WorkstationShortcutId.EXIT_FULLSCREEN_ESC.prefKey !in disabledIds) {
                GlobalShortcutAction.ExitFullscreen
            } else {
                null
            }
        }
        return null
    }
}

/**
 * Floating Liquid Glass Keyboard Shortcuts Cheatsheet & Toggle Panel inside DeX Desktop.
 */
@Composable
fun DexKeyboardShortcutsPopover(
    maxHeight: Dp = 560.dp,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val globalEnabled by AppPrefs.globalShortcutsEnabledFlow.collectAsState()
    val disabledIds by AppPrefs.disabledShortcutIdsFlow.collectAsState()
    LaunchedEffect(Unit) { AppPrefs.hydrateFlows(ctx) }

    val activeCount = WorkstationShortcutCatalog.countActiveGlobalShortcuts(globalEnabled, disabledIds)
    val customized = WorkstationShortcutCatalog.hasCustomizations(globalEnabled, disabledIds)
    val shape = RoundedCornerShape(20.dp)

    Column(
        modifier = modifier
            .desktopPanelEntrance()
            .widthIn(max = 368.dp)
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .liquidGlassSurface(
                shape = shape,
                fill = OpalPalette.SolidPopoverFill,
                rim = OpalPalette.SolidPopoverRim,
                elevation = 26.dp,
            )
            .pointerInput(Unit) { detectTapGestures {} }
            .padding(12.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier.weight(1f),
            ) {
                OpalText(text = stringResource(R.string.shortcuts_popover_title), fontSize = 14.sp, fontWeight = FontWeight.Bold)
                OpalStatusBadge(
                    label = WorkstationShortcutCatalog.formatCompactStatus(globalEnabled, disabledIds),
                    color = if (globalEnabled && activeCount > 0) OpalPalette.AccentEmerald else OpalPalette.TextMuted,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (customized) {
                    Box(
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(OpalPalette.ChipActiveFill)
                            .clickable { AppPrefs.resetKeyboardShortcuts(ctx) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        OpalText(
                            text = stringResource(R.string.common_restore_defaults),
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = OpalPalette.AccentBlue,
                        )
                    }
                }
                OpalButton(label = stringResource(R.string.common_done), compact = true, filled = false, onClick = onDismiss)
            }
        }

        Spacer(Modifier.height(8.dp))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .desktopVerticalScroll(rememberScrollState()),
        ) {
            // Outranks the whole catalogue below, so it is listed first in the popover as well.
            KeyMappingSwitchRow(ctx)
            Spacer(Modifier.height(8.dp))
            KeyboardShortcutsBody(
                globalEnabled = globalEnabled,
                disabledIds = disabledIds,
                compact = true,
                onToggleGlobal = { AppPrefs.setGlobalShortcutsEnabled(ctx, it) },
                onToggleItem = { id, enabled -> AppPrefs.setShortcutEnabled(ctx, id, enabled) },
            )
        }
    }
}

/**
 * Inner content for [OpalCollapsibleSectionCard] in Tab 1 ("显示与外设") without nested outer glass cards.
 */
@Composable
fun ConsoleKeyboardShortcutsSectionContent() {
    val ctx = LocalContext.current
    val globalEnabled by AppPrefs.globalShortcutsEnabledFlow.collectAsState()
    val disabledIds by AppPrefs.disabledShortcutIdsFlow.collectAsState()
    LaunchedEffect(Unit) { AppPrefs.hydrateFlows(ctx) }

    val customized = WorkstationShortcutCatalog.hasCustomizations(globalEnabled, disabledIds)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        // Rendered above the catalogue on purpose: while it is on, every row below gives way.
        KeyMappingSwitchRow(ctx)
        if (customized) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                OpalText(
                    text = WorkstationShortcutCatalog.formatDetailSubtitle(globalEnabled, disabledIds),
                    fontSize = 11.5.sp,
                    color = OpalPalette.TextSecondary,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                OpalText(
                    text = stringResource(R.string.common_restore_defaults),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OpalPalette.AccentBlue,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(OpalPalette.ChipActiveFill)
                        .clickable { AppPrefs.resetKeyboardShortcuts(ctx) }
                        .padding(horizontal = 9.dp, vertical = 4.dp),
                )
            }
        }
        KeyboardShortcutsBody(
            globalEnabled = globalEnabled,
            disabledIds = disabledIds,
            compact = false,
            showMasterSwitch = true,
            onToggleGlobal = { AppPrefs.setGlobalShortcutsEnabled(ctx, it) },
            onToggleItem = { id, enabled -> AppPrefs.setShortcutEnabled(ctx, id, enabled) },
        )
    }
}

/**
 * "按键完全映射到应用" master switch, rendered above the shortcut catalogue because it outranks it:
 * while it is on, `Alt+Tab`, a bare `Win` tap, `Ctrl+Alt+Q`, `Alt+2/3/4/G`, `Ctrl+W`, `Alt+Enter`
 * and IME switch keys all go to the focused app instead of OpalDesk.
 *
 * It is a superset of "全局快捷键" rather than a peer: turning the global switches off only stops the
 * chords OpalDesk knows about, while this switch also stops the ones it does not (an app's own
 * `Alt+Tab` menu lives in the app). Both stay independent so a user can go back to the desktop
 * shortcuts without losing the per-shortcut choices they made.
 */
@Composable
private fun KeyMappingSwitchRow(ctx: Context) {
    val keyMappingToApp by AppPrefs.keyMappingToAppEnabledFlow.collectAsState()
    val cardShape = RoundedCornerShape(13.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(OpalPalette.ChipFill)
            .border(0.75.dp, OpalPalette.BorderHairline, cardShape)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        OpalSwitchRow(
            title = stringResource(R.string.keymap_switch_title),
            subtitle = stringResource(R.string.keymap_switch_subtitle),
            checked = keyMappingToApp,
            onCheckedChange = { enabled ->
                // One path for the settings page and the adb rescue broadcast: persist the switch, drop
                // the Esc×2 override, write the OPALDESK_KEYMAP anchor, re-arm the daemon side-channel.
                BridgeClient.applyKeyMappingToApp(ctx = ctx, enabled = enabled, source = "settings")
            },
        )
    }
}

/**
 * Recorded window-switcher chord row (`TX_SET_SWITCHER_CHORD`).
 *
 * Rendered by [KeyboardShortcutsBody], i.e. in the DeX popover, the console card and the settings
 * section alike, so the recording lives wherever the shortcut list lives. The interaction is:
 *
 * 1. **Record** takes local focus and turns the row into a capture surface
 *    ([androidx.compose.ui.input.key.onPreviewKeyEvent] on the row itself); the prompt says so.
 * 2. The first `ACTION_DOWN` that is not a modifier becomes the chord; a refused key keeps the row in
 *    capture and shows the reason instead of silently ignoring the press.
 * 3. The chord is stored ([AppPrefs.setSwitcherChord]) and pushed to the running daemon, so it applies
 *    without a daemon restart; the built-in `Win+`` ` / `Win+Tab` / `Alt+Tab` aliases stay in place.
 * 4. **Esc** cancels the capture without touching the stored chord; **Reset** goes back to `Win+`` `.
 */
@Composable
internal fun SwitcherChordRow(
    enabled: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val encoded by AppPrefs.switcherChordFlow.collectAsState()
    val chord = remember(encoded) { SwitcherChordCodec.parse(encoded) }
    var recording by remember { mutableStateOf(false) }
    var rejection by remember { mutableStateOf<SwitcherChordRejection?>(null) }
    val focusRequester = remember { FocusRequester() }
    val cardShape = RoundedCornerShape(13.dp)

    LaunchedEffect(Unit) { AppPrefs.hydrateFlows(ctx) }
    // Capturing needs the row to hold focus: the settings window owns the key stream while it is up,
    // and `onPreviewKeyEvent` only fires on the focused node.
    LaunchedEffect(recording) { if (recording) runCatching { focusRequester.requestFocus() } }

    fun store(next: SwitcherChord) {
        AppPrefs.setSwitcherChord(ctx, next)
        BridgeClient.pushSwitcherChordAsync(ctx)
        recording = false
        rejection = null
    }

    val captureModifier = if (recording) {
        Modifier
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                val native = event.nativeKeyEvent
                if (native.action == KeyEvent.ACTION_UP) {
                    // A modifier released without any main key is the "modifier only" refusal; the
                    // press itself stays silent so a chord can be built up in the natural order.
                    if (isModifierOnlyKeyCode(native.keyCode)) {
                        rejection = SwitcherChordRejection.MODIFIER_ONLY
                    }
                    return@onPreviewKeyEvent true
                }
                if (native.action != KeyEvent.ACTION_DOWN) return@onPreviewKeyEvent true
                if (native.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                    recording = false
                    rejection = null
                    return@onPreviewKeyEvent true
                }
                when (val capture = SwitcherChordCodec.capture(native.keyCode, native.metaState)) {
                    is SwitcherChordCapture.Accepted -> store(capture.chord)
                    is SwitcherChordCapture.Rejected -> capture.reason
                        .takeIf { it != SwitcherChordRejection.MODIFIER_ONLY }
                        ?.let { rejection = it }
                }
                true
            }
    } else {
        Modifier
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(OpalPalette.ChipFill)
            .border(
                width = if (recording) 1.dp else 0.75.dp,
                color = if (recording) OpalPalette.AccentBlue else OpalPalette.BorderHairline,
                shape = cardShape,
            )
            .then(captureModifier)
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .alpha(if (enabled) 1f else 0.48f),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    ShortcutKeyCapRow(keys = chord.labels, active = enabled)
                    OpalText(
                        text = stringResource(R.string.shortcut_switcher_chord_title),
                        fontSize = if (compact) 12.sp else 13.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                OpalText(
                    text = stringResource(R.string.shortcut_switcher_chord_subtitle),
                    fontSize = if (compact) 10.sp else 11.sp,
                    color = OpalPalette.TextMuted,
                )
            }
            Spacer(Modifier.width(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OpalButton(
                    label = stringResource(R.string.shortcut_switcher_chord_record),
                    compact = true,
                    filled = !recording,
                    enabled = enabled,
                    onClick = {
                        rejection = null
                        recording = !recording
                    },
                )
                OpalButton(
                    label = stringResource(R.string.shortcut_switcher_chord_reset),
                    compact = true,
                    filled = false,
                    enabled = enabled && chord != SwitcherChord.DEFAULT,
                    onClick = { store(SwitcherChord.DEFAULT) },
                )
            }
        }
        val hint = when {
            // A refusal outranks the prompt: staying in capture while saying nothing would look like a
            // dropped keypress.
            rejection != null -> stringResource(
                when (rejection) {
                    SwitcherChordRejection.MODIFIER_ONLY -> R.string.shortcut_switcher_chord_reject_modifier_only
                    SwitcherChordRejection.UNSUPPORTED_KEY -> R.string.shortcut_switcher_chord_reject_unsupported
                    SwitcherChordRejection.NEEDS_MODIFIER -> R.string.shortcut_switcher_chord_reject_needs_modifier
                    SwitcherChordRejection.RESERVED, null -> R.string.shortcut_switcher_chord_reject_reserved
                },
            )
            recording -> stringResource(R.string.shortcut_switcher_chord_recording)
            else -> ""
        }
        if (hint.isNotEmpty()) {
            OpalText(
                text = hint,
                fontSize = if (compact) 10.sp else 11.sp,
                color = if (rejection != null) OpalPalette.AccentAmber else OpalPalette.AccentBlue,
            )
        }
    }
}

/**
 * Console Settings card under "显示与外设 → 键鼠与壁纸" allowing users to discover all
 * OpalDesk keyboard shortcuts and toggle them globally or individually before entering DeX.
 */
@Composable
fun ConsoleKeyboardShortcutsCard(
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val globalEnabled by AppPrefs.globalShortcutsEnabledFlow.collectAsState()
    val disabledIds by AppPrefs.disabledShortcutIdsFlow.collectAsState()
    var expanded by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { AppPrefs.hydrateFlows(ctx) }

    val activeCount = WorkstationShortcutCatalog.countActiveGlobalShortcuts(globalEnabled, disabledIds)
    val customized = WorkstationShortcutCatalog.hasCustomizations(globalEnabled, disabledIds)

    MacGlassSectionCard(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                OpalText(text = stringResource(R.string.shortcuts_card_title), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                OpalText(
                    text = WorkstationShortcutCatalog.formatDetailSubtitle(globalEnabled, disabledIds),
                    fontSize = 12.sp,
                    color = OpalPalette.TextSecondary,
                )
            }
            Spacer(Modifier.width(8.dp))
            OpalStatusBadge(
                label = WorkstationShortcutCatalog.formatCompactStatus(globalEnabled, disabledIds),
                color = if (globalEnabled && activeCount > 0) OpalPalette.AccentEmerald else OpalPalette.TextMuted,
            )
        }

        Spacer(Modifier.height(8.dp))
        // Listed before the master switch on purpose: when it is on, the catalogue below gives way.
        KeyMappingSwitchRow(ctx)
        Spacer(Modifier.height(6.dp))
        OpalSwitchRow(
            title = "启用桌面全局快捷键",
            subtitle = "关闭后，单键 Win / Alt+Tab / Ctrl+W / Alt+Enter / 分屏等快捷键全部原样透传给当前应用",
            checked = globalEnabled,
            onCheckedChange = { AppPrefs.setGlobalShortcutsEnabled(ctx, it) },
        )

        Spacer(Modifier.height(6.dp))
        val previewShape = RoundedCornerShape(12.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(previewShape)
                .background(OpalPalette.ChipFill)
                .border(0.75.dp, OpalPalette.BorderHairline, previewShape)
                .clickable { expanded = !expanded }
                .padding(horizontal = 11.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.weight(1f),
            ) {
                OpalText(
                    text = if (expanded) "收起快捷键列表" else "查看全部快捷键与单独开关",
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = OpalPalette.AccentBlue,
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (customized && expanded) {
                    OpalText(
                        text = "恢复默认",
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = OpalPalette.AccentBlue,
                        modifier = Modifier
                            .clip(CircleShape)
                            .background(OpalPalette.ChipActiveFill)
                            .clickable { AppPrefs.resetKeyboardShortcuts(ctx) }
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    )
                }
                OpalText(
                    text = if (expanded) "收起 ▴" else "展开 ▾",
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = OpalPalette.TextSecondary,
                )
            }
        }

        if (expanded) {
            Spacer(Modifier.height(10.dp))
            KeyboardShortcutsBody(
                globalEnabled = globalEnabled,
                disabledIds = disabledIds,
                compact = false,
                showMasterSwitch = false,
                onToggleGlobal = { AppPrefs.setGlobalShortcutsEnabled(ctx, it) },
                onToggleItem = { id, enabled -> AppPrefs.setShortcutEnabled(ctx, id, enabled) },
            )
        }
    }
}
