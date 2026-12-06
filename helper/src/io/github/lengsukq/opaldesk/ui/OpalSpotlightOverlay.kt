package io.github.lengsukq.opaldesk.ui

import android.view.Display
import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.lengsukq.opaldesk.R
import io.github.lengsukq.opaldesk.search.OpalSpotlightEngine
import io.github.lengsukq.opaldesk.search.SpotlightItem
import kotlinx.coroutines.delay

/**
 * Keyboard & selection controller for [OpalSpotlightOverlay] so Host [android.app.Activity]
 * `dispatchKeyEvent` (both `MainActivity` and DeX `DesktopActivity`/`ExternalDesktopActivity`)
 * can drive `↑ / ↓ / Enter / Esc` cleanly before focus traversal or VirtualDisplay forwarding.
 */
@Stable
class OpalSpotlightController {
    var selectedIndex by mutableIntStateOf(0)
        internal set

    internal var currentSelectableItems: List<SpotlightItem> = emptyList()
    internal var onExecuteItem: ((SpotlightItem) -> Unit)? = null
    internal var onDismissOverlay: (() -> Unit)? = null
    private val consumedDownKeys = HashSet<Int>()

    fun resetSelection() {
        selectedIndex = 0
    }
    internal fun replaceSelectableItems(next: List<SpotlightItem>) {
        val previous = currentSelectableItems.getOrNull(selectedIndex)?.id
        currentSelectableItems = next
        selectedIndex = next.indexOfFirst { it.id == previous }.takeIf { it >= 0 } ?: 0
    }

    fun selectIndex(index: Int) {
        if (currentSelectableItems.isEmpty()) {
            selectedIndex = 0
            return
        }
        selectedIndex = index.coerceIn(0, currentSelectableItems.lastIndex)
    }

    fun handleKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_UP) {
            return consumedDownKeys.remove(code)
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false

        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                val count = currentSelectableItems.size
                if (count > 0) {
                    selectedIndex = if (selectedIndex <= 0) count - 1 else selectedIndex - 1
                }
                consumedDownKeys.add(code)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                val count = currentSelectableItems.size
                if (count > 0) {
                    selectedIndex = (selectedIndex + 1) % count
                }
                consumedDownKeys.add(code)
                return true
            }
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            -> {
                val chosen = currentSelectableItems.getOrNull(selectedIndex)
                if (chosen != null) {
                    onExecuteItem?.invoke(chosen)
                }
                consumedDownKeys.add(code)
                return true
            }
            KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_BACK,
            -> {
                onDismissOverlay?.invoke()
                consumedDownKeys.add(code)
                return true
            }
            else -> return false
        }
    }
}

@Composable
fun rememberOpalSpotlightController(): OpalSpotlightController = remember { OpalSpotlightController() }

/**
 * Pure JVM-testable top-inset layout policy for [OpalSpotlightOverlay] so punch-hole cameras,
 * notches, and status bars never occlude the search input on phones or tablets while preserving
 * centered upper placement on external monitors.
 */
internal object SpotlightLayoutPolicy {
    const val COMPACT_MIN_TOP_OFFSET_DP = 64f
    const val COMPACT_CUTOUT_CLEARANCE_DP = 24f
    const val WIDE_MIN_TOP_OFFSET_DP = 44f
    const val WIDE_MAX_TOP_OFFSET_DP = 92f
    const val WIDE_CUTOUT_CLEARANCE_DP = 20f

    fun computeTopOffsetDp(
        maxHeightDp: Float,
        isCompact: Boolean,
        safeTopInsetDp: Float,
    ): Float {
        val inset = safeTopInsetDp.coerceAtLeast(0f)
        val safeFloor = inset + if (isCompact) COMPACT_CUTOUT_CLEARANCE_DP else WIDE_CUTOUT_CLEARANCE_DP
        val preferred = if (isCompact) {
            maxOf(COMPACT_MIN_TOP_OFFSET_DP, safeFloor)
        } else {
            maxOf((maxHeightDp * 0.10f).coerceIn(WIDE_MIN_TOP_OFFSET_DP, WIDE_MAX_TOP_OFFSET_DP), safeFloor)
        }
        val maxAllowed = (maxHeightDp * 0.28f).coerceAtLeast(safeFloor)
        return preferred.coerceAtMost(maxAllowed)
    }
}

/**
 * Unified macOS Spotlight-style Liquid Glass centered search modal shared by Host Console
 * (`MainActivity`) and DeX Desktop (`OpalCompositorWorkspace`).
 *
 * Built exclusively on `androidx.compose.foundation` + [OpalPrimitives] (zero Material3).
 */
