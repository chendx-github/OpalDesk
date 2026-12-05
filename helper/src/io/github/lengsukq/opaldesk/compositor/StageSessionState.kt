package io.github.lengsukq.opaldesk.compositor

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Session-local state of Stage Manager, independent from desktop content. */
@Stable
internal class StageSessionState {
    var groups by mutableStateOf<StageTaskGroups?>(null)
    var busy by mutableStateOf(false)
    var addAppPicker by mutableStateOf(false)
    var pickerSplitAssist by mutableStateOf<StageSplitAssist?>(null)
    var moveRequest by mutableStateOf<Pair<Int, Int>?>(null)
    var switchRequest by mutableStateOf<StageGroupSwitchRequest?>(null)
    var appDropRequest by mutableStateOf<Pair<String, Int>?>(null)
    var hoverId by mutableStateOf<Int?>(null)
    var railRevealed by mutableStateOf(false)
    var railBounds by mutableStateOf<androidx.compose.ui.geometry.Rect?>(null)
    var mergeRequest by mutableStateOf<Int?>(null)
    var menuGroupId by mutableStateOf<Int?>(null)
    var joinNextAppKey by mutableStateOf<String?>(null)
    var ghosts by mutableStateOf<List<StageWindowGhost>>(emptyList())
    val layoutStamps = mutableMapOf<Int, StageLayoutStamp>()
    val savedLayouts = mutableMapOf<Int, StageSavedLayout>()
    val layoutFailures = mutableMapOf<Int, StageLayoutStamp>()
    var snapRequest by mutableStateOf<StageSnapRequest?>(null)
    var tilingRequest by mutableStateOf<io.github.lengsukq.opaldesk.protocol.WindowTilingLayout?>(null)
    var frameRequest by mutableStateOf<Map<Int, io.github.lengsukq.opaldesk.protocol.WindowRect>?>(null)
    var splitAssist by mutableStateOf<StageSplitAssist?>(null)
    var splitSelection by mutableStateOf<StageSplitSelection?>(null)
    var pendingSplit by mutableStateOf<StageSplitSelection?>(null)
    val managedWindows = mutableSetOf<Int>()
    val dropTargets = mutableMapOf<Int, androidx.compose.ui.geometry.Rect>()

    fun clearTransientRequests() {
        addAppPicker = false
        pickerSplitAssist = null
        moveRequest = null
        switchRequest = null
        appDropRequest = null
        mergeRequest = null
        snapRequest = null
        tilingRequest = null
        frameRequest = null
        splitAssist = null
        splitSelection = null
        pendingSplit = null
        joinNextAppKey = null
        hoverId = null
        menuGroupId = null
        railRevealed = false
        railBounds = null
        dropTargets.clear()
    }
}
