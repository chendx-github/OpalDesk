package io.github.lengsukq.opaldesk.prefs

import android.content.Context
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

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

/** Legacy global preferences remain a fallback for older slots. */
object StageModePrefs {
    private fun legacy(ctx: Context): StageModeConfig {
        val p = ctx.applicationContext.getSharedPreferences("stage_mode_v1", Context.MODE_PRIVATE)
        fun get(key: String, fallback: StageBarVisibility) =
            StageBarVisibility.entries.firstOrNull { it.name == p.getString(key, "") } ?: fallback
        return StageModeConfig(get("top", StageBarVisibility.FOLLOW), get("dock", StageBarVisibility.AUTO_HIDE), p.getBoolean("autoHideRail", false))
    }

    fun current(ctx: Context): StageModeConfig = ProfileConfigStore.workingConfig.stageWorkspace?.config ?: legacy(ctx)

    fun observe(ctx: Context): kotlinx.coroutines.flow.Flow<StageModeConfig> {
        val fallback = legacy(ctx)
        return ProfileConfigStore.stateFlow.map { it.workingConfig.stageWorkspace?.config ?: fallback }.distinctUntilChanged()
    }

    fun update(ctx: Context, transform: (StageModeConfig) -> StageModeConfig) {
        ProfileConfigStore.hydrate(ctx)
        val fallback = legacy(ctx)
        ProfileConfigStore.updateWorkingConfig {
            val stage = it.stageWorkspace ?: SavedStageWorkspace(config = fallback)
            it.copy(stageWorkspace = stage.copy(config = transform(stage.config)))
        }
    }
}
