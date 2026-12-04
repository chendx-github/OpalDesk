package io.github.lengsukq.opaldesk.prefs

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class StageBarVisibility { FOLLOW, SHOW, HIDE, AUTO_HIDE }

data class StageModeConfig(val top: StageBarVisibility = StageBarVisibility.FOLLOW,
    val dock: StageBarVisibility = StageBarVisibility.AUTO_HIDE, val autoHideRail: Boolean = false) {
    fun topVisible(active: Boolean, normal: Boolean) = if (!active || top == StageBarVisibility.FOLLOW) normal else top != StageBarVisibility.HIDE
    // In Stage mode the Dock is the persistent navigation route. Legacy HIDE/FOLLOW
    // preferences are interpreted as auto-hide, never as the temporary quick pill.
    fun dockVisible(active: Boolean, normal: Boolean) = active || normal
    fun dockAutoHide(active: Boolean, normal: Boolean) = if (active) dock != StageBarVisibility.SHOW else normal
    fun dockOrbMode(active: Boolean, normal: Boolean) = !active && normal
}

object StageModePrefs {
    private val state = MutableStateFlow(StageModeConfig())
    private var loaded = false
    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences("stage_mode_v1", Context.MODE_PRIVATE)
    @Synchronized fun observe(ctx: Context): kotlinx.coroutines.flow.StateFlow<StageModeConfig> {
        if (!loaded) {
            val p = prefs(ctx)
            fun get(key: String) = StageBarVisibility.entries.firstOrNull { it.name == p.getString(key, "") } ?: StageBarVisibility.FOLLOW
            state.value = StageModeConfig(get("top"), get("dock"), p.getBoolean("autoHideRail", false))
            loaded = true
        }
        return state.asStateFlow()
    }
    @Synchronized fun update(ctx: Context, transform: (StageModeConfig) -> StageModeConfig) {
        observe(ctx)
        val next = transform(state.value)
        prefs(ctx).edit().putString("top", next.top.name).putString("dock", next.dock.name)
            .putBoolean("autoHideRail", next.autoHideRail).apply()
        state.value = next
    }
}