@Composable
fun OpalSpotlightOverlay(
    items: List<SpotlightItem>,
    recentIds: List<String>,
    placeholder: String = "",
    quickChips: List<Pair<String, String>> = emptyList(),
    controller: OpalSpotlightController = rememberOpalSpotlightController(),
    iconProvider: (@Composable (SpotlightItem) -> ImageBitmap?)? = null,
    appDrawerContent: (@Composable (query: String, modifier: Modifier) -> Unit)? = null,
    onSelectItem: (SpotlightItem) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    extraTopInsetDp: Float = 0f,
    onContextItem: ((SpotlightItem, Offset) -> Unit)? = null,
    autoShowKeyboard: Boolean = true,
    includeLocalDocuments: Boolean = false,
    onFileActions: ((SpotlightItem) -> Unit)? = null,
) {
    val drag = LocalSpotlightDrag.current
    val dragAlpha by androidx.compose.animation.core.animateFloatAsState(if (drag?.item != null || drag?.settling == true) 0.12f else 1f, androidx.compose.animation.core.tween(160), label = "spotlightDragFade")
    val ctx = LocalContext.current
    val resolvedPlaceholder = placeholder.ifBlank { stringResource(R.string.spotlight_default_placeholder) }
    val hostView = LocalView.current
    val focusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val searchState = rememberTextFieldState()
    val query = searchState.text.toString()
    var fieldFocused by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            if (fieldFocused) {
                val dispId = hostView.display?.displayId ?: Display.DEFAULT_DISPLAY
                OpalImeFocusTracker.setLocalTextFieldFocused(false, dispId)
            }
        }
    }

    LaunchedEffect(Unit) {
        delay(40L)
        runCatching { focusRequester.requestFocus() }
    }
    LaunchedEffect(query) { controller.resetSelection() }

    val trimmedQuery = query.trim()
    var categoryFilter by remember { mutableStateOf("all") }
    val showFusedAppGrid = appDrawerContent != null && trimmedQuery.isEmpty() && categoryFilter == "all"

    val documentRevision by io.github.lengsukq.opaldesk.search.SpotlightDocuments.revision.collectAsState()
    var documentItems by remember { mutableStateOf<List<SpotlightItem>>(emptyList()) }
    var documentQuery by remember { mutableStateOf("") }
    var resultRevision by remember { mutableStateOf(-1L) }
    LaunchedEffect(trimmedQuery, documentRevision, includeLocalDocuments) {
        documentItems = emptyList()
        documentQuery = ""
        if (includeLocalDocuments && trimmedQuery.isNotEmpty()) {
            delay(180)
            documentItems = io.github.lengsukq.opaldesk.search.SpotlightDocuments.search(ctx, trimmedQuery)
            documentQuery = trimmedQuery
            resultRevision = documentRevision
        }
    }
    val results = remember(items, trimmedQuery, recentIds, documentItems, documentQuery, documentRevision, resultRevision, categoryFilter) {
        val all = items + (if (documentQuery == trimmedQuery && resultRevision == documentRevision) documentItems else emptyList())
        OpalSpotlightEngine.search(
            items = all.filter { item -> when (categoryFilter) {
                "apps" -> item.category.name in listOf("APP", "RUNNING_WINDOW")
                "files" -> item.category.name in listOf("LOCAL_FILE", "SHELF_FILE")
                "workflows" -> item.category.name == "WORKFLOW"
                "actions" -> item.category.name in listOf("DEX_ACTION", "CONSOLE_ACTION", "CONSOLE_SECTION")
                else -> true
            } },
            query = trimmedQuery,
            recentIds = recentIds,
            maxResults = if (trimmedQuery.isEmpty()) 14 else 32,
        )
    }

    val recentHeader = stringResource(R.string.spotlight_section_recent)
    val runningWinHeader = stringResource(R.string.spotlight_section_windows)
    val (listEntries, flatSelectable) = remember(results, trimmedQuery, recentIds) {
        buildDisplayEntries(
            results = results.map { it.item },
            isEmptyQuery = trimmedQuery.isEmpty(),
            recentIdSet = recentIds.toSet(),
            ctx = ctx,
            recentHeader = recentHeader,
            runningWinHeader = runningWinHeader,
        )
    }

    androidx.compose.runtime.SideEffect {
        controller.replaceSelectableItems(if (showFusedAppGrid) emptyList() else flatSelectable)
    }
    controller.onExecuteItem = onSelectItem
    controller.onDismissOverlay = onDismiss

    // Auto-scroll LazyColumn when navigating with ↑/↓ hardware keys
    LaunchedEffect(controller.selectedIndex, listEntries) {
        if (flatSelectable.isEmpty()) return@LaunchedEffect
        val targetListIdx = listEntries.indexOfFirst {
            it is SpotlightListEntry.Row && it.flatIndex == controller.selectedIndex
        }
        if (targetListIdx >= 0) {
            val info = listState.layoutInfo
            val visible = info.visibleItemsInfo.any { it.index == targetListIdx }
            if (!visible) {
                runCatching { listState.animateScrollToItem((targetListIdx - 1).coerceAtLeast(0)) }
            }
        }
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(OpalPalette.ScrimColor.copy(alpha = (if (OpalPalette.isDark) 0.44f else 0.26f) * dragAlpha))
            .pointerInput(Unit) { detectTapGestures { onDismiss() } },
        contentAlignment = Alignment.TopCenter,
    ) {
        val isCompact = maxWidth < 520.dp
        val density = LocalDensity.current
        val cutoutInsetPx = maxOf(
            WindowInsets.displayCutout.getTop(density),
            hostView.rootWindowInsets?.displayCutout?.safeInsetTop ?: 0,
        )
        val statusInsetPx = WindowInsets.statusBars.getTop(density)
        val safeTopInsetDp = maxOf(
            with(density) { maxOf(cutoutInsetPx, statusInsetPx).toDp() },
            extraTopInsetDp.coerceAtLeast(0f).dp,
        )
        val topOffset = SpotlightLayoutPolicy.computeTopOffsetDp(
            maxHeightDp = maxHeight.value,
            isCompact = isCompact,
            safeTopInsetDp = safeTopInsetDp.value,
        ).dp
        val panelMaxH = (maxHeight - topOffset - 20.dp).coerceIn(240.dp, 600.dp)
        val panelShape = OpalShapes.panel

        Column(
            modifier = Modifier
                .padding(top = topOffset, start = 14.dp, end = 14.dp)
                .desktopPanelEntrance(travelDp = -6f)
                .then(Modifier.graphicsLayer { alpha = dragAlpha })
                .widthIn(max = if (appDrawerContent != null) 620.dp else 580.dp)
                .fillMaxWidth()
                .heightIn(max = panelMaxH)
                .liquidGlassSurface(
                    shape = panelShape,
                    fill = OpalPalette.SolidPopoverFill,
                    rim = OpalPalette.SolidPopoverRim,
                    elevation = 16.dp,
                )
                .pointerInput(Unit) { detectTapGestures {} }
                .padding(bottom = if (showFusedAppGrid) 10.dp else 0.dp),
        ) {
            SpotlightSearchHeader(
                searchState = searchState,
                autoShowKeyboard = autoShowKeyboard,
                placeholder = resolvedPlaceholder,
                isCompact = isCompact,
                focusRequester = focusRequester,
                controller = controller,
                onFocusChanged = { focused ->
                    fieldFocused = focused
                    val dispId = hostView.display?.displayId ?: Display.DEFAULT_DISPLAY
                    OpalImeFocusTracker.setLocalTextFieldFocused(focused, dispId)
                },
                onDismiss = onDismiss,
            )

            if (includeLocalDocuments) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val zh = ctx.resources.configuration.locales[0].language == "zh"
                    OpalButton(label = if (zh) "添加搜索目录" else "Add search folder", compact = true, filled = false,
                        onClick = {
                            runCatching { ctx.startActivity(android.content.Intent(ctx,
                                io.github.lengsukq.opaldesk.search.SpotlightDirectoryActivity::class.java)
                                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        })
                    val hasRoots = remember(documentRevision) {
                        io.github.lengsukq.opaldesk.search.SpotlightDocuments.roots(ctx).isNotEmpty() ||
                            io.github.lengsukq.opaldesk.search.SpotlightDocuments.mediaEnabled(ctx)
                    }
                    if (hasRoots && trimmedQuery.isNotEmpty() && (documentQuery != trimmedQuery || resultRevision != documentRevision)) {
                        OpalText(if (zh) "搜索文件中…" else "Searching files…", fontSize = 11.sp, color = OpalPalette.TextMuted, modifier = Modifier.align(Alignment.CenterVertically))
                    }
                    OpalButton(label = if (zh) "管理来源" else "Sources", compact = true, filled = false,
                        onClick = {
                            val docs = io.github.lengsukq.opaldesk.search.SpotlightDocuments
                            val roots = docs.roots(ctx).sorted()
                            val media = docs.mediaEnabled(ctx)
                            val labels = roots.map { (if (zh) "移除 · " else "Remove · ") + docs.rootLabel(it) } +
                                (if (media) (if (zh) "停用媒体库搜索" else "Disable media library") else (if (zh) "启用媒体库搜索" else "Enable media library")) +
                                (if (zh) "刷新索引" else "Refresh index")
                            runCatching {
                                android.app.AlertDialog.Builder(ctx).setTitle(if (zh) "文件搜索来源" else "File search sources")
                                    .setItems(labels.toTypedArray()) { _, i ->
                                        when {
                                            i < roots.size -> docs.forgetRoot(ctx, roots[i])
                                            i == roots.size && media -> docs.disableMedia(ctx)
                                            i == roots.size -> ctx.startActivity(android.content.Intent(ctx,
                                                io.github.lengsukq.opaldesk.search.SpotlightDirectoryActivity::class.java)
                                                .putExtra("media", true).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                                            else -> docs.invalidate()
                                        }
                                    }.setNegativeButton(android.R.string.cancel, null).show()
                            }
                        })
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    val zh = ctx.resources.configuration.locales[0].language == "zh"
                    listOf("all" to if (zh) "全部" else "All", "apps" to if (zh) "应用" else "Apps",
                        "files" to if (zh) "文件" else "Files", "workflows" to if (zh) "工作台" else "Workspaces",
                        "actions" to if (zh) "指令" else "Actions").forEach { (key, title) ->
                        OpalButton(label = title, compact = true, filled = categoryFilter == key,
                            onClick = { categoryFilter = key; controller.resetSelection() })
                    }
                }
            }
            if (showFusedAppGrid && appDrawerContent != null) {
                appDrawerContent(
                    trimmedQuery,
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                )
            } else {
                if (trimmedQuery.isEmpty() && quickChips.isNotEmpty()) {
                    SpotlightQuickChipsBar(
                        quickChips = quickChips,
                        onSelectChip = { fillQuery ->
                            searchState.edit { replace(0, length, fillQuery) }
                            controller.resetSelection()
                        },
                    )
                }

                if (listEntries.isEmpty()) {
                    SpotlightEmptyResults(trimmedQuery = trimmedQuery)
                } else {
                    SpotlightResultsList(
                        listEntries = listEntries,
                        listState = listState,
                        controller = controller,
                        iconProvider = iconProvider,
                        onSelectItem = onSelectItem,
                        onContextItem = onContextItem,
                        onFileActions = onFileActions,
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                    )
                }

                if (!isCompact) {
                    SpotlightFooterBar(
                        isEmptyQuery = trimmedQuery.isEmpty(),
                        matchCount = flatSelectable.size,
                    )
                }
            }
        }
    }
}

@Composable
private fun SpotlightSearchHeader(
    searchState: TextFieldState,
    autoShowKeyboard: Boolean,
    placeholder: String,
    isCompact: Boolean,
    focusRequester: FocusRequester,
    controller: OpalSpotlightController,
    onFocusChanged: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val query = searchState.text.toString()
    val capsuleShape = OpalShapes.capsule
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 6.dp)
            .clip(capsuleShape)
            .background(LocalOpalColors.current.inputBg)
            .border(0.8.dp, OpalPalette.BorderSubtle, capsuleShape)
            .padding(horizontal = 13.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        OpalGlyphIcon(
            glyph = ChromeGlyph.SEARCH,
            tint = OpalPalette.AccentBlue,
            size = 17.dp,
        )
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (query.isEmpty()) {
                OpalText(
                    text = placeholder,
                    fontSize = 14.5.sp,
                    color = OpalPalette.TextMuted,
                    maxLines = 1,
                )
            }
            BasicTextField(
                state = searchState,
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(showKeyboardOnFocus = autoShowKeyboard),
                textStyle = TextStyle(
                    color = OpalPalette.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                ),
                cursorBrush = SolidColor(OpalPalette.AccentBlue),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .onFocusChanged { onFocusChanged(it.isFocused) }
                    .onPreviewKeyEvent { controller.handleKeyEvent(it.nativeKeyEvent) },
            )
        }

        if (query.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .background(OpalPalette.ChipFill)
                    .clickable { searchState.edit { replace(0, length, "") } },
                contentAlignment = Alignment.Center,
            ) {
                OpalGlyphIcon(
                    glyph = ChromeGlyph.CLOSE,
                    tint = OpalPalette.TextSecondary,
                    size = 10.5.dp,
                )
            }
        }

        Box(
            modifier = Modifier
                .clip(CircleShape)
                .background(OpalPalette.ChipFill)
                .border(0.7.dp, OpalPalette.BorderHairline, CircleShape)
                .clickable(onClick = onDismiss)
                .padding(horizontal = 8.5.dp, vertical = 3.5.dp),
        ) {
            OpalText(
                text = if (isCompact) stringResource(R.string.common_cancel) else "Esc",
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                fontFamily = if (isCompact) null else FontFamily.Monospace,
                color = OpalPalette.TextSecondary,
                maxLines = 1,
            )
        }
    }
}
